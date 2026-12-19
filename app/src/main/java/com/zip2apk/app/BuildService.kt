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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.ConcurrentHashMap

sealed class BuildState {
    data class Running(val message: String) : BuildState()
    data class Ready(val apkFile: File) : BuildState()
    data class PushedNoWorkflow(val repo: String) : BuildState()
    data class Error(
        val summary: String,
        val details: String? = null,
        val geminiPrompt: String? = null
    ) : BuildState()
}

data class RepoBuildItem(
    val repo: String,
    val branch: String,
    val state: BuildState,
    val updatedAt: Long = System.currentTimeMillis()
)

class BuildService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val activeJobs = ConcurrentHashMap<String, Job>()
    private val activeMessages = ConcurrentHashMap<String, String>()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val repo = intent?.getStringExtra(EXTRA_REPO) ?: return START_NOT_STICKY
        val branch = intent.getStringExtra(EXTRA_BRANCH) ?: ""
        val pat = Prefs(this).pat

        if (intent.action == ACTION_CANCEL) {
            activeJobs.remove(repo)?.cancel()
            activeMessages.remove(repo)
            dismissRepo(repo)
            getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))

            if (pat.isNotBlank() && branch.isNotBlank()) {
                CoroutineScope(Dispatchers.IO).launch {
                    runCatching { GitHubClient(pat).cancelActiveRunsOnBranch(repo, branch) }
                }
            }

            if (activeJobs.isEmpty()) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                getSystemService(NotificationManager::class.java).cancel(PROGRESS_NOTIF_ID)
                stopSelf()
            } else {
                refreshForegroundProgress()
            }
            return START_NOT_STICKY
        }

        if (branch.isBlank()) return START_NOT_STICKY
        val zipUri = intent.data ?: intent.getStringExtra(EXTRA_ZIP_URI)?.let { Uri.parse(it) } ?: return START_NOT_STICKY

        // Cancel any previous in-flight build for the SAME repo (other repos keep running in parallel)
        activeJobs.remove(repo)?.cancel()
        activeMessages[repo] = "Preparing ZIP..."
        setRepoState(repo, branch, BuildState.Running("Preparing ZIP..."))

        // Clear any old Ready/Error alert for this specific repo
        getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))

        val notif = buildProgressNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_NOTIF_ID, notif)
        }

        val job = scope.launch {
            try {
                val gh = GitHubClient(pat)
                val update: (String) -> Unit = { msg ->
                    activeMessages[repo] = msg
                    setRepoState(repo, branch, BuildState.Running(msg))
                    refreshForegroundProgress()
                }

                val pushResult = gh.pushZip(this@BuildService, repo, branch, zipUri, update)

                if (!pushResult.hasWorkflow) {
                    setRepoState(repo, branch, BuildState.PushedNoWorkflow(repo))
                    notifyInfo(repo, "Code pushed to ${repo.substringAfter('/')} (no build workflow found)")
                    return@launch
                }

                val apkFile = gh.waitForBuildAndDownloadApk(repo, branch, pushResult.commitSha, cacheDir, update)

                setRepoState(repo, branch, BuildState.Ready(apkFile))
                notifyReady(repo, apkFile)
                launchInstaller(this@BuildService, apkFile)
            } catch (_: CancellationException) {
                // Canceled by user or replaced by a newer push to the same repo
            } catch (e: BuildFailedException) {
                setRepoState(
                    repo,
                    branch,
                    BuildState.Error(
                        summary = e.summary,
                        details = e.extractedLog,
                        geminiPrompt = e.geminiPrompt
                    )
                )
                notifyFailure(repo, "Build Failed — Tap to copy error for Gemini")
            } catch (e: Exception) {
                val err = e.message ?: "Unknown error"
                setRepoState(
                    repo,
                    branch,
                    BuildState.Error(
                        summary = err,
                        details = null,
                        geminiPrompt = "Zip2Apk error in $repo: $err"
                    )
                )
                notifyFailure(repo, "Error: $err")
            } finally {
                activeMessages.remove(repo)
                val currentJob = coroutineContext[Job]
                if (currentJob != null) {
                    activeJobs.remove(repo, currentJob)
                }
                if (activeJobs.isEmpty()) {
                    // Cleanly remove the progress notification so it can NEVER get stuck at 100%
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    getSystemService(NotificationManager::class.java).cancel(PROGRESS_NOTIF_ID)
                    stopSelf()
                } else {
                    refreshForegroundProgress()
                }
            }
        }

        activeJobs[repo] = job
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Zip2Apk Active Builds", NotificationManager.IMPORTANCE_LOW)
        )
        nm.createNotificationChannel(
            NotificationChannel(ALERT_CHANNEL_ID, "APK Ready & Errors", NotificationManager.IMPORTANCE_HIGH)
        )
    }

    private fun buildProgressNotification(): Notification {
        val openIntent = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val entries = activeMessages.entries.toList()
        val title: String
        val body: String
        when (entries.size) {
            0 -> {
                title = "Zip2Apk"
                body = "Working..."
            }
            1 -> {
                val (r, msg) = entries.first()
                title = "Zip2Apk • ${r.substringAfter('/')}"
                body = msg
            }
            else -> {
                title = "Zip2Apk • Building ${entries.size} apps"
                body = entries.joinToString(" | ") { "${it.key.substringAfter('/')}: ${it.value}" }
            }
        }

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload)
            .setContentTitle(title)
            .setContentText(body)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun refreshForegroundProgress() {
        if (activeJobs.isNotEmpty()) {
            getSystemService(NotificationManager::class.java)
                .notify(PROGRESS_NOTIF_ID, buildProgressNotification())
        }
    }

    private fun alertNotifIdFor(repo: String): Int = 2000 + (repo.hashCode() and 0x7FFF)

    private fun notifyReady(repo: String, apkFile: File) {
        val id = alertNotifIdFor(repo)
        val repoShort = repo.substringAfter('/')
        val installIntent = createInstallIntent(this, apkFile)
        val pi = PendingIntent.getActivity(
            this, id, installIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("$repoShort APK Ready")
            .setContentText("Tap to install / update")
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notif)
    }

    private fun notifyInfo(repo: String, text: String) {
        val id = alertNotifIdFor(repo)
        val openIntent = PendingIntent.getActivity(
            this, id,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle("Zip2Apk • ${repo.substringAfter('/')}")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notif)
    }

    private fun notifyFailure(repo: String, text: String) {
        val id = alertNotifIdFor(repo)
        val openIntent = PendingIntent.getActivity(
            this, id,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val notif = NotificationCompat.Builder(this, ALERT_CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("${repo.substringAfter('/')} Build Failed")
            .setContentText(text)
            .setAutoCancel(true)
            .setContentIntent(openIntent)
            .build()
        getSystemService(NotificationManager::class.java).notify(id, notif)
    }

    companion object {
        private const val CHANNEL_ID = "zip2apk_progress"
        private const val ALERT_CHANNEL_ID = "zip2apk_alerts"
        private const val PROGRESS_NOTIF_ID = 1001
        const val ACTION_CANCEL = "com.zip2apk.app.ACTION_CANCEL"
        const val EXTRA_REPO = "extra_repo"
        const val EXTRA_BRANCH = "extra_branch"
        const val EXTRA_ZIP_URI = "extra_zip_uri"

        private val _builds = MutableStateFlow<Map<String, RepoBuildItem>>(emptyMap())
        val builds: StateFlow<Map<String, RepoBuildItem>> = _builds

        private fun setRepoState(repo: String, branch: String, state: BuildState) {
            _builds.update { current ->
                current + (repo to RepoBuildItem(repo = repo, branch = branch, state = state))
            }
        }

        fun dismissRepo(repo: String) {
            _builds.update { current -> current - repo }
        }

        fun cancelBuild(context: Context, repo: String, branch: String) {
            dismissRepo(repo)
            runCatching {
                val intent = Intent(context, BuildService::class.java).apply {
                    action = ACTION_CANCEL
                    putExtra(EXTRA_REPO, repo)
                    putExtra(EXTRA_BRANCH, branch)
                }
                context.startService(intent)
            }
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
                // Background launch may be restricted on some OEMs; per-repo notification tap handles it.
            }
        }
    }
}
