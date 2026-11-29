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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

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
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Espejo síncrono ultrarrápido (<1 ms) para que TeacompanoTtsService lea la voz activa
    // en el instante exacto de onCreate() sin carrera asíncrona frente a DataStore.
    private val fastPrefs = appContext.getSharedPreferences(FAST_PREFS_NAME, Context.MODE_PRIVATE)

    private object Keys {
        val DEFAULT_SPANISH_VOICE_ID = stringPreferencesKey("default_spanish_voice_id")
        val DEFAULT_ENGLISH_VOICE_ID = stringPreferencesKey("default_english_voice_id")
        val BASE_SPEECH_RATE = floatPreferencesKey("base_speech_rate")
        val UI_LANGUAGE = stringPreferencesKey("ui_language")
    }

    private fun readInitialFastPrefs(): VoicePreferences {
        val esId = fastPrefs.getString(KEY_FAST_ES_VOICE, null)
            ?: VoiceCatalog.DEFAULT_SPANISH_VOICE_ID
        val enId = fastPrefs.getString(KEY_FAST_EN_VOICE, null)
            ?: VoiceCatalog.DEFAULT_ENGLISH_VOICE_ID
        val fallbackRate = VoiceCatalog.findById(esId)?.defaultPreviewRate ?: 0.90f
        val rate = if (fastPrefs.contains(KEY_FAST_RATE)) {
            fastPrefs.getFloat(KEY_FAST_RATE, fallbackRate)
        } else {
            fallbackRate
        }.coerceIn(0.60f, 1.30f)
        val langStr = fastPrefs.getString(KEY_FAST_LANG, null)
        val uiLang = runCatching {
            if (langStr != null) UiLanguage.valueOf(langStr) else UiLanguage.SPANISH
        }.getOrDefault(UiLanguage.SPANISH)
        return VoicePreferences(
            defaultSpanishVoiceId = esId,
            defaultEnglishVoiceId = enId,
            baseSpeechRate = rate,
            uiLanguage = uiLang
        )
    }

    private fun persistFastPrefs(prefs: VoicePreferences) {
        fastPrefs.edit()
            .putString(KEY_FAST_ES_VOICE, prefs.defaultSpanishVoiceId)
            .putString(KEY_FAST_EN_VOICE, prefs.defaultEnglishVoiceId)
            .putFloat(KEY_FAST_RATE, prefs.baseSpeechRate)
            .putString(KEY_FAST_LANG, prefs.uiLanguage.name)
            .apply()
    }

    val preferencesFlow: Flow<VoicePreferences> = appContext.voicePrefsDataStore.data.map { prefs ->
        val langStr = prefs[Keys.UI_LANGUAGE]
        val uiLang = runCatching {
            if (langStr != null) UiLanguage.valueOf(langStr) else UiLanguage.SPANISH
        }.getOrDefault(UiLanguage.SPANISH)

        val defaultEsId = prefs[Keys.DEFAULT_SPANISH_VOICE_ID]
            ?: VoiceCatalog.DEFAULT_SPANISH_VOICE_ID
        val fallbackRate = VoiceCatalog.findById(defaultEsId)?.defaultPreviewRate ?: 0.90f

        VoicePreferences(
            defaultSpanishVoiceId = defaultEsId,
            defaultEnglishVoiceId = prefs[Keys.DEFAULT_ENGLISH_VOICE_ID]
                ?: VoiceCatalog.DEFAULT_ENGLISH_VOICE_ID,
            baseSpeechRate = (prefs[Keys.BASE_SPEECH_RATE] ?: fallbackRate).coerceIn(0.60f, 1.30f),
            uiLanguage = uiLang
        )
    }

    private val _cachedPreferences = MutableStateFlow(readInitialFastPrefs())
    val cachedPreferencesFlow: StateFlow<VoicePreferences> = _cachedPreferences.asStateFlow()

    init {
        scope.launch {
            preferencesFlow.collect { latest ->
                _cachedPreferences.value = latest
                persistFastPrefs(latest)
            }
        }
    }

    fun getCachedSnapshot(): VoicePreferences = _cachedPreferences.value

    suspend fun getSnapshot(): VoicePreferences = preferencesFlow.first().also {
        _cachedPreferences.value = it
        persistFastPrefs(it)
    }

    suspend fun setDefaultSpanishVoice(voiceId: String) {
        val defaultRate = (VoiceCatalog.findById(voiceId)?.defaultPreviewRate ?: 0.90f)
            .coerceIn(0.60f, 1.30f)
        val updated = _cachedPreferences.value.copy(
            defaultSpanishVoiceId = voiceId,
            baseSpeechRate = defaultRate
        )
        _cachedPreferences.value = updated
        persistFastPrefs(updated)
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.DEFAULT_SPANISH_VOICE_ID] = voiceId
            prefs[Keys.BASE_SPEECH_RATE] = defaultRate
        }
    }

    suspend fun setDefaultEnglishVoice(voiceId: String) {
        val updated = _cachedPreferences.value.copy(defaultEnglishVoiceId = voiceId)
        _cachedPreferences.value = updated
        persistFastPrefs(updated)
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.DEFAULT_ENGLISH_VOICE_ID] = voiceId
        }
    }

    suspend fun setBaseSpeechRate(rate: Float) {
        val clamped = rate.coerceIn(0.60f, 1.30f)
        val updated = _cachedPreferences.value.copy(baseSpeechRate = clamped)
        _cachedPreferences.value = updated
        persistFastPrefs(updated)
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.BASE_SPEECH_RATE] = clamped
        }
    }

    suspend fun setUiLanguage(language: UiLanguage) {
        val updated = _cachedPreferences.value.copy(uiLanguage = language)
        _cachedPreferences.value = updated
        persistFastPrefs(updated)
        appContext.voicePrefsDataStore.edit { prefs ->
            prefs[Keys.UI_LANGUAGE] = language.name
        }
    }

    companion object {
        private const val FAST_PREFS_NAME = "teacompano_fast_prefs"
        private const val KEY_FAST_ES_VOICE = "es_voice"
        private const val KEY_FAST_EN_VOICE = "en_voice"
        private const val KEY_FAST_RATE = "speech_rate"
        private const val KEY_FAST_LANG = "ui_lang"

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
