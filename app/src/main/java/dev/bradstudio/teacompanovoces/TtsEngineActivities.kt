package dev.bradstudio.teacompanovoces

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.speech.tts.TextToSpeech
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import dev.bradstudio.teacompanovoces.tts.NeuralTtsEngineManager
import java.util.Locale

/**
 * Responde al intent estándar android.speech.tts.engine.CHECK_TTS_DATA para informar
 * al sistema Android qué idiomas están listos offline y cuáles faltan por descargar.
 */
class CheckVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val engineManager = NeuralTtsEngineManager.getInstance(applicationContext)
        val hasSpanishInstalled = VoiceCatalog.availableSpanishVoices()
            .any { engineManager.isVoiceDownloaded(it.id) }

        val spanishLocales = arrayListOf(
            "es-ES", "es-MX", "es-US", "es-419",
            "spa-ESP", "spa-MEX", "spa-USA", "spa-419",
            "spa-ARG", "spa-COL", "spa-CHL", "spa-PER",
            "spa-VEN", "spa-ECU", "spa-CRI", "spa-PAN",
            "spa-URY", "spa-PRY", "spa-BOL", "spa-GTM",
            "spa-HND", "spa-SLV", "spa-NIC", "spa-DOM",
            "spa-PRI", "spa-CUB", "spa"
        )
        val available = ArrayList<String>()
        val unavailable = ArrayList<String>()

        if (hasSpanishInstalled) {
            available.addAll(spanishLocales)
        } else {
            unavailable.addAll(spanishLocales)
        }

        val resultIntent = Intent().apply {
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_AVAILABLE_VOICES, available)
            putStringArrayListExtra(TextToSpeech.Engine.EXTRA_UNAVAILABLE_VOICES, unavailable)
        }

        setResult(TextToSpeech.Engine.CHECK_VOICE_DATA_PASS, resultIntent)
        finish()
    }
}

/**
 * Responde al botón "Escuchar un ejemplo" dentro de Ajustes → Salida de texto a voz.
 */
class GetSampleTextActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val language = intent?.getStringExtra("language")?.lowercase(Locale.ROOT).orEmpty()
        val sampleText = if (language.startsWith("en")) {
            "Hello, this is a sample of the TEAcompaño child voice."
        } else {
            "Hola, soy tu voz infantil de TEAcompaño. Estoy lista para hablar."
        }

        val resultIntent = Intent().apply {
            putExtra(TextToSpeech.Engine.EXTRA_SAMPLE_TEXT, sampleText)
        }
        setResult(TextToSpeech.LANG_AVAILABLE, resultIntent)
        finish()
    }
}

/**
 * Abre la pantalla de gestión y descarga de voces cuando Android lanza INSTALL_TTS_DATA.
 */
class InstallVoiceDataActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
        finish()
    }
}

/**
 * Abre la pantalla de configuración del motor cuando Android pulsa el icono de engranaje
 * junto a "Motor preferido → TEAcompaño: Voces".
 */
class TtsSettingsActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        startActivity(
            Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            }
        )
        finish()
    }
}
