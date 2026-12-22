package com.zip2apk.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.CallMerge
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Replay
import androidx.compose.material.icons.filled.NotificationsActive
import androidx.compose.material.icons.filled.NotificationsNone
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {

    private val incomingZipFlow = MutableStateFlow<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        extractIncomingZip(intent)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Color(0xFF38BDF8),
                    background = Color(0xFF0F172A),
                    surface = Color(0xFF1E293B),
                    onPrimary = Color(0xFF0F172A),
                    onBackground = Color(0xFFF8FAFC),
                    onSurface = Color(0xFFF8FAFC)
                )
            ) {
                Surface(modifier = Modifier.fillMaxSize()) {
                    val incomingZip by incomingZipFlow.collectAsState()
                    Zip2ApkScreen(
                        incomingZipUri = incomingZip,
                        onConsumeIncomingZip = { incomingZipFlow.value = null }
                    )
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIncomingZip(intent)
    }

    private fun extractIncomingZip(intent: Intent?) {
        if (intent == null) return
        val uri: Uri? = when (intent.action) {
            Intent.ACTION_SEND -> IntentCompat.getParcelableExtra(intent, Intent.EXTRA_STREAM, Uri::class.java)
            Intent.ACTION_VIEW -> intent.data
            else -> null
        }
        if (uri != null) {
            incomingZipFlow.value = uri
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Zip2ApkScreen(
    incomingZipUri: Uri?,
    onConsumeIncomingZip: () -> Unit
) {
    val context = LocalContext.current
    val prefs = remember { Prefs(context) }
    val scope = rememberCoroutineScope()

    var pat by remember { mutableStateOf(prefs.pat) }
    var showPatDialog by remember { mutableStateOf(pat.isBlank()) }
    var showNewRepoDialog by remember { mutableStateOf(false) }

    var repos by remember { mutableStateOf<List<RepoItem>>(emptyList()) }
    var selectedRepo by remember { mutableStateOf(prefs.lastRepo) }
    var branches by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedBranch by remember { mutableStateOf(prefs.lastBranch) }
    var loadingMeta by remember { mutableStateOf(false) }
    var metaError by remember { mutableStateOf<String?>(null) }

    // v13: Latest commit line, newer branch alert, merge conflict, and rollback history
    var latestCommit by remember { mutableStateOf<BranchCommitInfo?>(null) }
    var newerBranchAlert by remember { mutableStateOf<BranchCommitInfo?>(null) }
    var merging by remember { mutableStateOf(false) }
    var mergeConflictPrompt by remember { mutableStateOf<String?>(null) }
    var showHistoryDialog by remember { mutableStateOf(false) }
    var historyItems by remember { mutableStateOf<List<HistoryBuildItem>>(emptyList()) }
    var loadingHistory by remember { mutableStateOf(false) }

    // Confirmation dialog state (only shown if ZIP doesn't match any repo in your list)
    var pendingConfirmUri by remember { mutableStateOf<Uri?>(null) }
    var pendingConfirmZipName by remember { mutableStateOf("") }
    var dialogRepo by remember { mutableStateOf("") }

    // Pending build state across "Allow unknown apps" Settings redirect
    var pendingPermBuild by remember { mutableStateOf<Triple<Uri, String, String>?>(null) }

    val buildsMap by BuildService.builds.collectAsState()
    val sortedBuilds = remember(buildsMap) {
        buildsMap.values.sortedByDescending { it.updatedAt }
    }
    val watchedRepo by BuildService.watchedRepo.collectAsState()
    val isWatchingSelected = watchedRepo != null && watchedRepo == selectedRepo

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        withContext(Dispatchers.IO) {
            cleanupOldCache(context)
        }
    }

    fun startBuildServiceNow(uri: Uri, repo: String, branch: String) {
        val serviceIntent = Intent(context, BuildService::class.java).apply {
            data = uri
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            putExtra(BuildService.EXTRA_REPO, repo)
            putExtra(BuildService.EXTRA_BRANCH, branch)
            putExtra(BuildService.EXTRA_ZIP_URI, uri.toString())
        }
        context.startForegroundService(serviceIntent)
    }

    val unknownSourcesLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        val pending = pendingPermBuild
        pendingPermBuild = null
        if (pending != null) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || context.packageManager.canRequestPackageInstalls()) {
                startBuildServiceNow(pending.first, pending.second, pending.third)
            } else {
                Toast.makeText(context, "Install permission is needed to auto-install APKs", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun launchService(uri: Uri, repo: String = selectedRepo, branch: String = selectedBranch) {
        if (pat.isBlank() || repo.isBlank() || branch.isBlank()) {
            Toast.makeText(context, "Select PAT, Repo & Branch first", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            pendingPermBuild = Triple(uri, repo, branch)
            Toast.makeText(context, "Allow installing apps from Zip2Apk — build will resume automatically", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            unknownSourcesLauncher.launch(intent)
            return
        }
        startBuildServiceNow(uri, repo, branch)
    }

    fun launchFetchLatest() {
        if (pat.isBlank() || selectedRepo.isBlank()) {
            Toast.makeText(context, "Select PAT & Repo first", Toast.LENGTH_SHORT).show()
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && !context.packageManager.canRequestPackageInstalls()) {
            Toast.makeText(context, "Allow installing apps from Zip2Apk, then tap Fetch again", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:${context.packageName}")
            )
            context.startActivity(intent)
            return
        }
        BuildService.fetchLatest(context, selectedRepo, selectedBranch.ifBlank { "main" })
    }

    fun requestBuildWithAutoDetect(uri: Uri) {
        if (pat.isBlank()) {
            Toast.makeText(context, "Set your GitHub PAT first", Toast.LENGTH_SHORT).show()
            return
        }
        val zipName = queryDisplayName(context, uri)
        val matchedRepo = findBestMatchingRepo(zipName, repos)

        if (matchedRepo != null) {
            val targetRepo = matchedRepo.fullName
            val targetBranch = if (targetRepo == selectedRepo && selectedBranch.isNotBlank()) {
                selectedBranch
            } else {
                matchedRepo.defaultBranch.ifBlank { "main" }
            }

            if (targetRepo != selectedRepo) {
                selectedRepo = targetRepo
                selectedBranch = targetBranch
                prefs.lastRepo = targetRepo
                prefs.lastBranch = targetBranch
                branches = listOf(targetBranch)
                Toast.makeText(context, "Auto-detected $targetRepo", Toast.LENGTH_SHORT).show()
                scope.launch {
                    runCatching {
                        val bList = GitHubClient(pat).listBranches(targetRepo, targetBranch)
                        if (selectedRepo == targetRepo) branches = bList
                    }
                }
            }
            launchService(uri, targetRepo, targetBranch)
        } else {
            if (selectedRepo.isBlank() || selectedBranch.isBlank()) {
                Toast.makeText(context, "Select a repository first", Toast.LENGTH_SHORT).show()
                return
            }
            pendingConfirmZipName = zipName.ifBlank { "selected.zip" }
            dialogRepo = selectedRepo
            pendingConfirmUri = uri
        }
    }

    fun loadRepos(forceSelectRepo: String? = null) {
        if (pat.isBlank()) return
        scope.launch {
            loadingMeta = true
            metaError = null
            try {
                val gh = GitHubClient(pat)
                val list = gh.listRepos()
                repos = list
                if (!forceSelectRepo.isNullOrBlank()) {
                    selectedRepo = forceSelectRepo
                } else if (selectedRepo.isBlank() || list.none { it.fullName == selectedRepo }) {
                    selectedRepo = list.firstOrNull()?.fullName.orEmpty()
                }
                if (selectedRepo.isNotBlank()) {
                    prefs.lastRepo = selectedRepo
                    val def = list.firstOrNull { it.fullName == selectedRepo }?.defaultBranch ?: "main"
                    val bList = gh.listBranches(selectedRepo, def)
                    branches = bList
                    if (selectedBranch.isBlank() || selectedBranch !in bList) {
                        selectedBranch = if (def in bList) def else bList.firstOrNull().orEmpty()
                    }
                    prefs.lastBranch = selectedBranch
                }
            } catch (e: Exception) {
                metaError = e.message
            } finally {
                loadingMeta = false
            }
        }
    }

    LaunchedEffect(pat) {
        if (pat.isNotBlank()) loadRepos()
    }

    LaunchedEffect(selectedRepo, selectedBranch, branches, pat) {
        if (pat.isNotBlank() && selectedRepo.isNotBlank() && selectedBranch.isNotBlank()) {
            val gh = GitHubClient(pat)
            val info = gh.getBranchCommitInfo(selectedRepo, selectedBranch)
            latestCommit = info
            newerBranchAlert = if (info != null && branches.size > 1) {
                gh.findNewerBranchPush(selectedRepo, selectedBranch, info.timestampMs, branches)
            } else {
                null
            }
        } else {
            latestCommit = null
            newerBranchAlert = null
        }
    }

    // Handle shared/opened ZIP immediately (even while other repos are already building!)
    LaunchedEffect(incomingZipUri, repos, loadingMeta, pat) {
        if (incomingZipUri != null && pat.isNotBlank() && repos.isNotEmpty() && !loadingMeta) {
            val uri = incomingZipUri
            onConsumeIncomingZip()
            requestBuildWithAutoDetect(uri)
        }
    }

    val zipPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) requestBuildWithAutoDetect(uri)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Zip2Apk", fontWeight = FontWeight.Bold) },
                actions = {
                    IconButton(
                        onClick = {
                            if (isWatchingSelected) {
                                BuildService.stopWatch(context)
                                Toast.makeText(context, "Live Watcher stopped", Toast.LENGTH_SHORT).show()
                            } else if (selectedRepo.isNotBlank()) {
                                BuildService.startWatch(context, selectedRepo, selectedBranch.ifBlank { "main" })
                                Toast.makeText(context, "Live watching ${selectedRepo.substringAfter('/')} for new APKs", Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = pat.isNotBlank() && selectedRepo.isNotBlank()
                    ) {
                        Icon(
                            imageVector = if (isWatchingSelected) Icons.Default.NotificationsActive else Icons.Default.NotificationsNone,
                            contentDescription = "Live Watch for Releases",
                            tint = if (isWatchingSelected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onBackground
                        )
                    }
                    IconButton(
                        onClick = {
                            if (selectedRepo.isNotBlank()) {
                                showHistoryDialog = true
                                loadingHistory = true
                                historyItems = emptyList()
                                scope.launch {
                                    historyItems = runCatching { GitHubClient(pat).listRecentBuilds(selectedRepo) }.getOrDefault(emptyList())
                                    loadingHistory = false
                                }
                            }
                        },
                        enabled = pat.isNotBlank() && selectedRepo.isNotBlank()
                    ) {
                        Icon(Icons.Default.History, contentDescription = "Recent Builds / Rollback")
                    }
                    IconButton(
                        onClick = { showNewRepoDialog = true },
                        enabled = pat.isNotBlank() && !loadingMeta
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Create New Repository")
                    }
                    IconButton(
                        onClick = { loadRepos() },
                        enabled = pat.isNotBlank() && !loadingMeta
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh Repositories")
                    }
                    IconButton(onClick = { showPatDialog = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "GitHub PAT")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(containerColor = MaterialTheme.colorScheme.background)
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(20.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (metaError != null) {
                Text(metaError!!, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }

            DropdownField(
                label = "Repository",
                selected = selectedRepo,
                options = repos.map { it.fullName },
                enabled = !loadingMeta,
                onSelect = { repoName ->
                    selectedRepo = repoName
                    prefs.lastRepo = repoName
                    scope.launch {
                        loadingMeta = true
                        try {
                            val def = repos.firstOrNull { it.fullName == repoName }?.defaultBranch ?: "main"
                            val bList = GitHubClient(pat).listBranches(repoName, def)
                            branches = bList
                            selectedBranch = if (def in bList) def else bList.firstOrNull().orEmpty()
                            prefs.lastBranch = selectedBranch
                        } catch (e: Exception) {
                            metaError = e.message
                        } finally {
                            loadingMeta = false
                        }
                    }
                }
            )

            DropdownField(
                label = "Branch",
                selected = selectedBranch,
                options = branches,
                enabled = !loadingMeta,
                onSelect = { b ->
                    selectedBranch = b
                    prefs.lastBranch = b
                }
            )

            if (latestCommit != null) {
                Text(
                    text = "Latest: \"${latestCommit!!.message}\" • ${formatTimeAgo(latestCommit!!.timestampMs)}",
                    fontSize = 12.sp,
                    color = Color(0xFF94A3B8),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (newerBranchAlert != null) {
                val alert = newerBranchAlert!!
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable {
                            selectedBranch = alert.branch
                            prefs.lastBranch = alert.branch
                            newerBranchAlert = null
                        },
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF172554))
                ) {
                    Text(
                        text = "New push on ${alert.branch} (${formatTimeAgo(alert.timestampMs)}) — Tap to switch",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(6.dp))

            Button(
                onClick = { zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
                enabled = pat.isNotBlank() && selectedRepo.isNotBlank() && selectedBranch.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Default.UploadFile, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Pick ZIP & Build", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }

            OutlinedButton(
                onClick = { launchFetchLatest() },
                enabled = pat.isNotBlank() && selectedRepo.isNotBlank(),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(52.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Default.Download, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text("Fetch Latest APK", fontSize = 15.sp, fontWeight = FontWeight.Medium)
            }

            val defaultBranch = repos.firstOrNull { it.fullName == selectedRepo }?.defaultBranch?.ifBlank { "main" } ?: "main"
            if (selectedRepo.isNotBlank() && selectedBranch.isNotBlank() && selectedBranch != defaultBranch) {
                FilledTonalButton(
                    onClick = {
                        merging = true
                        scope.launch {
                            val res = runCatching {
                                GitHubClient(pat).mergeBranchToDefault(
                                    fullName = selectedRepo,
                                    headBranch = selectedBranch,
                                    baseBranch = defaultBranch,
                                    deleteHeadAfterMerge = true
                                )
                            }.getOrElse { MergeResult("error", it.message ?: "Merge error") }
                            merging = false
                            when (res.status) {
                                "merged", "already_up_to_date" -> {
                                    Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                    selectedBranch = defaultBranch
                                    prefs.lastBranch = defaultBranch
                                    loadRepos(forceSelectRepo = selectedRepo)
                                }
                                "conflict" -> {
                                    mergeConflictPrompt = res.conflictPrompt
                                }
                                else -> {
                                    Toast.makeText(context, res.message, Toast.LENGTH_LONG).show()
                                }
                            }
                        }
                    },
                    enabled = !merging && !loadingMeta,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp),
                    shape = RoundedCornerShape(14.dp)
                ) {
                    Icon(Icons.Default.CallMerge, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (merging) "Merging..." else "Merge $selectedBranch → $defaultBranch",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            if (watchedRepo != null) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0C2D48))
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = "Live watching ${watchedRepo!!.substringAfter('/')} for new APKs...",
                            fontSize = 12.sp,
                            color = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(
                            onClick = { BuildService.stopWatch(context) },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                        ) {
                            Text("Stop", fontSize = 12.sp)
                        }
                    }
                }
            }

            // Stacked live cards for parallel multi-repo builds
            sortedBuilds.forEach { item ->
                BuildStatusCard(item = item, context = context)
            }
        }
    }

    if (showHistoryDialog) {
        AlertDialog(
            onDismissRequest = { showHistoryDialog = false },
            title = { Text("Recent Builds (${selectedRepo.substringAfter('/')})") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (loadingHistory) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        Text("Loading recent APKs...", fontSize = 13.sp)
                    } else if (historyItems.isEmpty()) {
                        Text("No recent APK builds found.", fontSize = 13.sp)
                    } else {
                        historyItems.forEach { item ->
                            Card(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        showHistoryDialog = false
                                        BuildService.downloadHistory(context, selectedRepo, item)
                                    },
                                shape = RoundedCornerShape(10.dp)
                            ) {
                                Column(modifier = Modifier.padding(12.dp)) {
                                    Text(item.title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                                    Text(item.subtitle, fontSize = 11.sp, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showHistoryDialog = false }) { Text("Close") }
            }
        )
    }

    if (mergeConflictPrompt != null) {
        val prompt = mergeConflictPrompt!!
        AlertDialog(
            onDismissRequest = { mergeConflictPrompt = null },
            title = { Text("Merge Conflict") },
            text = {
                Text("GitHub couldn't auto-merge this branch because of conflicting edits. Copy this prompt and paste it into Antigravity to fix it automatically.")
            },
            confirmButton = {
                Button(onClick = {
                    copyToClipboard(context, prompt)
                    mergeConflictPrompt = null
                }) {
                    Text("Copy Fix for AI")
                }
            },
            dismissButton = {
                TextButton(onClick = { mergeConflictPrompt = null }) { Text("Cancel") }
            }
        )
    }

    if (showNewRepoDialog) {
        var newRepoName by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { showNewRepoDialog = false },
            title = { Text("New GitHub Repository") },
            text = {
                OutlinedTextField(
                    value = newRepoName,
                    onValueChange = { newRepoName = it },
                    label = { Text("Repository name (e.g. MyApp)") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val clean = newRepoName.trim().replace(" ", "-")
                        showNewRepoDialog = false
                        scope.launch {
                            loadingMeta = true
                            metaError = null
                            try {
                                val created = GitHubClient(pat).createRepo(clean, isPrivate = true)
                                Toast.makeText(context, "Created ${created.fullName}", Toast.LENGTH_SHORT).show()
                                loadRepos(forceSelectRepo = created.fullName)
                            } catch (e: Exception) {
                                metaError = e.message
                                loadingMeta = false
                            }
                        }
                    },
                    enabled = newRepoName.isNotBlank()
                ) {
                    Text("Create")
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewRepoDialog = false }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (pendingConfirmUri != null) {
        val uriToRun = pendingConfirmUri!!
        AlertDialog(
            onDismissRequest = { pendingConfirmUri = null },
            title = { Text("Select Repository") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("No exact repo match for '$pendingConfirmZipName'. Choose where to push:")
                    DropdownField(
                        label = "Repository",
                        selected = dialogRepo,
                        options = repos.map { it.fullName },
                        enabled = true,
                        onSelect = { dialogRepo = it }
                    )
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val targetRepo = dialogRepo
                        val targetBranch = if (targetRepo == selectedRepo && selectedBranch.isNotBlank()) {
                            selectedBranch
                        } else {
                            repos.firstOrNull { it.fullName == targetRepo }?.defaultBranch?.ifBlank { "main" } ?: "main"
                        }
                        selectedRepo = targetRepo
                        selectedBranch = targetBranch
                        prefs.lastRepo = targetRepo
                        prefs.lastBranch = targetBranch
                        pendingConfirmUri = null
                        launchService(uriToRun, targetRepo, targetBranch)
                    },
                    enabled = dialogRepo.isNotBlank()
                ) {
                    Text("Push & Build")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirmUri = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    if (showPatDialog) {
        var inputPat by remember { mutableStateOf(pat) }
        AlertDialog(
            onDismissRequest = { if (pat.isNotBlank()) showPatDialog = false },
            title = { Text("GitHub Personal Access Token") },
            text = {
                OutlinedTextField(
                    value = inputPat,
                    onValueChange = { inputPat = it },
                    label = { Text("ghp_... or github_pat_...") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation()
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        prefs.pat = inputPat
                        pat = inputPat.trim()
                        showPatDialog = false
                    },
                    enabled = inputPat.isNotBlank()
                ) {
                    Text("Save")
                }
            }
        )
    }
}

@Composable
private fun BuildStatusCard(item: RepoBuildItem, context: Context) {
    val repoShort = item.repo.substringAfter('/')
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "$repoShort (${item.branch})",
                    fontWeight = FontWeight.Bold,
                    fontSize = 15.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )
                IconButton(
                    onClick = {
                        if (item.state is BuildState.Running) {
                            BuildService.cancelBuild(context, item.repo, item.branch)
                            Toast.makeText(context, "Canceled $repoShort build", Toast.LENGTH_SHORT).show()
                        } else {
                            BuildService.dismissRepo(item.repo)
                        }
                    },
                    modifier = Modifier.size(28.dp)
                ) {
                    Icon(
                        Icons.Default.Close,
                        contentDescription = if (item.state is BuildState.Running) "Cancel build" else "Dismiss",
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            when (val s = item.state) {
                is BuildState.Running -> {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Text(s.message, fontSize = 13.sp)
                }
                is BuildState.Ready -> {
                    Text("Release APK Ready", fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, fontSize = 13.sp)
                    Button(
                        onClick = { BuildService.launchInstaller(context, s.apkFile) },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp)
                    ) {
                        Text("Install / Update $repoShort")
                    }
                }
                is BuildState.PushedNoWorkflow -> {
                    Text(
                        "Uploaded to ${s.repo}, but no .github/workflows/ file was found to build an APK.",
                        fontSize = 13.sp
                    )
                }
                is BuildState.Error -> {
                    Text(s.summary, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
                    if (!s.details.isNullOrBlank()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 240.dp)
                                .background(Color(0xFF0B1120), RoundedCornerShape(10.dp))
                                .padding(12.dp)
                                .verticalScroll(rememberScrollState())
                        ) {
                            Text(
                                text = s.details,
                                fontSize = 11.sp,
                                lineHeight = 15.sp,
                                fontFamily = FontFamily.Monospace,
                                color = Color(0xFFFCA5A5)
                            )
                        }
                    }
                    val copyPayload = s.geminiPrompt ?: s.summary
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { copyToClipboard(context, copyPayload) },
                            modifier = Modifier.weight(1f),
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Copy for AI", fontSize = 13.sp)
                        }
                        OutlinedButton(
                            onClick = { BuildService.retryBuild(context, item.repo, item.branch) },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Replay, contentDescription = "Retry Build", modifier = Modifier.size(18.dp))
                        }
                        OutlinedButton(
                            onClick = { shareText(context, copyPayload) },
                            shape = RoundedCornerShape(12.dp)
                        ) {
                            Icon(Icons.Default.Share, contentDescription = "Share", modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun formatTimeAgo(timestampMs: Long): String {
    if (timestampMs <= 0L) return "just now"
    val diffSec = ((System.currentTimeMillis() - timestampMs) / 1000L).coerceAtLeast(0L)
    return when {
        diffSec < 60L -> "just now"
        diffSec < 3600L -> "${diffSec / 60L}m ago"
        diffSec < 86400L -> "${diffSec / 3600L}h ago"
        else -> "${diffSec / 86400L}d ago"
    }
}

private fun cleanupOldCache(context: Context) {
    runCatching {
        val cutoff = System.currentTimeMillis() - 24L * 60L * 60L * 1000L
        context.cacheDir.listFiles()?.forEach { f ->
            val isStale = f.lastModified() < cutoff
            val isZip2ApkTemp = f.name.endsWith("_update.apk") ||
                f.name.endsWith("_artifact.zip") ||
                f.name.endsWith(".tmp") ||
                f.name.startsWith("zip_extract_")
            if (isStale && isZip2ApkTemp) {
                if (f.isDirectory) f.deleteRecursively() else f.delete()
            }
        }
    }
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    return runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) cursor.getString(0) else ""
        } ?: ""
    }.getOrDefault("")
}

private fun findBestMatchingRepo(zipName: String, repos: List<RepoItem>): RepoItem? {
    if (zipName.isBlank() || repos.isEmpty()) return null
    val cleanZip = zipName.substringBeforeLast('.').lowercase().replace(Regex("[^a-z0-9]"), "")
    if (cleanZip.isBlank()) return null

    val candidates = repos.mapNotNull { repo ->
        val cleanRepo = repo.fullName.substringAfter('/').lowercase().replace(Regex("[^a-z0-9]"), "")
        when {
            cleanRepo.isBlank() -> null
            cleanZip == cleanRepo -> repo to 1000
            cleanZip.startsWith(cleanRepo) -> repo to (500 + cleanRepo.length)
            cleanZip.contains(cleanRepo) && cleanRepo.length >= 3 -> repo to (200 + cleanRepo.length)
            cleanRepo.contains(cleanZip) && cleanZip.length >= 3 -> repo to (100 + cleanZip.length)
            else -> null
        }
    }
    return candidates.maxByOrNull { it.second }?.first
}

private fun copyToClipboard(context: Context, text: String) {
    val cm = context.getSystemService(ClipboardManager::class.java)
    cm.setPrimaryClip(ClipData.newPlainText("Zip2Apk Build Error", text))
    Toast.makeText(context, "Copied for Gemini!", Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "Send error to..."))
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DropdownField(
    label: String,
    selected: String,
    options: List<String>,
    enabled: Boolean,
    onSelect: (String) -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    ExposedDropdownMenuBox(
        expanded = expanded,
        onExpandedChange = { if (enabled && options.isNotEmpty()) expanded = !expanded }
    ) {
        OutlinedTextField(
            value = selected,
            onValueChange = {},
            readOnly = true,
            enabled = enabled,
            label = { Text(label) },
            trailingIcon = { ExposedDropdownMenuDefaults.TrailingIcon(expanded = expanded) },
            modifier = Modifier
                .menuAnchor(MenuAnchorType.PrimaryNotEditable, enabled)
                .fillMaxWidth()
        )
        ExposedDropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEach { item ->
                DropdownMenuItem(
                    text = { Text(item) },
                    onClick = {
                        onSelect(item)
                        expanded = false
                    }
                )
            }
        }
    }
}
