package dev.bradstudio.teacompanovoces.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.PlaybackParams
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import dev.bradstudio.teacompanovoces.model.NeuralVoiceSpec
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sqrt
import org.json.JSONObject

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

    private val engineLock = Any()
    private val generateLock = Any()
    private val engines = mutableMapOf<String, OfflineTts>()
    private val warmedUpVoices = java.util.Collections.synchronizedSet(mutableSetOf<String>())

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
        checkForVoiceUpdates()
        scope.launch {
            val defaultId = runCatching {
                dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
                    .getInstance(appContext)
                    .getSnapshot()
                    .defaultSpanishVoiceId
            }.getOrNull() ?: VoiceCatalog.DEFAULT_SPANISH_VOICE_ID
            val targetId = resolveBestAvailableVoiceId(null, defaultId)
            if (targetId != null) {
                warmUpVoiceInternal(targetId)
            }
        }
    }

    fun warmUpVoice(voiceId: String) {
        scope.launch {
            warmUpVoiceInternal(voiceId)
        }
    }

    private fun warmUpVoiceInternal(voiceId: String) {
        val engine = getOrCreateEngine(voiceId) ?: return
        if (!warmedUpVoices.add(voiceId)) return
        synchronized(generateLock) {
            runCatching { engine.generate("a.", 0, 1.0f) }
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
            runCatching {
                File(appContext.filesDir, "voices_manifest.json").writeText(body)
            }
            JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun cachedManifestEntry(voiceId: String): JSONObject? {
        val manifestFile = File(appContext.filesDir, "voices_manifest.json")
        if (!manifestFile.exists()) return null
        val key = manifestKeyFor(voiceId) ?: voiceId
        return runCatching {
            JSONObject(manifestFile.readText()).optJSONObject(key)
        }.getOrNull()
    }

    fun getDefaultRate(voiceId: String): Float {
        val fallback = VoiceCatalog.findById(voiceId)?.defaultPreviewRate ?: 0.90f
        val entry = cachedManifestEntry(voiceId) ?: return fallback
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
                    synchronized(engineLock) {
                        engines.remove(voiceId)?.let { runCatching { it.release() } }
                    }
                    warmedUpVoices.remove(voiceId)
                }
                if (modelFile.exists()) modelFile.delete()
                if (!tmpFile.renameTo(modelFile)) {
                    throw IllegalStateException("No se pudo guardar el modelo en almacenamiento local")
                }
                File(baseDir, spec.markerName).writeText("ok")
                File(baseDir, "${spec.modelName}.version").writeText(remoteVersion.toString())
                _availableUpdates.value = _availableUpdates.value - voiceId
                refreshDownloadedVoices()
                getOrCreateEngine(voiceId)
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
        synchronized(engineLock) {
            engines.remove(voiceId)?.let { runCatching { it.release() } }
        }
        warmedUpVoices.remove(voiceId)
        val baseDir = File(appContext.filesDir, spec.assetDir)
        File(baseDir, spec.modelName).delete()
        File(baseDir, "${spec.modelName}.tmp").delete()
        File(baseDir, spec.markerName).delete()
        File(baseDir, "${spec.modelName}.version").delete()
        _availableUpdates.value = _availableUpdates.value - voiceId
        refreshDownloadedVoices()
    }

    fun getOrCreateEngine(voiceId: String): OfflineTts? {
        val spec = VoiceCatalog.findById(voiceId) ?: return null
        if (!isVoiceDownloaded(voiceId)) return null
        synchronized(engineLock) {
            engines[voiceId]?.let { return it }
            return buildOfflineTts(spec)?.also { created ->
                engines[voiceId] = created
            }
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
        val modelConfig = OfflineTtsModelConfig(
            vits = vitsConfig,
            numThreads = 2,
            debug = false,
            provider = "cpu"
        )
        val config = OfflineTtsConfig(model = modelConfig)
        OfflineTts(assetManager = null, config = config)
    }.onFailure { err ->
        Log.e(TAG, "Error inicializando OfflineTts para ${spec.id}", err)
    }.getOrNull()

    /**
     * Sintetiza texto frase por frase entregando PCM 16-bit Little Endian en streaming
     * para minimizar la latencia de arranque en comunicadores CAA y lectores del sistema.
     */
    fun synthesizeStreaming(
        text: String,
        voiceId: String,
        systemSpeechRate: Int = 100,
        baseRate: Float = 0.90f,
        shouldStop: () -> Boolean,
        onStart: (sampleRate: Int) -> Unit,
        onPcmChunk: (ByteArray) -> Unit
    ): Boolean {
        val engine = getOrCreateEngine(voiceId) ?: return false
        val sentences = splitIntoSentences(text)
        if (sentences.isEmpty()) return false

        val systemMultiplier = (systemSpeechRate.coerceIn(25, 300) / 100f)
        val effectiveSpeed = (baseRate * systemMultiplier).coerceIn(0.50f, 1.40f)

        val isBoyVoice = voiceId == "es-es-sebas"
        var started = false
        var sampleRate = DEFAULT_SAMPLE_RATE

        for (idx in sentences.indices) {
            if (shouldStop()) return false
            val preparedSentence = normalizeAacShortSentence(sentences[idx])
            val part = if (preparedSentence.last() in charArrayOf('.', '!', '?', ',', ';', ':')) {
                preparedSentence
            } else {
                "$preparedSentence."
            }
            val plan = buildShortSpeechPlan(preparedSentence, effectiveSpeed, isBoyVoice)
            val audio = synchronized(generateLock) {
                if (shouldStop()) return false
                runCatching { engine.generate(part, 0, plan.speed) }.getOrNull()
            } ?: continue

            if (audio.samples.isEmpty() || shouldStop()) continue

            sampleRate = engine.sampleRate().takeIf { it > 0 }
                ?: audio.sampleRate.takeIf { it > 0 }
                ?: DEFAULT_SAMPLE_RATE

            var samples = audio.samples.copyOf()
            if (plan.stretchFactor > 1.03f) {
                samples = stretchSpeechNccWsola(samples, plan.stretchFactor, sampleRate)
            }
            applyEdgeFade(samples, sampleRate)

            if (!started) {
                started = true
                onStart(sampleRate)
                if (shouldStop()) return false
                val leadInSec = if (sentences.size == 1 && preparedSentence.length <= 20) 0.25f else 0.18f
                onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * leadInSec).toInt())))
            } else {
                onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * 0.35f).toInt())))
            }
            if (shouldStop()) return false
            onPcmChunk(floatToPcm16Le(samples))
        }

        if (!started || shouldStop()) return false
        onPcmChunk(floatToPcm16Le(FloatArray((sampleRate * 0.50f).toInt())))

        return true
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
                        Thread.sleep(250)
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

    private fun splitIntoSentences(rawText: String): List<String> = rawText
        .replace("¡", "")
        .replace("¿", "")
        .replace(Regex("\\s+"), " ")
        .trim()
        .split(Regex("(?<=[.!?])\\s+"))
        .map { it.trim() }
        .filter { it.isNotEmpty() }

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

    private data class ShortSpeechPlan(
        val speed: Float,
        val stretchFactor: Float
    )

    private fun buildShortSpeechPlan(
        sentence: String,
        baseSpeed: Float,
        isBoyVoice: Boolean
    ): ShortSpeechPlan {
        val words = sentence.trim().split(Regex("\\s+")).filter { it.any { c -> c.isLetter() } }
        if (words.size == 1) {
            val syllables = countSpanishSyllables(words[0])
            return when {
                syllables <= 1 -> if (isBoyVoice) {
                    ShortSpeechPlan((baseSpeed * 0.50f).coerceIn(0.45f, 0.65f), 1.70f)
                } else {
                    ShortSpeechPlan((baseSpeed * 0.75f).coerceIn(0.50f, 0.68f), 1.32f)
                }
                syllables == 2 -> if (isBoyVoice) {
                    ShortSpeechPlan((baseSpeed * 0.72f).coerceIn(0.62f, 0.85f), 1.0f)
                } else {
                    ShortSpeechPlan((baseSpeed * 0.88f).coerceIn(0.60f, 0.82f), 1.0f)
                }
                else -> ShortSpeechPlan(baseSpeed, 1.0f)
            }
        }
        val totalLetters = words.sumOf { w -> w.count { it.isLetter() } }
        if (words.size == 2 && totalLetters <= 10) {
            return if (isBoyVoice) {
                ShortSpeechPlan((baseSpeed * 0.82f).coerceIn(0.70f, 0.92f), 1.0f)
            } else {
                ShortSpeechPlan((baseSpeed * 0.92f).coerceIn(0.64f, 0.84f), 1.0f)
            }
        }
        return ShortSpeechPlan(baseSpeed, 1.0f)
    }

    /**
     * WSOLA con correlación cruzada normalizada (NCC) y avance de fase fijo,
     * para alargar monosílabos sin sesgo de amplitud ni timbre metálico.
     */
    private fun stretchSpeechNccWsola(samples: FloatArray, factor: Float, sampleRate: Int): FloatArray {
        val win = ((sampleRate * 0.018f).toInt() and -2).coerceAtLeast(128)
        if (factor <= 1.03f || samples.size <= win + 64) return samples
        val half = win / 2
        val hs = half
        val ha = hs.toDouble() / factor
        val search = (sampleRate * 0.008f).toInt()
        val hann = FloatArray(win) { k ->
            0.5f * (1f - cos(2f * PI.toFloat() * k / (win - 1)))
        }
        val outLen = (samples.size * factor).roundToInt() + win
        val out = FloatArray(outLen)
        val norm = FloatArray(outLen)

        for (k in 0 until win) {
            out[k] += samples[k] * hann[k]
            norm[k] += hann[k]
        }

        var step = 1
        while (true) {
            val inPos = (step * ha).roundToInt()
            val outPos = step * hs
            if (inPos + win >= samples.size || outPos + win >= outLen) break

            var refE = 1e-8f
            for (k in 0 until half) {
                val v = out[outPos + k]
                refE += v * v
            }
            val lo = (inPos - search).coerceAtLeast(0)
            val hi = (inPos + search).coerceAtMost(samples.size - win)
            var bestC = inPos
            var bestNcc = Float.NEGATIVE_INFINITY
            for (c in lo..hi) {
                var dot = 0f
                var candE = 1e-8f
                for (k in 0 until half) {
                    val rv = out[outPos + k]
                    val cv = samples[c + k]
                    dot += rv * cv
                    candE += cv * cv
                }
                val ncc = dot / sqrt(refE * candE)
                if (ncc > bestNcc) {
                    bestNcc = ncc
                    bestC = c
                }
            }
            for (k in 0 until win) {
                out[outPos + k] += samples[bestC + k] * hann[k]
                norm[outPos + k] += hann[k]
            }
            step++
        }

        val finalLen = (step * hs + half).coerceAtMost(outLen)
        val result = FloatArray(finalLen)
        for (i in 0 until finalLen) {
            result[i] = if (norm[i] > 1e-4f) (out[i] / norm[i]).coerceIn(-1f, 1f) else 0f
        }
        return result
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
        val isShort = samples.size < sampleRate * 0.5f
        val fadeInSec = if (isShort) 0.008f else 0.015f
        val fadeOutSec = if (isShort) 0.025f else 0.050f
        val fadeIn = minOf((sampleRate * fadeInSec).toInt(), samples.size / 8)
        for (i in 0 until fadeIn) {
            samples[i] *= i.toFloat() / fadeIn.toFloat()
        }
        val fadeOut = minOf((sampleRate * fadeOutSec).toInt(), samples.size / 6)
        for (i in 0 until fadeOut) {
            val idx = samples.size - 1 - i
            samples[idx] *= i.toFloat() / fadeOut.toFloat()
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
        private const val MIN_MODEL_BYTES = 50_000_000L
        private const val DEFAULT_SAMPLE_RATE = 22050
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
