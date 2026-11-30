package dev.bradstudio.teacompanovoces.updates

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import dev.bradstudio.teacompanovoces.MainActivity
import dev.bradstudio.teacompanovoces.R
import dev.bradstudio.teacompanovoces.data.VoicePreferencesRepository
import dev.bradstudio.teacompanovoces.model.UiLanguage
import dev.bradstudio.teacompanovoces.model.VoiceCatalog
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.TimeUnit

class VoiceUpdateWorker(
    appContext: Context,
    workerParams: WorkerParameters
) : CoroutineWorker(appContext, workerParams) {

    override suspend fun doWork(): Result {
        val context = applicationContext
        val installedSpecs = VoiceCatalog.allVoices.filter { spec ->
            if (spec.isComingSoon) return@filter false
            val baseDir = File(context.filesDir, spec.assetDir)
            val marker = File(baseDir, spec.markerName)
            val modelFile = File(baseDir, spec.modelName)
            val tokensFile = File(baseDir, "tokens.txt")
            marker.exists() && modelFile.exists() && modelFile.length() > MIN_MODEL_BYTES && tokensFile.exists()
        }
        if (installedSpecs.isEmpty()) {
            return Result.success()
        }

        val manifest = runCatching { fetchManifest() }.getOrNull() ?: return Result.retry()
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pendingNewVoices = mutableListOf<Pair<String, Int>>()

        for (spec in installedSpecs) {
            val key = manifestKeyFor(spec.id) ?: spec.id
            val entry = manifest.optJSONObject(key) ?: continue
            val remoteVersion = entry.optInt("version", 1)

            val versionFile = File(File(context.filesDir, spec.assetDir), "${spec.modelName}.version")
            val localVersion = if (versionFile.exists()) {
                versionFile.readText().trim().toIntOrNull() ?: 1
            } else {
                1
            }

            if (remoteVersion > localVersion) {
                val lastNotified = prefs.getInt("notified_${spec.id}", 0)
                if (remoteVersion > lastNotified) {
                    pendingNewVoices.add(spec.id to remoteVersion)
                }
            }
        }

        if (pendingNewVoices.isNotEmpty()) {
            val voiceNames = pendingNewVoices.mapNotNull { (id, _) ->
                VoiceCatalog.findById(id)?.displayName
            }
            val uiLang = runCatching {
                VoicePreferencesRepository.getInstance(context).getCachedSnapshot().uiLanguage
            }.getOrDefault(UiLanguage.SPANISH)

            if (VoiceUpdateNotifier.showUpdateNotification(context, voiceNames, uiLang)) {
                prefs.edit().apply {
                    pendingNewVoices.forEach { (id, ver) -> putInt("notified_$id", ver) }
                }.apply()
            }
        }

        return Result.success()
    }

    private fun manifestKeyFor(voiceId: String): String? = when (voiceId) {
        "es-es-isabella" -> "girl_neural"
        "es-es-sebas" -> "boy_neural"
        else -> null
    }

    private fun fetchManifest(): JSONObject? {
        val conn = (URL("$MANIFEST_URL?t=${System.currentTimeMillis()}").openConnection() as HttpURLConnection).apply {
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
                File(applicationContext.filesDir, "voices_manifest.json").writeText(body)
            }
            JSONObject(body)
        } catch (t: Throwable) {
            Log.w(TAG, "Error consultando manifest en segundo plano", t)
            null
        } finally {
            conn.disconnect()
        }
    }

    companion object {
        private const val TAG = "VoiceUpdateWorker"
        private const val MIN_MODEL_BYTES = 50_000_000L
        private const val PREFS_NAME = "voice_update_notifier_prefs"
        private const val MANIFEST_URL =
            "https://raw.githubusercontent.com/BradleyRL/teacompano-voices/main/voices_manifest.json"
    }
}

object VoiceUpdateNotifier {
    private const val WORK_NAME = "teacompano_voces_update_check"
    private const val CHANNEL_ID = "voice_updates_channel"
    private const val NOTIFICATION_ID = 4101

    fun schedulePeriodicCheck(context: Context) {
        val constraints = Constraints.Builder()
            .setRequiredNetworkType(NetworkType.CONNECTED)
            .build()
        val request = PeriodicWorkRequestBuilder<VoiceUpdateWorker>(12, TimeUnit.HOURS)
            .setConstraints(constraints)
            .build()
        WorkManager.getInstance(context.applicationContext).enqueueUniquePeriodicWork(
            WORK_NAME,
            ExistingPeriodicWorkPolicy.KEEP,
            request
        )
    }

    fun showUpdateNotification(
        context: Context,
        voiceNames: List<String>,
        language: UiLanguage
    ): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return false
        }

        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return false

        val channelName = if (language == UiLanguage.ENGLISH) {
            "Voice updates"
        } else {
            "Actualizaciones de voces"
        }
        val channel = NotificationChannel(
            CHANNEL_ID,
            channelName,
            NotificationManager.IMPORTANCE_DEFAULT
        )
        manager.createNotificationChannel(channel)

        val namesJoined = voiceNames.joinToString(", ")
        val title = if (language == UiLanguage.ENGLISH) {
            "Voice update available"
        } else {
            "Actualización de voz disponible"
        }
        val body = if (language == UiLanguage.ENGLISH) {
            "An improved neural voice version is ready for: $namesJoined. Tap to update."
        } else {
            "Hay una versión mejorada lista para: $namesJoined. Toca para actualizar."
        }

        val launchIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            context,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setAutoCancel(true)
            .setContentIntent(pendingIntent)
            .build()

        manager.notify(NOTIFICATION_ID, notification)
        return true
    }

    fun cancelNotification(context: Context) {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            ?: return
        manager.cancel(NOTIFICATION_ID)
    }
}
