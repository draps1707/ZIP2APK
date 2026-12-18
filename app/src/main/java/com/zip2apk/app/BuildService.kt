package com.zip2apk.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.FileProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.io.File

sealed class BuildState {
    data object Idle : BuildState()
    data class Running(val message: String) : BuildState()
    data class Ready(val apkFile: File) : BuildState()
    data class PushedNoWorkflow(val repo: String) : BuildState()
    data class Error(
        val summary: String,
        val details: String? = null,
        val geminiPrompt: String? = null
    ) : BuildState()
}

class BuildService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repo = intent?.getStringExtra(EXTRA_REPO) ?: return START_NOT_STICKY
        val branch = intent.getStringExtra(EXTRA_BRANCH) ?: return START_NOT_STICKY
        val zipUri = intent.data ?: intent.getStringExtra(EXTRA_ZIP_URI)?.let { Uri.parse(it) } ?: return START_NOT_STICKY
        val pat = Prefs(this).pat

        val notif = buildNotification("Starting Zip2Apk...", ongoing = true)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIF_ID, notif)
        }

        scope.launch {
            try {
                val gh = GitHubClient(pat)
                val update: (String) -> Unit = { msg ->
                    _state.value = BuildState.Running(msg)
                    notifyProgress(msg, ongoing = true)
                }

                update("Preparing ZIP...")
                val pushResult = gh.pushZip(this@BuildService, repo, branch, zipUri, update)

                if (!pushResult.hasWorkflow) {
                    _state.value = BuildState.PushedNoWorkflow(repo)
                    notifyInfo("Code pushed to $repo (no build workflow found)")
                    return@launch
                }

                val apkFile = gh.waitForBuildAndDownloadApk(repo, branch, pushResult.commitSha, cacheDir, update)

                _state.value = BuildState.Ready(apkFile)
                notifyReady(apkFile)
                launchInstaller(this@BuildService, apkFile)
            } catch (e: BuildFailedException) {
                _state.value = BuildState.Error(
                    summary = e.summary,
                    details = e.extractedLog,
                    geminiPrompt = e.geminiPrompt
                )
                notifyFailure("Build Failed — Tap to copy error for Gemini")
            } catch (e: Exception) {
                val err = e.message ?: "Unknown error"
                _state.value = BuildState.Error(
                    summary = err,
                    details = null,
                    geminiPrompt = "Zip2Apk error in $repo: $err"
                )
                notifyFailure("Error: $err")
            } finally {
                stopForeground(STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Zip2Apk Builds", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "APK Ready & Errors", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildNotification(text: String, ongoing: Boolean): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle("Zip2Apk")
            .setContentText(text)
            .setOngoing(ongoing)
            .setContentIntent(openIntent)
            .build()
    }

    private fun notifyProgress(text: String, ongoing: Boolean) {
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text, ongoing))
    }

    private fun notifyReady(apkFile: File) {
        val installIntent = createInstallIntent(this, apkFile)
        val pi = PendingIntent.getActivity(
            this, 1, installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Release APK Ready")
            .setContentText("Tap to install / update")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif)
    }

    private fun notifyInfo(text: String) {
        val openIntent = PendingIntent.getActivity(
            this, 3,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Zip2Apk")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif)
    }

    private fun notifyFailure(text: String) {
        val openIntent = PendingIntent.getActivity(
            this, 2,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Zip2Apk Build Failed")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, notif)
    }

    companion object {
        private const val CHANNEL_ID = "zip2apk_progress"
        private const val ALERT_CHANNEL_ID = "zip2apk_alerts"
        private const val NOTIF_ID = 1001
        const val EXTRA_REPO = "extra_repo"
        const val EXTRA_BRANCH = "extra_branch"
        const val EXTRA_ZIP_URI = "extra_zip_uri"

        private val _state = MutableStateFlow<BuildState>(BuildState.Idle)
        val state: StateFlow<BuildState> = _state

        fun resetState() {
            _state.value = BuildState.Idle
        }

        fun createInstallIntent(context: Context, apkFile: File): Intent {
            val uri = FileProvider.getUriForFile(
                context,
                "${context.packageName}.fileprovider",
                apkFile
            )
            return Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        }

        fun launchInstaller(context: Context, apkFile: File) {
            try {
                context.startActivity(createInstallIntent(context, apkFile))
            } catch (_: Exception) {
                // Background launch may be restricted on some OEMs; notification tap handles it.
            }
        }
    }
}
