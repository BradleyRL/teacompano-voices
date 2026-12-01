package dev.bradstudio.teacompanovoces

import android.app.Application
import dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
import dev.bradstudio.teacompanovoces.tts.NeuralTtsEngineManager

/**
 * Inicializa las preferencias rápidas y precarga el motor neuronal apenas Android
 * levanta el proceso de TEAcompaño: Voces (ya sea por UI o por binding de TextToSpeechService),
 * eliminando demoras en la primera síntesis desde cualquier aplicación.
 */
class VocesApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        VoicePreferencesRepository.getInstance(this)
        NeuralTtsEngineManager.getInstance(this)
    }
}
