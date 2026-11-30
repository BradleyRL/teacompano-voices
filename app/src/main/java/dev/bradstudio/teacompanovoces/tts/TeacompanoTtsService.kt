package dev.bradstudio.teacompanovoces.tts

import android.media.AudioFormat
import android.speech.tts.SynthesisCallback
import android.speech.tts.SynthesisRequest
import android.speech.tts.TextToSpeech
import android.speech.tts.TextToSpeechService
import android.speech.tts.Voice
import dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import dev.bradstudio.teacompanovoces.updates.VoiceUpdateNotifier
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Servicio oficial de Android TextToSpeechService para TEAcompaño: Voces.
 * Permite que cualquier app del dispositivo (comunicadores CAA, lectores, accesibilidad)
 * sintetice voz infantil 100% offline mediante sherpa-onnx.
 */
class TeacompanoTtsService : TextToSpeechService() {

    private val engineManager: NeuralTtsEngineManager by lazy {
        NeuralTtsEngineManager.getInstance(applicationContext)
    }
    private val prefsRepository: VoicePreferencesRepository by lazy {
        VoicePreferencesRepository.getInstance(applicationContext)
    }

    private val activeToken = AtomicInteger(0)

    @Volatile
    private var currentLanguageIso3 = "spa"

    @Volatile
    private var currentCountryIso3 = "ESP"

    @Volatile
    private var currentVariant = ""

    override fun onCreate() {
        // TextToSpeechService.onCreate() llama a onLoadLanguage()/onIsLanguageAvailable() antes de retornar.
        prefsRepository
        engineManager
        VoiceUpdateNotifier.schedulePeriodicCheck(applicationContext)
        super.onCreate()
    }

    override fun onIsLanguageAvailable(lang: String?, country: String?, variant: String?): Int {
        val normLang = lang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normLang != "es" && normLang != "spa") {
            return TextToSpeech.LANG_NOT_SUPPORTED
        }

        val hasAnySpanishVoice = VoiceCatalog.availableSpanishVoices()
            .any { engineManager.isVoiceDownloaded(it.id) }
        if (!hasAnySpanishVoice) {
            return TextToSpeech.LANG_MISSING_DATA
        }

        val normCountry = country?.trim()?.uppercase(Locale.ROOT).orEmpty()
        if (normCountry.isEmpty()) {
            return TextToSpeech.LANG_AVAILABLE
        }
        return if (normCountry in SUPPORTED_SPANISH_COUNTRIES) {
            TextToSpeech.LANG_COUNTRY_AVAILABLE
        } else {
            TextToSpeech.LANG_AVAILABLE
        }
    }

    override fun onGetLanguage(): Array<String> =
        arrayOf(currentLanguageIso3, currentCountryIso3, currentVariant)

    override fun onLoadLanguage(lang: String?, country: String?, variant: String?): Int {
        val availability = onIsLanguageAvailable(lang, country, variant)
        if (availability >= TextToSpeech.LANG_AVAILABLE) {
            currentLanguageIso3 = "spa"
            currentCountryIso3 = country?.trim()?.uppercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
                ?: "ESP"
            currentVariant = variant?.trim().orEmpty()

            val prefs = prefsRepository.getCachedSnapshot()
            val resolved = engineManager.resolveBestAvailableVoiceId(
                requestedId = null,
                preferredDefaultId = prefs.defaultSpanishVoiceId
            )
            if (resolved != null) {
                // Precarga asíncrona para no bloquear el hilo principal del servicio al arrancar.
                engineManager.warmUpVoice(resolved)
            }
        }
        return availability
    }

    override fun onGetVoices(): List<Voice> {
        val preferredId = prefsRepository.getCachedSnapshot().defaultSpanishVoiceId
        return VoiceCatalog.availableSpanishVoices()
            .sortedByDescending { it.id == preferredId }
            .map { spec ->
                val installed = engineManager.isVoiceDownloaded(spec.id)
                val features = if (installed) {
                    emptySet()
                } else {
                    setOf(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED)
                }
                Voice(
                    spec.id,
                    spec.primaryLocale,
                    Voice.QUALITY_VERY_HIGH,
                    Voice.LATENCY_LOW,
                    false,
                    features
                )
            }
    }

    override fun onGetDefaultVoiceNameFor(lang: String?, country: String?, variant: String?): String {
        val normLang = lang?.trim()?.lowercase(Locale.ROOT).orEmpty()
        if (normLang != "es" && normLang != "spa") {
            return ""
        }
        val prefs = prefsRepository.getCachedSnapshot()
        return engineManager.resolveBestAvailableVoiceId(
            requestedId = null,
            preferredDefaultId = prefs.defaultSpanishVoiceId
        ) ?: prefs.defaultSpanishVoiceId
    }

    override fun onIsValidVoiceName(voiceName: String?): Int {
        val spec = VoiceCatalog.findById(voiceName) ?: return TextToSpeech.ERROR
        if (spec.isComingSoon) return TextToSpeech.ERROR
        return TextToSpeech.SUCCESS
    }

    override fun onLoadVoice(voiceName: String?): Int {
        val spec = VoiceCatalog.findById(voiceName) ?: return TextToSpeech.ERROR
        if (spec.isComingSoon || !engineManager.isVoiceDownloaded(spec.id)) {
            return TextToSpeech.ERROR
        }
        engineManager.warmUpVoice(spec.id)
        return TextToSpeech.SUCCESS
    }

    override fun onStop() {
        activeToken.incrementAndGet()
    }

    override fun onSynthesizeText(request: SynthesisRequest?, callback: SynthesisCallback?) {
        if (request == null || callback == null) return

        val token = activeToken.incrementAndGet()
        val text = request.charSequenceText?.toString().orEmpty().trim()
        if (text.isBlank()) {
            callback.start(DEFAULT_SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
            callback.done()
            return
        }

        val prefs = prefsRepository.getCachedSnapshot()
        val resolvedVoiceId = engineManager.resolveBestAvailableVoiceId(
            requestedId = request.voiceName,
            preferredDefaultId = prefs.defaultSpanishVoiceId
        )

        if (resolvedVoiceId == null) {
            callback.error(TextToSpeech.ERROR_NOT_INSTALLED_YET)
            return
        }

        var synthesisHadError = false
        val baseRate = if (resolvedVoiceId == prefs.defaultSpanishVoiceId) {
            prefs.baseSpeechRate
        } else {
            engineManager.getDefaultRate(resolvedVoiceId)
        }
        val started = engineManager.synthesizeStreaming(
            text = text,
            voiceId = resolvedVoiceId,
            systemSpeechRate = request.speechRate,
            baseRate = baseRate,
            isSystemService = true,
            shouldStop = { activeToken.get() != token || synthesisHadError },
            onStart = { sampleRate ->
                val res = callback.start(sampleRate, AudioFormat.ENCODING_PCM_16BIT, 1)
                if (res != TextToSpeech.SUCCESS) {
                    synthesisHadError = true
                }
            },
            onPcmChunk = { pcmBytes ->
                val maxSlice = callback.maxBufferSize.coerceIn(1024, 4096)
                var offset = 0
                while (offset < pcmBytes.size && activeToken.get() == token && !synthesisHadError) {
                    val count = minOf(maxSlice, pcmBytes.size - offset)
                    val writeRes = callback.audioAvailable(pcmBytes, offset, count)
                    if (writeRes != TextToSpeech.SUCCESS) {
                        synthesisHadError = true
                        break
                    }
                    offset += count
                }
            }
        )

        if (activeToken.get() == token && !synthesisHadError) {
            if (!started) {
                callback.start(DEFAULT_SAMPLE_RATE, AudioFormat.ENCODING_PCM_16BIT, 1)
            }
            callback.done()
        }
    }

    companion object {
        private const val DEFAULT_SAMPLE_RATE = 22050
        private val SUPPORTED_SPANISH_COUNTRIES = setOf(
            "ES", "ESP", "MX", "MEX", "US", "USA", "419",
            "AR", "ARG", "CO", "COL", "CL", "CHL", "PE", "PER",
            "VE", "VEN", "EC", "ECU", "CR", "CRI", "PA", "PAN",
            "UY", "URY", "PY", "PRY", "BO", "BOL", "GT", "GTM",
            "HN", "HND", "SV", "SLV", "NI", "NIC", "DO", "DOM",
            "PR", "PRI", "CU", "CUB"
        )
    }
}
