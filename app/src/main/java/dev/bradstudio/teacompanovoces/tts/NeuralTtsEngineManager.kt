package dev.bradstudio.teacompanovoces.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.util.Log
import android.util.LruCache
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
import dev.bradstudio.teacompanovoces.model.NeuralVoiceSpec
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Gestor central singleton del motor neuronal local (sherpa-onnx VITS/Piper).
 * Compartido entre la UI de TEAcompaño: Voces y el servicio del sistema TeacompanoTtsService.
 */
class NeuralTtsEngineManager private constructor(context: Context) {

    data class VoiceDownloadState(
        val activeVoiceId: String? = null,
        val progress: Float = 0f,
        val errorMessage: String? = null
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Único lock nativo: espeak-ng usa estado C estático global.
    private val nativeTtsLock = Any()
    private val engines = mutableMapOf<String, OfflineTts>()
    private val warmedUpVoices = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val liveSynthesisCount = AtomicInteger(0)
    private var prewarmJob: Job? = null

    // Caché ultrarrápida en RAM (6 MB) + disco persistente para pictogramas y frases cortas CAA (<3 ms de respuesta).
    private val ramPcmCache = object : LruCache<String, ByteArray>(6 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ByteArray): Int = value.size.coerceAtLeast(1)
    }
    private val diskCacheDir: File by lazy {
        File(appContext.filesDir, PCM_CACHE_DIR).apply { mkdirs() }
    }

    @Volatile
    private var cachedManifestJson: JSONObject? = null

    @Volatile
    private var manifestCacheInitialized = false

    private val _downloadState = MutableStateFlow(VoiceDownloadState())
    val downloadState: StateFlow<VoiceDownloadState> = _downloadState.asStateFlow()

    private val _downloadedVoiceIds = MutableStateFlow<Set<String>>(emptySet())
    val downloadedVoiceIds: StateFlow<Set<String>> = _downloadedVoiceIds.asStateFlow()

    private val _availableUpdates = MutableStateFlow<Map<String, Int>>(emptyMap())
    val availableUpdates: StateFlow<Map<String, Int>> = _availableUpdates.asStateFlow()

    private val _isSpeakingPreview = MutableStateFlow(false)
    val isSpeakingPreview: StateFlow<Boolean> = _isSpeakingPreview.asStateFlow()

    private val previewToken = AtomicInteger(0)
    private var previewAudioTrack: AudioTrack? = null

    init {
        refreshDownloadedVoices()
        val fastPrefs = VoicePreferencesRepository.getInstance(appContext).getCachedSnapshot()
        val primaryId = resolveBestAvailableVoiceId(null, fastPrefs.defaultSpanishVoiceId)
        if (primaryId != null) {
            warmUpVoice(primaryId)
        }
        scope.launch {
            ensureManifestLoaded()
            delay(10_000L)
            checkForVoiceUpdates()
        }
    }

    fun warmUpVoice(voiceId: String) {
        scope.launch {
            warmUpVoiceInternal(voiceId)
            scheduleCoreAacPrewarm(voiceId)
        }
    }

    private fun warmUpVoiceInternal(voiceId: String) {
        if (!isVoiceDownloaded(voiceId)) return
        synchronized(nativeTtsLock) {
            val engine = getOrCreateEngineLocked(voiceId) ?: return
            if (warmedUpVoices.add(voiceId) && liveSynthesisCount.get() == 0) {
                runCatching { engine.generate("Hola.", 0, 1.0f) }
            }
        }
    }

    private fun scheduleCoreAacPrewarm(voiceId: String) {
        if (!isVoiceDownloaded(voiceId)) return
        prewarmJob?.cancel()
        prewarmJob = scope.launch {
            val prefs = VoicePreferencesRepository.getInstance(appContext).getCachedSnapshot()
            val baseRate = if (voiceId == prefs.defaultSpanishVoiceId) {
                prefs.baseSpeechRate
            } else {
                getDefaultRate(voiceId)
            }
            val effectiveSpeed = baseRate.coerceIn(0.55f, 1.35f)
            val isBoyVoice = voiceId == "es-es-sebas"

            for (word in CORE_AAC_PREWARM_WORDS) {
                while (liveSynthesisCount.get() > 0) {
                    delay(40L)
                }
                if (!isVoiceDownloaded(voiceId)) break
                val normalized = normalizeAacShortSentence(word)
                val key = buildPcmCacheKey(voiceId, effectiveSpeed, normalized)
                if (ramPcmCache.get(key) != null || diskCacheFileFor(key).exists()) {
                    continue
                }
                val synth = synthesizeNaturalSentenceAudio(
                    voiceId = voiceId,
                    preparedSentence = normalized,
                    effectiveSpeed = effectiveSpeed,
                    isBoyVoice = isBoyVoice,
                    shouldStop = { liveSynthesisCount.get() > 0 }
                ) ?: continue

                val trimmed = trimLeadingSilence(synth.samples, synth.sampleRate)
                applyEdgeFade(trimmed, synth.sampleRate)
                val pcmBytes = floatToPcm16Le(trimmed)
                saveToPcmCache(key, pcmBytes)
                delay(15L)
            }
        }
    }

    private fun buildPcmCacheKey(voiceId: String, effectiveSpeed: Float, sentence: String): String {
        val ver = getLocalVersion(voiceId)
        val speedBucket = (effectiveSpeed * 20f).roundToInt()
        return "$CACHE_SCHEMA|$voiceId|v$ver|s$speedBucket|$sentence"
    }

    private fun diskCacheFileFor(cacheKey: String): File {
        val digest = MessageDigest.getInstance("SHA-256").digest(cacheKey.toByteArray(Charsets.UTF_8))
        val hex = buildString(32) {
            for (i in 0 until 16) {
                append(String.format(Locale.US, "%02x", digest[i].toInt() and 0xFF))
            }
        }
        return File(diskCacheDir, "$hex.pcm")
    }

    private fun getFromPcmCache(cacheKey: String): ByteArray? {
        ramPcmCache.get(cacheKey)?.let { return it }
        val file = diskCacheFileFor(cacheKey)
        if (!file.exists()) return null
        val len = file.length()
        if (len < 256L || len > 320_000L) return null
        return runCatching {
            file.readBytes().also { bytes ->
                ramPcmCache.put(cacheKey, bytes)
            }
        }.getOrNull()
    }

    private fun saveToPcmCache(cacheKey: String, pcmBytes: ByteArray) {
        if (pcmBytes.isEmpty() || pcmBytes.size > 320_000) return
        ramPcmCache.put(cacheKey, pcmBytes)
        runCatching {
            val target = diskCacheFileFor(cacheKey)
            if (!target.exists()) {
                val tmp = File(diskCacheDir, "${target.name}.tmp")
                tmp.writeBytes(pcmBytes)
                tmp.renameTo(target)
                pruneDiskCacheIfNeeded()
            }
        }
    }

    private fun pruneDiskCacheIfNeeded() {
        val files = diskCacheDir.listFiles() ?: return
        if (files.size <= 450) return
        files.sortedBy { it.lastModified() }
            .take(files.size - 380)
            .forEach { runCatching { it.delete() } }
    }

    private fun clearAllPcmCache() {
        ramPcmCache.evictAll()
        runCatching {
            diskCacheDir.listFiles()?.forEach { it.delete() }
        }
    }

    fun refreshDownloadedVoices() {
        val ready = VoiceCatalog.allVoices
            .filter { isVoiceDownloaded(it.id) }
            .map { it.id }
            .toSet()
        _downloadedVoiceIds.value = ready
    }

    fun isVoiceDownloaded(voiceId: String): Boolean {
        val spec = VoiceCatalog.findById(voiceId) ?: return false
        if (spec.isComingSoon) return false
        val baseDir = File(appContext.filesDir, spec.assetDir)
        val marker = File(baseDir, spec.markerName)
        val modelFile = File(baseDir, spec.modelName)
        val tokensFile = File(baseDir, "tokens.txt")
        val dataDir = File(File(appContext.filesDir, SHARED_ESPEAK_DIR), "espeak-ng-data")
        return marker.exists() &&
            modelFile.exists() &&
            modelFile.length() > MIN_MODEL_BYTES &&
            tokensFile.exists() &&
            dataDir.exists()
    }

    fun resolveBestAvailableVoiceId(requestedId: String?, preferredDefaultId: String): String? {
        if (requestedId != null && isVoiceDownloaded(requestedId)) {
            return requestedId
        }
        if (isVoiceDownloaded(preferredDefaultId)) {
            return preferredDefaultId
        }
        return VoiceCatalog.availableSpanishVoices()
            .firstOrNull { isVoiceDownloaded(it.id) }
            ?.id
    }

    private fun manifestKeyFor(voiceId: String): String? = when (voiceId) {
        "es-es-isabella" -> "girl_neural"
        "es-es-sebas" -> "boy_neural"
        else -> null
    }

    fun getLocalVersion(voiceId: String): Int {
        val spec = VoiceCatalog.findById(voiceId) ?: return 0
        if (!isVoiceDownloaded(voiceId)) return 0
        val versionFile = File(File(appContext.filesDir, spec.assetDir), "${spec.modelName}.version")
        return if (versionFile.exists()) {
            versionFile.readText().trim().toIntOrNull() ?: 1
        } else {
            1
        }
    }

    private fun ensureManifestLoaded(): JSONObject? {
        cachedManifestJson?.let { return it }
        if (manifestCacheInitialized) return null
        val manifestFile = File(appContext.filesDir, "voices_manifest.json")
        val loaded = if (manifestFile.exists()) {
            runCatching { JSONObject(manifestFile.readText()) }.getOrNull()
        } else {
            null
        }
        cachedManifestJson = loaded
        manifestCacheInitialized = true
        return loaded
    }

    private fun fetchManifestJson(): JSONObject? {
        val url = "$MANIFEST_URL?t=${System.currentTimeMillis()}"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 10_000
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("Cache-Control", "no-cache")
        }
        return try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            val parsed = JSONObject(body)
            cachedManifestJson = parsed
            manifestCacheInitialized = true
            runCatching {
                File(appContext.filesDir, "voices_manifest.json").writeText(body)
            }
            parsed
        } finally {
            conn.disconnect()
        }
    }

    private fun cachedManifestEntry(voiceId: String): JSONObject? {
        val root = ensureManifestLoaded() ?: return null
        val key = manifestKeyFor(voiceId) ?: voiceId
        return root.optJSONObject(key)
    }

    fun getDefaultRate(voiceId: String): Float {
        val fallback = VoiceCatalog.findById(voiceId)?.defaultPreviewRate ?: 0.90f
        val entry = cachedManifestJson?.optJSONObject(manifestKeyFor(voiceId) ?: voiceId)
            ?: cachedManifestEntry(voiceId)
            ?: return fallback
        return entry.optDouble("default_rate", fallback.toDouble()).toFloat()
    }

    fun checkForVoiceUpdates(onResult: (Map<String, Int>) -> Unit = {}) {
        scope.launch {
            val updates = runCatching {
                val manifest = fetchManifestJson() ?: return@runCatching emptyMap()
                val found = mutableMapOf<String, Int>()
                for (spec in VoiceCatalog.allVoices) {
                    if (spec.isComingSoon || !isVoiceDownloaded(spec.id)) continue
                    val key = manifestKeyFor(spec.id) ?: spec.id
                    val entry = manifest.optJSONObject(key) ?: continue
                    val remoteVersion = entry.optInt("version", 1)
                    if (remoteVersion > getLocalVersion(spec.id)) {
                        found[spec.id] = remoteVersion
                    }
                }
                found
            }.onFailure { err ->
                Log.w(TAG, "No se pudo verificar actualizaciones de voces", err)
            }.getOrDefault(emptyMap())

            _availableUpdates.value = updates
            withContext(Dispatchers.Main) {
                onResult(updates)
            }
        }
    }

    fun downloadVoice(
        voiceId: String,
        forceUpdate: Boolean = false,
        onComplete: (Boolean) -> Unit = {}
    ) {
        val spec = VoiceCatalog.findById(voiceId)
        if (spec == null || spec.isComingSoon) {
            onComplete(false)
            return
        }
        if (!forceUpdate && isVoiceDownloaded(voiceId)) {
            refreshDownloadedVoices()
            onComplete(true)
            return
        }
        if (_downloadState.value.activeVoiceId != null) return

        _downloadState.value = VoiceDownloadState(
            activeVoiceId = voiceId,
            progress = 0f,
            errorMessage = null
        )

        scope.launch {
            var success = false
            var errMsg: String? = null
            try {
                val baseDir = File(appContext.filesDir, spec.assetDir).apply { mkdirs() }
                val sharedEspeakParent = File(appContext.filesDir, SHARED_ESPEAK_DIR).apply { mkdirs() }
                val dataDir = File(sharedEspeakParent, "espeak-ng-data")
                if (!dataDir.exists()) {
                    unzipAssetToDir("$SHARED_ESPEAK_DIR/espeak-ng-data.zip", sharedEspeakParent)
                }

                val tokensFile = File(baseDir, "tokens.txt")
                if (!tokensFile.exists()) {
                    copyAssetToFile("${spec.assetDir}/tokens.txt", tokensFile)
                }

                val manifestEntry = runCatching {
                    val key = manifestKeyFor(voiceId) ?: voiceId
                    fetchManifestJson()?.optJSONObject(key)
                }.getOrNull()
                val remoteVersion = manifestEntry?.optInt("version", 1)
                    ?: _availableUpdates.value[voiceId]
                    ?: 1
                val rawUrl = manifestEntry?.optString("model_url")?.takeIf { it.isNotBlank() }
                    ?: spec.downloadUrl
                val cacheBustedUrl = "$rawUrl?t=${System.currentTimeMillis()}"

                val modelFile = File(baseDir, spec.modelName)
                val tmpFile = File(baseDir, "${spec.modelName}.tmp")
                if (tmpFile.exists()) tmpFile.delete()

                val conn = (URL(cacheBustedUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 15_000
                    readTimeout = 30_000
                    instanceFollowRedirects = true
                    useCaches = false
                    setRequestProperty("Cache-Control", "no-cache")
                }
                try {
                    val code = conn.responseCode
                    if (code !in 200..299) {
                        throw IllegalStateException("HTTP $code")
                    }
                    val totalBytes = conn.contentLengthLong.takeIf { it > 0L } ?: spec.expectedSizeBytes
                    var downloaded = 0L
                    val buf = ByteArray(32 * 1024)
                    conn.inputStream.use { input ->
                        FileOutputStream(tmpFile).use { output ->
                            while (true) {
                                val read = input.read(buf)
                                if (read <= 0) break
                                output.write(buf, 0, read)
                                downloaded += read
                                val pct = (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 0.99f)
                                _downloadState.value = VoiceDownloadState(
                                    activeVoiceId = voiceId,
                                    progress = pct
                                )
                            }
                        }
                    }
                } finally {
                    conn.disconnect()
                }

                if (tmpFile.length() < MIN_MODEL_BYTES) {
                    val actualLen = tmpFile.length()
                    tmpFile.delete()
                    throw IllegalStateException("Archivo incompleto ($actualLen bytes)")
                }
                if (forceUpdate) {
                    stopPreview()
                    clearAllPcmCache()
                    synchronized(nativeTtsLock) {
                        engines.remove(voiceId)?.let { runCatching { it.release() } }
                        warmedUpVoices.remove(voiceId)
                    }
                }
                if (modelFile.exists()) modelFile.delete()
                if (!tmpFile.renameTo(modelFile)) {
                    throw IllegalStateException("No se pudo guardar el modelo en almacenamiento local")
                }
                File(baseDir, spec.markerName).writeText("ok")
                File(baseDir, "${spec.modelName}.version").writeText(remoteVersion.toString())
                _availableUpdates.value = _availableUpdates.value - voiceId
                if (_availableUpdates.value.isEmpty()) {
                    dev.bradstudio.teacompanovoces.updates.VoiceUpdateNotifier.cancelNotification(appContext)
                }
                refreshDownloadedVoices()
                warmUpVoiceInternal(voiceId)
                scheduleCoreAacPrewarm(voiceId)
                success = true
            } catch (t: Throwable) {
                Log.e(TAG, "Error descargando voz $voiceId", t)
                errMsg = t.message ?: "Error de descarga"
            }

            _downloadState.value = VoiceDownloadState(
                activeVoiceId = null,
                progress = if (success) 1f else 0f,
                errorMessage = errMsg
            )
            withContext(Dispatchers.Main) {
                onComplete(success)
            }
        }
    }

    fun deleteVoice(voiceId: String) {
        val spec = VoiceCatalog.findById(voiceId) ?: return
        stopPreview()
        clearAllPcmCache()
        synchronized(nativeTtsLock) {
            engines.remove(voiceId)?.let { runCatching { it.release() } }
            warmedUpVoices.remove(voiceId)
        }
        val baseDir = File(appContext.filesDir, spec.assetDir)
        File(baseDir, spec.modelName).delete()
        File(baseDir, "${spec.modelName}.tmp").delete()
        File(baseDir, spec.markerName).delete()
        File(baseDir, "${spec.modelName}.version").delete()
        _availableUpdates.value = _availableUpdates.value - voiceId
        refreshDownloadedVoices()
    }

    fun getOrCreateEngine(voiceId: String): OfflineTts? {
        synchronized(nativeTtsLock) {
            return getOrCreateEngineLocked(voiceId)
        }
    }

    private fun getOrCreateEngineLocked(voiceId: String): OfflineTts? {
        val spec = VoiceCatalog.findById(voiceId) ?: return null
        if (!isVoiceDownloaded(voiceId)) return null
        engines[voiceId]?.let { return it }

        // Mantener solo 1 modelo ONNX (~75 MB) activo en memoria nativa evita que Android
        // mate el servicio TTS en segundo plano por consumo excesivo de RAM.
        val otherKeys = engines.keys.filter { it != voiceId }
        for (other in otherKeys) {
            engines.remove(other)?.let { runCatching { it.release() } }
            warmedUpVoices.remove(other)
        }

        return buildOfflineTts(spec)?.also { created ->
            engines[voiceId] = created
        }
    }

    private fun buildOfflineTts(spec: NeuralVoiceSpec): OfflineTts? = runCatching {
        val baseDir = File(appContext.filesDir, spec.assetDir)
        val modelFile = File(baseDir, spec.modelName)
        val tokensFile = File(baseDir, "tokens.txt")
        val dataDir = File(File(appContext.filesDir, SHARED_ESPEAK_DIR), "espeak-ng-data")
        val manifestEntry = cachedManifestEntry(spec.id)
        val effNoiseScale = manifestEntry?.optDouble("noise_scale", spec.noiseScale.toDouble())?.toFloat()
            ?: spec.noiseScale
        val effNoiseScaleW = manifestEntry?.optDouble("noise_scale_w", spec.noiseScaleW.toDouble())?.toFloat()
            ?: spec.noiseScaleW
        val effLengthScale = manifestEntry?.optDouble("length_scale", spec.lengthScale.toDouble())?.toFloat()
            ?: spec.lengthScale

        val vitsConfig = OfflineTtsVitsModelConfig(
            model = modelFile.absolutePath,
            lexicon = "",
            tokens = tokensFile.absolutePath,
            dataDir = dataDir.absolutePath,
            dictDir = "",
            noiseScale = effNoiseScale,
            noiseScaleW = effNoiseScaleW,
            lengthScale = effLengthScale
        )
        val optimalThreads = Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        val modelConfig = OfflineTtsModelConfig(
            vits = vitsConfig,
            numThreads = optimalThreads,
            debug = false,
            provider = "cpu"
        )
        val config = OfflineTtsConfig(model = modelConfig)
        OfflineTts(assetManager = null, config = config)
    }.onFailure { err ->
        Log.e(TAG, "Error inicializando OfflineTts para ${spec.id}", err)
    }.getOrNull()

    private data class RawSynthesisResult(
        val samples: FloatArray,
        val sampleRate: Int
    )

    private fun generateRaw(
        voiceId: String,
        text: String,
        speed: Float,
        shouldStop: () -> Boolean
    ): RawSynthesisResult? {
        if (shouldStop()) return null
        synchronized(nativeTtsLock) {
            if (shouldStop()) return null
            val engine = getOrCreateEngineLocked(voiceId) ?: return null
            warmedUpVoices.add(voiceId)
            val audio = runCatching { engine.generate(text, 0, speed) }.getOrNull() ?: return null
            if (audio.samples.isEmpty()) return null
            val sr = engine.sampleRate().takeIf { it > 0 }
                ?: audio.sampleRate.takeIf { it > 0 }
                ?: DEFAULT_SAMPLE_RATE
            return RawSynthesisResult(audio.samples.copyOf(), sr)
        }
    }

    /**
     * Sintetiza texto cláusula por cláusula con caché instantánea RAM+disco (<3 ms) para
     * pictogramas y palabras frecuentes de comunicadores CAA como AsTeRICS Grid.
     */
    fun synthesizeStreaming(
        text: String,
        voiceId: String,
        systemSpeechRate: Int = 100,
        baseRate: Float = 0.90f,
        isSystemService: Boolean = false,
        shouldStop: () -> Boolean,
        onStart: (sampleRate: Int) -> Unit,
        onPcmChunk: (ByteArray) -> Unit
    ): Boolean {
        val clauses = splitIntoStreamingClauses(text)
        if (clauses.isEmpty()) return false
        if (!isVoiceDownloaded(voiceId)) return false

        val systemMultiplier = (systemSpeechRate.coerceIn(25, 300) / 100f)
        val effectiveSpeed = (baseRate * systemMultiplier).coerceIn(0.55f, 1.35f)
        val isBoyVoice = voiceId == "es-es-sebas"

        // Ruta ultrarrápida sin bloqueo nativo si el pictograma/frase corta ya está en caché RAM o disco.
        if (clauses.size == 1) {
            val normalizedSingle = normalizeAacShortSentence(clauses[0])
            if (normalizedSingle.length <= MAX_CACHED_CHARS) {
                val cacheKey = buildPcmCacheKey(voiceId, effectiveSpeed, normalizedSingle)
                val cachedPcm = getFromPcmCache(cacheKey)
                if (cachedPcm != null) {
                    if (shouldStop()) return false
                    onStart(DEFAULT_SAMPLE_RATE)
                    if (shouldStop()) return false
                    if (!isSystemService) {
                        onPcmChunk(floatToPcm16Le(FloatArray((DEFAULT_SAMPLE_RATE * 0.08f).toInt())))
                    }
                    onPcmChunk(cachedPcm)
                    val tailSec = if (isSystemService) 0.03f else 0.18f
                    onPcmChunk(floatToPcm16Le(FloatArray((DEFAULT_SAMPLE_RATE * tailSec).toInt())))
                    return true
                }
            }
        }

        liveSynthesisCount.incrementAndGet()
        try {
            var started = false
            var sampleRate = DEFAULT_SAMPLE_RATE

            for (idx in clauses.indices) {
                if (shouldStop()) return false
                val preparedClause = normalizeAacShortSentence(clauses[idx])
                val canCache = preparedClause.length <= MAX_CACHED_CHARS
                val cacheKey = if (canCache) buildPcmCacheKey(voiceId, effectiveSpeed, preparedClause) else null
                var pcmChunk = if (cacheKey != null) getFromPcmCache(cacheKey) else null

                if (pcmChunk == null) {
                    val synth = synthesizeNaturalSentenceAudio(
                        voiceId = voiceId,
                        preparedSentence = preparedClause,
                        effectiveSpeed = effectiveSpeed,
                        isBoyVoice = isBoyVoice,
                        shouldStop = shouldStop
                    ) ?: continue

                    if (synth.samples.isEmpty() || shouldStop()) continue
                    sampleRate = synth.sampleRate
                    val trimmed = trimLeadingSilence(synth.samples, sampleRate)
                    applyEdgeFade(trimmed, sampleRate)
                    pcmChunk = floatToPcm16Le(trimmed)
                    if (cacheKey != null) {
                        val toStore = pcmChunk
                        scope.launch { saveToPcmCache(cacheKey, toStore) }
                    }
                }

                if (shouldStop()) return false
                if (!started) {
                    started = true
                    onStart(sampleRate)
                    if (shouldStop()) return false
                    if (!isSystemService) {
                        onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * 0.08f).toInt())))
                    }
                } else {
                    val prevEnd = clauses[idx - 1].lastOrNull()
                    val pauseSec = if (prevEnd != null && prevEnd in charArrayOf(',', ';', ':')) 0.12f else 0.20f
                    onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * pauseSec).toInt())))
                }
                if (shouldStop()) return false
                onPcmChunk(pcmChunk)
            }

            if (!started || shouldStop()) return false
            val tailSec = if (isSystemService) 0.03f else 0.18f
            onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * tailSec).toInt())))
            return true
        } finally {
            liveSynthesisCount.decrementAndGet()
        }
    }

    private fun synthesizeNaturalSentenceAudio(
        voiceId: String,
        preparedSentence: String,
        effectiveSpeed: Float,
        isBoyVoice: Boolean,
        shouldStop: () -> Boolean
    ): RawSynthesisResult? {
        val words = preparedSentence.trim()
            .split(Regex("\\s+"))
            .filter { w -> w.any { it.isLetter() } }

        if (words.size == 1) {
            val coreWord = words[0].trimEnd('.', '!', '?', ',', ';', ':')
            val syllables = countSpanishSyllables(coreWord)
            val speed = when {
                syllables <= 1 -> (effectiveSpeed * (if (isBoyVoice) 0.68f else 0.94f)).coerceIn(0.64f, 0.78f)
                syllables == 2 -> (effectiveSpeed * (if (isBoyVoice) 0.85f else 0.98f)).coerceIn(0.70f, 0.90f)
                else -> effectiveSpeed
            }
            if (syllables <= 3) {
                val firstLetter = coreWord.firstOrNull { it.isLetter() }
                if (isBoyVoice && syllables <= 2 && firstLetter != null && firstLetter in BOY_EH_PREFIX_CONSONANTS) {
                    val rawEh = generateRaw(voiceId, "Eh: $coreWord; pa.", speed, shouldStop)
                    if (rawEh != null) {
                        val cut = extractFullTailSandwich(rawEh.samples, rawEh.sampleRate)
                        if (cut != null) {
                            return RawSynthesisResult(cut, rawEh.sampleRate)
                        }
                    }
                }
                val rawPa = generateRaw(voiceId, "$coreWord; pa.", speed, shouldStop)
                if (rawPa != null) {
                    val cut = extractFullTailSuffix(rawPa.samples, rawPa.sampleRate)
                    if (cut != null) {
                        return RawSynthesisResult(cut, rawPa.sampleRate)
                    }
                }
            }
            return generateRaw(voiceId, "$coreWord.", speed, shouldStop)
        }

        val totalSyllables = words.sumOf { countSpanishSyllables(it) }
        if (words.size == 2 && totalSyllables <= 4) {
            val corePhrase = preparedSentence.trim().trimEnd('.', '!', '?', ',', ';', ':')
            val speed = (effectiveSpeed * (if (isBoyVoice) 0.88f else 0.98f)).coerceIn(0.72f, 0.94f)
            val rawPa = generateRaw(voiceId, "$corePhrase; pa.", speed, shouldStop)
            if (rawPa != null) {
                val cut = extractFullTailSuffix(rawPa.samples, rawPa.sampleRate)
                if (cut != null) {
                    return RawSynthesisResult(cut, rawPa.sampleRate)
                }
            }
            return generateRaw(voiceId, "$corePhrase.", speed, shouldStop)
        }

        val part = if (preparedSentence.last() in charArrayOf('.', '!', '?', ',', ';', ':')) {
            preparedSentence
        } else {
            "$preparedSentence."
        }
        return generateRaw(voiceId, part, effectiveSpeed, shouldStop)
    }

    private fun computeFrameRms(samples: FloatArray, hop: Int, numFrames: Int): FloatArray {
        val rms = FloatArray(numFrames)
        for (i in 0 until numFrames) {
            val start = i * hop
            var sumSq = 0f
            for (k in 0 until hop) {
                val v = samples[start + k]
                sumSq += v * v
            }
            rms[i] = sqrt(sumSq / hop.toFloat())
        }
        return rms
    }

    /**
     * Extrae la palabra objetivo de "Eh: <palabra>; pa." preservando el 100% de la cola
     * natural de la vocal/consonante final (corte en los 2/3 finales del silencio previo a "pa.").
     */
    private fun extractFullTailSandwich(samples: FloatArray, sampleRate: Int): FloatArray? {
        val hop = (sampleRate * 0.005f).toInt().coerceAtLeast(1)
        val n = samples.size / hop
        if (n < 50) return null
        val rms = computeFrameRms(samples, hop, n)
        var peak = 0f
        for (v in rms) if (v > peak) peak = v
        if (peak < 1e-4f) return null

        val speechThr = maxOf(0.010f, peak * 0.14f)
        val valleyThr = maxOf(0.008f, peak * 0.13f)

        var firstSpeech = -1
        var lastSpeech = -1
        var activeCount = 0
        for (i in 0 until n) {
            if (rms[i] > speechThr) {
                if (firstSpeech == -1) firstSpeech = i
                lastSpeech = i
                activeCount++
            }
        }
        if (activeCount < 10 || firstSpeech < 0) return null

        var rightCut = -1
        var silRun = 0
        val loR = firstSpeech + 18
        for (rIdx in (lastSpeech - 5) downTo (loR + 1)) {
            if (rms[rIdx] < valleyThr) {
                silRun++
            } else {
                if (silRun >= 5) {
                    val vEnd = rIdx + silRun
                    val halfStart = rIdx + maxOf(1, (silRun * 2) / 3)
                    var minIdx = halfStart
                    var minVal = rms[halfStart]
                    for (j in (halfStart + 1)..vEnd) {
                        if (rms[j] < minVal) {
                            minVal = rms[j]
                            minIdx = j
                        }
                    }
                    rightCut = minIdx
                    break
                }
                silRun = 0
            }
        }
        if (rightCut < 0) return null

        var leftCut = -1
        silRun = 0
        val hiL = minOf(firstSpeech + 68, rightCut - 18)
        for (idx in (firstSpeech + 6) until hiL) {
            if (rms[idx] < valleyThr) {
                silRun++
            } else {
                if (silRun >= 5) {
                    val vStart = idx - silRun
                    val halfEnd = vStart + maxOf(2, (silRun * 2) / 3)
                    var minIdx = vStart
                    var minVal = rms[vStart]
                    for (j in (vStart + 1) until halfEnd) {
                        if (rms[j] < minVal) {
                            minVal = rms[j]
                            minIdx = j
                        }
                    }
                    leftCut = minIdx
                    break
                }
                silRun = 0
            }
        }
        if (leftCut < 0 || rightCut - leftCut < 18) return null

        val startSample = (leftCut * hop).coerceIn(0, samples.size)
        val endSample = (rightCut * hop).coerceIn(startSample, samples.size)
        if (endSample - startSample < hop * 14) return null
        return samples.copyOfRange(startSample, endSample)
    }

    private fun extractFullTailSuffix(samples: FloatArray, sampleRate: Int): FloatArray? {
        val hop = (sampleRate * 0.005f).toInt().coerceAtLeast(1)
        val n = samples.size / hop
        if (n < 30) return null
        val rms = computeFrameRms(samples, hop, n)
        var peak = 0f
        for (v in rms) if (v > peak) peak = v
        if (peak < 1e-4f) return null

        val speechThr = maxOf(0.010f, peak * 0.14f)
        val valleyThr = maxOf(0.008f, peak * 0.13f)

        var firstSpeech = -1
        var lastSpeech = -1
        var activeCount = 0
        for (i in 0 until n) {
            if (rms[i] > speechThr) {
                if (firstSpeech == -1) firstSpeech = i
                lastSpeech = i
                activeCount++
            }
        }
        if (activeCount < 8 || firstSpeech < 0) return null

        var rightCut = -1
        var silRun = 0
        val loR = firstSpeech + 8
        for (rIdx in (lastSpeech - 5) downTo (loR + 1)) {
            if (rms[rIdx] < valleyThr) {
                silRun++
            } else {
                if (silRun >= 5) {
                    val vEnd = rIdx + silRun
                    val halfStart = rIdx + maxOf(1, (silRun * 2) / 3)
                    var minIdx = halfStart
                    var minVal = rms[halfStart]
                    for (j in (halfStart + 1)..vEnd) {
                        if (rms[j] < minVal) {
                            minVal = rms[j]
                            minIdx = j
                        }
                    }
                    rightCut = minIdx
                    break
                }
                silRun = 0
            }
        }
        if (rightCut < 0) return null

        var firstNonZero = 0
        var foundNonZero = false
        for (i in 0..firstSpeech) {
            if (rms[i] > 0.002f) {
                firstNonZero = maxOf(0, i - 2)
                foundNonZero = true
                break
            }
        }
        val startFrame = if (foundNonZero) firstNonZero else 0
        val startSample = (startFrame * hop).coerceIn(0, samples.size)
        val endSample = (rightCut * hop).coerceIn(startSample, samples.size)
        if (endSample - startSample < hop * 10) return null
        return samples.copyOfRange(startSample, endSample)
    }

    /**
     * Recorta silencios digitales iniciales de VITS dejando solo ~6 ms previos al ataque
     * para eliminar cualquier demora perceptible antes de oír la voz.
     */
    private fun trimLeadingSilence(samples: FloatArray, sampleRate: Int): FloatArray {
        val hop = (sampleRate * 0.003f).toInt().coerceAtLeast(1)
        val n = samples.size / hop
        if (n < 6) return samples
        for (i in 0 until n) {
            val base = i * hop
            var sumSq = 0f
            for (k in 0 until hop) {
                val v = samples[base + k]
                sumSq += v * v
            }
            if (sqrt(sumSq / hop.toFloat()) > 0.0028f) {
                val keepStart = maxOf(0, (i - 2) * hop)
                return if (keepStart > 0) samples.copyOfRange(keepStart, samples.size) else samples
            }
        }
        return samples
    }

    fun speakPreview(text: String, voiceId: String, baseRate: Float) {
        stopPreview()
        val cleanText = text.trim()
        if (cleanText.isBlank() || !isVoiceDownloaded(voiceId)) return

        val token = previewToken.incrementAndGet()
        _isSpeakingPreview.value = true

        scope.launch {
            var track: AudioTrack? = null
            try {
                var totalFrames = 0
                synthesizeStreaming(
                    text = cleanText,
                    voiceId = voiceId,
                    systemSpeechRate = 100,
                    baseRate = baseRate,
                    isSystemService = false,
                    shouldStop = { previewToken.get() != token },
                    onStart = { sampleRate ->
                        val minBufBytes = AudioTrack.getMinBufferSize(
                            sampleRate,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT
                        ).coerceAtLeast(8192)

                        val created = AudioTrack.Builder()
                            .setAudioAttributes(
                                AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build()
                            )
                            .setAudioFormat(
                                AudioFormat.Builder()
                                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                    .setSampleRate(sampleRate)
                                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                                    .build()
                            )
                            .setBufferSizeInBytes(minBufBytes)
                            .setTransferMode(AudioTrack.MODE_STREAM)
                            .build()

                        synchronized(this@NeuralTtsEngineManager) {
                            if (previewToken.get() != token) {
                                created.release()
                                return@synthesizeStreaming
                            }
                            previewAudioTrack = created
                            track = created
                        }
                        runCatching {
                            created.playbackParams = PlaybackParams().setPitch(1.0f).setSpeed(1.0f)
                            created.play()
                        }
                    },
                    onPcmChunk = { pcmBytes ->
                        totalFrames += pcmBytes.size / 2
                        val activeTrack = track ?: return@synthesizeStreaming
                        var offset = 0
                        while (offset < pcmBytes.size && previewToken.get() == token) {
                            val chunk = minOf(4096, pcmBytes.size - offset)
                            activeTrack.write(pcmBytes, offset, chunk)
                            offset += chunk
                        }
                    }
                )

                val finishedTrack = track
                if (finishedTrack != null && previewToken.get() == token) {
                    val waitStart = System.currentTimeMillis()
                    while (
                        previewToken.get() == token &&
                        finishedTrack.playbackHeadPosition < totalFrames &&
                        System.currentTimeMillis() - waitStart < 5000L
                    ) {
                        Thread.sleep(20)
                    }
                    if (previewToken.get() == token) {
                        Thread.sleep(120)
                    }
                    runCatching { finishedTrack.stop() }
                }
            } catch (t: Throwable) {
                Log.e(TAG, "Error en vista previa de voz", t)
            } finally {
                synchronized(this@NeuralTtsEngineManager) {
                    if (previewAudioTrack === track) {
                        previewAudioTrack = null
                    }
                }
                runCatching { track?.release() }
                if (previewToken.get() == token) {
                    _isSpeakingPreview.value = false
                }
            }
        }
    }

    fun stopPreview() {
        previewToken.incrementAndGet()
        synchronized(this) {
            runCatching {
                previewAudioTrack?.pause()
                previewAudioTrack?.flush()
                previewAudioTrack?.stop()
                previewAudioTrack?.release()
            }
            previewAudioTrack = null
        }
        _isSpeakingPreview.value = false
    }

    /**
     * Divide por oraciones y, si una oración larga (>= 6 palabras) contiene comas/pausas,
     * transmite la primera cláusula de inmediato mientras el resto se sintetiza.
     */
    private fun splitIntoStreamingClauses(rawText: String): List<String> {
        val sentences = rawText
            .replace("¡", "")
            .replace("¿", "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val result = ArrayList<String>(sentences.size * 2)
        for (s in sentences) {
            val wordCount = s.split(' ').count { it.isNotBlank() }
            if (wordCount >= 6 && s.any { it in charArrayOf(',', ';', ':') }) {
                val subClauses = s.split(Regex("(?<=[,;:])\\s+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                var acc = ""
                for (sub in subClauses) {
                    val candidate = if (acc.isEmpty()) sub else "$acc $sub"
                    if (candidate.split(' ').count { it.isNotBlank() } >= 2) {
                        result.add(candidate)
                        acc = ""
                    } else {
                        acc = candidate
                    }
                }
                if (acc.isNotEmpty()) {
                    if (result.isNotEmpty()) {
                        result[result.lastIndex] = "${result.last()} $acc"
                    } else {
                        result.add(acc)
                    }
                }
            } else {
                result.add(s)
            }
        }
        return result
    }

    private fun normalizeAacShortSentence(sentence: String): String {
        val cleaned = sentence.trim().trim('"', '\'', '(', ')', '[', ']', ' ')
        val tokens = cleaned.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.size != 1) return cleaned.ifEmpty { sentence }
        val raw = tokens[0]
        val endPunct = if (raw.last() in charArrayOf('.', '!', '?', ',', ';', ':')) raw.last().toString() else ""
        val core = if (endPunct.isNotEmpty()) raw.dropLast(1) else raw
        val letters = core.filter { it.isLetter() }
        if (letters.isEmpty()) return sentence

        val normalizedCase = if (letters.length >= 2 && letters.all { it.isUpperCase() }) {
            core.lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }
        } else {
            core
        }
        val accentTarget = STANDALONE_AAC_ACCENTS[normalizedCase.lowercase(Locale.ROOT)]
        val finalCore = if (accentTarget != null) {
            if (normalizedCase.first().isUpperCase()) {
                accentTarget.replaceFirstChar { it.titlecase(Locale.ROOT) }
            } else {
                accentTarget
            }
        } else {
            normalizedCase
        }
        return "$finalCore$endPunct"
    }

    private fun countSpanishSyllables(word: String): Int {
        val clean = word.lowercase(Locale.ROOT).filter { it.isLetter() }
        if (clean.isEmpty()) return 0
        val strong = setOf('a', 'e', 'o', 'á', 'é', 'ó', 'í', 'ú')
        val allVowels = setOf('a', 'e', 'o', 'u', 'i', 'y', 'á', 'é', 'í', 'ó', 'ú', 'ü')
        var syllables = 0
        var i = 0
        while (i < clean.length) {
            val ch = clean[i]
            val isVowel = ch in allVowels && (ch != 'y' || i == clean.lastIndex)
            if (!isVowel) {
                i++
                continue
            }
            syllables++
            i++
            while (i < clean.length) {
                val next = clean[i]
                val prev = clean[i - 1]
                val nextIsVowel = next in allVowels && (next != 'y' || i == clean.lastIndex)
                if (!nextIsVowel) break
                if (prev in strong && next in strong) break
                i++
            }
        }
        return maxOf(1, syllables)
    }

    private fun applyEdgeFade(samples: FloatArray, sampleRate: Int) {
        val isShort = samples.size < sampleRate * 0.55f
        val fadeInSec = if (isShort) 0.004f else 0.010f
        val fadeOutSec = if (isShort) 0.022f else 0.038f
        val fadeIn = minOf((sampleRate * fadeInSec).toInt(), samples.size / 12)
        for (i in 0 until fadeIn) {
            samples[i] *= i.toFloat() / fadeIn.toFloat()
        }
        val fadeOut = minOf((sampleRate * fadeOutSec).toInt(), samples.size / 5)
        if (fadeOut > 1) {
            val startOut = samples.size - fadeOut
            for (i in 0 until fadeOut) {
                val gain = 0.5f * (1f + cos(PI.toFloat() * i.toFloat() / (fadeOut - 1).toFloat()))
                samples[startOut + i] *= gain
            }
        }
    }

    private fun floatToPcm16Le(samples: FloatArray): ByteArray {
        val out = ByteArray(samples.size * 2)
        for (i in samples.indices) {
            val s = (samples[i].coerceIn(-1f, 1f) * Short.MAX_VALUE).toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun copyAssetToFile(assetPath: String, destFile: File) {
        appContext.assets.open(assetPath).use { input ->
            FileOutputStream(destFile).use { output ->
                input.copyTo(output)
            }
        }
    }

    private fun unzipAssetToDir(assetPath: String, destDir: File) {
        val canonicalDest = destDir.canonicalPath
        appContext.assets.open(assetPath).use { rawIn ->
            ZipInputStream(rawIn).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val outFile = File(destDir, entry.name)
                    if (!outFile.canonicalPath.startsWith(canonicalDest + File.separator)) {
                        throw SecurityException("Invalid zip entry: ${entry.name}")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                    } else {
                        outFile.parentFile?.mkdirs()
                        FileOutputStream(outFile).use { out ->
                            zis.copyTo(out)
                        }
                    }
                    zis.closeEntry()
                    entry = zis.nextEntry
                }
            }
        }
    }

    companion object {
        private const val TAG = "NeuralTtsEngineManager"
        private const val SHARED_ESPEAK_DIR = "voz_infantil_es"
        private const val PCM_CACHE_DIR = "aac_pcm_cache_v2"
        private const val CACHE_SCHEMA = "v2"
        private const val MAX_CACHED_CHARS = 36
        private const val MIN_MODEL_BYTES = 50_000_000L
        private const val DEFAULT_SAMPLE_RATE = 22050

        private val BOY_EH_PREFIX_CONSONANTS = setOf(
            'y', 't', 'p', 'b', 'v', 'c', 'q', 'k', 'g', 'f', 'j', 'z',
            'Y', 'T', 'P', 'B', 'V', 'C', 'Q', 'K', 'G', 'F', 'J', 'Z'
        )

        private val STANDALONE_AAC_ACCENTS = mapOf(
            "si" to "sí",
            "tu" to "tú",
            "el" to "él",
            "mi" to "mí",
            "te" to "té",
            "mas" to "más",
            "se" to "sé",
            "de" to "dé",
            "mama" to "mamá",
            "papa" to "papá"
        )

        private val CORE_AAC_PREWARM_WORDS = listOf(
            "Yo", "Sí", "No", "Tú", "Él", "Ella", "Mí", "Más", "Pan", "Luz",
            "Voy", "Ven", "Dar", "Ver", "Ir", "Bien", "Mal", "Sol",
            "Agua", "Casa", "Mamá", "Papá", "Hola", "Adiós", "Baño", "Cama",
            "Gato", "Perro", "Todo", "Nada", "Quiero", "Dame", "Toma", "Mira",
            "Comer", "Beber", "Jugar", "Dormir", "Salir", "Abrir",
            "Feliz", "Triste", "Dolor", "Ayuda", "Espera", "Gracias",
            "Por favor", "Me gusta", "No quiero", "Quiero agua"
        )

        private const val MANIFEST_URL =
            "https://raw.githubusercontent.com/BradleyRL/teacompano-voices/main/voices_manifest.json"

        @Volatile
        private var instance: NeuralTtsEngineManager? = null

        fun getInstance(context: Context): NeuralTtsEngineManager {
            return instance ?: synchronized(this) {
                instance ?: NeuralTtsEngineManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
