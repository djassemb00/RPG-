package ai.djb.agent

import ai.djb.agent.core.AdbBridge
import ai.djb.agent.core.BackupManager
import ai.djb.agent.core.AgentEngine
import ai.djb.agent.core.CapabilityFactsHolder
import ai.djb.agent.core.EventBus
import ai.djb.agent.core.GitHubBridge
import ai.djb.agent.core.VoiceEngine
import ai.djb.agent.core.GrowthEngine
import ai.djb.agent.core.HealthCheck
import ai.djb.agent.core.JsonStore
import ai.djb.agent.core.LessonLearner
import ai.djb.agent.core.TrainingData
import ai.djb.agent.core.LlmClient
import ai.djb.agent.core.PermissionBroker
import ai.djb.agent.core.TaskStore
import ai.djb.agent.core.ProviderRegistry
import ai.djb.agent.core.PatchSandbox
import ai.djb.agent.core.SelfCode
import ai.djb.agent.core.SelfInstaller
import ai.djb.agent.core.SelfUpgrade
import ai.djb.agent.core.SettingsStore
import ai.djb.agent.core.Soul
import ai.djb.agent.core.ToolContext
import ai.djb.agent.core.CloudBridge
import ai.djb.agent.core.ToolRegistry
import ai.djb.agent.core.WebBridge
import ai.djb.agent.core.ToolRegistryHolder
import ai.djb.agent.tools.ShellBridge
import android.app.Application
import java.io.File
import org.json.JSONObject

/**
 * Minimal service locator. The app is small enough that a manual object graph is
 * clearer (and easier to audit) than a DI framework.
 */
class AgentApp : Application() {

    lateinit var store: JsonStore
        private set
    lateinit var settings: SettingsStore
        private set
    lateinit var bus: EventBus
        private set
    lateinit var permissions: PermissionBroker
        private set
    lateinit var registry: ToolRegistry
        private set
    lateinit var providers: ProviderRegistry
        private set
    lateinit var client: LlmClient
        private set
    lateinit var engine: AgentEngine
        private set
    lateinit var shell: ShellBridge
        private set
    lateinit var tasks: TaskStore
        private set
    lateinit var adb: AdbBridge
        private set

    /** Everything the agent learned, moved in and out as one JSON file. */
    lateinit var backup: BackupManager
        private set

    /** Read-only view of own sources + staging area for proposed patches. */
    lateinit var selfCode: SelfCode
        private set

    /** Closed container: a candidate must pass every check here before promotion. */
    lateinit var sandbox: PatchSandbox
        private set

    /** A/B versions and the safety valve that restores the previous stable one. */
    lateinit var upgrade: SelfUpgrade
        private set

    /** Startup self-check that feeds the safety valve real faults, not guesses. */
    lateinit var health: HealthCheck
        private set

    /** The loop that turns its own track record into changes to itself. */
    lateinit var growth: GrowthEngine
        private set

    /** Distils successful runs into one-line lessons injected into future plans. */
    lateinit var lessons: LessonLearner
        private set

    /** Exports verified successful runs as fine-tuning JSONL. */
    lateinit var training: TrainingData
        private set

    /** Guarded outbound HTTP for reading the web. */
    lateinit var web: WebBridge
        private set

    /** Optional cloud worker: long tasks + cross-device memory. */
    lateinit var cloud: CloudBridge
        private set

    /** The build farm: the only route to a capability the APK doesn't have yet. */
    lateinit var github: GitHubBridge
        private set

    /** Downloads a self-built APK and hands it to the system installer. */
    lateinit var installer: SelfInstaller
        private set

    /** Continuity: identity, values, voice, diary, bond, promises. */
    lateinit var soul: Soul
        private set

    /**
     * Microphone and speaker.
     *
     * Created here so a single instance owns the microphone for the process lifetime:
     * two recognisers would fight over it, and a leaked one holds it open.
     */
    lateinit var voice: VoiceEngine
        private set

    override fun onCreate() {
        super.onCreate()
        store = JsonStore(File(filesDir, "agent").apply { mkdirs() })
        tasks = TaskStore(store)
        adb = AdbBridge(store)
        settings = SettingsStore(store)
        bus = EventBus()
        permissions = PermissionBroker(bus)
        shell = ShellBridge(this)
        providers = ProviderRegistry(store).also { it.migrateLegacySettings(settings) }
        client = LlmClient(settings, providers, bus)
        backup = BackupManager(this, store, settings, providers, tasks, adb)
        selfCode = SelfCode(this, store)
        sandbox = PatchSandbox(store, settings)
        upgrade = SelfUpgrade(this, store, settings)
        health = HealthCheck(store, settings, providers)
        // Constructed before ToolContext because tools reach it: leaving it unset would
        // mean an uninitialised lateinit crash on the first launch after install.
        growth = GrowthEngine(store, settings, sandbox, client)
        lessons = LessonLearner(store, client, settings)
        training = TrainingData(store)
        web = WebBridge()
        cloud = CloudBridge(settings)
        github = GitHubBridge(settings)
        installer = SelfInstaller(this, store, settings)
        soul = Soul(store)
        voice = VoiceEngine(this)

        val context = ToolContext(
            this, store, settings, permissions, bus, shell, adb, backup,
            selfCode, sandbox, upgrade, growth, lessons, training, web, cloud, github, installer, soul,
        )
        registry = ToolRegistry(context)
        registry.installDefaults()
        ToolRegistryHolder.attach(registry)

        // Publish the capability facts once the bridges exist. Everything here is an
        // observable fact at this instant — never an inference about what "should" work.
        runCatching {
            val base = health.capabilities()
            CapabilityFactsHolder.publish(
                health.withDeviceFacts(
                    base,
                    adbPaired = adb.isConnected(),
                    workflowRegistered = github.workflows()?.let { entries ->
                        ai.djb.agent.core.WorkflowResolver.resolve(
                            entries, settings.githubWorkflow
                        ) is ai.djb.agent.core.WorkflowResolver.Resolution.Found
                    } ?: false,
                    hasRecognizer = voice.hasRecognizer(),
                    // The permission is checked lazily in the UI: at startup it may not be
                    // granted, and claiming otherwise would be exactly the lie this guards.
                    microphoneGranted = checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED,
                ).copy(
                    backgroundEnabled = settings.backgroundService,
                    backgroundRunning = settings.foregroundRunning,
                    nightShiftEnabled = settings.nightShift,
                    nightShiftMode = if (settings.nightShift) {
                        ai.djb.agent.core.NightShift.modeFor(
                            ai.djb.agent.core.NightShift.State(
                                runsRecorded = metricsSummary().runs,
                                successRate = metricsSummary().successRate ?: 0.0,
                            )
                        )
                    } else {
                        null
                    },
                    pupilEnabled = settings.pupilEnabled,
                    pupilPhase = pupilStore.phase(),
                    pupilLessons = pupilStore.lessons().size,
                    localModelChosen = localModelStore().state().modelId.isNotBlank(),
                    localModelVerified = localModelStore().verify(),
                    // available() asks the native loader, so a bundle whose library is
                    // missing reads as not installed instead of optimistically true.
                    localEngineInstalled = runCatching { localRuntime.available() }.getOrDefault(false),
                )
            )
        }

        // The safety valve fires on its own. A newly promoted version that fails the
        // startup check twice is reverted without the user having to notice anything.
        runCatching {
            val report = health.run()
            val state = upgrade.healthCheckOnStartup(!report.ok, report.summary())
            if (state.lastRollbackAt > 0 && state.lastRollbackReason.isNotBlank()) {
                store.appendLog(
                    JSONObject().apply {
                        put("at", System.currentTimeMillis())
                        put("kind", "upgrade")
                        put("text", "استعادة تلقائية: " + state.lastRollbackReason)
                    }.toString()
                )
            }
        }

        engine = AgentEngine(
            app = this,
            store = store,
            settings = settings,
            bus = bus,
            registry = registry,
            client = client,
            permissions = permissions,
            lessons = lessons,
            soul = soul,
        )

        // Re-arm anything scheduled; cheap and idempotent.
        runCatching { ai.djb.agent.services.TaskScheduler.scheduleAll(this) }
        // Automatic sync is armed here rather than only when the user opens the cloud
        // screen: a feature that requires being remembered is not automatic.
        runCatching { ai.djb.agent.services.TaskScheduler.scheduleSync(this, settings.autoSync) }
    }

    /**
     * What the pupil learned, read from disk on demand.
     *
     * Not cached: the ladder moves while the app runs, and a stale audit would report a
     * phase the user already left.
     */
    private val pupilStore: ai.djb.agent.core.PupilStore
        get() = ai.djb.agent.core.PupilStore(store)

    /** The model file on disk. Reads state on demand for the same reason [pupilStore] does. */
    private fun localModelStore() = ai.djb.agent.core.LocalModelStore(store)

    /**
     * The inference engine.
     *
     * Deliberately lazy: constructing it reads no files, and the native library is only
     * loaded when a model question actually arrives. An app that loads 40MB of native code
     * on every cold start, for a feature the owner may never enable, is an app that feels
     * slow for no visible reason.
     *
     * [JniLlamaRuntime.loadOutcome] is the source of truth: no engine installed means it
     * reports why, and the caller falls back to the provider exactly as before.
     */
    private val engineInstaller by lazy { ai.djb.agent.core.EngineInstaller(store) }

    val localRuntime: ai.djb.agent.core.LocalRuntime by lazy {
        ai.djb.agent.core.JniLlamaRuntime(
            installer = engineInstaller,
            modelStore = localModelStore(),
            deviceAbis = android.os.Build.SUPPORTED_ABIS.toList(),
        )
    }

    /** Whether a native engine bundle is installed and its library present. */
    fun engineInstalled(): Boolean = runCatching { engineInstaller.liveDir() != null }.getOrDefault(false)

    /** Aggregate run metrics, for the night shift's autonomy decision. */
    fun metricsSummary(): ai.djb.agent.core.RunMetrics.Summary =
        ai.djb.agent.core.MetricsStore(store).summary()

    /**
     * One night's work on itself.
     *
     * The two modes are the whole safety story:
     *  - **PROPOSE** reads its own source and records concrete suggestions. It writes no
     *    code, so a bad night costs a log entry, not a broken app.
     *  - **APPLY** is only reached when the track record allows it, and even then it goes
     *    through the same closed sandbox a manual patch does: a failed build publishes
     *    nothing.
     *
     * Returns a short Arabic summary for the audit log.
     */
    suspend fun runNightShift(mode: ai.djb.agent.core.NightShift.Mode): String {
        // The agent asks itself a question with the same engine a user would. That keeps
        // one code path for "the agent does something", rather than a second, untested one.
        val prompt = when (mode) {
            ai.djb.agent.core.NightShift.Mode.PROPOSE ->
                "أنت الآن في نوبتك الليلية، ولا أحد يراقب. اقرأ كودك الفعلي عبر source_search " +
                    "وحدّد تحسينًا واحدًا حقيقيًا يستحق التنفيذ. لا تكتب أي ملف. " +
                    "سجّل اقتراحك عبر remember، واذكر الملف والسطور والسبب بدقة."
            ai.djb.agent.core.NightShift.Mode.APPLY ->
                "أنت الآن في نوبتك الليلية، ولا أحد يراقب. اقرأ كودك الفعلي، ونفّذ تحسينًا " +
                    "واحدًا محددًا: اكتبه بـ source_write، ثم sandbox_verify، ثم self_build. " +
                    "إن فشل التحقق أو البناء فتوقّف واترك النسخة الحالية سليمة."
        }
        val answer = engine.runBlockingTask(prompt)
        return "${mode.name}: ${answer.take(300)}"
    }

    companion object {
        fun get(app: Application): AgentApp = app as AgentApp
    }
}
