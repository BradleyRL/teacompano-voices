package dev.bradstudio.teacompanovoces

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.lifecycleScope
import dev.bradstudio.teacompanovoces.data.VoicePreferences
import dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
import dev.bradstudio.teacompanovoces.model.UiLanguage
import dev.bradstudio.teacompanovoces.model.stringsFor
import dev.bradstudio.teacompanovoces.tts.NeuralTtsEngineManager
import dev.bradstudio.teacompanovoces.ui.VocesDashboardScreen
import dev.bradstudio.teacompanovoces.updates.VoiceUpdateNotifier
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private lateinit var engineManager: NeuralTtsEngineManager
    private lateinit var prefsRepository: VoicePreferencesRepository

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        engineManager = NeuralTtsEngineManager.getInstance(applicationContext)
        prefsRepository = VoicePreferencesRepository.getInstance(applicationContext)
        VoiceUpdateNotifier.schedulePeriodicCheck(applicationContext)

        setContent {
            MaterialTheme {
                val notificationPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
                ) { }
                LaunchedEffect(Unit) {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val granted = ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            Manifest.permission.POST_NOTIFICATIONS
                        ) == PackageManager.PERMISSION_GRANTED
                        if (!granted) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    }
                }
                val prefs by prefsRepository.preferencesFlow.collectAsState(initial = VoicePreferences())
                val downloadedVoiceIds by engineManager.downloadedVoiceIds.collectAsState()
                val availableUpdates by engineManager.availableUpdates.collectAsState()
                val downloadState by engineManager.downloadState.collectAsState()
                val isSpeakingPreview by engineManager.isSpeakingPreview.collectAsState()

                var isEngineActive by remember { mutableStateOf(checkIfSelectedAsDefaultTts()) }
                var statusMessage by remember { mutableStateOf<String?>(null) }

                val lifecycleOwner = LocalLifecycleOwner.current
                DisposableEffect(lifecycleOwner) {
                    val observer = LifecycleEventObserver { _, event ->
                        if (event == Lifecycle.Event.ON_RESUME) {
                            isEngineActive = checkIfSelectedAsDefaultTts()
                            engineManager.refreshDownloadedVoices()
                            engineManager.checkForVoiceUpdates()
                        }
                    }
                    lifecycleOwner.lifecycle.addObserver(observer)
                    onDispose {
                        lifecycleOwner.lifecycle.removeObserver(observer)
                    }
                }

                VocesDashboardScreen(
                    prefs = prefs,
                    isEngineActive = isEngineActive,
                    downloadedVoiceIds = downloadedVoiceIds,
                    availableUpdates = availableUpdates,
                    downloadState = downloadState,
                    isSpeakingPreview = isSpeakingPreview,
                    statusMessage = statusMessage,
                    onClearStatusMessage = { statusMessage = null },
                    onChangeUiLanguage = { lang ->
                        lifecycleScope.launch { prefsRepository.setUiLanguage(lang) }
                    },
                    onOpenAndroidTtsSettings = {
                        val opened = openAndroidTtsSettings()
                        if (!opened) {
                            statusMessage = stringsFor(prefs.uiLanguage).settingsErrorFallback
                        }
                    },
                    onSelectDefaultSpanishVoice = { voiceId ->
                        engineManager.warmUpVoice(voiceId)
                        lifecycleScope.launch {
                            prefsRepository.setDefaultSpanishVoice(voiceId)
                        }
                    },
                    onDownloadVoice = { voiceId ->
                        engineManager.downloadVoice(voiceId)
                    },
                    onUpdateVoice = { voiceId ->
                        engineManager.downloadVoice(voiceId, forceUpdate = true)
                    },
                    onDeleteVoice = { voiceId ->
                        engineManager.deleteVoice(voiceId)
                    },
                    onPlaySample = { spec ->
                        val readyWord = if (spec.gender == dev.bradstudio.teacompanovoces.model.VoiceGender.BOY) {
                            "listo"
                        } else {
                            "lista"
                        }
                        val sampleText = if (prefs.uiLanguage == UiLanguage.ENGLISH) {
                            "Hola, soy ${spec.displayName}. Esta es mi voz infantil de TEAcompaño."
                        } else {
                            "Hola, soy ${spec.displayName}. Estoy $readyWord para hablar en tu comunicador."
                        }
                        engineManager.speakPreview(
                            text = sampleText,
                            voiceId = spec.id,
                            baseRate = engineManager.getDefaultRate(spec.id)
                        )
                    },
                    onSpeakLabText = { text, voiceId, rate ->
                        engineManager.speakPreview(
                            text = text,
                            voiceId = voiceId,
                            baseRate = rate
                        )
                    },
                    onStopPreview = {
                        engineManager.stopPreview()
                    },
                    onChangeBaseRate = { newRate ->
                        lifecycleScope.launch {
                            prefsRepository.setBaseSpeechRate(newRate)
                        }
                    }
                )
            }
        }
    }

    override fun onStop() {
        super.onStop()
        engineManager.stopPreview()
    }

    private fun checkIfSelectedAsDefaultTts(): Boolean = runCatching {
        val currentDefault = Settings.Secure.getString(contentResolver, "tts_default_synth")
        currentDefault == packageName
    }.getOrDefault(false)

    private fun openAndroidTtsSettings(): Boolean {
        val candidates = listOf(
            Intent("com.android.settings.TTS_SETTINGS"),
            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            Intent(Settings.ACTION_SETTINGS)
        )
        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val resolved = runCatching {
                startActivity(intent)
                true
            }.getOrDefault(false)
            if (resolved) return true
        }
        return false
    }
}
