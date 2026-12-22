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

data class RemoteApkSource(
    val marker: String,
    val updatedAt: String,
    val label: String,
    val releaseAssetUrl: String? = null,
    val actionRunId: Long? = null,
    val inProgressRunId: Long? = null
)

data class BranchCommitInfo(
    val branch: String,
    val sha: String,
    val message: String,
    val dateIso: String,
    val timestampMs: Long
)

data class MergeResult(
    val status: String, // "merged", "already_up_to_date", "conflict", "error"
    val message: String,
    val conflictPrompt: String? = null
)

data class HistoryBuildItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val releaseAssetUrl: String? = null,
    val actionRunId: Long? = null
)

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

    // Tight read & call timeouts so stalled CDN/Azure chunks auto-retry quickly
    private val fastDownloadClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(15, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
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
        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val workDir = File(context.cacheDir, "zip_extract_${safeRepoKey}_${System.currentTimeMillis()}").apply { mkdirs() }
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
            }.filter { (path, _) -> path.isNotBlank() && !shouldIgnore(path) }.toMutableList()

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

            // Fetch remote tree for smart diffing + .github/ & keystore & README protection
            val remoteBlobs = mutableMapOf<String, Triple<String, String, Long>>() // path -> (sha, mode, size)
            val treeJson = JSONObject(
                executeJson(requestBuilder("https://api.github.com/repos/$fullName/git/trees/$baseTreeSha?recursive=1").build())
            )
            val remoteTreeArr = treeJson.optJSONArray("tree")
            if (remoteTreeArr != null) {
                for (i in 0 until remoteTreeArr.length()) {
                    val item = remoteTreeArr.getJSONObject(i)
                    if (item.optString("type") == "blob") {
                        remoteBlobs[item.getString("path")] = Triple(
                            item.getString("sha"),
                            item.optString("mode", "100644"),
                            item.optLong("size", 0L)
                        )
                    }
                }
            }

            // Auto "What's What" README generator if ZIP has no README and remote has none or only a <=120B stub
            val zipHasReadme = normalizedFiles.any { (path, _) -> path.equals("README.md", ignoreCase = true) }
            val remoteReadmeEntry = remoteBlobs.entries.firstOrNull { it.key.equals("README.md", ignoreCase = true) }
            if (!zipHasReadme) {
                val remoteSize = remoteReadmeEntry?.value?.third ?: 0L
                if (remoteReadmeEntry == null || remoteSize <= 120L) {
                    val generatedReadme = generateAutoReadme(fullName.substringAfter('/'), normalizedFiles)
                    val readmeFile = File(workDir, "AUTO_README.md")
                    readmeFile.writeText(generatedReadme, Charsets.UTF_8)
                    normalizedFiles.add("README.md" to readmeFile)
                }
            }

            // Auto-inject cached Release build.yml for raw Android ZIPs if neither ZIP nor repo has any workflow
            val hasZipWorkflow = normalizedFiles.any { (path, _) ->
                path.startsWith(".github/workflows/") && (path.endsWith(".yml") || path.endsWith(".yaml"))
            }
            val hasRemoteWorkflow = remoteBlobs.keys.any { path ->
                path.startsWith(".github/workflows/") && (path.endsWith(".yml") || path.endsWith(".yaml"))
            }
            val isAndroidProject = normalizedFiles.any { (path, _) ->
                path == "settings.gradle.kts" || path == "settings.gradle" ||
                    path == "app/build.gradle.kts" || path == "app/build.gradle"
            }
            if (!hasZipWorkflow && !hasRemoteWorkflow && isAndroidProject) {
                onProgress("No workflow found — auto-injecting build.yml...")
                val wfFile = File(workDir, "AUTO_BUILD.yml")
                wfFile.writeText(generateDefaultBuildWorkflow(fullName.substringAfter('/')), Charsets.UTF_8)
                normalizedFiles.add(".github/workflows/build.yml" to wfFile)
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

            // Protect existing .github/workflows/, .jks/.keystore, and custom README.md if incoming ZIP omits them
            val existingLocalPaths = normalizedFiles.map { it.first }.toSet()
            val zipHasWorkflows = normalizedFiles.any { (path, _) -> path.startsWith(".github/workflows/") }
            val zipHasKeystore = normalizedFiles.any { (path, _) ->
                path.endsWith(".jks", ignoreCase = true) || path.endsWith(".keystore", ignoreCase = true)
            }
            val localHasReadmeNow = normalizedFiles.any { (path, _) -> path.equals("README.md", ignoreCase = true) }

            for ((remotePath, meta) in remoteBlobs) {
                if (remotePath in existingLocalPaths) continue
                val keepWorkflow = !zipHasWorkflows && remotePath.startsWith(".github/")
                val keepKeystore = !zipHasKeystore && (remotePath.endsWith(".jks", ignoreCase = true) || remotePath.endsWith(".keystore", ignoreCase = true))
                val keepReadme = !localHasReadmeNow && remotePath.equals("README.md", ignoreCase = true)
                if (keepWorkflow || keepKeystore || keepReadme) {
                    unchanged.add(Triple(remotePath, meta.first, meta.second))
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

    private fun generateAutoReadme(repoShort: String, files: List<Pair<String, File>>): String {
        var appName = repoShort
        var appId: String? = null
        var versionName: String? = null
        var minSdk: String? = null
        var targetSdk: String? = null
        val permissions = linkedSetOf<String>()
        val techStack = linkedSetOf<String>()
        val fileMapRows = mutableListOf<Pair<String, String>>()

        // 1. Parse strings.xml for app_name
        files.firstOrNull { it.first.endsWith("res/values/strings.xml") }?.let { (_, f) ->
            runCatching {
                val txt = f.readText()
                Regex("""<string\s+name="app_name"\s*>([^<]+)</string>""").find(txt)?.groupValues?.getOrNull(1)?.let {
                    if (it.isNotBlank()) appName = it.trim()
                }
            }
        }

        // 2. Parse app/build.gradle(.kts)
        files.firstOrNull { it.first.endsWith("app/build.gradle.kts") || it.first.endsWith("app/build.gradle") }?.let { (_, f) ->
            runCatching {
                val txt = f.readText()
                appId = Regex("""applicationId\s*=?\s*["']([^"']+)["']""").find(txt)?.groupValues?.getOrNull(1)
                val v = Regex("""versionName\s*=?\s*["']([^"']+)["']""").find(txt)?.groupValues?.getOrNull(1)
                if (!v.isNullOrBlank() && !v.contains('$')) versionName = v
                minSdk = Regex("""minSdk\s*=?\s*(\d+)""").find(txt)?.groupValues?.getOrNull(1)
                targetSdk = Regex("""targetSdk\s*=?\s*(\d+)""").find(txt)?.groupValues?.getOrNull(1)

                if (txt.contains("compose", ignoreCase = true)) techStack.add("Jetpack Compose")
                if (txt.contains("material3", ignoreCase = true)) techStack.add("Material 3")
                if (txt.contains("okhttp", ignoreCase = true)) techStack.add("OkHttp")
                if (txt.contains("retrofit", ignoreCase = true)) techStack.add("Retrofit")
                if (txt.contains("coroutines", ignoreCase = true)) techStack.add("Kotlin Coroutines")
                if (txt.contains("room", ignoreCase = true)) techStack.add("Room Database")
                if (txt.contains("security-crypto", ignoreCase = true)) techStack.add("EncryptedSharedPreferences")
                if (txt.contains("coil", ignoreCase = true)) techStack.add("Coil Image Loader")
                if (txt.contains("hilt", ignoreCase = true)) techStack.add("Hilt DI")
                if (txt.contains("gson", ignoreCase = true) || txt.contains("serialization", ignoreCase = true)) techStack.add("JSON Serialization")
            }
        }

        // 3. Parse AndroidManifest.xml for permissions
        files.firstOrNull { it.first.endsWith("AndroidManifest.xml") }?.let { (_, f) ->
            runCatching {
                val txt = f.readText()
                Regex("""<uses-permission\s+[^>]*android:name="([^"]+)"""").findAll(txt).forEach { m ->
                    permissions.add(m.groupValues[1].substringAfterLast('.'))
                }
            }
        }

        // 4. Inspect Kotlin/Java source files and GitHub workflows for What's What table
        val sortedFiles = files.sortedBy { it.first }
        for ((path, f) in sortedFiles) {
            when {
                path.endsWith(".kt") || path.endsWith(".java") -> {
                    val summary = runCatching {
                        val txt = f.readText()
                        val types = Regex("""(?:class|object|interface|enum class|data class|sealed class)\s+([A-Za-z0-9_]+)""")
                            .findAll(txt)
                            .map { it.groupValues[1] }
                            .distinct()
                            .take(5)
                            .toList()
                        val composables = Regex("""@Composable\s+(?:private\s+|internal\s+)?fun\s+([A-Za-z0-9_]+)""")
                            .findAll(txt)
                            .map { it.groupValues[1] }
                            .distinct()
                            .take(4)
                            .toList()

                        val parts = mutableListOf<String>()
                        if (types.isNotEmpty()) parts.add("Defines ${types.joinToString(", ") { "`$it`" }}")
                        if (composables.isNotEmpty()) parts.add("UI: ${composables.joinToString(", ") { "`$it()`" }}")
                        if (parts.isEmpty()) "Source module" else parts.joinToString(" • ")
                    }.getOrDefault("Source module")
                    fileMapRows.add(path to summary)
                }
                path.startsWith(".github/workflows/") && (path.endsWith(".yml") || path.endsWith(".yaml")) -> {
                    val wfName = runCatching {
                        Regex("""^name:\s*(.+)$""", RegexOption.MULTILINE).find(f.readText())?.groupValues?.getOrNull(1)?.trim()
                    }.getOrNull()
                    fileMapRows.add(path to "GitHub Actions workflow${if (!wfName.isNullOrBlank()) ": **$wfName**" else ""}")
                }
            }
        }

        val sb = StringBuilder()
        sb.append("# $appName\n\n")
        sb.append("*Auto-documented by Zip2Apk.*\n\n")

        sb.append("## App Overview\n\n")
        if (!appId.isNullOrBlank()) sb.append("- **Package ID:** `$appId`\n")
        if (!versionName.isNullOrBlank()) sb.append("- **Version:** `$versionName`\n")
        if (!minSdk.isNullOrBlank() || !targetSdk.isNullOrBlank()) {
            sb.append("- **SDK:** Min `${minSdk ?: "?"}` / Target `${targetSdk ?: "?"}`\n")
        }
        if (techStack.isNotEmpty()) {
            sb.append("- **Tech Stack:** ${techStack.joinToString(", ")}\n")
        }
        sb.append("\n")

        if (permissions.isNotEmpty()) {
            sb.append("## Permissions\n\n")
            permissions.forEach { sb.append("- `$it`\n") }
            sb.append("\n")
        }

        if (fileMapRows.isNotEmpty()) {
            sb.append("## What's What (File Map)\n\n")
            sb.append("| File | Role |\n")
            sb.append("| :--- | :--- |\n")
            for ((p, desc) in fileMapRows.take(40)) {
                sb.append("| `$p` | $desc |\n")
            }
            sb.append("\n")
        }

        return sb.toString()
    }

    private fun generateDefaultBuildWorkflow(repoShort: String): String {
        val safeName = repoShort.replace(Regex("[^a-zA-Z0-9._-]"), "-")
        return """name: Build Release APK

on:
  push:
    branches: [ main, master ]
  workflow_dispatch:

permissions:
  contents: write

concurrency:
  group: build-${'$'}{{ github.ref }}
  cancel-in-progress: true

jobs:
  build:
    runs-on: ubuntu-latest
    steps:
      - name: Checkout
        uses: actions/checkout@v4

      - name: Setup JDK 17
        uses: actions/setup-java@v4
        with:
          java-version: '17'
          distribution: 'temurin'

      - name: Setup Gradle (Cached)
        uses: gradle/actions/setup-gradle@v4
        with:
          gradle-version: '8.9'

      - name: Prepare Release Keystore
        env:
          KEYSTORE_BASE64: ${'$'}{{ secrets.KEYSTORE_BASE64 }}
        run: |
          if [ -n "${'$'}KEYSTORE_BASE64" ]; then
            echo "${'$'}KEYSTORE_BASE64" | base64 -d > app/release.jks
          elif [ ! -f "app/release.jks" ]; then
            keytool -genkeypair -v -keystore app/release.jks -keyalg RSA -keysize 2048 -validity 10000 -alias zip2apk -storepass zip2apk123 -keypass zip2apk123 -dname "CN=$safeName, OU=Dev, O=Personal, C=IN"
          fi

      - name: Build Release APK
        env:
          KEYSTORE_PASSWORD: ${'$'}{{ secrets.KEYSTORE_PASSWORD }}
          KEY_ALIAS: ${'$'}{{ secrets.KEY_ALIAS }}
          KEY_PASSWORD: ${'$'}{{ secrets.KEY_PASSWORD }}
          GITHUB_RUN_NUMBER: ${'$'}{{ github.run_number }}
        run: |
          if [ -f "./gradlew" ]; then
            chmod +x ./gradlew
            ./gradlew assembleRelease -x lint -x test
          else
            gradle assembleRelease -x lint -x test
          fi

      - name: Sign Unsigned APK If Needed
        env:
          KEYSTORE_PASSWORD: ${'$'}{{ secrets.KEYSTORE_PASSWORD }}
          KEY_ALIAS: ${'$'}{{ secrets.KEY_ALIAS }}
          KEY_PASSWORD: ${'$'}{{ secrets.KEY_PASSWORD }}
        run: |
          UNSIGNED=${'$'}(ls app/build/outputs/apk/release/*-unsigned.apk 2>/dev/null | head -n 1 || true)
          if [ -n "${'$'}UNSIGNED" ]; then
            BT_DIR=${'$'}(ls -d "${'$'}ANDROID_HOME"/build-tools/* | sort -V | tail -n 1)
            KS_PASS="${'$'}{KEYSTORE_PASSWORD:-zip2apk123}"
            K_ALIAS="${'$'}{KEY_ALIAS:-zip2apk}"
            K_PASS="${'$'}{KEY_PASSWORD:-zip2apk123}"
            "${'$'}BT_DIR/zipalign" -f -p 4 "${'$'}UNSIGNED" app/build/outputs/apk/release/aligned.apk
            "${'$'}BT_DIR/apksigner" sign --ks app/release.jks --ks-key-alias "${'$'}K_ALIAS" --ks-pass "pass:${'$'}KS_PASS" --key-pass "pass:${'$'}K_PASS" --out app/build/outputs/apk/release/app-release.apk app/build/outputs/apk/release/aligned.apk
            rm -f "${'$'}UNSIGNED" app/build/outputs/apk/release/aligned.apk
          fi

      - name: Upload APK Artifact
        uses: actions/upload-artifact@v4
        with:
          name: app-release
          path: app/build/outputs/apk/release/*.apk
          compression-level: 1
          retention-days: 7

      - name: Publish Rolling Latest Release
        env:
          GH_TOKEN: ${'$'}{{ secrets.GITHUB_TOKEN }}
          BUILD_NUM: ${'$'}{{ github.run_number }}
        run: |
          APK_PATH=${'$'}(ls app/build/outputs/apk/release/*.apk | head -n 1)
          cp "${'$'}APK_PATH" $safeName-latest.apk
          git tag -f latest "${'$'}{{ github.sha }}"
          git push origin refs/tags/latest --force
          if gh release view latest >/dev/null 2>&1; then
            gh release edit latest --title "$safeName build #${'$'}{BUILD_NUM}" --notes "Automated Release APK build #${'$'}{BUILD_NUM}."
            gh release upload latest $safeName-latest.apk --clobber
          else
            gh release create latest $safeName-latest.apk --title "$safeName build #${'$'}{BUILD_NUM}" --notes "Automated Release APK build #${'$'}{BUILD_NUM}."
          fi
"""
    }

    suspend fun cancelActiveRunsOnBranch(fullName: String, branch: String) = withContext(Dispatchers.IO) {
        cancelOlderRuns(fullName, branch, keepCommitSha = "")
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

        // Wait up to 15 minutes total (resilient to brief DNS / Wi-Fi hiccups)
        var consecutiveNetErrors = 0
        while (System.currentTimeMillis() - startTime < 15 * 60 * 1000L) {
            delay(5000)
            val runsJson = try {
                val j = JSONObject(
                    executeJson(
                        requestBuilder("https://api.github.com/repos/$fullName/actions/runs?branch=$branch&per_page=6").build()
                    )
                )
                consecutiveNetErrors = 0
                j
            } catch (e: Exception) {
                consecutiveNetErrors++
                if (consecutiveNetErrors >= 10) throw e
                onProgress("Network hiccup — retrying (${consecutiveNetErrors}/10)...")
                continue
            }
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

        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
        if (apkFile.exists()) apkFile.delete()

        // FAST PATH: Prefer direct Release APK from GitHub's global Fastly CDN
        val releaseAssetApiUrl = findMatchingReleaseApkAssetUrl(fullName, commitSha)
        if (releaseAssetApiUrl != null) {
            try {
                onProgress("Fetching Release APK (Fast CDN)...")
                val signedCdnUrl = resolveSignedDownloadUrl(releaseAssetApiUrl, acceptOctetStream = true)
                downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                if (apkFile.exists() && apkFile.length() > 1024L) {
                    return@withContext apkFile
                }
            } catch (_: Exception) {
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
        val artifactZip = File(cacheDir, "${safeRepoKey}_artifact.zip")
        if (artifactZip.exists()) artifactZip.delete()

        try {
            val signedArtifactUrl = resolveSignedDownloadUrl(artifactDownloadUrl, acceptOctetStream = false)
            downloadFileFast(signedArtifactUrl, artifactZip, cacheDir, safeRepoKey, onProgress)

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

    private fun parseIsoToMillis(iso: String): Long {
        if (iso.isBlank()) return 0L
        return runCatching {
            val fmt = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone = java.util.TimeZone.getTimeZone("UTC")
            fmt.parse(iso)?.time ?: 0L
        }.getOrDefault(0L)
    }

    suspend fun getBranchCommitInfo(fullName: String, branch: String): BranchCommitInfo? = withContext(Dispatchers.IO) {
        runCatching {
            val (code, raw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/commits/$branch").build()
            )
            if (code !in 200..299) return@runCatching null
            val obj = JSONObject(raw)
            val sha = obj.getString("sha")
            val commit = obj.getJSONObject("commit")
            val msg = commit.optString("message", "").lineSequence().firstOrNull()?.trim().orEmpty()
            val dateIso = commit.optJSONObject("committer")?.optString("date").orEmpty()
                .ifBlank { commit.optJSONObject("author")?.optString("date").orEmpty() }
            BranchCommitInfo(
                branch = branch,
                sha = sha,
                message = msg.ifBlank { "Commit ${sha.take(7)}" },
                dateIso = dateIso,
                timestampMs = parseIsoToMillis(dateIso)
            )
        }.getOrNull()
    }

    suspend fun findNewerBranchPush(
        fullName: String,
        currentBranch: String,
        currentTimestampMs: Long,
        branches: List<String>
    ): BranchCommitInfo? = withContext(Dispatchers.IO) {
        val candidates = branches.filter { it != currentBranch }.take(6)
        if (candidates.isEmpty()) return@withContext null
        val cutoff24h = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        var freshest: BranchCommitInfo? = null
        for (b in candidates) {
            val info = getBranchCommitInfo(fullName, b) ?: continue
            if (info.timestampMs > currentTimestampMs && info.timestampMs >= cutoff24h) {
                if (freshest == null || info.timestampMs > freshest.timestampMs) {
                    freshest = info
                }
            }
        }
        freshest
    }

    suspend fun mergeBranchToDefault(
        fullName: String,
        headBranch: String,
        baseBranch: String,
        deleteHeadAfterMerge: Boolean = true
    ): MergeResult = withContext(Dispatchers.IO) {
        val repoShort = fullName.substringAfter('/')
        val payload = JSONObject()
            .put("base", baseBranch)
            .put("head", headBranch)
            .put("commit_message", "Merge $headBranch into $baseBranch via Zip2Apk")
            .toString()

        val (code, body) = executeRaw(
            requestBuilder("https://api.github.com/repos/$fullName/merges")
                .post(payload.toRequestBody(jsonMedia))
                .build()
        )

        when (code) {
            201 -> {
                var deletedNote = ""
                if (deleteHeadAfterMerge && headBranch != baseBranch) {
                    val (delCode, _) = executeRaw(
                        requestBuilder("https://api.github.com/repos/$fullName/git/refs/heads/$headBranch")
                            .delete()
                            .build()
                    )
                    if (delCode in 200..299) deletedNote = " & cleaned up $headBranch"
                }
                MergeResult("merged", "Merged $headBranch into $baseBranch$deletedNote.")
            }
            204 -> MergeResult("already_up_to_date", "$baseBranch already has all changes from $headBranch.")
            409 -> MergeResult(
                status = "conflict",
                message = "Merge conflict between $headBranch and $baseBranch.",
                conflictPrompt = "Resolve merge conflicts between branch `$headBranch` and `$baseBranch` in $repoShort, then commit and push cleanly."
            )
            else -> MergeResult("error", "Merge failed (HTTP $code): ${body.take(180)}")
        }
    }

    suspend fun listRecentBuilds(fullName: String): List<HistoryBuildItem> = withContext(Dispatchers.IO) {
        val results = mutableListOf<HistoryBuildItem>()

        // 1. Recent GitHub Releases with .apk assets
        runCatching {
            val (code, raw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/releases?per_page=8").build()
            )
            if (code in 200..299) {
                val arr = JSONArray(raw)
                for (i in 0 until arr.length()) {
                    val rel = arr.getJSONObject(i)
                    if (rel.optBoolean("draft", false)) continue
                    val relName = rel.optString("name").ifBlank { rel.optString("tag_name", "Release") }
                    val pub = rel.optString("published_at", "").take(16).replace("T", " ")
                    val assets = rel.optJSONArray("assets") ?: continue
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            results.add(
                                HistoryBuildItem(
                                    id = "rel_${asset.getLong("id")}",
                                    title = relName,
                                    subtitle = "Release APK • $name • $pub",
                                    releaseAssetUrl = asset.getString("url")
                                )
                            )
                            break
                        }
                    }
                    if (results.size >= 5) break
                }
            }
        }

        // 2. Supplement with recent successful Actions runs if < 5
        if (results.size < 5) {
            runCatching {
                val (code, raw) = executeRaw(
                    requestBuilder("https://api.github.com/repos/$fullName/actions/runs?status=success&per_page=8").build()
                )
                if (code in 200..299) {
                    val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: JSONArray()
                    for (i in 0 until runs.length()) {
                        val r = runs.getJSONObject(i)
                        val id = r.getLong("id")
                        val runNum = r.optInt("run_number", 0)
                        val branch = r.optString("head_branch", "main")
                        val created = r.optString("created_at", "").take(16).replace("T", " ")
                        results.add(
                            HistoryBuildItem(
                                id = "run_$id",
                                title = "Build #$runNum ($branch)",
                                subtitle = "Actions Artifact • $created",
                                actionRunId = id
                            )
                        )
                        if (results.size >= 5) break
                    }
                }
            }
        }

        results.take(5)
    }

    suspend fun downloadHistoryBuild(
        fullName: String,
        releaseAssetUrl: String?,
        actionRunId: Long?,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
        if (apkFile.exists()) apkFile.delete()

        when {
            !releaseAssetUrl.isNullOrBlank() -> {
                onProgress("Downloading historical Release APK...")
                val signedCdnUrl = resolveSignedDownloadUrl(releaseAssetUrl, acceptOctetStream = true)
                downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                if (!apkFile.exists() || apkFile.length() < 1024L) {
                    throw IllegalStateException("Downloaded APK is empty.")
                }
                apkFile
            }
            actionRunId != null && actionRunId > 0L -> {
                downloadArtifactFromRunId(fullName, actionRunId, cacheDir, onProgress)
            }
            else -> throw IllegalStateException("Invalid build selection.")
        }
    }

    suspend fun triggerOrRepairAndBuild(
        fullName: String,
        branch: String,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): Pair<File, String> = withContext(Dispatchers.IO) {
        onProgress("Starting GitHub Actions build on $branch...")

        // 1. Try workflow_dispatch on existing workflow file
        val dispatchStartMs = System.currentTimeMillis() - 5000L
        var dispatched = false
        val workflowCandidates = mutableListOf<String>()
        runCatching {
            val (wfCode, wfRaw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/actions/workflows").build()
            )
            if (wfCode in 200..299) {
                val arr = JSONObject(wfRaw).optJSONArray("workflows") ?: JSONArray()
                for (i in 0 until arr.length()) {
                    val wf = arr.getJSONObject(i)
                    val path = wf.optString("path", "")
                    if (path.endsWith(".yml") || path.endsWith(".yaml")) {
                        val fileName = path.substringAfterLast('/')
                        if (!fileName.contains("keystore", ignoreCase = true)) {
                            workflowCandidates.add(fileName)
                        }
                    }
                }
            }
        }
        if ("build.yml" !in workflowCandidates) workflowCandidates.add("build.yml")

        val dispatchPayload = JSONObject().put("ref", branch).toString()
        for (wfFile in workflowCandidates) {
            val (dCode, _) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/actions/workflows/$wfFile/dispatches")
                    .post(dispatchPayload.toRequestBody(jsonMedia))
                    .build()
            )
            if (dCode == 204 || dCode in 200..299) {
                dispatched = true
                break
            }
        }

        if (dispatched) {
            onProgress("Build triggered on $branch — waiting for runner...")
            val headSha = getBranchCommitInfo(fullName, branch)?.sha.orEmpty()
            val startWait = System.currentTimeMillis()
            var foundRunId: Long? = null
            while (System.currentTimeMillis() - startWait < 90_000L) {
                delay(4000)
                runCatching {
                    val (code, raw) = executeRaw(
                        requestBuilder("https://api.github.com/repos/$fullName/actions/runs?branch=$branch&per_page=5").build()
                    )
                    if (code in 200..299) {
                        val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: JSONArray()
                        for (i in 0 until runs.length()) {
                            val r = runs.getJSONObject(i)
                            val createdMs = parseIsoToMillis(r.optString("created_at", ""))
                            if (createdMs >= dispatchStartMs || (headSha.isNotBlank() && r.optString("head_sha") == headSha)) {
                                foundRunId = r.getLong("id")
                                break
                            }
                        }
                    }
                }
                if (foundRunId != null) break
            }
            if (foundRunId != null) {
                val apk = waitForRunIdAndDownloadApk(fullName, foundRunId!!, cacheDir, onProgress)
                val marker = inspectLatestApkSource(fullName)?.marker ?: "run:$foundRunId"
                return@withContext apk to marker
            }
        }

        // 2. Auto-Repair Workflow: inject/update .github/workflows/build.yml on this branch so push triggers a build!
        onProgress("Workflow missing/disabled on $branch — auto-repairing build.yml...")
        val wfPath = ".github/workflows/build.yml"
        var existingSha: String? = null
        runCatching {
            val (cCode, cRaw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/contents/$wfPath?ref=$branch").build()
            )
            if (cCode in 200..299) {
                existingSha = JSONObject(cRaw).optString("sha", "").ifBlank { null }
            }
        }

        val wfContent = generateDefaultBuildWorkflow(fullName.substringAfter('/'))
            .replace("branches: [ main, master ]", "branches: [ main, master, \"**\" ]")
        val contentB64 = Base64.encodeToString(wfContent.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val putObj = JSONObject()
            .put("message", "Auto-repair build.yml for $branch via Zip2Apk")
            .put("content", contentB64)
            .put("branch", branch)
        if (!existingSha.isNullOrBlank()) {
            putObj.put("sha", existingSha)
        }

        val putResp = JSONObject(
            executeJson(
                requestBuilder("https://api.github.com/repos/$fullName/contents/$wfPath")
                    .put(putObj.toString().toRequestBody(jsonMedia))
                    .build()
            )
        )
        val newCommitSha = putResp.getJSONObject("commit").getString("sha")
        val apk = waitForBuildAndDownloadApk(fullName, branch, newCommitSha, cacheDir, onProgress)
        val marker = inspectLatestApkSource(fullName)?.marker ?: "commit:$newCommitSha"
        apk to marker
    }

    suspend fun inspectLatestApkSource(fullName: String): RemoteApkSource? = withContext(Dispatchers.IO) {
        var inProgressRunId: Long? = null
        var inProgressLabel = "Active build"
        var latestSuccessRunId: Long? = null
        var latestSuccessUpdatedAt = ""

        // 1. Check latest GitHub Actions runs (catches active builds & artifact-only builds)
        runCatching {
            val (code, raw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/actions/runs?per_page=5").build()
            )
            if (code in 200..299) {
                val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: JSONArray()
                for (i in 0 until runs.length()) {
                    val r = runs.getJSONObject(i)
                    val status = r.optString("status")
                    val conclusion = r.optString("conclusion")
                    val id = r.getLong("id")
                    val runNum = r.optInt("run_number", 0)
                    val updatedAt = r.optString("updated_at", "")
                    if (inProgressRunId == null && (status == "in_progress" || status == "queued" || status == "waiting")) {
                        inProgressRunId = id
                        inProgressLabel = if (runNum > 0) "Active build #$runNum" else "Active build"
                    }
                    if (latestSuccessRunId == null && status == "completed" && conclusion == "success") {
                        latestSuccessRunId = id
                        latestSuccessUpdatedAt = updatedAt
                    }
                }
            }
        }

        if (inProgressRunId != null) {
            return@withContext RemoteApkSource(
                marker = "run:$inProgressRunId",
                updatedAt = "",
                label = inProgressLabel,
                inProgressRunId = inProgressRunId
            )
        }

        // 2. Check GitHub Releases (catches Antigravity direct APK releases, versioned releases, & rolling latest)
        var bestReleaseAssetUrl: String? = null
        var bestReleaseMarker: String? = null
        var bestReleaseUpdatedAt = ""
        var bestReleaseLabel = "Release APK"

        runCatching {
            val (code, raw) = executeRaw(
                requestBuilder("https://api.github.com/repos/$fullName/releases?per_page=5").build()
            )
            if (code in 200..299) {
                val releases = JSONArray(raw)
                for (i in 0 until releases.length()) {
                    val rel = releases.getJSONObject(i)
                    if (rel.optBoolean("draft", false)) continue
                    val relName = rel.optString("name").ifBlank { rel.optString("tag_name", "Release") }
                    val assets = rel.optJSONArray("assets") ?: continue
                    for (j in 0 until assets.length()) {
                        val asset = assets.getJSONObject(j)
                        val name = asset.optString("name")
                        if (name.endsWith(".apk", ignoreCase = true)) {
                            val assetId = asset.getLong("id")
                            val assetUpdated = asset.optString("updated_at").ifBlank { rel.optString("published_at", "") }
                            if (bestReleaseAssetUrl == null || assetUpdated > bestReleaseUpdatedAt) {
                                bestReleaseAssetUrl = asset.getString("url")
                                bestReleaseUpdatedAt = assetUpdated
                                bestReleaseMarker = "rel:$assetId:$assetUpdated"
                                bestReleaseLabel = "$relName ($name)"
                            }
                        }
                    }
                }
            }
        }

        // 3. Pick the freshest source (prefer Release CDN when available and at least as recent as Actions)
        if (bestReleaseAssetUrl != null && bestReleaseMarker != null) {
            if (latestSuccessRunId == null || bestReleaseUpdatedAt >= latestSuccessUpdatedAt) {
                return@withContext RemoteApkSource(
                    marker = bestReleaseMarker!!,
                    updatedAt = bestReleaseUpdatedAt,
                    label = bestReleaseLabel,
                    releaseAssetUrl = bestReleaseAssetUrl
                )
            }
        }

        if (latestSuccessRunId != null) {
            return@withContext RemoteApkSource(
                marker = "run:$latestSuccessRunId",
                updatedAt = latestSuccessUpdatedAt,
                label = "Latest Actions build",
                actionRunId = latestSuccessRunId
            )
        }

        if (bestReleaseAssetUrl != null && bestReleaseMarker != null) {
            return@withContext RemoteApkSource(
                marker = bestReleaseMarker!!,
                updatedAt = bestReleaseUpdatedAt,
                label = bestReleaseLabel,
                releaseAssetUrl = bestReleaseAssetUrl
            )
        }

        null
    }

    suspend fun fetchLatestApk(
        fullName: String,
        branch: String,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): Pair<File, String> = withContext(Dispatchers.IO) {
        onProgress("Checking latest commit on $branch...")
        val headCommit = if (branch.isNotBlank()) getBranchCommitInfo(fullName, branch) else null

        // Strict Latest-Commit Check on the selected branch
        if (headCommit != null) {
            var matchingActiveRunId: Long? = null
            var matchingSuccessRunId: Long? = null
            runCatching {
                val (code, raw) = executeRaw(
                    requestBuilder("https://api.github.com/repos/$fullName/actions/runs?branch=$branch&per_page=8").build()
                )
                if (code in 200..299) {
                    val runs = JSONObject(raw).optJSONArray("workflow_runs") ?: JSONArray()
                    for (i in 0 until runs.length()) {
                        val r = runs.getJSONObject(i)
                        if (r.optString("head_sha") == headCommit.sha) {
                            val status = r.optString("status")
                            val conclusion = r.optString("conclusion")
                            if (status == "in_progress" || status == "queued" || status == "waiting") {
                                matchingActiveRunId = r.getLong("id")
                                break
                            }
                            if (status == "completed" && conclusion == "success") {
                                matchingSuccessRunId = r.getLong("id")
                                break
                            }
                        }
                    }
                }
            }

            if (matchingActiveRunId != null) {
                val downloaded = waitForRunIdAndDownloadApk(fullName, matchingActiveRunId!!, cacheDir, onProgress)
                val finalMarker = inspectLatestApkSource(fullName)?.marker ?: "run:$matchingActiveRunId"
                return@withContext downloaded to finalMarker
            }

            if (matchingSuccessRunId != null) {
                val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
                if (apkFile.exists()) apkFile.delete()
                val releaseAssetApiUrl = findMatchingReleaseApkAssetUrl(fullName, headCommit.sha)
                if (releaseAssetApiUrl != null) {
                    try {
                        onProgress("Fetching Release APK (Fast CDN)...")
                        val signedCdnUrl = resolveSignedDownloadUrl(releaseAssetApiUrl, acceptOctetStream = true)
                        downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                        if (apkFile.exists() && apkFile.length() > 1024L) {
                            return@withContext apkFile to "commit:${headCommit.sha}"
                        }
                    } catch (_: Exception) {
                        if (apkFile.exists()) apkFile.delete()
                    }
                }
                val downloaded = downloadArtifactFromRunId(fullName, matchingSuccessRunId!!, cacheDir, onProgress)
                return@withContext downloaded to "run:$matchingSuccessRunId"
            }

            // Latest commit on this branch has NO Actions run yet!
            // Check if a direct Release APK was uploaded AFTER this commit; otherwise auto-trigger build!
            val sourceCheck = inspectLatestApkSource(fullName)
            val releaseTimeMs = if (sourceCheck?.releaseAssetUrl != null) parseIsoToMillis(sourceCheck.updatedAt) else 0L
            if (sourceCheck?.releaseAssetUrl != null && releaseTimeMs >= headCommit.timestampMs && headCommit.timestampMs > 0L) {
                val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
                val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
                if (apkFile.exists()) apkFile.delete()
                onProgress("Fetching ${sourceCheck.label} (Fast CDN)...")
                val signedCdnUrl = resolveSignedDownloadUrl(sourceCheck.releaseAssetUrl, acceptOctetStream = true)
                downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                if (apkFile.exists() && apkFile.length() > 1024L) {
                    return@withContext apkFile to sourceCheck.marker
                }
            }

            // Unbuilt commit detected -> auto-trigger workflow_dispatch (or auto-repair build.yml)!
            return@withContext triggerOrRepairAndBuild(fullName, branch, cacheDir, onProgress)
        }

        onProgress("Checking GitHub Releases & Actions...")
        val source = inspectLatestApkSource(fullName)
            ?: throw IllegalStateException("No Release APK or completed Actions build found in $fullName.")

        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
        if (apkFile.exists()) apkFile.delete()

        when {
            source.inProgressRunId != null -> {
                val downloaded = waitForRunIdAndDownloadApk(fullName, source.inProgressRunId, cacheDir, onProgress)
                val finalMarker = inspectLatestApkSource(fullName)?.marker ?: source.marker
                downloaded to finalMarker
            }
            source.releaseAssetUrl != null -> {
                onProgress("Fetching ${source.label} (Fast CDN)...")
                val signedCdnUrl = resolveSignedDownloadUrl(source.releaseAssetUrl, acceptOctetStream = true)
                downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                if (!apkFile.exists() || apkFile.length() < 1024L) {
                    throw IllegalStateException("Downloaded Release APK is empty.")
                }
                apkFile to source.marker
            }
            source.actionRunId != null -> {
                val downloaded = downloadArtifactFromRunId(fullName, source.actionRunId, cacheDir, onProgress)
                downloaded to source.marker
            }
            else -> throw IllegalStateException("No downloadable APK found in $fullName.")
        }
    }

    private suspend fun waitForRunIdAndDownloadApk(
        fullName: String,
        runId: Long,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        var consecutiveNetErrors = 0
        var headSha = ""

        while (System.currentTimeMillis() - startTime < 15 * 60 * 1000L) {
            val runJson = try {
                val j = JSONObject(
                    executeJson(requestBuilder("https://api.github.com/repos/$fullName/actions/runs/$runId").build())
                )
                consecutiveNetErrors = 0
                j
            } catch (e: Exception) {
                consecutiveNetErrors++
                if (consecutiveNetErrors >= 10) throw e
                onProgress("Network hiccup — retrying (${consecutiveNetErrors}/10)...")
                delay(5000)
                continue
            }

            val status = runJson.optString("status")
            val conclusion = runJson.optString("conclusion")
            headSha = runJson.optString("head_sha", headSha)
            val elapsed = (System.currentTimeMillis() - startTime) / 1000

            when (status) {
                "completed" -> {
                    if (conclusion != "success") {
                        onProgress("Build failed ($conclusion). Fetching error log...")
                        throw fetchAndFormatBuildError(fullName, runId, conclusion)
                    }
                    break
                }
                "in_progress" -> onProgress("Attached to live build on GitHub (${elapsed}s)...")
                else -> onProgress("Build $status (${elapsed}s)...")
            }
            delay(5000)
        }

        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
        if (apkFile.exists()) apkFile.delete()

        // Prefer Fast CDN Release if this run published one
        if (headSha.isNotBlank()) {
            val releaseAssetApiUrl = findMatchingReleaseApkAssetUrl(fullName, headSha)
            if (releaseAssetApiUrl != null) {
                try {
                    onProgress("Fetching Release APK (Fast CDN)...")
                    val signedCdnUrl = resolveSignedDownloadUrl(releaseAssetApiUrl, acceptOctetStream = true)
                    downloadFileFast(signedCdnUrl, apkFile, cacheDir, safeRepoKey, onProgress)
                    if (apkFile.exists() && apkFile.length() > 1024L) {
                        return@withContext apkFile
                    }
                } catch (_: Exception) {
                    if (apkFile.exists()) apkFile.delete()
                }
            }
        }

        downloadArtifactFromRunId(fullName, runId, cacheDir, onProgress)
    }

    private suspend fun downloadArtifactFromRunId(
        fullName: String,
        runId: Long,
        cacheDir: File,
        onProgress: (String) -> Unit
    ): File = withContext(Dispatchers.IO) {
        val safeRepoKey = fullName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val apkFile = File(cacheDir, "${safeRepoKey}_update.apk")
        if (apkFile.exists()) apkFile.delete()

        onProgress("Fetching APK artifact...")
        val artifactsJson = JSONObject(
            executeJson(
                requestBuilder("https://api.github.com/repos/$fullName/actions/runs/$runId/artifacts").build()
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
        val artifactZip = File(cacheDir, "${safeRepoKey}_artifact.zip")
        if (artifactZip.exists()) artifactZip.delete()

        try {
            val signedArtifactUrl = resolveSignedDownloadUrl(artifactDownloadUrl, acceptOctetStream = false)
            downloadFileFast(signedArtifactUrl, artifactZip, cacheDir, safeRepoKey, onProgress)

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
        safeRepoKey: String,
        onProgress: (String) -> Unit
    ) {
        var totalSize = -1L
        var supportsRange = false
        runCatching {
            val probeReq = Request.Builder().url(url).header("Range", "bytes=0-0").build()
            fastDownloadClient.newCall(probeReq).execute().use { resp ->
                if (resp.code == 206) {
                    val contentRange = resp.header("Content-Range").orEmpty()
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
            val stamp = System.currentTimeMillis()
            val partFiles = List(threads) { idx -> File(cacheDir, "${safeRepoKey}_part_${stamp}_$idx.tmp") }
            val downloadedBytes = AtomicLong(0L)
            val startMs = System.currentTimeMillis()
            val lastReportMs = AtomicLong(0L)

            fun reportProgress() {
                val now = System.currentTimeMillis()
                val prev = lastReportMs.get()
                if (now - prev < 600L) return
                if (!lastReportMs.compareAndSet(prev, now)) return
                val done = downloadedBytes.get().coerceAtMost(totalSize)
                // Cap at 99% during active download so we never fire a redundant 100% notification right before Ready
                val pct = ((done * 100L) / totalSize).toInt().coerceIn(0, 99)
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
                                onTick = { reportProgress() }
                            )
                        }
                    }.awaitAll()
                }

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
                            if (now - lastReport >= 600L) {
                                lastReport = now
                                val elapsedSec = ((now - startMs).coerceAtLeast(1L)) / 1000.0
                                val kbps = (done / 1024.0) / elapsedSec
                                val doneMb = done / (1024.0 * 1024.0)
                                if (total > 0L) {
                                    val pct = ((done * 100L) / total).toInt().coerceIn(0, 99)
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
                    if (resp.code != 206) {
                        throw IllegalStateException("Range chunk expected HTTP 206, got ${resp.code}")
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
