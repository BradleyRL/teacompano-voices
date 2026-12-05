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
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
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

    private data class StreamingClause(
        val text: String,
        val pauseAfterSec: Float
    )

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Único lock nativo: espeak-ng usa estado C estático global.
    private val nativeTtsLock = Any()
    private val engines = mutableMapOf<String, OfflineTts>()
    private val loadedEngineSignatures = mutableMapOf<String, String>()
    private val warmedUpVoices = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val liveSynthesisCount = AtomicInteger(0)

    // Caché ultrarrápida en RAM (6 MB) + disco persistente bajo demanda (<3 ms de respuesta, sin contención de fondo).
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
            // Limpiar directorios de caché antiguos si existieran
            runCatching { File(appContext.filesDir, "aac_pcm_cache_v3").deleteRecursively() }
            runCatching { File(appContext.filesDir, "aac_pcm_cache_v2").deleteRecursively() }
            runCatching { File(appContext.filesDir, "aac_pcm_cache").deleteRecursively() }
            ensureManifestLoaded()
            delay(10_000L)
            checkForVoiceUpdates()
        }
    }

    /**
     * Precarga el modelo ONNX una sola vez sin volver a tomar nativeTtsLock cuando
     * Android invoca onLoadLanguage() u onLoadVoice() justo antes de hablar.
     */
    fun warmUpVoice(voiceId: String) {
        if (warmedUpVoices.contains(voiceId)) return
        scope.launch {
            warmUpVoiceInternal(voiceId)
        }
    }

    private fun warmUpVoiceInternal(voiceId: String) {
        if (warmedUpVoices.contains(voiceId) || !isVoiceDownloaded(voiceId)) return
        if (liveSynthesisCount.get() > 0) return
        synchronized(nativeTtsLock) {
            if (warmedUpVoices.contains(voiceId) || liveSynthesisCount.get() > 0) return
            val engine = getOrCreateEngineLocked(voiceId) ?: return
            if (warmedUpVoices.add(voiceId) && liveSynthesisCount.get() == 0) {
                runCatching { engine.generate("Sí.", 0, 1.0f) }
            }
        }
    }

    private fun normalizeCacheSentenceKey(sentence: String): String {
        val trimmed = sentence.trim()
        val words = trimmed.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (words.size == 1 && !trimmed.endsWith("!") && !trimmed.endsWith("?")) {
            return trimmed.trimEnd('.', ',', ';', ':')
        }
        return trimmed
    }

    private fun buildPcmCacheKey(voiceId: String, effectiveSpeed: Float, sentence: String): String {
        val ver = getLocalVersion(voiceId)
        val speedBucket = (effectiveSpeed * 20f).roundToInt()
        val normKey = normalizeCacheSentenceKey(sentence)
        return "$CACHE_SCHEMA|$voiceId|v$ver|s$speedBucket|$normKey"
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
            val manifestChanged = runCatching {
                val prev = File(appContext.filesDir, "voices_manifest.json").takeIf { it.exists() }?.readText()
                prev != body
            }.getOrDefault(true)
            cachedManifestJson = parsed
            manifestCacheInitialized = true
            if (manifestChanged) {
                runCatching {
                    File(appContext.filesDir, "voices_manifest.json").writeText(body)
                }
                reloadEnginesIfManifestParamsChanged()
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
                if (!tokensFile.exists() || forceUpdate) {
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
            loadedEngineSignatures[voiceId] = vitsSignatureFor(spec)
        }
    }

    private fun vitsSignatureFor(spec: NeuralVoiceSpec): String {
        val manifestEntry = cachedManifestEntry(spec.id)
        val ns = manifestEntry?.optDouble("noise_scale", spec.noiseScale.toDouble())?.toFloat() ?: spec.noiseScale
        val nsw = manifestEntry?.optDouble("noise_scale_w", spec.noiseScaleW.toDouble())?.toFloat() ?: spec.noiseScaleW
        val ls = manifestEntry?.optDouble("length_scale", spec.lengthScale.toDouble())?.toFloat() ?: spec.lengthScale
        return "$ns|$nsw|$ls"
    }

    private fun reloadEnginesIfManifestParamsChanged() {
        var anyInvalidated = false
        synchronized(nativeTtsLock) {
            val keys = engines.keys.toList()
            for (voiceId in keys) {
                val spec = VoiceCatalog.findById(voiceId) ?: continue
                val newSig = vitsSignatureFor(spec)
                if (loadedEngineSignatures[voiceId] != newSig) {
                    engines.remove(voiceId)?.let { runCatching { it.release() } }
                    loadedEngineSignatures.remove(voiceId)
                    warmedUpVoices.remove(voiceId)
                    anyInvalidated = true
                }
            }
        }
        if (anyInvalidated) {
            clearAllPcmCache()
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
        val optimalThreads = detectOptimalTtsThreads()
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

    private fun detectOptimalTtsThreads(): Int = runCatching {
        val cpuRoot = File("/sys/devices/system/cpu")
        val freqs = cpuRoot.listFiles { file ->
            file.isDirectory && file.name.matches(Regex("cpu\\d+"))
        }?.mapNotNull { cpuDir ->
            File(cpuDir, "cpufreq/cpuinfo_max_freq")
                .takeIf { it.canRead() }
                ?.readText()
                ?.trim()
                ?.toLongOrNull()
                ?.takeIf { it > 0L }
        }.orEmpty()

        if (freqs.isEmpty()) {
            Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
        } else {
            val maxFreq = freqs.max()
            val threshold = (maxFreq * 90L) / 100L
            freqs.count { it >= threshold }.coerceIn(2, 4)
        }
    }.getOrElse {
        Runtime.getRuntime().availableProcessors().coerceIn(2, 4)
    }

    private data class RawSynthesisResult(
        val samples: FloatArray,
        val sampleRate: Int
    )

    private data class PreparedStreamingChunk(
        val idx: Int,
        val sampleRate: Int,
        val pcmBytes: ByteArray?,
        val isEnd: Boolean = false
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
     * Sintetiza texto con arranque ultrarrápido en cualquier aplicación:
     * - Caché instantánea RAM+disco (<3 ms, sin lock nativo) para palabras/frases cortas repetidas.
     * - Arranque rápido del primer grupo fónico (~3-4 palabras) en oraciones largas para oír la
     *   primera sílaba en ~100-140 ms mientras el resto de la oración se sintetiza en paralelo.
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
            val normalizedSingle = normalizeAacShortSentence(clauses[0].text)
            if (normalizedSingle.length <= MAX_CACHED_CHARS) {
                val cacheKey = buildPcmCacheKey(voiceId, effectiveSpeed, normalizedSingle)
                val cachedPcm = getFromPcmCache(cacheKey)
                if (cachedPcm != null) {
                    if (shouldStop()) return false
                    onStart(DEFAULT_SAMPLE_RATE)
                    if (shouldStop()) return false
                    if (!isSystemService) {
                        onPcmChunk(floatToPcm16Le(FloatArray((DEFAULT_SAMPLE_RATE * 0.008f).toInt())))
                    }
                    onPcmChunk(cachedPcm)
                    val tailSec = if (isSystemService) 0.020f else 0.08f
                    onPcmChunk(floatToPcm16Le(FloatArray((DEFAULT_SAMPLE_RATE * tailSec).toInt())))
                    return true
                }
            }
        }

        liveSynthesisCount.incrementAndGet()
        val queue = ArrayBlockingQueue<PreparedStreamingChunk>(3)
        val producerJob = scope.launch(Dispatchers.Default) {
            try {
                for (idx in clauses.indices) {
                    if (shouldStop()) break
                    val clauseObj = clauses[idx]
                    val preparedClause = normalizeAacShortSentence(clauseObj.text)
                    val canCache = preparedClause.length <= MAX_CACHED_CHARS
                    val cacheKey = if (canCache) buildPcmCacheKey(voiceId, effectiveSpeed, preparedClause) else null
                    var pcmChunk = if (cacheKey != null) getFromPcmCache(cacheKey) else null
                    var chunkSampleRate = DEFAULT_SAMPLE_RATE

                    if (pcmChunk == null) {
                        val synth = synthesizeNaturalSentenceAudio(
                            voiceId = voiceId,
                            preparedSentence = preparedClause,
                            effectiveSpeed = effectiveSpeed,
                            isBoyVoice = isBoyVoice,
                            shouldStop = shouldStop
                        ) ?: continue

                        if (synth.samples.isEmpty() || shouldStop()) continue
                        chunkSampleRate = synth.sampleRate
                        val trimmed = trimSpeechEdges(synth.samples, chunkSampleRate)
                        applyEdgeFade(trimmed, chunkSampleRate)
                        pcmChunk = floatToPcm16Le(trimmed)
                        if (cacheKey != null) {
                            val toStore = pcmChunk
                            scope.launch { saveToPcmCache(cacheKey, toStore) }
                        }
                    }

                    val item = PreparedStreamingChunk(idx, chunkSampleRate, pcmChunk)
                    while (!shouldStop()) {
                        if (queue.offer(item, 50, TimeUnit.MILLISECONDS)) break
                    }
                }
            } finally {
                val endMarker = PreparedStreamingChunk(-1, DEFAULT_SAMPLE_RATE, null, isEnd = true)
                while (!queue.offer(endMarker, 50, TimeUnit.MILLISECONDS) && !shouldStop()) {
                    queue.poll()
                }
            }
        }

        try {
            var started = false
            var sampleRate = DEFAULT_SAMPLE_RATE
            var lastPlayedIdx = -1
            val prebufferTarget = if (!isSystemService && clauses.size >= 2) 2 else 1
            val prebuffer = ArrayList<PreparedStreamingChunk>(prebufferTarget)
            var prebufferedSamples = 0
            var hitEnd = false

            while (!shouldStop() && !hitEnd) {
                val item = queue.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (item.isEnd) {
                    hitEnd = true
                } else if (item.pcmBytes != null) {
                    if (!started) {
                        prebuffer.add(item)
                        prebufferedSamples += item.pcmBytes.size / 2
                        val minPrebufferSamples = (item.sampleRate * 1.4f).toInt()
                        if (prebuffer.size < prebufferTarget && prebufferedSamples < minPrebufferSamples) continue
                    } else {
                        if (lastPlayedIdx >= 0) {
                            val prevPauseSec = clauses[lastPlayedIdx].pauseAfterSec
                            if (prevPauseSec > 0.005f) {
                                onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * prevPauseSec).toInt())))
                            }
                        }
                        if (shouldStop()) return false
                        onPcmChunk(item.pcmBytes)
                        lastPlayedIdx = item.idx
                        continue
                    }
                } else {
                    continue
                }

                if (!started && prebuffer.isNotEmpty()) {
                    started = true
                    sampleRate = prebuffer[0].sampleRate
                    onStart(sampleRate)
                    if (shouldStop()) return false
                    if (!isSystemService) {
                        onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * 0.008f).toInt())))
                    }
                    for (bufItem in prebuffer) {
                        if (shouldStop()) return false
                        if (lastPlayedIdx >= 0) {
                            val prevPauseSec = clauses[lastPlayedIdx].pauseAfterSec
                            if (prevPauseSec > 0.005f) {
                                onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * prevPauseSec).toInt())))
                            }
                        }
                        onPcmChunk(bufItem.pcmBytes!!)
                        lastPlayedIdx = bufItem.idx
                    }
                    prebuffer.clear()
                }
            }

            if (!started || shouldStop()) return false
            val tailSec = if (isSystemService) 0.020f else 0.08f
            onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * tailSec).toInt())))
            return true
        } finally {
            producerJob.cancel()
            queue.clear()
            liveSynthesisCount.decrementAndGet()
        }
    }

    /**
     * Síntesis directa 100% nativa sin portadoras ni cortes artificiales:
     * los modelos Isabella v2 y Sebas v3 están entrenados directamente con monosílabos,
     * bisílabos y frases cortas declarativas naturales.
     */
    private fun synthesizeNaturalSentenceAudio(
        voiceId: String,
        preparedSentence: String,
        effectiveSpeed: Float,
        isBoyVoice: Boolean,
        shouldStop: () -> Boolean
    ): RawSynthesisResult? {
        val words = preparedSentence.trim()
            .split(Regex("\\s+"))
            .filter { w -> w.any { it.isLetterOrDigit() } }

        if (words.size == 1) {
            val rawWord = words[0]
            val coreWord = rawWord.trimEnd('.', '!', '?', ',', ';', ':')
            if (coreWord.isEmpty()) return null
            val lowerCore = coreWord.lowercase(Locale.ROOT)
            if (lowerCore.length == 1 && lowerCore[0].isLetter()) {
                return synthesizeSingleSpanishLetter(voiceId, lowerCore[0], effectiveSpeed, isBoyVoice, shouldStop)
            }
            val terminal = rawWord.lastOrNull()?.takeIf { it in charArrayOf('!', '?') }
                ?: if (!isBoyVoice && (lowerCore == "más" || lowerCore == "papá")) '!' else '.'
            val syllables = countSpanishSyllables(coreWord)
            val wordScale = when {
                syllables <= 1 -> if (isBoyVoice) 0.90f else 0.94f
                syllables == 2 -> if (isBoyVoice) 0.94f else 0.97f
                else -> 1.0f
            }
            val speed = (effectiveSpeed * wordScale).coerceIn(0.62f, 1.25f)
            return generateRaw(voiceId, "$coreWord$terminal", speed, shouldStop)
        }

        val part = if (preparedSentence.last() in charArrayOf('.', '!', '?', ',', ';', ':')) {
            preparedSentence
        } else {
            "$preparedSentence."
        }
        return generateRaw(voiceId, part, effectiveSpeed, shouldStop)
    }

    /**
     * Deletreo fonético exacto del abecedario español:
     * - 'y' -> "Ye." (evita que espeak-ng la lea como la conjunción "i").
     * - 'r' -> "Erre." (nombre oficial RAE en lugar de "ere").
     * - 'l' en Sebas -> "Él e." (reesilabificación alveolar limpia "ele" sin palatalizar a "elle").
     * - 'e' y letras con ataque 'E-' en Isabella -> elimina el micro-transitorio oclusivo inicial (~48 ms)
     *   del borde BOS ^_ˈe para que suene "e" pura en lugar de "pee".
     */
    private fun synthesizeSingleSpanishLetter(
        voiceId: String,
        letterLower: Char,
        effectiveSpeed: Float,
        isBoyVoice: Boolean,
        shouldStop: () -> Boolean
    ): RawSynthesisResult? {
        val spokenForm = when (letterLower) {
            'a' -> if (isBoyVoice) "A!" else "A."
            'b' -> "Be."
            'c' -> "Ce."
            'd' -> "De."
            'e' -> if (isBoyVoice) "E." else "Ee!"
            'f' -> "Efe."
            'g' -> "Ge."
            'h' -> "Hache."
            'i' -> "I."
            'j' -> "Jota."
            'k' -> "Ka."
            'l' -> if (isBoyVoice) "Él e." else "Ele."
            'm' -> "Eme."
            'n' -> "Ene."
            'ñ' -> "Eñe."
            'o' -> "O."
            'p' -> "Pe."
            'q' -> "Cu."
            'r' -> "Erre."
            's' -> "Ese."
            't' -> "Te."
            'u' -> "U."
            'v' -> "Uve."
            'w' -> "Uve doble."
            'x' -> "Equis."
            'y' -> "Ye."
            'z' -> "Zeta."
            else -> "$letterLower."
        }
        val speed = (effectiveSpeed * (if (isBoyVoice) 0.93f else 0.95f)).coerceIn(0.62f, 1.20f)
        val raw = generateRaw(voiceId, spokenForm, speed, shouldStop) ?: return null
        if (isBoyVoice || letterLower !in ISABELLA_E_INITIAL_LETTERS) {
            return raw
        }

        val sr = raw.sampleRate
        val hop = (sr * 0.003f).toInt().coerceAtLeast(1)
        var onsetIdx = 0
        var i = 0
        while (i + hop <= raw.samples.size) {
            var sumSq = 0f
            for (k in 0 until hop) {
                val v = raw.samples[i + k]
                sumSq += v * v
            }
            if (sqrt(sumSq / hop.toFloat()) > 0.008f) {
                onsetIdx = i
                break
            }
            i += hop
        }
        val cutSamples = (sr * 0.048f).toInt()
        val start = onsetIdx + cutSamples
        if (raw.samples.size - start < (sr * 0.12f).toInt()) {
            return raw
        }
        val leadZeros = (sr * 0.015f).toInt()
        val bodyLen = raw.samples.size - start
        val cleaned = FloatArray(leadZeros + bodyLen)
        System.arraycopy(raw.samples, start, cleaned, leadZeros, bodyLen)
        val fadeSamples = minOf((sr * 0.025f).toInt(), bodyLen / 3)
        for (f in 0 until fadeSamples) {
            val gain = 0.5f * (1f - cos(PI.toFloat() * f.toFloat() / fadeSamples.toFloat()))
            cleaned[leadZeros + f] *= gain
        }
        return RawSynthesisResult(cleaned, sr)
    }

    /**
     * Recorta de forma adaptativa el silencio/siseo inicial y final de VITS dejando solo ~15 ms
     * previos al ataque consonántico (preservando fricativas suaves /f/, /s/, /p/, /t/) y ~45 ms
     * de caída natural al final.
     */
    private fun trimSpeechEdges(samples: FloatArray, sampleRate: Int): FloatArray {
        val hop = (sampleRate * 0.003f).toInt().coerceAtLeast(1)
        val n = samples.size / hop
        if (n < 8) return samples

        val rms = FloatArray(n)
        var peakRms = 0f
        for (i in 0 until n) {
            val base = i * hop
            var sumSq = 0f
            for (k in 0 until hop) {
                val v = samples[base + k]
                sumSq += v * v
            }
            val r = sqrt(sumSq / hop.toFloat())
            rms[i] = r
            if (r > peakRms) peakRms = r
        }
        if (peakRms < 1e-4f) return samples

        val padNoise = minOf(0.010f, minOf(rms[0], minOf(rms[1], rms[2])))
        val onsetThr = maxOf(0.0030f, maxOf(padNoise * 2.2f, peakRms * 0.015f))

        var firstSpeech = 0
        for (i in 0 until n) {
            if (rms[i] >= onsetThr) {
                firstSpeech = maxOf(0, i - 6) // ~18 ms pre-ataque intacto para no recortar oclusivas (/k/, /t/, /p/)
                break
            }
        }

        var lastSpeech = n - 1
        val tailThr = minOf(0.0035f, onsetThr * 0.5f)
        for (i in (n - 1) downTo firstSpeech) {
            if (rms[i] >= tailThr) {
                lastSpeech = minOf(n, i + 8) // ~24 ms de cola natural para preservar consonantes finales suaves (/s/, /d/, /r/)
                break
            }
        }

        val startSample = (firstSpeech * hop).coerceIn(0, samples.size)
        val endSample = (lastSpeech * hop).coerceIn(startSample, samples.size)
        if (endSample - startSample < hop * 4) return samples
        return if (startSample == 0 && endSample == samples.size) {
            samples
        } else {
            samples.copyOfRange(startSample, endSample)
        }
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
                        val minBufBytes = (AudioTrack.getMinBufferSize(
                            sampleRate,
                            AudioFormat.CHANNEL_OUT_MONO,
                            AudioFormat.ENCODING_PCM_16BIT
                        ) * 4).coerceAtLeast(32768)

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
                        Thread.sleep(100)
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
     * Divide por oraciones y cláusulas, y si la PRIMERA cláusula carece de comas pero tiene >= 7 palabras,
     * separa un grupo fónico inicial natural de 3-4 palabras para comenzar a sonar en ~110 ms
     * en cualquier aplicación del teléfono sin pausas artificiales.
     */
    private fun splitIntoStreamingClauses(rawText: String): List<StreamingClause> {
        val sentences = rawText
            .replace("¡", "")
            .replace("¿", "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .split(Regex("(?<=[.!?])\\s+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val rawClauses = ArrayList<StreamingClause>(sentences.size * 2)
        for (s in sentences) {
            val wordCount = s.split(' ').count { it.isNotBlank() }
            if (wordCount >= 5 && s.any { it in charArrayOf(',', ';', ':') }) {
                val subClauses = s.split(Regex("(?<=[,;:])\\s+"))
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
                var acc = ""
                for (sub in subClauses) {
                    val candidate = if (acc.isEmpty()) sub else "$acc $sub"
                    if (candidate.split(' ').count { it.isNotBlank() } >= 2) {
                        val endCh = candidate.lastOrNull()
                        val pause = if (endCh != null && endCh in charArrayOf(',', ';', ':')) 0.05f else 0.11f
                        rawClauses.add(StreamingClause(candidate, pause))
                        acc = ""
                    } else {
                        acc = candidate
                    }
                }
                if (acc.isNotEmpty()) {
                    if (rawClauses.isNotEmpty()) {
                        val prev = rawClauses.removeAt(rawClauses.lastIndex)
                        val merged = "${prev.text} $acc"
                        val endCh = merged.lastOrNull()
                        val pause = if (endCh != null && endCh in charArrayOf(',', ';', ':')) 0.05f else 0.11f
                        rawClauses.add(StreamingClause(merged, pause))
                    } else {
                        rawClauses.add(StreamingClause(acc, 0.11f))
                    }
                }
            } else {
                rawClauses.add(StreamingClause(s, 0.11f))
            }
        }

        return rawClauses
    }

    private fun trySplitOpeningPhrase(clause: String): Pair<String, String>? {
        val words = clause.trim().split(Regex("\\s+")).filter { it.isNotBlank() }
        if (words.size < 10) return null

        fun cleanWord(w: String): String =
            w.lowercase(Locale.ROOT).trim(',', ';', ':', '.', '!', '?', '"', '\'', '(', ')')

        var splitAfterIdx = -1
        // 1) Buscar frontera natural antes de preposición/conjunción entre las palabras 2..5
        val maxIdx = minOf(4, words.size - 4)
        for (i in 1..maxIdx) {
            val cur = cleanWord(words[i])
            val next = cleanWord(words[i + 1])
            if (cur !in NON_BREAK_END_WORDS && next in NATURAL_PHRASE_STARTERS) {
                splitAfterIdx = i
                break
            }
        }
        // 2) Si no hay nexo explícito, cortar tras 2-4 palabras en una palabra léxica plena
        if (splitAfterIdx < 0) {
            for (i in 1..maxIdx) {
                val cur = cleanWord(words[i])
                val next = cleanWord(words[i + 1])
                if (cur !in NON_BREAK_END_WORDS && next !in TIGHT_CONTINUATION_WORDS) {
                    splitAfterIdx = i
                    break
                }
            }
        }
        if (splitAfterIdx < 0) return null

        val head = words.subList(0, splitAfterIdx + 1).joinToString(" ").trimEnd(',', ';', ':', '.')
        val tail = words.subList(splitAfterIdx + 1, words.size).joinToString(" ")
        return "$head," to tail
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
        val fadeInSec = if (isShort) 0.004f else 0.008f
        val fadeOutSec = if (isShort) 0.020f else 0.032f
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
        private const val PCM_CACHE_DIR = "aac_pcm_cache_v4"
        private const val CACHE_SCHEMA = "v4"
        private const val MAX_CACHED_CHARS = 40
        private const val MIN_MODEL_BYTES = 50_000_000L
        private const val DEFAULT_SAMPLE_RATE = 22050

        private val ISABELLA_E_INITIAL_LETTERS = setOf('e', 'f', 'l', 'm', 'n', 'ñ', 'r', 's', 'x')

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

        private val NON_BREAK_END_WORDS = setOf(
            "el", "la", "los", "las", "un", "una", "unos", "unas", "lo", "al", "del",
            "mi", "mis", "tu", "tus", "su", "sus", "este", "esta", "estos", "estas",
            "ese", "esa", "esos", "esas", "aquel", "aquella",
            "de", "a", "en", "con", "por", "para", "sin", "sobre", "entre", "hasta", "hacia", "desde",
            "y", "e", "o", "u", "ni", "que", "pero", "porque", "cuando", "como", "donde", "si",
            "no", "muy", "más", "mas", "tan", "ya", "me", "te", "se", "le", "les", "nos",
            "he", "ha", "han", "es", "son", "fue", "voy", "va", "van", "vamos", "puedo", "puede", "quiero", "quiere"
        )

        private val NATURAL_PHRASE_STARTERS = setOf(
            "en", "con", "para", "por", "sin", "sobre", "entre", "desde", "hasta",
            "cuando", "mientras", "porque", "aunque", "pero", "donde", "y", "o"
        )

        private val TIGHT_CONTINUATION_WORDS = setOf(
            "de", "del", "a", "al", "que"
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
