package ai.djb.agent.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.core.content.ContextCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cloud
import androidx.compose.material.icons.filled.Chat
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import ai.djb.agent.AgentApp
import ai.djb.agent.core.Risk

private enum class Tab { CHAT, SKILLS, TASKS, PROVIDERS, ADB, SETTINGS, LOGS, BACKUP, SELFCODE, UPGRADE, GROWTH, LEARNING, CLOUD, SOUL }

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AgentRoot(app: AgentApp) {
    val vm: AgentViewModel = viewModel(
        factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T =
                AgentViewModel(app) as T
        }
    )
    val state by vm.state.collectAsState()
    var tab by remember { mutableStateOf(Tab.CHAT) }
    var settingsVersion by remember { mutableIntStateOf(0) }
    val context = LocalContext.current

    // Microphone permission is held as UI state, re-read whenever the app returns to the
    // foreground, because the owner can revoke it in system settings while we are away.
    var micGranted by remember { mutableStateOf(
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
    ) }
    val micRequest = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        micGranted = granted
        if (!granted) {
            vm.noteVoice("لم يُمنح إذن الميكروفون. المحادثة تعمل بالكتابة، والردود تُقرأ بصوت إن فعّلت ذلك.")
        }
    }

    // Re-check accessibility + config whenever the app comes back to the foreground.
    LaunchedEffect(tab, settingsVersion) { vm.onResume() }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Column {
                        Text(state.agentName, fontWeight = FontWeight.SemiBold)
                        Text(
                            when {
                                !state.configured -> "غير مكوّن — افتح الإعدادات"
                                state.accessibilityOn -> "جاهز · تحكم الشاشة مفعّل"
                                else -> "جاهز · بلا تحكم بالشاشة"
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                colors = TopAppBarDefaults.centerAlignedTopAppBarColors(
                    containerColor = MaterialTheme.colorScheme.background,
                ),
            )
        },
        bottomBar = {
            NavigationBar(containerColor = MaterialTheme.colorScheme.surface) {
                NavigationBarItem(
                    selected = tab == Tab.CHAT,
                    onClick = { tab = Tab.CHAT },
                    icon = { Icon(Icons.Filled.Chat, contentDescription = null) },
                    label = { Text("المحادثة") },
                )
                NavigationBarItem(
                    selected = tab == Tab.SKILLS,
                    onClick = { tab = Tab.SKILLS },
                    icon = { Icon(Icons.Filled.Build, contentDescription = null) },
                    label = { Text("المهارات") },
                )
                NavigationBarItem(
                    selected = tab == Tab.TASKS,
                    onClick = { tab = Tab.TASKS },
                    icon = { Icon(Icons.Filled.Schedule, contentDescription = null) },
                    label = { Text("المهام") },
                )
                NavigationBarItem(
                    selected = tab == Tab.PROVIDERS,
                    onClick = { tab = Tab.PROVIDERS },
                    icon = { Icon(Icons.Filled.Cloud, contentDescription = null) },
                    label = { Text("المزوّدون") },
                )
                NavigationBarItem(
                    selected = tab == Tab.SETTINGS,
                    onClick = { tab = Tab.SETTINGS },
                    icon = { Icon(Icons.Filled.Settings, contentDescription = null) },
                    label = { Text("الإعدادات") },
                )
            }
        },
    ) { padding ->
        Box(modifier = Modifier.fillMaxSize().padding(padding)) {
            when (tab) {
                Tab.CHAT -> ChatScreen(
                    state = state,
                    onSubmit = vm::submit,
                    onStop = vm::stop,
                    onClear = vm::clearFeed,
                    onEnableAccessibility = {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    onGoSettings = { tab = Tab.SETTINGS },
                    voiceAvailable = vm.voiceAvailable() && micGranted,
                    onStartListening = { onResult, onStatus ->
                        // The runtime permission is asked here, in the UI, and only when
                        // the owner taps the microphone. The agent never asks for itself.
                        if (!micGranted) {
                            micRequest.launch(Manifest.permission.RECORD_AUDIO)
                            onStatus("امنح إذن الميكروفون ثم اضغط مرة أخرى. القرار قرارك.")
                            false
                        } else {
                            vm.startListening(onResult, onStatus)
                        }
                    },
                    onStopListening = vm::stopListening,
                )
                Tab.SKILLS -> SkillsScreen(
                    vm = vm,
                    state = state,
                    onChanged = { settingsVersion++ },
                )
                Tab.TASKS -> TasksScreen(
                    tasks = state.tasks,
                    onAdd = { title, prompt, hour, minute, repeat ->
                        vm.addTask(title, prompt, hour, minute, repeat)
                        settingsVersion++
                    },
                    onToggle = { id, on -> vm.toggleTask(id, on); settingsVersion++ },
                    onDelete = { id -> vm.deleteTask(id); settingsVersion++ },
                    onRunNow = { id -> vm.runTaskNow(id) },
                )
                Tab.PROVIDERS -> ProvidersScreen(
                    state = state,
                    onAdd = { id, label, base, model, key ->
                        vm.addOrUpdateProvider(id, label, base, model, key)
                        settingsVersion++
                    },
                    onRemove = { id, label -> vm.removeProvider(id, label); settingsVersion++ },
                    onToggle = { id, on -> vm.setProviderEnabled(id, on); settingsVersion++ },
                    onMove = { id, up -> vm.moveProvider(id, up); settingsVersion++ },
                    onTest = { id -> vm.testProvider(id) },
                    onDiagnose = { id -> vm.diagnose(id) },
                    onLoadModels = { id -> vm.loadModels(id) },
                    onPickModel = { id, model -> vm.setModel(id, model); settingsVersion++ },
                    onAutoFix = { id -> vm.autoFixModel(id); settingsVersion++ },
                    onSetRole = { id, role -> vm.setProviderRole(id, role); settingsVersion++ },
                    onSetPlanModel = { id, model -> vm.setPlanModel(id, model); settingsVersion++ },
                )
                Tab.ADB -> AdbScreen(
                    state = state,
                    onConnect = { host, port -> vm.adbConnect(host, port); settingsVersion++ },
                    onDisconnect = { vm.adbDisconnect(); settingsVersion++ },
                    onProbe = { vm.adbProbe() },
                    onOpenSettings = { vm.adbOpenWirelessSettings() },
                    onReadScreen = { vm.adbReadScreen() },
                    onScreenshot = { vm.adbScreenshot() },
                )
                Tab.SETTINGS -> SettingsScreen(
                    state = state,
                    onOpenAdb = { tab = Tab.ADB },
                    onOpenLogs = { tab = Tab.LOGS },
                    onOpenBackup = { vm.refreshBackupCounts(); tab = Tab.BACKUP },
                    onOpenSelfCode = { vm.refreshSelfCode(); tab = Tab.SELFCODE },
                    onOpenUpgrade = { vm.refreshUpgrade(); vm.runHealthCheck(); vm.refreshUpdate(); tab = Tab.UPGRADE },
                    onOpenGrowth = { vm.refreshGrowth(); tab = Tab.GROWTH },
                    onOpenLearning = { vm.refreshLearning(); tab = Tab.LEARNING },
                    onOpenCloud = { tab = Tab.CLOUD },
                    onOpenSoul = { vm.refreshSoul(); tab = Tab.SOUL },
                    onSaveBehaviour = { name, autonomy, selfImprove, steps, extra, vision, autoLearn, speak ->
                        vm.saveBehaviour(name, autonomy, selfImprove, steps, extra, vision, autoLearn, speak)
                        settingsVersion++
                    },
                    onEnableAccessibility = {
                        context.startActivity(
                            Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        )
                    },
                    onToggleBackground = { enabled ->
                        vm.setBackgroundEnabled(context, enabled)
                        settingsVersion++
                    },
                    onToggleNightShift = { enabled ->
                        vm.setNightShiftEnabled(enabled)
                        settingsVersion++
                    },
                    onTogglePupil = { enabled ->
                        vm.setPupilEnabled(enabled)
                        settingsVersion++
                    },
                    onTogglePupilReview = { enabled ->
                        vm.setPupilReview(enabled)
                        settingsVersion++
                    },
                    onResetPupil = {
                        vm.resetPupil()
                        settingsVersion++
                    },
                    onToggleLocalModel = { enabled ->
                        vm.setLocalModelEnabled(enabled)
                        settingsVersion++
                    },
                    onChooseLocalModel = { id ->
                        vm.chooseLocalModel(id)
                        settingsVersion++
                    },
                    onInstallEngine = { url -> vm.installEngine(url) },
                    onRollbackEngine = {
                        vm.rollbackEngine()
                        settingsVersion++
                    },
                    onUninstallEngine = {
                        vm.uninstallEngine()
                        settingsVersion++
                    },
                )
                Tab.BACKUP -> {
                    // Storage Access Framework: the user picks where the file goes,
                    // so we never guess an external path we may not be able to write.
                    val importPicker = rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.OpenDocument()
                    ) { uri -> uri?.let { vm.importBackup(it) } }

                    BackupScreen(
                        onBack = { tab = Tab.SETTINGS },
                        lastMessage = state.backupMessage,
                        exporting = state.backupBusy,
                        counts = state.backupCounts,
                        onExport = { includeKeys -> vm.exportBackup(includeKeys) },
                        onShareLast = { vm.shareBackup() },
                        onImport = { importPicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                    )
                }
                Tab.SELFCODE -> SelfCodeScreen(
                    onBack = { tab = Tab.SETTINGS },
                    patterns = state.patterns,
                    patches = state.patches,
                    sourceCount = state.sourceCount,
                    message = state.selfCodeMessage,
                    onRefresh = { vm.refreshSelfCode() },
                    onExportPatch = { id -> vm.exportPatch(id) },
                    onAdoptPattern = { pattern -> vm.adoptPattern(pattern) },
                )
                Tab.UPGRADE -> UpgradeScreen(
                    onBack = { tab = Tab.SETTINGS },
                    state = state.upgradeState,
                    onRefresh = { vm.refreshUpgrade() },
                    onRunHealth = { vm.runHealthCheck() },
                    onRollback = { reason -> vm.rollbackSelf(reason) },
                    onRestore = { id -> vm.restoreVersion(id) },
                    update = state.update,
                    onDownloadUpdate = { vm.downloadSelfUpdate() },
                    onInstallUpdate = { vm.installDownloaded() },
                    onRollbackApk = { vm.rollbackInstall() },
                )
                Tab.GROWTH -> GrowthScreen(
                    onBack = { tab = Tab.SETTINGS },
                    state = state.growth,
                    onRefresh = { vm.refreshGrowth() },
                    onImprove = { apply -> vm.runGrowth(apply) },
                    onGraduate = { apply -> vm.graduateSelf(apply) },
                )
                Tab.LEARNING -> LearningScreen(
                    onBack = { tab = Tab.SETTINGS },
                    state = state.learning,
                    onRefresh = { vm.refreshLearning() },
                    onLearn = { vm.learnLesson() },
                    onExport = { vm.exportTraining() },
                    onClear = { vm.clearLessons() },
                )
                Tab.CLOUD -> CloudScreen(
                    onBack = { tab = Tab.SETTINGS },
                    state = state.cloud,
                    onSave = { url, token, client -> vm.saveCloud(url, token, client) },
                    onProbe = { vm.probeCloud() },
                    onPush = { vm.pushToCloud() },
                    onToggleAutoSync = { vm.toggleAutoSync(it) },
                    onLoadRevisions = { vm.loadRevisions() },
                    onRestore = { vm.restoreRevision(it) },
                    onSaveGitHub = { token, repo, branch -> vm.saveGitHub(token, repo, branch) },
                )
                Tab.SOUL -> SoulScreen(
                    onBack = { tab = Tab.SETTINGS },
                    state = state.soul,
                    onBirth = { name, origin, values, voice ->
                        vm.birthSoul(name, origin, values, voice)
                    },
                    onDiary = { text -> vm.addDiaryEntry(text) },
                    onReflect = { vm.reflectNow() },
                    onKeepPromise = { id -> vm.keepPromise(id) },
                    onToggleReflect = { enabled -> vm.setSoulReflect(enabled) },
                )
                Tab.LOGS -> LogsScreen(vm)
            }
        }
    }

    state.pending?.let { pending ->
        val what = pending.args.take(400)
        val title = when (pending.risk) {
            Risk.HIGH -> "إجراء عالي الخطورة"
            Risk.MEDIUM -> "إجراء يحتاج موافقة"
            Risk.LOW -> "تأكيد"
        }
        AlertDialog(
            onDismissRequest = { vm.decide(false) },
            title = { Text(title) },
            text = {
                Column {
                    Text("الأداة: ${pending.tool}", fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(8.dp))
                    MonoLabel(what)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "راجع المعاملات قبل السماح. الرفض يوقف هذا الإجراء فقط.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.decide(true) }) { Text("اسمح") }
            },
            dismissButton = {
                TextButton(onClick = { vm.decide(false) }) { Text("ارفض") }
            },
        )
    }
}
