package dev.bradstudio.teacompanovoces.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.bradstudio.teacompanovoces.model.UiLanguage
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map

private val Context.voicePrefsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "teacompano_voces_prefs"
)

data class VoicePreferences(
    val defaultSpanishVoiceId: String = VoiceCatalog.DEFAULT_SPANISH_VOICE_ID,
    val defaultEnglishVoiceId: String = VoiceCatalog.DEFAULT_ENGLISH_VOICE_ID,
    val baseSpeechRate: Float = 0.90f,
    val uiLanguage: UiLanguage = UiLanguage.SPANISH
)

class VoicePreferencesRepository private constructor(context: Context) {

    private val appContext = context.applicationContext

    private object Keys {
        val DEFAULT_SPANISH_VOICE_ID = stringPreferencesKey("default_spanish_voice_id")
        val DEFAULT_ENGLISH_VOICE_ID = stringPreferencesKey("default_english_voice_id")
        val BASE_SPEECH_RATE = floatPreferencesKey("base_speech_rate")
        val UI_LANGUAGE = stringPreferencesKey("ui_language")
    }

    val preferencesFlow: Flow<VoicePreferences> = appContext.voicePrefsDataStore.data.map { prefs ->
        val langStr = prefs[Keys.UI_LANGUAGE]
        val uiLang = runCatching {
            if (langStr != null) UiLanguage.valueOf(langStr) else UiLanguage.SPANISH
        }.getOrDefault(UiLanguage.SPANISH)

        VoicePreferences(
            defaultSpanishVoiceId = prefs[Keys.DEFAULT_SPANISH_VOICE_ID]
                ?: VoiceCatalog.DEFAULT_SPANISH_VOICE_ID,
            defaultEnglishVoiceId = prefs[Keys.DEFAULT_ENGLISH_VOICE_ID]
                ?: VoiceCatalog.DEFAULT_ENGLISH_VOICE_ID,
            baseSpeechRate = (prefs[Keys.BASE_SPEECH_RATE] ?: 0.90f).coerceIn(0.60f, 1.30f),
            uiLanguage = uiLang
        )
    }

    suspend fun getSnapshot(): VoicePreferences = preferencesFlow.first()

    suspend fun setDefaultSpanishVoice(voiceId: String) {
        val defaultRate = VoiceCatalog.findById(voiceId)?.defaultPreviewRate ?: 0.90f
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.DEFAULT_SPANISH_VOICE_ID] = voiceId
            prefs[Keys.BASE_SPEECH_RATE] = defaultRate.coerceIn(0.60f, 1.30f)
        }
    }

    suspend fun setDefaultEnglishVoice(voiceId: String) {
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.DEFAULT_ENGLISH_VOICE_ID] = voiceId
        }
    }

    suspend fun setBaseSpeechRate(rate: Float) {
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.BASE_SPEECH_RATE] = rate.coerceIn(0.60f, 1.30f)
        }
    }

    suspend fun setUiLanguage(language: UiLanguage) {
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.UI_LANGUAGE] = language.name
        }
    }

    companion object {
        @Volatile
        private var instance: VoicePreferencesRepository? = null

        fun getInstance(context: Context): VoicePreferencesRepository {
            return instance ?: synchronized(this) {
                instance ?: VoicePreferencesRepository(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}
