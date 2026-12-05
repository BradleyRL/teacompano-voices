package dev.bradstudio.teacompanovoces.model

import java.util.Locale

enum class UiLanguage(val displayName: String) {
    SPANISH("Español"),
    ENGLISH("English")
}

enum class VoiceLanguageGroup(val iso3: String, val iso2: String) {
    SPANISH("spa", "es"),
    ENGLISH("eng", "en")
}

enum class VoiceGender {
    GIRL,
    BOY
}

/**
 * Especificación de una voz neuronal infantil para sherpa-onnx VITS/Piper.
 */
data class NeuralVoiceSpec(
    val id: String,
    val displayName: String,
    val roleEs: String,
    val roleEn: String,
    val gender: VoiceGender,
    val languageGroup: VoiceLanguageGroup,
    val primaryLocale: Locale,
    val supportedLocales: List<Locale>,
    val localeLabel: String,
    val assetDir: String,
    val modelName: String,
    val markerName: String,
    val downloadUrl: String,
    val expectedSizeBytes: Long,
    val noiseScale: Float,
    val noiseScaleW: Float,
    val lengthScale: Float,
    val defaultPreviewRate: Float = 0.90f,
    val isComingSoon: Boolean = false
) {
    val sizeMbText: String
        get() = String.format(Locale.US, "%.1f MB", expectedSizeBytes / (1024f * 1024f))
}

object VoiceCatalog {
    const val DEFAULT_SPANISH_VOICE_ID = "es-es-isabella"
    const val DEFAULT_ENGLISH_VOICE_ID = "en-us-emma"

    val allVoices: List<NeuralVoiceSpec> = listOf(
        NeuralVoiceSpec(
            id = "es-es-isabella",
            displayName = "Isabella",
            roleEs = "Voz Infantil de Niña · Cálida y pausada",
            roleEn = "Spanish Girl Neural Voice · Warm & gentle",
            gender = VoiceGender.GIRL,
            languageGroup = VoiceLanguageGroup.SPANISH,
            primaryLocale = Locale("es", "ES"),
            supportedLocales = listOf(
                Locale("es", "ES"),
                Locale("es", "MX"),
                Locale("es", "US"),
                Locale("es")
            ),
            localeLabel = "es-ES · es-MX · es-US",
            assetDir = "voz_infantil_es",
            modelName = "voz_infantil_es.onnx",
            markerName = ".ready_v3",
            downloadUrl = "https://github.com/BradleyRL/teacompano-voices/releases/download/voices-v6-v4/voz_infantil_es.onnx",
            expectedSizeBytes = 114_204_185L,
            noiseScale = 0.32f,
            noiseScaleW = 0.15f,
            lengthScale = 1.08f,
            defaultPreviewRate = 0.75f,
            isComingSoon = false
        ),
        NeuralVoiceSpec(
            id = "es-es-sebas",
            displayName = "Sebas",
            roleEs = "Voz Infantil de Niño · Clara y expresiva",
            roleEn = "Spanish Boy Neural Voice · Clear & expressive",
            gender = VoiceGender.BOY,
            languageGroup = VoiceLanguageGroup.SPANISH,
            primaryLocale = Locale("es", "ES"),
            supportedLocales = listOf(
                Locale("es", "ES"),
                Locale("es", "MX"),
                Locale("es", "US"),
                Locale("es")
            ),
            localeLabel = "es-ES · es-MX · es-US",
            assetDir = "voz_infantil_es_nino",
            modelName = "voz_infantil_es_nino.onnx",
            markerName = ".ready_v1",
            downloadUrl = "https://github.com/BradleyRL/teacompano-voices/releases/download/voices-v6-v4/voz_infantil_es_nino.onnx",
            expectedSizeBytes = 114_204_185L,
            noiseScale = 0.50f,
            noiseScaleW = 0.35f,
            lengthScale = 0.98f,
            defaultPreviewRate = 1.00f,
            isComingSoon = false
        ),
        NeuralVoiceSpec(
            id = "en-us-emma",
            displayName = "Emma",
            roleEs = "Voz Infantil de Niña (Inglés) · Suave y clara",
            roleEn = "Girl Neural Voice · Gentle & clear",
            gender = VoiceGender.GIRL,
            languageGroup = VoiceLanguageGroup.ENGLISH,
            primaryLocale = Locale.US,
            supportedLocales = listOf(Locale.US, Locale.UK, Locale.ENGLISH),
            localeLabel = "en-US · en-GB",
            assetDir = "voz_infantil_en",
            modelName = "voz_infantil_en.onnx",
            markerName = ".ready_v1",
            downloadUrl = "https://raw.githubusercontent.com/BradleyRL/teacompano-voices/main/voz_infantil_en.onnx",
            expectedSizeBytes = 63_531_540L,
            noiseScale = 0.45f,
            noiseScaleW = 0.35f,
            lengthScale = 1.05f,
            isComingSoon = true
        ),
        NeuralVoiceSpec(
            id = "en-us-liam",
            displayName = "Liam",
            roleEs = "Voz Infantil de Niño (Inglés) · Natural y amigable",
            roleEn = "Boy Neural Voice · Natural & friendly",
            gender = VoiceGender.BOY,
            languageGroup = VoiceLanguageGroup.ENGLISH,
            primaryLocale = Locale.US,
            supportedLocales = listOf(Locale.US, Locale.UK, Locale.ENGLISH),
            localeLabel = "en-US · en-GB",
            assetDir = "voz_infantil_en_boy",
            modelName = "voz_infantil_en_boy.onnx",
            markerName = ".ready_v1",
            downloadUrl = "https://raw.githubusercontent.com/BradleyRL/teacompano-voices/main/voz_infantil_en_boy.onnx",
            expectedSizeBytes = 63_531_540L,
            noiseScale = 0.55f,
            noiseScaleW = 0.50f,
            lengthScale = 0.85f,
            isComingSoon = true
        )
    )

    fun findById(id: String?): NeuralVoiceSpec? = allVoices.firstOrNull { it.id == id }

    fun voicesForLanguage(group: VoiceLanguageGroup): List<NeuralVoiceSpec> =
        allVoices.filter { it.languageGroup == group }

    fun availableSpanishVoices(): List<NeuralVoiceSpec> =
        allVoices.filter { it.languageGroup == VoiceLanguageGroup.SPANISH && !it.isComingSoon }
}
