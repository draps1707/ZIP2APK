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

            // Fetch remote tree for smart diffing + .github/ protection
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

            // Protect existing .github/workflows/ if incoming ZIP doesn't include any workflow files
            val zipHasWorkflows = normalizedFiles.any { (path, _) -> path.startsWith(".github/workflows/") }
            if (!zipHasWorkflows) {
                val existingLocalPaths = normalizedFiles.map { it.first }.toSet()
                for ((remotePath, shaAndMode) in remoteBlobs) {
                    if (remotePath.startsWith(".github/") && remotePath !in existingLocalPaths) {
                        unchanged.add(Triple(remotePath, shaAndMode.first, shaAndMode.second))
                    }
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

        val downloadUrl = chosenArtifact.getString("archive_download_url")
        onProgress("Downloading Release APK...")

        val artifactZip = File(cacheDir, "artifact_download.zip")
        val apkFile = File(cacheDir, "zip2apk_update.apk")
        if (artifactZip.exists()) artifactZip.delete()
        if (apkFile.exists()) apkFile.delete()

        try {
            // Step 1: Request GitHub artifact URL without auto-redirect so Azure Blob Storage doesn't receive GitHub headers
            var signedBlobUrl: String? = null
            noRedirectClient.newCall(requestBuilder(downloadUrl).build()).execute().use { resp ->
                when (resp.code) {
                    in 300..399 -> {
                        signedBlobUrl = resp.header("Location")
                            ?: throw IllegalStateException("GitHub returned redirect ${resp.code} without Location header.")
                    }
                    in 200..299 -> {
                        val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty artifact response.")
                        FileOutputStream(artifactZip).use { fos -> stream.copyTo(fos, 64 * 1024) }
                    }
                    else -> {
                        throw IllegalStateException("Artifact download failed: HTTP ${resp.code} ${resp.body?.string().orEmpty().take(200)}")
                    }
                }
            }

            // Step 2: Download directly from the signed Azure Blob URL with clean headers
            if (signedBlobUrl != null) {
                client.newCall(Request.Builder().url(signedBlobUrl!!).build()).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        throw IllegalStateException("Signed artifact download failed: HTTP ${resp.code}")
                    }
                    val stream = resp.body?.byteStream() ?: throw IllegalStateException("Empty signed artifact response.")
                    FileOutputStream(artifactZip).use { fos -> stream.copyTo(fos, 64 * 1024) }
                }
            }

            if (!artifactZip.exists() || artifactZip.length() < 4L) {
                throw IllegalStateException("Downloaded artifact ZIP is empty.")
            }

            // Step 3: Extract APK using ZipFile (reads Central Directory — 100% compatible with compression-level 0 & ZIP64)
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
