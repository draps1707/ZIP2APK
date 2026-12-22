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
import kotlinx.coroutines.delay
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
    private var watchJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        val repo = intent?.getStringExtra(EXTRA_REPO).orEmpty()
        val branch = intent?.getStringExtra(EXTRA_BRANCH).orEmpty()
        val prefs = Prefs(this)
        val pat = prefs.pat

        when (action) {
            ACTION_STOP_WATCH -> {
                watchJob?.cancel()
                watchJob = null
                _watchedRepo.value = null
                checkStopIfIdle()
                return START_NOT_STICKY
            }

            ACTION_START_WATCH -> {
                if (repo.isBlank() || pat.isBlank()) return START_NOT_STICKY
                startWatchLoop(repo, branch.ifBlank { "main" }, pat, prefs)
                return START_NOT_STICKY
            }

            ACTION_CANCEL -> {
                if (repo.isBlank()) return START_NOT_STICKY
                activeJobs.remove(repo)?.cancel()
                activeMessages.remove(repo)
                dismissRepo(repo)
                getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))

                if (pat.isNotBlank() && branch.isNotBlank()) {
                    CoroutineScope(Dispatchers.IO).launch {
                        runCatching { GitHubClient(pat).cancelActiveRunsOnBranch(repo, branch) }
                    }
                }
                checkStopIfIdle()
                return START_NOT_STICKY
            }

            ACTION_FETCH_LATEST -> {
                if (repo.isBlank() || pat.isBlank()) return START_NOT_STICKY
                startFetchLatestJob(repo, branch.ifBlank { "main" }, pat, prefs)
                return START_NOT_STICKY
            }

            ACTION_RETRY_BUILD -> {
                if (repo.isBlank() || pat.isBlank()) return START_NOT_STICKY
                startRetryBuildJob(repo, branch.ifBlank { "main" }, pat, prefs)
                return START_NOT_STICKY
            }

            ACTION_DOWNLOAD_HISTORY -> {
                if (repo.isBlank() || pat.isBlank()) return START_NOT_STICKY
                val assetUrl = intent.getStringExtra(EXTRA_RELEASE_ASSET_URL)
                val runId = intent.getLongExtra(EXTRA_ACTION_RUN_ID, -1L).takeIf { it > 0L }
                startDownloadHistoryJob(repo, branch.ifBlank { "history" }, assetUrl, runId, pat)
                return START_NOT_STICKY
            }
        }

        // Default action: Push ZIP & Build
        if (repo.isBlank() || branch.isBlank() || pat.isBlank()) return START_NOT_STICKY
        val zipUri = intent?.data ?: intent?.getStringExtra(EXTRA_ZIP_URI)?.let { Uri.parse(it) } ?: return START_NOT_STICKY

        activeJobs.remove(repo)?.cancel()
        activeMessages[repo] = "Preparing ZIP..."
        setRepoState(repo, branch, BuildState.Running("Preparing ZIP..."))
        getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))
        ensureForeground()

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

                // Record marker so Live Watcher won't re-download the build we just installed
                runCatching {
                    gh.inspectLatestApkSource(repo)?.marker?.let { prefs.setLastApkMarker(repo, it) }
                }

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
                checkStopIfIdle()
            }
        }

        activeJobs[repo] = job
        return START_NOT_STICKY
    }

    private fun startFetchLatestJob(repo: String, branch: String, pat: String, prefs: Prefs) {
        activeJobs.remove(repo)?.cancel()
        activeMessages[repo] = "Checking GitHub Releases & Actions..."
        setRepoState(repo, branch, BuildState.Running("Checking GitHub Releases & Actions..."))
        getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))
        ensureForeground()

        val job = scope.launch {
            try {
                val gh = GitHubClient(pat)
                val update: (String) -> Unit = { msg ->
                    activeMessages[repo] = msg
                    setRepoState(repo, branch, BuildState.Running(msg))
                    refreshForegroundProgress()
                }
                val (apkFile, marker) = gh.fetchLatestApk(repo, branch, cacheDir, update)
                if (marker.isNotBlank()) {
                    prefs.setLastApkMarker(repo, marker)
                }
                setRepoState(repo, branch, BuildState.Ready(apkFile))
                notifyReady(repo, apkFile)
                launchInstaller(this@BuildService, apkFile)
            } catch (_: CancellationException) {
                // Canceled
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
                        geminiPrompt = "Zip2Apk fetch error in $repo: $err"
                    )
                )
                notifyFailure(repo, "Fetch error: $err")
            } finally {
                activeMessages.remove(repo)
                val currentJob = coroutineContext[Job]
                if (currentJob != null) {
                    activeJobs.remove(repo, currentJob)
                }
                checkStopIfIdle()
            }
        }

        activeJobs[repo] = job
    }

    private fun startRetryBuildJob(repo: String, branch: String, pat: String, prefs: Prefs) {
        activeJobs.remove(repo)?.cancel()
        activeMessages[repo] = "Retrying build on $branch..."
        setRepoState(repo, branch, BuildState.Running("Retrying build on $branch..."))
        getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))
        ensureForeground()

        val job = scope.launch {
            try {
                val gh = GitHubClient(pat)
                val update: (String) -> Unit = { msg ->
                    activeMessages[repo] = msg
                    setRepoState(repo, branch, BuildState.Running(msg))
                    refreshForegroundProgress()
                }
                val (apkFile, marker) = gh.triggerOrRepairAndBuild(repo, branch, cacheDir, update)
                if (marker.isNotBlank()) prefs.setLastApkMarker(repo, marker)
                setRepoState(repo, branch, BuildState.Ready(apkFile))
                notifyReady(repo, apkFile)
                launchInstaller(this@BuildService, apkFile)
            } catch (_: CancellationException) {
            } catch (e: BuildFailedException) {
                setRepoState(repo, branch, BuildState.Error(e.summary, e.extractedLog, e.geminiPrompt))
                notifyFailure(repo, "Build Failed — Tap to copy error for AI")
            } catch (e: Exception) {
                val err = e.message ?: "Unknown error"
                setRepoState(repo, branch, BuildState.Error(err, null, "Zip2Apk error in $repo ($branch): $err"))
                notifyFailure(repo, "Error: $err")
            } finally {
                activeMessages.remove(repo)
                coroutineContext[Job]?.let { activeJobs.remove(repo, it) }
                checkStopIfIdle()
            }
        }
        activeJobs[repo] = job
    }

    private fun startDownloadHistoryJob(
        repo: String,
        label: String,
        releaseAssetUrl: String?,
        actionRunId: Long?,
        pat: String
    ) {
        activeJobs.remove(repo)?.cancel()
        activeMessages[repo] = "Downloading $label..."
        setRepoState(repo, label, BuildState.Running("Downloading $label..."))
        getSystemService(NotificationManager::class.java).cancel(alertNotifIdFor(repo))
        ensureForeground()

        val job = scope.launch {
            try {
                val gh = GitHubClient(pat)
                val update: (String) -> Unit = { msg ->
                    activeMessages[repo] = msg
                    setRepoState(repo, label, BuildState.Running(msg))
                    refreshForegroundProgress()
                }
                val apkFile = gh.downloadHistoryBuild(repo, releaseAssetUrl, actionRunId, cacheDir, update)
                setRepoState(repo, label, BuildState.Ready(apkFile))
                notifyReady(repo, apkFile)
                launchInstaller(this@BuildService, apkFile)
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                val err = e.message ?: "Unknown error"
                setRepoState(repo, label, BuildState.Error(err, null, "Zip2Apk rollback error in $repo: $err"))
                notifyFailure(repo, "Rollback error: $err")
            } finally {
                activeMessages.remove(repo)
                coroutineContext[Job]?.let { activeJobs.remove(repo, it) }
                checkStopIfIdle()
            }
        }
        activeJobs[repo] = job
    }

    private fun startWatchLoop(repo: String, branch: String, pat: String, prefs: Prefs) {
        watchJob?.cancel()
        _watchedRepo.value = repo
        ensureForeground()

        watchJob = scope.launch {
            val gh = GitHubClient(pat)
            var lastActivityMs = System.currentTimeMillis()
            val idleTimeoutMs = 60L * 60L * 1000L // Auto-stop after 60 min idle to save battery

            // Establish initial baseline if never fetched before so we don't re-pull an ancient APK
            var lastSeenMarker = prefs.getLastApkMarker(repo)
            if (lastSeenMarker.isBlank()) {
                runCatching {
                    val current = gh.inspectLatestApkSource(repo)
                    // If a live build is ALREADY running when user turns Watch ON, grab it immediately!
                    if (current != null && current.inProgressRunId == null) {
                        lastSeenMarker = current.marker
                        prefs.setLastApkMarker(repo, lastSeenMarker)
                    }
                }
            }

            try {
                while (System.currentTimeMillis() - lastActivityMs < idleTimeoutMs) {
                    if (!activeJobs.containsKey(repo)) {
                        val latest = runCatching { gh.inspectLatestApkSource(repo) }.getOrNull()
                        if (latest != null && latest.marker.isNotBlank() && latest.marker != lastSeenMarker) {
                            lastSeenMarker = latest.marker
                            lastActivityMs = System.currentTimeMillis()
                            startFetchLatestJob(repo, branch, pat, prefs)
                        }
                    } else {
                        lastActivityMs = System.currentTimeMillis()
                    }
                    delay(15_000L)
                }
            } finally {
                val me = coroutineContext[Job]
                if (watchJob == me) {
                    watchJob = null
                    _watchedRepo.value = null
                    checkStopIfIdle()
                }
            }
        }
    }

    private fun ensureForeground() {
        val notif = buildProgressNotification()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(PROGRESS_NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(PROGRESS_NOTIF_ID, notif)
        }
    }

    private fun checkStopIfIdle() {
        if (activeJobs.isEmpty() && watchJob == null) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            getSystemService(NotificationManager::class.java).cancel(PROGRESS_NOTIF_ID)
            stopSelf()
        } else {
            refreshForegroundProgress()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        _watchedRepo.value = null
        scope.cancel()
    }

    private fun createChannel() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "Zip2Apk Active Builds & Watcher", NotificationManager.IMPORTANCE_LOW)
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
        val watching = _watchedRepo.value
        val title: String
        val body: String
        when {
            entries.size == 1 -> {
                val (r, msg) = entries.first()
                title = "Zip2Apk • ${r.substringAfter('/')}"
                body = msg
            }
            entries.size > 1 -> {
                title = "Zip2Apk • Building ${entries.size} apps"
                body = entries.joinToString(" | ") { "${it.key.substringAfter('/')}: ${it.value}" }
            }
            watching != null -> {
                title = "Zip2Apk • Live Watching"
                body = "Auto-fetching new APKs from ${watching.substringAfter('/')}"
            }
            else -> {
                title = "Zip2Apk"
                body = "Working..."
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
        if (activeJobs.isNotEmpty() || watchJob != null) {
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
                const val ACTION_FETCH_LATEST = "com.zip2apk.app.ACTION_FETCH_LATEST"
        const val ACTION_RETRY_BUILD = "com.zip2apk.app.ACTION_RETRY_BUILD"
        const val ACTION_DOWNLOAD_HISTORY = "com.zip2apk.app.ACTION_DOWNLOAD_HISTORY"
        const val EXTRA_RELEASE_ASSET_URL = "extra_release_asset_url"
        const val EXTRA_ACTION_RUN_ID = "extra_action_run_id" 
        const val ACTION_START_WATCH = "com.zip2apk.app.ACTION_START_WATCH"
        const val ACTION_STOP_WATCH = "com.zip2apk.app.ACTION_STOP_WATCH"
        const val EXTRA_REPO = "extra_repo"
        const val EXTRA_BRANCH = "extra_branch"
        const val EXTRA_ZIP_URI = "extra_zip_uri"

        private val _builds = MutableStateFlow<Map<String, RepoBuildItem>>(emptyMap())
        val builds: StateFlow<Map<String, RepoBuildItem>> = _builds

        private val _watchedRepo = MutableStateFlow<String?>(null)
        val watchedRepo: StateFlow<String?> = _watchedRepo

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

        fun fetchLatest(context: Context, repo: String, branch: String) {
            val intent = Intent(context, BuildService::class.java).apply {
                action = ACTION_FETCH_LATEST
                putExtra(EXTRA_REPO, repo)
                putExtra(EXTRA_BRANCH, branch)
            }
            context.startForegroundService(intent)
        }

        fun startWatch(context: Context, repo: String, branch: String) {
            val intent = Intent(context, BuildService::class.java).apply {
                action = ACTION_START_WATCH
                putExtra(EXTRA_REPO, repo)
                putExtra(EXTRA_BRANCH, branch)
            }
            context.startForegroundService(intent)
        }

        fun stopWatch(context: Context) {
            runCatching {
                val intent = Intent(context, BuildService::class.java).apply {
                    action = ACTION_STOP_WATCH
                }
                context.startService(intent)
            }
        }

        fun retryBuild(context: Context, repo: String, branch: String) {
            val intent = Intent(context, BuildService::class.java).apply {
                action = ACTION_RETRY_BUILD
                putExtra(EXTRA_REPO, repo)
                putExtra(EXTRA_BRANCH, branch)
            }
            context.startForegroundService(intent)
        }

        fun downloadHistory(context: Context, repo: String, item: HistoryBuildItem) {
            val intent = Intent(context, BuildService::class.java).apply {
                action = ACTION_DOWNLOAD_HISTORY
                putExtra(EXTRA_REPO, repo)
                putExtra(EXTRA_BRANCH, item.title)
                if (!item.releaseAssetUrl.isNullOrBlank()) {
                    putExtra(EXTRA_RELEASE_ASSET_URL, item.releaseAssetUrl)
                }
                if (item.actionRunId != null) {
                    putExtra(EXTRA_ACTION_RUN_ID, item.actionRunId)
                }
            }
            context.startForegroundService(intent)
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
