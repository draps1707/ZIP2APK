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
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.UploadFile
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.IntentCompat
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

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

    // Confirmation dialog state (only shown if ZIP doesn't match any repo in your list)
    var pendingConfirmUri by remember { mutableStateOf<Uri?>(null) }
    var pendingConfirmZipName by remember { mutableStateOf("") }
    var dialogRepo by remember { mutableStateOf("") }

    // Pending build state across "Allow unknown apps" Settings redirect
    var pendingPermBuild by remember { mutableStateOf<Triple<Uri, String, String>?>(null) }

    val buildState by BuildService.state.collectAsState()

    val notifPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {}

    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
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

    // Wait until repos are loaded before handling shared/opened ZIP so auto-detect has the full list
    LaunchedEffect(incomingZipUri, repos, loadingMeta, pat) {
        if (incomingZipUri != null && pat.isNotBlank() && repos.isNotEmpty() && !loadingMeta && buildState !is BuildState.Running) {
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
                        onClick = { showNewRepoDialog = true },
                        enabled = pat.isNotBlank() && !loadingMeta && buildState !is BuildState.Running
                    ) {
                        Icon(Icons.Default.Add, contentDescription = "Create New Repository")
                    }
                    IconButton(
                        onClick = { loadRepos() },
                        enabled = pat.isNotBlank() && !loadingMeta && buildState !is BuildState.Running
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
                enabled = !loadingMeta && buildState !is BuildState.Running,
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
                enabled = !loadingMeta && buildState !is BuildState.Running,
                onSelect = { b ->
                    selectedBranch = b
                    prefs.lastBranch = b
                }
            )

            Spacer(modifier = Modifier.height(6.dp))

            Button(
                onClick = { zipPicker.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
                enabled = pat.isNotBlank() && selectedRepo.isNotBlank() && selectedBranch.isNotBlank() && buildState !is BuildState.Running,
                modifier = Modifier
                    .fillMaxWidth()
                    .height(60.dp),
                shape = RoundedCornerShape(16.dp)
            ) {
                Icon(Icons.Default.UploadFile, contentDescription = null)
                Spacer(Modifier.width(10.dp))
                Text("Pick ZIP & Build", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }

            when (val s = buildState) {
                is BuildState.Idle -> {}
                is BuildState.Running -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                            Text(s.message, fontSize = 14.sp)
                        }
                    }
                }
                is BuildState.Ready -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text("Release APK Ready", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Button(
                                onClick = { BuildService.launchInstaller(context, s.apkFile) },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Install / Update APK")
                            }
                        }
                    }
                }
                is BuildState.PushedNoWorkflow -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Text("Code Pushed", fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                            Text(
                                "Uploaded to ${s.repo}, but no .github/workflows/ file was found to build an APK.",
                                fontSize = 13.sp
                            )
                            TextButton(onClick = { BuildService.resetState() }) {
                                Text("OK")
                            }
                        }
                    }
                }
                is BuildState.Error -> {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp)
                    ) {
                        Column(
                            modifier = Modifier.padding(18.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(s.summary, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.error)

                            if (!s.details.isNullOrBlank()) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .heightIn(max = 260.dp)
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
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = { copyToClipboard(context, copyPayload) },
                                    modifier = Modifier.weight(1f),
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Copy for Gemini")
                                }
                                OutlinedButton(
                                    onClick = { shareText(context, copyPayload) },
                                    shape = RoundedCornerShape(12.dp)
                                ) {
                                    Icon(Icons.Default.Share, contentDescription = "Share", modifier = Modifier.size(18.dp))
                                }
                            }

                            TextButton(
                                onClick = { BuildService.resetState() },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text("Dismiss")
                            }
                        }
                    }
                }
            }
        }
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

    // Prefer exact match, then longest repo-name match inside the ZIP filename (e.g. "medukti" in "meduktiv11403")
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
