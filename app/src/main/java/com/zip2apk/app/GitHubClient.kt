package com.zip2apk.app

import android.content.Context
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream

data class RepoItem(val fullName: String, val defaultBranch: String)

data class PushResult(val commitSha: String, val hasWorkflow: Boolean)

class BuildFailedException(
    val summary: String,
    val extractedLog: String,
    val geminiPrompt: String
) : Exception(summary)

class GitHubClient(private val pat: String) {

    private val client = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val noRedirectClient = client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .build()

    // Shorter read timeout so stalled CDN/Azure connections trigger auto-retry fast
    private val fastDownloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    private fun requestBuilder(url: String): Request.Builder =
        Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $pat")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")

    private fun executeRaw(request: Request): Pair<Int, String> {
        client.newCall(request).execute().use { resp ->
            return resp.code to resp.body?.string().orEmpty()
        }
    }

    private fun executeJson(request: Request): String {
        val (code, body) = executeRaw(request)
        if (code !in 200..299) {
            throw IllegalStateException("GitHub API $code: ${body.take(250)}")
        }
        return body
    }

    suspend fun createRepo(name: String, isPrivate: Boolean = true): RepoItem = withContext(Dispatchers.IO) {
        val payload = JSONObject()
            .put("name", name.trim())
            .put("private", isPrivate)
            .put("auto_init", true)
            .toString()
        val raw = executeJson(
            requestBuilder("https://api.github.com/user/repos")
                .post(payload.toRequestBody(jsonMedia))
                .build()
        )
        val obj = JSONObject(raw)
        RepoItem(
            fullName = obj.getString("full_name"),
            defaultBranch = obj.optString("default_branch", "main").ifBlank { "main" }
        )
    }

    suspend fun listRepos(): List<RepoItem> = withContext(Dispatchers.IO) {
        val raw = executeJson(
            requestBuilder("https://api.github.com/user/repos?sort=updated&per_page=100&affiliation=owner,collaborator").build()
        )
        val arr = JSONArray(raw)
        List(arr.length()) { i ->
            val obj = arr.getJSONObject(i)
            RepoItem(
                fullName = obj.getString("full_name"),
                defaultBranch = obj.optString("default_branch", "main").ifBlank { "main" }
            )
        }
    }

    suspend fun listBranches(fullName: String, defaultBranch: String = "main"): List<String> = withContext(Dispatchers.IO) {
        val (code, raw) = executeRaw(
            requestBuilder("https://api.github.com/repos/$fullName/branches?per_page=100").build()
        )
        if (code !in 200..299) {
            return@withContext listOf(defaultBranch.ifBlank { "main" })
        }
        val arr = JSONArray(raw)
        val list = List(arr.length()) { i -> arr.getJSONObject(i).getString("name") }
        list.ifEmpty { listOf(defaultBranch.ifBlank { "main" }) }
    }

    suspend fun pushZip(
        context: Context,
        fullName: String,
        branch: String,
        zipUri: Uri,
        onProgress: (String) -> Unit
    ): PushResult = withContext(Dispatchers.IO) {
        val workDir = File(context.cacheDir, "zip_extract_${System.currentTimeMillis()}").apply { mkdirs() }
        try {
            onProgress("Scanning & extracting ZIP...")
            val extractedPaths = mutableListOf<String>()
            val rawEntries = mutableListOf<Pair<String, File>>()
            var detectedVersion: String? = null

            context.contentResolver.openInputStream(zipUri)?.use { input ->
                ZipInputStream(input).use { zis ->
                    var entry = zis.nextEntry
                    while (entry != null) {
                        val name = entry.name.replace("\\", "/").trimStart('/')
                        if (!entry.isDirectory && name.isNotBlank() && !shouldIgnore(name)) {
                            val tempFile = File(workDir, "f_${rawEntries.size}.tmp")
                            FileOutputStream(tempFile).use { fos ->
                                zis.copyTo(fos, bufferSize = 32 * 1024)
                            }
                            rawEntries.add(name to tempFile)
                            extractedPaths.add(name)
                        }
                        zis.closeEntry()
                        entry = zis.nextEntry
                    }
                }
            } ?: throw IllegalStateException("Could not open selected ZIP file.")

            if (rawEntries.isEmpty()) {
                throw IllegalStateException("ZIP contains no valid project files.")
            }

            // Strip single common root folder if all files share one (e.g. "MyApp/app/...")
            val prefixToStrip = findCommonRootPrefix(extractedPaths)
            val normalizedFiles = rawEntries.map { (path, file) ->
                val cleanPath = if (prefixToStrip != null) path.removePrefix(prefixToStrip) else path
                if (detectedVersion == null && (cleanPath.endsWith("build.gradle.kts") || cleanPath.endsWith("build.gradle"))) {
                    detectedVersion = extractVersionName(file)
                }
                cleanPath to file
            }.filter { (path, _) -> path.isNotBlank() && !shouldIgnore(path) }

            // Auto-initialize empty repository if needed
            onProgress("Checking remote repository...")
            var (refCode, refBody) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/git/ref/heads/$branch").build()
            )
            if (refCode == 404 || refCode == 409) {
                onProgress("Empty repository detected — initializing...")
                val repoShortInit = fullName.substringAfter('/')
                val readmeB64 = Base64.encodeToString("# $repoShortInit\n".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
                val initPayload = JSONObject()
                    .put("message", "Initialize repository")
                    .put("content", readmeB64)
                    .put("branch", branch)
                    .toString()
                executeJson(
                    requestBuilder("https://api.github.com/repos/$fullName/contents/README.md")
                        .put(initPayload.toRequestBody(jsonMedia))
                        .build()
                )
                delay(1200)
                val retry = executeRaw(
                    requestBuilder("https://api.github.com/repos/$fullName/git/ref/heads/$branch").build()
                )
                refCode = retry.first
                refBody = retry.second
            }
            if (refCode !in 200..299) {
                throw IllegalStateException("GitHub API $refCode: ${refBody.take(250)}")
            }

            val refJson = JSONObject(refBody)
            val headCommitSha = refJson.getJSONObject("object").getString("sha")
            val commitJson = JSONObject(
                executeJson(requestBuilder("https://api.github.com/repos/$fullName/git/commits/$headCommitSha").build())
            )
            val baseTreeSha = commitJson.getJSONObject("tree").getString("sha")

            // Fetch remote tree for smart diffing + .github/ & keystore protection
            val remoteBlobs = mutableMapOf<String, Pair<String, String>>() // path -> (sha, mode)
            val treeJson = JSONObject(
                executeJson(requestBuilder("https://api.github.com/repos/$fullName/git/trees/$baseTreeSha?recursive=1").build())
            )
            val remoteTreeArr = treeJson.optJSONArray("tree")
            if (remoteTreeArr != null) {
                for (i in 0 until remoteTreeArr.length()) {
                    val item = remoteTreeArr.getJSONObject(i)
                    if (item.optString("type") == "blob") {
                        remoteBlobs[item.getString("path")] =
                            item.getString("sha") to item.optString("mode", "100644")
                    }
                }
            }

            // Compute local Git SHA-1 and filter only changed/new files
            onProgress("Diffing ${normalizedFiles.size} files...")
            val toUpload = mutableListOf<Pair<String, File>>()
            val unchanged = mutableListOf<Triple<String, String, String>>() // path, sha, mode

            for ((path, file) in normalizedFiles) {
                val localSha = computeGitBlobSha1(file)
                val remote = remoteBlobs[path]
                if (remote != null && remote.first == localSha) {
                    unchanged.add(Triple(path, localSha, remote.second))
                } else {
                    toUpload.add(path to file)
                }
            }

            // Protect existing .github/workflows/ and .jks/.keystore files if incoming ZIP doesn't include them
            val existingLocalPaths = normalizedFiles.map { it.first }.toSet()
            val zipHasWorkflows = normalizedFiles.any { (path, _) -> path.startsWith(".github/workflows/") }
            val zipHasKeystore = normalizedFiles.any { (path, _) ->
                path.endsWith(".jks", ignoreCase = true) || path.endsWith(".keystore", ignoreCase = true)
            }
            for ((remotePath, shaAndMode) in remoteBlobs) {
                if (remotePath in existingLocalPaths) continue
                val keepWorkflow = !zipHasWorkflows && remotePath.startsWith(".github/")
                val keepKeystore = !zipHasKeystore && (remotePath.endsWith(".jks", ignoreCase = true) || remotePath.endsWith(".keystore", ignoreCase = true))
                if (keepWorkflow || keepKeystore) {
                    unchanged.add(Triple(remotePath, shaAndMode.first, shaAndMode.second))
                }
            }

            if (toUpload.isEmpty()) {
                onProgress("No file changes detected. Triggering commit...")
            } else {
                onProgress("Uploading ${toUpload.size} changed files (${unchanged.size} skipped)...")
            }

            // Memory-safe uploads: <= 5 MB in parallel (6x), > 5 MB sequentially (1x)
            val largeThreshold = 5L * 1024L * 1024L
            val smallFiles = toUpload.filter { it.second.length() <= largeThreshold }
            val largeFiles = toUpload.filter { it.second.length() > largeThreshold }
            val totalUploads = toUpload.size
            val doneCount = AtomicInteger(0)

            fun uploadSingleBlob(path: String, file: File): Triple<String, String, String> {
                val bytes = file.readBytes()
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                val payload = JSONObject()
                    .put("content", b64)
                    .put("encoding", "base64")
                    .toString()
                val resp = JSONObject(
                    executeJson(
                        requestBuilder("https://api.github.com/repos/$fullName/git/blobs")
                            .post(payload.toRequestBody(jsonMedia))
                            .build()
                    )
                )
                val count = doneCount.incrementAndGet()
                onProgress("Uploading $count / $totalUploads files...")
                val mode = if (path.endsWith("gradlew") || path.endsWith(".sh")) "100755" else "100644"
                return Triple(path, resp.getString("sha"), mode)
            }

            val semaphore = Semaphore(6)
            val uploadedSmall = coroutineScope {
                smallFiles.map { (path, file) ->
                    async(Dispatchers.IO) {
                        semaphore.withPermit { uploadSingleBlob(path, file) }
                    }
                }.awaitAll()
            }

            val uploadedLarge = largeFiles.map { (path, file) ->
                onProgress("Uploading large file: ${path.substringAfterLast('/')}...")
                uploadSingleBlob(path, file)
            }

            val allTreeEntries = unchanged + uploadedSmall + uploadedLarge
            val hasWorkflow = allTreeEntries.any { (path, _, _) ->
                path.startsWith(".github/workflows/") && (path.endsWith(".yml") || path.endsWith(".yaml"))
            }

            // Build new tree
            onProgress("Creating commit...")
            val treeItems = JSONArray()
            for ((path, sha, mode) in allTreeEntries) {
                treeItems.put(
                    JSONObject()
                        .put("path", path)
                        .put("mode", mode)
                        .put("type", "blob")
                        .put("sha", sha)
                )
            }

            val newTreePayload = JSONObject()
                .put("tree", treeItems)
                .toString()
            val newTreeSha = JSONObject(
                executeJson(
                    requestBuilder("https://api.github.com/repos/$fullName/git/trees")
                        .post(newTreePayload.toRequestBody(jsonMedia))
                        .build()
                )
            ).getString("sha")

            // Automated commit message
            val repoShort = fullName.substringAfter('/')
            val timestamp = SimpleDateFormat("dd MMM yyyy, hh:mm a", Locale.US).format(Date())
            val commitMsg = if (!detectedVersion.isNullOrBlank()) {
                "$repoShort • v$detectedVersion • $timestamp"
            } else {
                "$repoShort • $timestamp"
            }

            val newCommitPayload = JSONObject()
                .put("message", commitMsg)
                .put("tree", newTreeSha)
                .put("parents", JSONArray().put(headCommitSha))
                .toString()
            val newCommitSha = JSONObject(
                executeJson(
                    requestBuilder("https://api.github.com/repos/$fullName/git/commits")
                        .post(newCommitPayload.toRequestBody(jsonMedia))
                        .build()
                )
            ).getString("sha")

            // Update branch ref
            val updateRefPayload = JSONObject()
                .put("sha", newCommitSha)
                .put("force", false)
                .toString()
            executeJson(
                requestBuilder("https://api.github.com/repos/$fullName/git/refs/heads/$branch")
                    .patch(updateRefPayload.toRequestBody(jsonMedia))
                    .build()
            )

            // Auto-cancel older queued/in-progress builds on this branch
            if (hasWorkflow) {
                cancelOlderRuns(fullName, branch, newCommitSha)
            }

            PushResult(commitSha = newCommitSha, hasWorkflow = hasWorkflow)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun cancelOlderRuns(fullName: String, branch: String, keepCommitSha: String) {
        runCatching {
            val (code, raw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/actions/runs?branch=$branch&per_page=10").build()
            )
            if (code !in 200..299) return
            val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: return
            for (i in 0 until runs.length()) {
                val r = runs.getJSONObject(i)
                val status = r.optString("status")
                val sha = r.optString("head_sha")
                if (sha != keepCommitSha && (status == "in_progress" || status == "queued" || status == "waiting")) {
                    val oldId = r.getLong("id")
                    executeRaw(
                        requestBuilder("https://api.github.com/repos/$fullName/actions/runs/$oldId/cancel")
                            .post("".toRequestBody(jsonMedia))
                            .build()
                    )
                }
            }
        }
    }

    suspend fun waitForBuildAndDownloadApk(
        fullName: String,
        branch: String,
        commitSha: String,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        onProgress("Waiting for GitHub Actions to start...")
        var runId: Long? = null
        val startTime = System.currentTimeMillis()

        // Wait up to 15 minutes total
        while (System.currentTimeMillis() - startTime < 15 * 60 * 1000L) {
            delay(5000)
            val runsJson = JSONObject(
                executeJson(
                    requestBuilder("https://api.github.com/repos/$fullName/actions/runs?branch=$branch&per_page=6").build()
                )
            )
            val runs = runsJson.optJSONArray("workflow_runs") ?: JSONArray()
            var targetRun: JSONObject? = null
            for (i in 0 until runs.length()) {
                val r = runs.getJSONObject(i)
                if (r.optString("head_sha") == commitSha) {
                    targetRun = r
                    break
                }
            }

            if (targetRun == null) {
                val elapsed = (System.currentTimeMillis() - startTime) / 1000
                onProgress("Waiting for workflow to queue (${elapsed}s)...")
                continue
            }

            runId = targetRun.getLong("id")
            val status = targetRun.optString("status")
            val conclusion = targetRun.optString("conclusion")
            val elapsed = (System.currentTimeMillis() - startTime) / 1000

            when (status) {
                "completed" -> {
                    if (conclusion != "success") {
                        onProgress("Build failed ($conclusion). Fetching error log...")
                        throw fetchAndFormatBuildError(fullName, runId, conclusion)
                    }
                    break
                }
                "in_progress" -> onProgress("Building Release APK on GitHub (${elapsed}s)...")
                else -> onProgress("Build $status (${elapsed}s)...")
            }
        }

        val finalRunId = runId ?: throw IllegalStateException("Timed out waiting for GitHub Actions run.")

        val apkFile = File(cacheDir, "zip2apk_update.apk")
        if (apkFile.exists()) apkFile.delete()

        // FAST PATH: Prefer direct Release APK from GitHub's global Fastly CDN (skips slow Azure ZIP + unzip)
        val releaseAssetApiUrl = findMatchingReleaseApkAssetUrl(fullName, commitSha)
        if (releaseAssetApiUrl != null) {
            try {
                onProgress("Fetching Release APK (Fast CDN)...")
                val signedCdnUrl = resolveSignedDownloadUrl(releaseAssetApiUrl, acceptOctetStream = true)
                downloadFileFast(signedCdnUrl, apkFile, cacheDir, onProgress)
                if (apkFile.exists() && apkFile.length() > 1024L) {
                    return@withContext apkFile
                }
            } catch (_: Exception) {
                // Fall back to Actions Artifact seamlessly if Release CDN fails
                if (apkFile.exists()) apkFile.delete()
            }
        }

        // FALLBACK PATH: Download Actions Artifact ZIP using 4-thread parallel downloader, then extract .apk
        onProgress("Fetching APK artifact...")
        val artifactsJson = JSONObject(
            executeJson(
                requestBuilder("https://api.github.com/repos/$fullName/actions/runs/$finalRunId/artifacts").build()
            )
        )
        val artifacts = artifactsJson.optJSONArray("artifacts") ?: JSONArray()
        if (artifacts.length() == 0) {
            throw IllegalStateException("Build succeeded, but no APK artifact was uploaded.")
        }

        var chosenArtifact = artifacts.getJSONObject(0)
        for (i in 0 until artifacts.length()) {
            val a = artifacts.getJSONObject(i)
            val name = a.optString("name").lowercase(Locale.US)
            if (name.contains("apk") || name.contains("release")) {
                chosenArtifact = a
                break
            }
        }

        val artifactDownloadUrl = chosenArtifact.getString("archive_download_url")
        val artifactZip = File(cacheDir, "artifact_download.zip")
        if (artifactZip.exists()) artifactZip.delete()

        try {
            val signedArtifactUrl = resolveSignedDownloadUrl(artifactDownloadUrl, acceptOctetStream = false)
            downloadFileFast(signedArtifactUrl, artifactZip, cacheDir, onProgress)

            if (!artifactZip.exists() || artifactZip.length() < 4L) {
                throw IllegalStateException("Downloaded artifact ZIP is empty.")
            }

            onProgress("Extracting Release APK...")
            val foundNames = mutableListOf<String>()
            ZipFile(artifactZip).use { zf ->
                val entries = zf.entries()
                while (entries.hasMoreElements()) {
                    val entry = entries.nextElement()
                    if (!entry.isDirectory) {
                        foundNames.add(entry.name)
                        if (entry.name.endsWith(".apk", ignoreCase = true)) {
                            zf.getInputStream(entry).use { zis ->
                                FileOutputStream(apkFile).use { fos ->
                                    zis.copyTo(fos, 64 * 1024)
                                }
                            }
                            break
                        }
                    }
                }
            }

            if (!apkFile.exists() || apkFile.length() == 0L) {
                throw IllegalStateException("No .apk file found inside downloaded artifact (entries: ${foundNames.joinToString()}).")
            }
        } finally {
            if (artifactZip.exists()) artifactZip.delete()
        }

        apkFile
    }

    private fun findMatchingReleaseApkAssetUrl(fullName: String, commitSha: String): String? {
        return runCatching {
            val (tagCode, tagRaw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/git/ref/tags/latest").build()
            )
            if (tagCode !in 200..299) return null
            val tagSha = JSONObject(tagRaw).getJSONObject("object").getString("sha")
            if (tagSha != commitSha) return null

            val (relCode, relRaw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/releases/tags/latest").build()
            )
            if (relCode !in 200..299) return null
            val assets = JSONObject(relRaw).optJSONArray("assets") ?: return null
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                val name = asset.optString("name")
                if (name.endsWith(".apk", ignoreCase = true)) {
                    return asset.getString("url")
                }
            }
            null
        }.getOrNull()
    }

    private fun resolveSignedDownloadUrl(apiUrl: String, acceptOctetStream: Boolean): String {
        val reqBuilder = Request.Builder()
            .url(apiUrl)
            .header("Authorization", "Bearer $pat")
            .header("X-GitHub-Api-Version", "2022-11-28")
        if (acceptOctetStream) {
            reqBuilder.header("Accept", "application/octet-stream")
        } else {
            reqBuilder.header("Accept", "application/vnd.github+json")
        }
        noRedirectClient.newCall(reqBuilder.build()).execute().use { resp ->
            return when (resp.code) {
                in 300..399 -> resp.header("Location")
                    ?: throw IllegalStateException("Redirect ${resp.code} missing Location header.")
                in 200..299 -> apiUrl
                else -> throw IllegalStateException("Download auth failed: HTTP ${resp.code}")
            }
        }
    }

    private suspend fun downloadFileFast(
        url: String,
        destFile: File,
        cacheDir: File,
        onProgress: (String) -> Unit
    ) {
        // Probe total size & HTTP Range support with a 1-byte range request
        var totalSize = -1L
        var supportsRange = false
        runCatching {
            val probeReq = Request.Builder().url(url).header("Range", "bytes=0-0").build()
            fastDownloadClient.newCall(probeReq).execute().use { resp ->
                if (resp.code == 206) {
                    val contentRange = resp.header("Content-Range").orEmpty() // e.g. "bytes 0-0/6789012"
                    val parsed = contentRange.substringAfter('/', "").toLongOrNull()
                    if (parsed != null && parsed > 0L) {
                        totalSize = parsed
                        supportsRange = true
                    }
                } else if (resp.isSuccessful) {
                    totalSize = resp.body?.contentLength() ?: -1L
                }
            }
        }

        // Use 4-thread parallel Range download if supported and > 512 KB
        if (supportsRange && totalSize > 512L * 1024L) {
            val threads = 4
            val chunkSize = totalSize / threads
            val partFiles = List(threads) { idx -> File(cacheDir, "dl_part_${System.currentTimeMillis()}_$idx.tmp") }
            val downloadedBytes = AtomicLong(0L)
            val startMs = System.currentTimeMillis()
            val lastReportMs = AtomicLong(0L)

            fun reportProgress(force: Boolean = false) {
                val now = System.currentTimeMillis()
                val prev = lastReportMs.get()
                if (!force && now - prev < 500L) return
                if (!lastReportMs.compareAndSet(prev, now) && !force) return
                val done = downloadedBytes.get().coerceAtMost(totalSize)
                val pct = ((done * 100L) / totalSize).toInt().coerceIn(0, 100)
                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                val kbps = (done / 1024.0) / elapsedSec
                val speedStr = if (kbps >= 1024.0) {
                    String.format(Locale.US, "%.1f MB/s", kbps / 1024.0)
                } else {
                    String.format(Locale.US, "%.0f KB/s", kbps)
                }
                val doneMb = done / (1024.0 * 1024.0)
                val totalMb = totalSize / (1024.0 * 1024.0)
                onProgress(String.format(Locale.US, "Downloading APK: %d%% (%.1f/%.1f MB • %s)", pct, doneMb, totalMb, speedStr))
            }

            try {
                onProgress("Downloading APK (4x parallel)...")
                coroutineScope {
                    (0 until threads).map { idx ->
                        val rangeStart = idx * chunkSize
                        val rangeEnd = if (idx == threads - 1) totalSize - 1L else (rangeStart + chunkSize - 1L)
                        val partFile = partFiles[idx]
                        async(Dispatchers.IO) {
                            downloadRangeWithRetry(
                                url = url,
                                start = rangeStart,
                                end = rangeEnd,
                                partFile = partFile,
                                downloadedBytes = downloadedBytes,
                                onTick = { reportProgress(false) }
                            )
                        }
                    }.awaitAll()
                }
                reportProgress(true)

                // Assemble parts into destination file
                FileOutputStream(destFile).use { fos ->
                    val buf = ByteArray(64 * 1024)
                    for (part in partFiles) {
                        part.inputStream().use { fis ->
                            var read = fis.read(buf)
                            while (read != -1) {
                                fos.write(buf, 0, read)
                                read = fis.read(buf)
                            }
                        }
                    }
                }
                return
            } finally {
                partFiles.forEach { if (it.exists()) it.delete() }
            }
        }

        // Single-stream fallback with live progress + auto-retry
        var lastError: Exception? = null
        for (attempt in 1..3) {
            try {
                val startMs = System.currentTimeMillis()
                var lastReport = 0L
                fastDownloadClient.newCall(Request.Builder().url(url).build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw IllegalStateException("Download HTTP ${resp.code}")
                    val total = resp.body?.contentLength() ?: totalSize
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty download stream")
                    FileOutputStream(destFile).use { fos ->
                        val buf = ByteArray(64 * 1024)
                        var done = 0L
                        var read = stream.read(buf)
                        while (read != -1) {
                            fos.write(buf, 0, read)
                            done += read
                            val now = System.currentTimeMillis()
                            if (now - lastReport >= 500L) {
                                lastReport = now
                                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                                val kbps = (done / 1024.0) / elapsedSec
                                val doneMb = done / (1024.0 * 1024.0)
                                if (total > 0L) {
                                    val pct = ((done * 100L) / total).toInt().coerceIn(0, 100)
                                    val totalMb = total / (1024.0 * 1024.0)
                                    onProgress(String.format(Locale.US, "Downloading APK: %d%% (%.1f/%.1f MB • %.0f KB/s)", pct, doneMb, totalMb, kbps))
                                } else {
                                    onProgress(String.format(Locale.US, "Downloading APK: %.1f MB (%.0f KB/s)", doneMb, kbps))
                                }
                            }
                            read = stream.read(buf)
                        }
                    }
                }
                return
            } catch (e: Exception) {
                lastError = e
                if (attempt < 3) {
                    onProgress("Download stalled — retrying ($attempt/3)...")
                    delay(1000L * attempt)
                }
            }
        }
        throw lastError ?: IllegalStateException("Download failed after 3 attempts.")
    }

    private suspend fun downloadRangeWithRetry(
        url: String,
        start: Long,
        end: Long,
        partFile: File,
        downloadedBytes: AtomicLong,
        onTick: () -> Unit
    ) {
        val expectedLen = (end - start) + 1L
        var currentOffset = 0L
        var lastError: Exception? = null

        for (attempt in 1..4) {
            try {
                val resumeStart = start + currentOffset
                if (resumeStart > end) return
                val req = Request.Builder()
                    .url(url)
                    .header("Range", "bytes=$resumeStart-$end")
                    .build()
                fastDownloadClient.newCall(req).execute().use { resp ->
                    if (resp.code != 206 && resp.code != 200) {
                        throw IllegalStateException("Range chunk HTTP ${resp.code}")
                    }
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty chunk stream")
                    FileOutputStream(partFile, currentOffset > 0L).use { fos ->
                        val buf = ByteArray(32 * 1024)
                        var read = stream.read(buf)
                        while (read != -1) {
                            fos.write(buf, 0, read)
                            currentOffset += read
                            downloadedBytes.addAndGet(read.toLong())
                            onTick()
                            read = stream.read(buf)
                        }
                    }
                }
                if (currentOffset >= expectedLen) return
            } catch (e: Exception) {
                lastError = e
                if (attempt < 4) delay(800L * attempt)
            }
        }
        throw lastError ?: IllegalStateException("Chunk download stalled.")
    }

    private fun fetchAndFormatBuildError(fullName: String, runId: Long, conclusion: String): BuildFailedException {
        val repoShort = fullName.substringAfter('/')
        var failedStep = "Build"
        var extracted = "Could not fetch job logs automatically (conclusion: $conclusion)."

        runCatching {
            val jobsJson = JSONObject(
                executeJson(requestBuilder("https://api.github.com/repos/$fullName/actions/runs/$runId/jobs").build())
            )
            val jobs = jobsJson.optJSONArray("jobs") ?: JSONArray()
            var targetJob: JSONObject? = null
            for (i in 0 until jobs.length()) {
                val j = jobs.getJSONObject(i)
                if (j.optString("conclusion") == "failure" || j.optString("conclusion") == conclusion) {
                    targetJob = j
                    break
                }
            }
            if (targetJob == null && jobs.length() > 0) targetJob = jobs.getJSONObject(0)

            if (targetJob != null) {
                val steps = targetJob.optJSONArray("steps")
                if (steps != null) {
                    for (i in 0 until steps.length()) {
                        val st = steps.getJSONObject(i)
                        if (st.optString("conclusion") == "failure") {
                            failedStep = st.optString("name", failedStep)
                            break
                        }
                    }
                }
                val jobId = targetJob.getLong("id")
                val (logCode, rawLog) = executeRaw(
                    requestBuilder("https://api.github.com/repos/$fullName/actions/jobs/$jobId/logs").build()
                )
                if (logCode in 200..299 && rawLog.isNotBlank()) {
                    extracted = extractRelevantError(rawLog)
                }
            }
        }

        val summary = "Build failed at step: $failedStep"
        val geminiPrompt = "GitHub Actions build failed in $repoShort (Step: $failedStep). Fix this error:\n\n$extracted"
        return BuildFailedException(summary, extracted, geminiPrompt)
    }

    private fun extractRelevantError(rawLog: String): String {
        val tsRegex = Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}\\.\\d+Z\\s?")
        val ansiRegex = Regex("\\u001B\\[[;\\d]*m")

        val allLines = rawLog.lines()
            .map { it.replace(tsRegex, "").replace(ansiRegex, "").trimEnd() }
            .filter { it.isNotBlank() }

        val cleanupIdx = allLines.indexOfFirst {
            it.startsWith("Post job cleanup.") || it.startsWith("##[group]Stopping Gradle daemons")
        }
        val lines = if (cleanupIdx > 0) allLines.subList(0, cleanupIdx) else allLines

        val picked = mutableListOf<String>()
        val seenIndices = mutableSetOf<Int>()

        fun addRange(start: Int, end: Int) {
            val s = start.coerceAtLeast(0)
            val e = end.coerceAtMost(lines.lastIndex)
            for (idx in s..e) {
                if (seenIndices.add(idx)) picked.add(lines[idx])
            }
        }

        for (i in lines.indices) {
            val l = lines[i]
            when {
                l.startsWith("e: file://") || l.startsWith("e: ") -> addRange(i, i + 2)
                l.contains("AAPT: error:") || l.contains("ERROR:") || l.contains("Unresolved reference") -> addRange(i - 1, i + 2)
                l.startsWith("FAILURE: Build failed with an exception.") -> addRange(i, i + 18)
                l.startsWith("* What went wrong:") -> addRange(i, i + 12)
                l.contains("Execution failed for task") -> addRange(i - 1, i + 8)
                l.startsWith("##[error]") -> addRange(i - 2, i)
            }
        }

        val resultLines = if (picked.isNotEmpty()) {
            picked.take(55)
        } else {
            lines.takeLast(40)
        }

        return resultLines.joinToString("\n").take(4000)
    }

    private fun shouldIgnore(path: String): Boolean {
        val parts = path.split('/')
        return parts.any {
            it == ".git" || it == ".gradle" || it == "build" || it == ".idea" ||
                it == "__MACOSX" || it == ".DS_Store" || it == "local.properties"
        }
    }

    private fun findCommonRootPrefix(paths: List<String>): String? {
        if (paths.isEmpty()) return null
        val firstSlash = paths.first().indexOf('/')
        if (firstSlash <= 0) return null
        val candidate = paths.first().substring(0, firstSlash + 1)
        return if (paths.all { it.startsWith(candidate) }) candidate else null
    }

    private fun extractVersionName(file: File): String? {
        return try {
            val text = file.readText()
            val regex = Regex("versionName\\s*=?\\s*[\"']([^\"']+)[\"']")
            val value = regex.find(text)?.groupValues?.getOrNull(1)?.trim()
            if (value.isNullOrBlank() || value.contains('$') || value.endsWith('.')) null else value
        } catch (_: Exception) {
            null
        }
    }

    private fun computeGitBlobSha1(file: File): String {
        val md = MessageDigest.getInstance("SHA-1")
        val header = "blob ${file.length()}\u0000".toByteArray(Charsets.UTF_8)
        md.update(header)
        file.inputStream().use { fis ->
            val buf = ByteArray(32 * 1024)
            var read = fis.read(buf)
            while (read != -1) {
                md.update(buf, 0, read)
                read = fis.read(buf)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }
}
