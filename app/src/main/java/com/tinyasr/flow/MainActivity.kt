package com.tinyasr.flow

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.inputmethod.InputMethodManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.tinyasr.flow.asr.AsrEngine
import com.tinyasr.flow.asr.AudioFileDecoder
import com.tinyasr.flow.asr.LanguagePackInfo
import com.tinyasr.flow.asr.ModelManager
import com.tinyasr.flow.engine.*
import com.tinyasr.flow.service.FlowAccessibilityService
import com.tinyasr.flow.service.FlowOverlayService
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BgDark = Color(0xFF0B0D13)
private val CardDark = Color(0xFF151822)
private val AccentPurple = Color(0xFF7C5CFF)
private val AccentPink = Color(0xFFFF4D6D)
private val TextMuted = Color(0xFF94A3B8)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = AccentPurple,
                    background = BgDark,
                    surface = CardDark,
                    onBackground = Color.White,
                    onSurface = Color.White
                )
            ) {
                TinyAsrFlowApp()
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TinyAsrFlowApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val prefs = remember { FlowPreferences(context) }
    val modelManager = remember { ModelManager(context) }
    val asrEngine = remember { AsrEngine.get(context) }

    var selectedTab by remember { mutableIntStateOf(0) }
    var hasMicPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
        )
    }
    var modelReady by remember { mutableStateOf(modelManager.isReadyForDictation()) }
    var activeLang by remember { mutableStateOf(modelManager.getActiveLanguage()) }
    var pillRunning by remember { mutableStateOf(FlowOverlayService.isRunning) }

    var history by remember { mutableStateOf(prefs.getHistory()) }
    var dictionary by remember { mutableStateOf(prefs.getDictionary()) }
    var snippets by remember { mutableStateOf(prefs.getSnippets()) }
    var languages by remember { mutableStateOf(modelManager.getCachedLanguageList()) }

    var downloadStage by remember { mutableStateOf<String?>(null) }
    var downloadProgress by remember { mutableFloatStateOf(0f) }

    val micLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        hasMicPerm = grants[Manifest.permission.RECORD_AUDIO] == true
    }

    val audioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                downloadStage = "Transcribing audio file..."
                downloadProgress = 0.5f
                runCatching {
                    val pcm = AudioFileDecoder.decodeToMono16k(context, uri)
                    val raw = asrEngine.transcribePcm16k(pcm)
                    val cleaned = FlowProcessor.process(raw, prefs)
                    prefs.recordDictation(raw, cleaned, "Audio File", prefs.tone, 0L)
                    history = prefs.getHistory()
                    Toast.makeText(context, "Audio transcribed!", Toast.LENGTH_SHORT).show()
                }.onFailure {
                    Toast.makeText(context, it.message ?: "Transcription failed", Toast.LENGTH_LONG).show()
                }
                downloadStage = null
            }
        }
    }

    LaunchedEffect(Unit) {
        if (languages.isEmpty()) {
            runCatching { languages = modelManager.fetchModelsCatalog() }
        }
    }

    Scaffold(
        containerColor = BgDark,
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(10.dp)
                                .clip(CircleShape)
                                .background(if (modelReady) Color(0xFF22C55E) else AccentPink)
                        )
                        Spacer(Modifier.width(10.dp))
                        Text("TinyASR Flow", fontWeight = FontWeight.Bold)
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = BgDark,
                    titleContentColor = Color.White
                ),
                actions = {
                    Text(
                        activeLang.uppercase(),
                        color = AccentPurple,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .padding(end = 16.dp)
                            .clickable { selectedTab = 2 }
                    )
                }
            )
        },
        bottomBar = {
            NavigationBar(containerColor = CardDark) {
                NavigationBarItem(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    icon = { Icon(Icons.Default.GraphicEq, contentDescription = null) },
                    label = { Text("Flow") }
                )
                NavigationBarItem(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    icon = { Icon(Icons.Default.Book, contentDescription = null) },
                    label = { Text("Dictionary") }
                )
                NavigationBarItem(
                    selected = selectedTab == 2,
                    onClick = { selectedTab = 2 },
                    icon = { Icon(Icons.Default.Translate, contentDescription = null) },
                    label = { Text("Models") }
                )
                NavigationBarItem(
                    selected = selectedTab == 3,
                    onClick = { selectedTab = 3 },
                    icon = { Icon(Icons.Default.Tune, contentDescription = null) },
                    label = { Text("Settings") }
                )
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (downloadStage != null) {
                LinearProgressIndicator(
                    progress = { downloadProgress },
                    modifier = Modifier.fillMaxWidth(),
                    color = AccentPurple
                )
                Text(
                    downloadStage!!,
                    color = TextMuted,
                    style = MaterialTheme.typography.bodySmall,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp)
                )
            }

            when (selectedTab) {
                0 -> FlowHomeTab(
                    context = context,
                    prefs = prefs,
                    asrEngine = asrEngine,
                    hasMicPerm = hasMicPerm,
                    modelReady = modelReady,
                    pillRunning = pillRunning,
                    history = history,
                    onRequestMic = {
                        val perms = mutableListOf(Manifest.permission.RECORD_AUDIO)
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            perms.add(Manifest.permission.POST_NOTIFICATIONS)
                        }
                        micLauncher.launch(perms.toTypedArray())
                    },
                    onDownloadDefaultModel = {
                        scope.launch {
                            runCatching {
                                modelManager.downloadRequiredForLanguage("en") { stage, p ->
                                    downloadStage = stage
                                    downloadProgress = p
                                }
                                modelReady = modelManager.isReadyForDictation()
                                activeLang = modelManager.getActiveLanguage()
                                languages = modelManager.getCachedLanguageList()
                            }.onFailure {
                                Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
                            }
                            downloadStage = null
                        }
                    },
                    onTogglePill = { enable ->
                        if (enable) {
                            if (!Settings.canDrawOverlays(context)) {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                )
                            } else {
                                prefs.floatingPillEnabled = true
                                FlowOverlayService.start(context)
                                pillRunning = true
                            }
                        } else {
                            prefs.floatingPillEnabled = false
                            FlowOverlayService.stop(context)
                            pillRunning = false
                        }
                    },
                    onPickAudioFile = { audioPicker.launch("audio/*") },
                    onRefreshHistory = { history = prefs.getHistory() }
                )

                1 -> DictionaryAndSnippetsTab(
                    dictionary = dictionary,
                    snippets = snippets,
                    onSaveDictionary = {
                        prefs.saveDictionary(it)
                        dictionary = it
                    },
                    onSaveSnippets = {
                        prefs.saveSnippets(it)
                        snippets = it
                    }
                )

                2 -> ModelsTab(
                    languages = languages,
                    activeLang = activeLang,
                    onRefresh = {
                        scope.launch {
                            runCatching {
                                languages = modelManager.fetchModelsCatalog(forceRefresh = true)
                            }.onFailure {
                                Toast.makeText(context, it.message, Toast.LENGTH_SHORT).show()
                            }
                        }
                    },
                    onDownload = { code ->
                        scope.launch {
                            runCatching {
                                modelManager.downloadRequiredForLanguage(code) { stage, p ->
                                    downloadStage = stage
                                    downloadProgress = p
                                }
                                modelReady = modelManager.isReadyForDictation()
                                activeLang = modelManager.getActiveLanguage()
                                languages = modelManager.getCachedLanguageList()
                            }.onFailure {
                                Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
                            }
                            downloadStage = null
                        }
                    },
                    onSelectActive = { code ->
                        modelManager.setActiveLanguage(code)
                        activeLang = code
                    },
                    onDelete = { pack ->
                        modelManager.deleteModel(pack)
                        modelReady = modelManager.isReadyForDictation()
                        languages = modelManager.getCachedLanguageList()
                    }
                )

                3 -> SettingsTab(context = context, prefs = prefs)
            }
        }
    }
}

@Composable
private fun FlowHomeTab(
    context: Context,
    prefs: FlowPreferences,
    asrEngine: AsrEngine,
    hasMicPerm: Boolean,
    modelReady: Boolean,
    pillRunning: Boolean,
    history: List<DictationRecord>,
    onRequestMic: () -> Unit,
    onDownloadDefaultModel: () -> Unit,
    onTogglePill: (Boolean) -> Unit,
    onPickAudioFile: () -> Unit,
    onRefreshHistory: () -> Unit
) {
    val scope = rememberCoroutineScope()
    var isDictating by remember { mutableStateOf(false) }
    var livePreview by remember { mutableStateOf("") }
    var startMs by remember { mutableLongStateOf(0L) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (!modelReady || !hasMicPerm) {
            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1F1B33)),
                    shape = RoundedCornerShape(16.dp)
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("Quick Setup", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                        if (!hasMicPerm) {
                            Button(onClick = onRequestMic, modifier = Modifier.fillMaxWidth()) {
                                Text("1. Grant Microphone Permission")
                            }
                        }
                        if (!modelReady) {
                            Button(onClick = onDownloadDefaultModel, modifier = Modifier.fillMaxWidth()) {
                                Text("2. Download English TinyASR (~33 MB)")
                            }
                        }
                    }
                }
            }
        }

        // Stats row
        item {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                StatCard(
                    title = "Words",
                    value = prefs.totalWords.toString(),
                    modifier = Modifier.weight(1f)
                )
                StatCard(
                    title = "Sessions",
                    value = prefs.totalSessions.toString(),
                    modifier = Modifier.weight(1f)
                )
                val minsSaved = (prefs.totalWords / 45.0)
                StatCard(
                    title = "Min Saved",
                    value = String.format(Locale.US, "%.1f", minsSaved),
                    modifier = Modifier.weight(1f)
                )
            }
        }

        // System-wide controls
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Use Everywhere (Like Wispr Flow)", fontWeight = FontWeight.Bold)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("Floating Flow Pill", fontWeight = FontWeight.Medium)
                            Text("Dictate in WhatsApp, Gmail, ChatGPT, etc.", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        }
                        Switch(checked = pillRunning, onCheckedChange = onTogglePill)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("1. Enable KB", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                                imm.showInputMethodPicker()
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("2. Switch KB", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                context.startActivity(
                                    Intent(
                                        Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                        Uri.parse("package:${context.packageName}")
                                    )
                                )
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            Text("Allow Restricted", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        OutlinedButton(
                            onClick = {
                                context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
                            },
                            modifier = Modifier.weight(1f)
                        ) {
                            val active = FlowAccessibilityService.instance != null
                            Text(if (active) "Auto-Insert ON" else "Auto-Insert", maxLines = 1)
                        }
                    }
                    if (FlowAccessibilityService.instance == null) {
                        Text(
                            "If Android says 'App was denied access': tap 'Allow Restricted' → tap ⋮ (top-right) → 'Allow restricted settings', then turn on Auto-Insert.",
                            color = TextMuted,
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }

        // In-app Quick Dictate & Audio File Transcription
        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardDark),
                shape = RoundedCornerShape(16.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Voice Note & Sandbox", fontWeight = FontWeight.Bold)
                    if (livePreview.isNotBlank()) {
                        Text(livePreview, color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = {
                                if (!isDictating) {
                                    isDictating = true
                                    startMs = System.currentTimeMillis()
                                    livePreview = "Listening..."
                                    scope.launch {
                                        asrEngine.startLiveDictation(
                                            contextHints = prefs.getDictionary().map { it.word },
                                            onAmplitude = {},
                                            onState = { st ->
                                                if (isDictating && st.fullPreview.isNotBlank()) {
                                                    livePreview = st.fullPreview
                                                }
                                            },
                                            onError = { err ->
                                                isDictating = false
                                                livePreview = err.message ?: "Error"
                                            }
                                        )
                                    }
                                } else {
                                    isDictating = false
                                    scope.launch {
                                        val raw = asrEngine.finishLiveDictation()
                                        val cleaned = FlowProcessor.process(raw, prefs)
                                        livePreview = cleaned
                                        prefs.recordDictation(
                                            raw,
                                            cleaned,
                                            "Flow Note",
                                            prefs.tone,
                                            System.currentTimeMillis() - startMs
                                        )
                                        onRefreshHistory()
                                    }
                                }
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = if (isDictating) AccentPink else AccentPurple
                            ),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(Icons.Default.Mic, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text(if (isDictating) "Stop & Polish" else "Dictate Note")
                        }
                        OutlinedButton(onClick = onPickAudioFile) {
                            Icon(Icons.Default.AudioFile, contentDescription = null)
                            Spacer(Modifier.width(6.dp))
                            Text("File")
                        }
                    }
                }
            }
        }

        item {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Recent Dictations", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
                if (history.isNotEmpty()) {
                    TextButton(onClick = {
                        prefs.clearHistory()
                        onRefreshHistory()
                    }) {
                        Text("Clear")
                    }
                }
            }
        }

        if (history.isEmpty()) {
            item {
                Text(
                    "Your cleaned dictations will appear here.",
                    color = TextMuted,
                    style = MaterialTheme.typography.bodyMedium
                )
            }
        } else {
            items(history, key = { it.id }) { item ->
                HistoryCard(context = context, record = item)
            }
        }
    }
}

@Composable
private fun StatCard(title: String, value: String, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(12.dp)) {
            Text(value, fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleLarge)
            Text(title, color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun HistoryCard(context: Context, record: DictationRecord) {
    var showRaw by remember { mutableStateOf(false) }
    val timeStr = remember(record.timestampMs) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(record.timestampMs))
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = CardDark),
        shape = RoundedCornerShape(14.dp)
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("${record.targetApp} · ${record.tone}", color = AccentPurple, style = MaterialTheme.typography.labelMedium)
                Text(timeStr, color = TextMuted, style = MaterialTheme.typography.labelSmall)
            }
            Text(
                if (showRaw) record.rawText else record.cleanedText,
                style = MaterialTheme.typography.bodyMedium
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = { showRaw = !showRaw }) {
                    Text(if (showRaw) "Show Cleaned" else "Show Raw")
                }
                TextButton(onClick = {
                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("TinyASR Flow", record.cleanedText))
                    Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
                }) {
                    Text("Copy")
                }
            }
        }
    }
}

@Composable
private fun DictionaryAndSnippetsTab(
    dictionary: List<DictionaryEntry>,
    snippets: List<SnippetEntry>,
    onSaveDictionary: (List<DictionaryEntry>) -> Unit,
    onSaveSnippets: (List<SnippetEntry>) -> Unit
) {
    var newWord by remember { mutableStateOf("") }
    var newSpoken by remember { mutableStateOf("") }
    var newTrigger by remember { mutableStateOf("") }
    var newExpansion by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Personal Dictionary", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            Text("Custom names, jargon, and spellings", color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newWord,
                        onValueChange = { newWord = it },
                        label = { Text("Exact word (e.g. TinyASR)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = newSpoken,
                        onValueChange = { newSpoken = it },
                        label = { Text("Optional spoken alias (e.g. tiny a s r)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    Button(
                        onClick = {
                            if (newWord.isNotBlank()) {
                                val updated = dictionary + DictionaryEntry(
                                    id = System.currentTimeMillis().toString(),
                                    word = newWord.trim(),
                                    spokenAs = newSpoken.trim()
                                )
                                onSaveDictionary(updated)
                                newWord = ""
                                newSpoken = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Add to Dictionary")
                    }
                }
            }
        }
        items(dictionary, key = { "d_${it.id}" }) { entry ->
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column {
                        Text(entry.word, fontWeight = FontWeight.SemiBold)
                        if (entry.spokenAs.isNotBlank()) {
                            Text("Spoken as: ${entry.spokenAs}", color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    IconButton(onClick = { onSaveDictionary(dictionary.filterNot { it.id == entry.id }) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = TextMuted)
                    }
                }
            }
        }

        item {
            Spacer(Modifier.height(8.dp))
            Text("Voice Snippets", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            Text("Say a trigger phrase to expand full text", color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = newTrigger,
                        onValueChange = { newTrigger = it },
                        label = { Text("Trigger phrase (e.g. my email)") },
                        modifier = Modifier.fillMaxWidth(),
                        singleLine = true
                    )
                    OutlinedTextField(
                        value = newExpansion,
                        onValueChange = { newExpansion = it },
                        label = { Text("Expanded text") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(
                        onClick = {
                            if (newTrigger.isNotBlank() && newExpansion.isNotBlank()) {
                                val updated = snippets + SnippetEntry(
                                    id = System.currentTimeMillis().toString(),
                                    trigger = newTrigger.trim(),
                                    expansion = newExpansion.trim()
                                )
                                onSaveSnippets(updated)
                                newTrigger = ""
                                newExpansion = ""
                            }
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Add Snippet")
                    }
                }
            }
        }
        items(snippets, key = { "s_${it.id}" }) { s ->
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("\"${s.trigger}\"", color = AccentPurple, fontWeight = FontWeight.SemiBold)
                        Text(s.expansion, style = MaterialTheme.typography.bodySmall)
                    }
                    IconButton(onClick = { onSaveSnippets(snippets.filterNot { it.id == s.id }) }) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete", tint = TextMuted)
                    }
                }
            }
        }
    }
}

@Composable
private fun ModelsTab(
    languages: List<LanguagePackInfo>,
    activeLang: String,
    onRefresh: () -> Unit,
    onDownload: (String) -> Unit,
    onSelectActive: (String) -> Unit,
    onDelete: (LanguagePackInfo) -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(languages, query) {
        if (query.isBlank()) languages
        else languages.filter {
            it.displayName.contains(query, ignoreCase = true) ||
                it.code.contains(query, ignoreCase = true)
        }
    }

    Column(Modifier.fillMaxSize().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("TinyASR Models (75 Languages)", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            IconButton(onClick = onRefresh) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh")
            }
        }
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            placeholder = { Text("Search language (e.g. English, Hindi, Spanish)") },
            modifier = Modifier.fillMaxWidth(),
            singleLine = true
        )
        LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.code }) { pack ->
                val isActive = pack.code.equals(activeLang, ignoreCase = true) && pack.isDownloaded
                Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(pack.displayName, fontWeight = FontWeight.SemiBold)
                            val subtitle = if (pack.isDownloaded) {
                                val mb = pack.sizeBytes / (1024f * 1024f)
                                String.format(Locale.US, "Downloaded · %.1f MB", mb)
                            } else {
                                "~33 MB · Zipformer INT4"
                            }
                            Text(subtitle, color = TextMuted, style = MaterialTheme.typography.bodySmall)
                        }
                        if (pack.isDownloaded) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                if (isActive) {
                                    Text("Active", color = Color(0xFF22C55E), fontWeight = FontWeight.Bold)
                                } else {
                                    TextButton(onClick = { onSelectActive(pack.code) }) {
                                        Text("Use")
                                    }
                                }
                                IconButton(onClick = { onDelete(pack) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete", tint = TextMuted)
                                }
                            }
                        } else {
                            Button(onClick = { onDownload(pack.code) }) {
                                Text("Get")
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsTab(context: Context, prefs: FlowPreferences) {
    var removeFillers by remember { mutableStateOf(prefs.removeFillers) }
    var selfCorrections by remember { mutableStateOf(prefs.selfCorrections) }
    var spokenFormatting by remember { mutableStateOf(prefs.spokenFormatting) }
    var holdToTalk by remember { mutableStateOf(prefs.holdToTalk) }
    var selectedTone by remember { mutableStateOf(prefs.tone) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("Wispr Flow Intelligence", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
        }
        item {
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingToggle("Remove Filler Words", "Strips um, uh, you know, and stutters", removeFillers) {
                        removeFillers = it; prefs.removeFillers = it
                    }
                    SettingToggle("Real-Time Self-Corrections", "Rewrites phrases after 'actually', 'scratch that', 'I mean'", selfCorrections) {
                        selfCorrections = it; prefs.selfCorrections = it
                    }
                    SettingToggle("Spoken Formatting", "Converts 'new line', 'new paragraph', 'bullet point', lists", spokenFormatting) {
                        spokenFormatting = it; prefs.spokenFormatting = it
                    }
                    SettingToggle("Hold-to-Talk Mode", "Hold pill/mic to speak, release to insert (off = tap to toggle)", holdToTalk) {
                        holdToTalk = it; prefs.holdToTalk = it
                    }
                }
            }
        }

        item {
            Text("Writing Tone", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(Modifier.padding(12.dp)) {
                    FlowTone.entries.forEach { tone ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    selectedTone = tone
                                    prefs.tone = tone
                                }
                                .padding(vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(
                                selected = selectedTone == tone,
                                onClick = {
                                    selectedTone = tone
                                    prefs.tone = tone
                                }
                            )
                            Spacer(Modifier.width(8.dp))
                            Column {
                                Text(tone.label, fontWeight = FontWeight.Medium)
                                val desc = when (tone) {
                                    FlowTone.AUTO -> "Casual in chat apps, Formal in email/docs"
                                    FlowTone.CLEAN -> "Polished punctuation & grammar"
                                    FlowTone.CASUAL -> "Conversational, drops trailing periods"
                                    FlowTone.FORMAL -> "Structured, always ends with punctuation"
                                    FlowTone.RAW -> "Direct TinyASR output without Flow edits"
                                }
                                Text(desc, color = TextMuted, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        item {
            Text("System Integrations", fontWeight = FontWeight.Bold, style = MaterialTheme.typography.titleMedium)
            Card(colors = CardDefaults.cardColors(containerColor = CardDark)) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = { context.startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Open Keyboard Settings")
                    }
                    OutlinedButton(
                        onClick = {
                            val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
                            imm.showInputMethodPicker()
                        },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Switch Active Keyboard")
                    }
                    OutlinedButton(
                        onClick = { context.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("Enable Auto-Insert Accessibility")
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingToggle(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontWeight = FontWeight.Medium)
            Text(subtitle, color = TextMuted, style = MaterialTheme.typography.bodySmall)
        }
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
