package ai.djb.agent.ui

import ai.djb.agent.AgentApp
import ai.djb.agent.core.AgentEvent
import ai.djb.agent.core.Autonomy
import ai.djb.agent.core.LogLevel
import ai.djb.agent.core.ProviderSlot
import ai.djb.agent.core.Repeat
import ai.djb.agent.core.AgentPhase
import ai.djb.agent.core.ScheduledTask
import ai.djb.agent.core.Risk
import ai.djb.agent.services.AgentAccessibilityService
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class FeedKind { USER, AGENT, TOOL, ANSWER, SYSTEM, ERROR }

data class FeedItem(
    val id: Long,
    val kind: FeedKind,
    val title: String,
    val body: String = "",
    val at: String = "",
)

data class ProviderSlotView(
    val role: AgentPhase = AgentPhase.ANY,
    val planModel: String = "",
    val presetId: String,
    val label: String,
    val baseUrl: String,
    val model: String,
    val configured: Boolean,
    val enabled: Boolean,
    val hasKey: Boolean,
    val successCount: Int,
    val failCount: Int,
    val lastError: String?,
)

data class PendingConfirmation(val id: Long, val tool: String, val args: String, val risk: Risk)

data class UiState(
    val feed: List<FeedItem> = emptyList(),
    val running: Boolean = false,
    val pending: PendingConfirmation? = null,
    val accessibilityOn: Boolean = false,
    val configured: Boolean = false,
    val apiBaseUrl: String = "",
    val model: String = "",
    val hasApiKey: Boolean = false,
    val agentName: String = "djb",
    val autonomy: Autonomy = Autonomy.ASK,
    val selfImprove: Boolean = true,
    val maxSteps: Int = 12,
    val extraInstruction: String = "",
    val skillsCount: Int = 0,
    val memoryCount: Int = 0,
    val rulesCount: Int = 0,
    val providers: List<ProviderSlotView> = emptyList(),
    val providerChain: String = "",
    val providerTesting: String? = null,
    val providerTestResult: String? = null,
    /** presetId -> live model list fetched from the provider. */
    val modelLists: Map<String, List<String>> = emptyMap(),
    val modelLoadingFor: String? = null,
    val modelListError: String? = null,
    val tasks: List<ScheduledTask> = emptyList(),
    val routingSummary: String = "",
    val adbConnected: Boolean = false,
    val adbTarget: String = "",
    val adbKeyFingerprint: String = "",
    val adbLastError: String = "",
    val adbBusy: Boolean = false,
    val adbResult: String? = null,
    val visionEnabled: Boolean = true,
    /** Read replies aloud. Off by default: a phone that talks in a pocket is alarming. */
    val speakReplies: Boolean = false,
    /** Continuous background operation. Off by default: the only setting that costs battery. */
    val backgroundService: Boolean = false,
    /** Nightly self-development. Off by default, and APPLY must be earned. */
    val nightShift: Boolean = false,
    /** Let the pupil answer from what it learned instead of always calling a provider. */
    val pupilEnabled: Boolean = true,
    /** Let the provider grade solo answers — the only source of the evidence it earns. */
    val pupilReview: Boolean = true,
    /** A readable status of the ladder, recomputed from disk on every refresh. */
    val pupilReport: String = "",
    /** Answer from an on-device model. Off by default; a 1GB download is not a default. */
    val localModelEnabled: Boolean = false,
    /** What this phone can run, what is installed, and why anything is refused. */
    val localReport: String = "",
    /** A model id the owner picked, or empty. */
    val localModelId: String = "",
    /** Installed engine version, or empty when nothing is installed. */
    val engineVersion: String = "",
    /** Whether a rollback target exists. */
    val engineRollback: String = "",
    /** Progress text while an engine download runs; null when idle. */
    val engineBusy: String? = null,
    val autoLearn: Boolean = true,
    val cloudConfigured: Boolean = false,
    val soulBorn: Boolean = false,
    val backupBusy: Boolean = false,
    val backupMessage: String? = null,
    val backupCounts: BackupCounts = BackupCounts(),
    val lastBackupPath: String? = null,
    val patterns: List<PatternView> = emptyList(),
    val patches: List<PatchView> = emptyList(),
    val sourceCount: Int = 0,
    val selfCodeMessage: String? = null,
    val upgradeState: UpgradeViewState = UpgradeViewState(),
    val growth: GrowthViewState = GrowthViewState(),
    val learning: LearningViewState = LearningViewState(),
    val cloud: CloudViewState = CloudViewState(),
    val update: UpdateViewState = UpdateViewState(),
    val soul: SoulViewState = SoulViewState(),
)

class AgentViewModel(private val app: AgentApp) : ViewModel() {

    private val _state = MutableStateFlow(UiState())
    val state: StateFlow<UiState> = _state.asStateFlow()

    private var seq = 0L
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    init {
        viewModelScope.launch {
            app.bus.events.collect { event -> handle(event) }
        }
        refreshSettings()
        system("جاهز. اكتب مهمتك، أو اضغط ⚙ للتكوين.")
    }

    fun refreshSettings() {
        val s = app.settings
        _state.value = _state.value.copy(
            apiBaseUrl = s.apiBaseUrl,
            model = s.model,
            hasApiKey = s.apiKey.isNotBlank(),
            agentName = s.agentName,
            autonomy = s.autonomy,
            selfImprove = s.selfImprove,
            maxSteps = s.maxSteps,
            extraInstruction = s.extraInstruction,
            accessibilityOn = AgentAccessibilityService.isEnabled(),
            skillsCount = app.store.readSkills().size,
            memoryCount = app.store.readMemory().size,
            rulesCount = app.store.readRules().size,
            providers = app.providers.load().map { slot ->
                ProviderSlotView(
                    presetId = slot.presetId,
                    label = slot.label,
                    baseUrl = slot.baseUrl,
                    model = slot.model,
                    configured = slot.configured,
                    enabled = slot.enabled,
                    hasKey = slot.key.isNotBlank(),
                    successCount = slot.successCount,
                    failCount = slot.failCount,
                    lastError = slot.lastError,
                    role = slot.role,
                    planModel = slot.planModel,
                )
            },
            tasks = app.tasks.load(),
            routingSummary = app.client.routingSummary(),
            adbConnected = app.adb.isConnected(),
            adbTarget = app.adb.connectedTarget().orEmpty(),
            adbKeyFingerprint = app.adb.keyFingerprint(),
            adbLastError = app.adb.config().lastError,
            visionEnabled = s.visionEnabled,
            speakReplies = s.speakReplies,
            backgroundService = s.backgroundService,
            nightShift = s.nightShift,
            pupilEnabled = s.pupilEnabled,
            pupilReview = s.pupilReview,
            pupilReport = runCatching {
                val pupil = ai.djb.agent.core.PupilStore(app.store)
                ai.djb.agent.core.Mentorship.report(pupil.phase(), pupil.progress())
            }.getOrDefault(""),
            localModelEnabled = s.localModelEnabled,
            localModelId = runCatching {
                ai.djb.agent.core.LocalModelStore(app.store).state().modelId
            }.getOrDefault(""),
            localReport = runCatching { localModelReport() }.getOrDefault(""),
            engineVersion = runCatching {
                ai.djb.agent.core.EngineInstaller(app.store)
                    .installed().takeIf { app.engineInstalled() }?.version.orEmpty()
            }.getOrDefault(""),
            engineRollback = runCatching {
                val eng = ai.djb.agent.core.EngineInstaller(app.store)
                val st = eng.installed()
                if (ai.djb.agent.core.EngineBundle.rollbackAvailable(st)) st.previousVersion else ""
            }.getOrDefault(""),
            autoLearn = s.autoLearn,
            cloud = _state.value.cloud.copy(
                url = s.cloudUrl,
                token = s.cloudToken,
                clientId = s.cloudClientId,
                githubToken = s.githubToken,
                githubRepo = s.githubRepo,
                githubBranch = s.githubBranch,
                lastSyncAt = s.lastSyncAt(),
                autoSync = s.autoSync,
                revision = ai.djb.agent.core.SyncEngine(app.store, s, app.cloud).lastRev(),
                builtIn = s.cloudUrl.isNotBlank() &&
                    s.cloudUrl == ai.djb.agent.core.BuildDefaults.SYNC_URL,
            ),
            cloudConfigured = s.cloudUrl.isNotBlank() && s.cloudToken.isNotBlank(),
            soulBorn = app.soul.identity() != null,
            providerChain = app.client.describeChain(),
            configured = app.client.hasUsableProvider(),
        )
    }

    fun onResume() = refreshSettings()

    // ------------------------------------------------------------------ voice

    /**
     * Reads the answer aloud, when the owner asked for it.
     *
     * Two gates, both deliberate: the setting must be on (it is off by default, because
     * a phone that starts talking unexpectedly is alarming), and [VoicePolicy] must allow
     * the text — a reply containing a key or password is never spoken, and the refusal is
     * shown rather than swallowed so the silence makes sense.
     */
    private fun speakIfEnabled(answer: String) {
        if (!app.settings.speakReplies) return
        val blocker = app.voice.speak(answer, "answer-${System.currentTimeMillis()}")
        if (blocker != null) {
            add(FeedItem(0, FeedKind.SYSTEM, "الصوت", blocker, now()))
        }
    }

    /** Whether this device can listen at all (recogniser + TTS present). */
    fun voiceAvailable(): Boolean = app.voice.hasRecognizer()

    /**
     * Starts listening for a spoken task.
     *
     * The microphone permission is *not* requested here. If it is missing the engine
     * reports that plainly and this returns false, because granting the microphone is a
     * decision the owner makes, not one the agent takes on their behalf.
     */
    fun startListening(onResult: (String) -> Unit, onStatus: (String) -> Unit): Boolean {
        val error = app.voice.startListening { event ->
            when (event) {
                is ai.djb.agent.core.VoiceEngine.Event.Heard -> {
                    onStatus("")
                    onResult(event.text)
                }
                is ai.djb.agent.core.VoiceEngine.Event.Partial -> onStatus(event.text)
                is ai.djb.agent.core.VoiceEngine.Event.Failed -> {
                    // Shown either way: silence and noise are normal, so the message
                    // says "retry" rather than raising an alarm.
                    onStatus(event.message)
                    add(FeedItem(0, FeedKind.SYSTEM, "الصوت", event.message, now()))
                }
                is ai.djb.agent.core.VoiceEngine.Event.Spoken -> Unit
            }
        }
        if (error != null) {
            onStatus(error)
            add(FeedItem(0, FeedKind.SYSTEM, "الصوت", error, now()))
            return false
        }
        return true
    }

    // ------------------------------------------------- continuous operation

    /** Whether the owner has enabled continuous background operation. */
    fun backgroundEnabled(): Boolean = app.settings.backgroundService

    /**
     * Turns continuous operation on or off.
     *
     * Enabling is the user's decision and only starts the service after they confirm in the
     * UI; disabling stops it immediately and clears the persistent notification. The agent
     * never calls this itself.
     */
    fun setBackgroundEnabled(context: android.content.Context, enabled: Boolean) {
        app.settings.backgroundService = enabled
        if (enabled) {
            val started = ai.djb.agent.services.AgentForegroundService.start(context)
            noteVoice(
                if (started) {
                    "بدأ التشغيل المستمر. ستجد إشعارًا دائمًا، وفيه زر إيقاف."
                } else {
                    "لم يبدأ التشغيل المستمر: ${backgroundBlocker(context)}"
                }
            )
        } else {
            ai.djb.agent.services.AgentForegroundService.stop(context)
            // Also clear the flag here: if the service was already gone, nothing else will.
            app.settings.foregroundRunning = false
            noteVoice("أُوقف التشغيل المستمر، وأُزيل الإشعار.")
        }
        refreshSettings()
    }

    /** Turns the nightly self-development shift on or off. */
    fun setNightShiftEnabled(enabled: Boolean) {
        app.settings.nightShift = enabled
        if (enabled) {
            // Re-arm now: enabling at 23:00 must not wait for the next reboot.
            runCatching {
                ai.djb.agent.services.TaskScheduler.scheduleNightShift(app)
            }
            val mode = ai.djb.agent.core.NightShift.modeFor(
                ai.djb.agent.core.NightShift.State(
                    runsRecorded = app.metricsSummary().runs,
                    successRate = app.metricsSummary().successRate ?: 0.0,
                )
            )
            noteVoice(
                if (mode == ai.djb.agent.core.NightShift.Mode.APPLY) {
                    "النوبة الليلية مفعّلة: سجلّي يسمح بالتعديل الذاتي داخل صندوق مغلق."
                } else {
                    "النوبة الليلية مفعّلة في وضع الاقتراح فقط: التعديل الذاتي يحتاج ٢٠ تشغيلًا بنجاح ٨٠%."
                }
            )
        } else {
            noteVoice("أُوقفت النوبة الليلية.")
        }
        refreshSettings()
    }

    /**
     * Turns the pupil on or off.
     *
     * Says what will actually change rather than "saved": off means every task waits on a
     * provider again, and that is a cost the owner should hear about at the moment of the
     * switch, not discover from a bill.
     */
    fun setPupilEnabled(enabled: Boolean) {
        app.settings.pupilEnabled = enabled
        noteVoice(
            if (enabled) "فعّلت التلميذ: سأجيب عمّا تعلّمته دون استدعاء مزوّد عند وجود درس مطابق."
            else "أوقفت التلميذ: كل مهمة ستعود إلى المزوّد، ولن أتعلّم من إجاباته."
        )
        refreshSettings()
    }

    /** Turns supervisor review on or off, and is honest that off freezes the ladder. */
    fun setPupilReview(enabled: Boolean) {
        app.settings.pupilReview = enabled
        noteVoice(
            if (enabled) "المراجعة مفعّلة: المزوّد يصحّح إجاباتي وحدي، ومنها أستحق الاستقلال."
            else "أوقفت المراجعة: سأجيب كما تعلّمت، لكن لا شيء سيُقيَّم، فلن أرتقي ولن أُخفَّض."
        )
        refreshSettings()
    }

    /**
     * The state of the on-device model, in words the owner can act on.
     *
     * Built from the device's own numbers rather than a fixed table: the same APK is
     * installed on phones that differ by 8GB of memory, and telling a small phone it can
     * run a model it cannot is the fastest way to a crash the owner blames on the app.
     */
    private fun localModelReport(): String = buildString {
        val stats = ai.djb.agent.tools.DeviceMemory.read(app)
        val store = ai.djb.agent.core.LocalModelStore(app.store)
        val state = store.state()

        if (stats.totalRam <= 0) {
            appendLine("تعذّر قراءة ذاكرة الجهاز، فلا أضمن أي نموذج.")
        } else {
            val gb = { b: Long -> "%.1fGB".format(b / (1024.0 * 1024 * 1024)) }
            appendLine("هاتفك: ذاكرة ${gb(stats.totalRam)} · مساحة حرة ${gb(stats.freeDisk)}")
            val best = ai.djb.agent.core.LocalModel.bestFor(stats.totalRam, stats.freeDisk)
            appendLine(
                if (best == null) "لا نموذج يناسب هذا الهاتف — المزوّد هو الطريق الوحيد."
                else "الأنسب لهاتفك: ${best.label} (${best.megabytes}MB)"
            )
        }

        appendLine()
        if (state.modelId.isBlank()) {
            appendLine("لم تختر نموذجًا.")
        } else {
            val model = ai.djb.agent.core.LocalModel.byId(state.modelId)
            appendLine("المختار: ${model?.label ?: state.modelId}")
            val verified = store.verifyDetailed()
            appendLine(
                if (verified.isSuccess) "الملف: متحقق ✓"
                else "الملف: ${verified.exceptionOrNull()?.message}"
            )
        }
        appendLine()
        val engine = ai.djb.agent.core.EngineInstaller(app.store)
        val engineState = engine.installed()
        if (app.engineInstalled()) {
            appendLine("المحرّك: ${engineState.version} ✓")
            if (ai.djb.agent.core.EngineBundle.rollbackAvailable(engineState)) {
                appendLine("تراجع متاح إلى ${engineState.previousVersion}")
            }
        } else {
            appendLine("المحرّك: غير مثبّت — لن يعمل النموذج بلا إنترنت قبل تثبيته.")
        }
        appendLine()
        append(ai.djb.agent.core.LocalModel.honestyNote)
    }

    /**
     * Downloads and installs the engine bundle.
     *
     * HIGH risk, so it is a deliberate action with a shown URL rather than an automatic
     * check. Native code that runs with the app's own permissions is not something that
     * should appear on its own.
     */
    fun installEngine(url: String) {
        if (url.isBlank()) {
            noteVoice("ألصق رابط حزمة المحرّك من إصدارات GitHub أولًا.")
            return
        }
        ai.djb.agent.core.EngineBundle.originAllowed(url)?.let {
            noteVoice(it)
            return
        }
        _state.value = _state.value.copy(engineBusy = "أنزّل المحرّك…")
        viewModelScope.launch {
            val result = withContext(kotlinx.coroutines.Dispatchers.IO) {
                val installer = ai.djb.agent.core.EngineInstaller(app.store)
                val download = installer.download(url) { done, total ->
                    val pct = if (total > 0) " (${done * 100 / total}%)" else ""
                    _state.value = _state.value.copy(
                        engineBusy = "أنزّل المحرّك… ${done / (1024 * 1024)}MB$pct"
                    )
                }
                if (download.isFailure) {
                    return@withContext download.exceptionOrNull()?.message.orEmpty()
                }
                val abis = android.os.Build.SUPPORTED_ABIS.toList()
                val installed = installer.installFrom(download.getOrThrow(), abis)
                download.getOrThrow().delete()
                installed.fold(
                    onSuccess = { "ثُبّت المحرّك ${it.version}." },
                    onFailure = { "لم يُثبّت: ${it.message}. النسخة السابقة لم تُمسّ." },
                )
            }
            _state.value = _state.value.copy(engineBusy = null)
            noteVoice(result)
            refreshSettings()
        }
    }

    /** Steps back to the previous engine, for a build that loads and then misbehaves. */
    fun rollbackEngine() {
        val result = ai.djb.agent.core.EngineInstaller(app.store).rollback()
        noteVoice(
            result.fold(
                onSuccess = { "رجعت إلى المحرّك ${it.version}." },
                onFailure = { "لم أتراجع: ${it.message}" },
            )
        )
        refreshSettings()
    }

    /** Removes the engine entirely; the model file is kept. */
    fun uninstallEngine() {
        ai.djb.agent.core.EngineInstaller(app.store).uninstall()
        noteVoice("أزلت المحرّك. النموذج المحلي لن يعمل حتى تعيد تثبيته.")
        refreshSettings()
    }

    /** Turns the local model on or off, and states the cost of each direction. */
    fun setLocalModelEnabled(enabled: Boolean) {
        app.settings.localModelEnabled = enabled
        noteVoice(
            if (enabled) {
                "فعّلت النموذج المحلي: سأجيب من الهاتف بلا إنترنت، بعد أن يتفوّق على المزوّد في القياس."
            } else {
                "أوقفت النموذج المحلي: المزوّد يجيب، والملف يبقى على القرص حتى تحذفه."
            }
        )
        refreshSettings()
    }

    /** Records the owner's chosen model id from the catalog. */
    fun chooseLocalModel(id: String) {
        val model = ai.djb.agent.core.LocalModel.byId(id)
        if (model == null) {
            noteVoice("معرّف غير معروف: $id")
            return
        }
        runCatching {
            ai.djb.agent.core.LocalModelStore(app.store).choose(model.id, expectedSha256 = "")
        }
        noteVoice("اخترت ${model.label}. الخطوة التالية: درّبه بدفتر Colab وأدخل بصمته.")
        refreshSettings()
    }

    /** Forgets every lesson and returns to the first rung. Irreversible by design. */
    fun resetPupil() {
        runCatching { ai.djb.agent.core.PupilStore(app.store).reset() }
        noteVoice("نسيت كل الدروس وعدت إلى أول درجة.")
        refreshSettings()
    }

    /** Why continuous operation cannot start right now, or a confirmation that it can. */
    fun backgroundBlocker(context: android.content.Context): String =
        ai.djb.agent.core.ForegroundPolicy.startBlocker(
            enabledByUser = app.settings.backgroundService,
            hasProvider = app.client.hasUsableProvider(),
            alreadyRunning = app.settings.foregroundRunning,
        ) ?: "جاهز للعمل."

    /** Surfaces a voice-related note in the feed, e.g. a refused permission. */
    fun noteVoice(message: String) {
        add(FeedItem(0, FeedKind.SYSTEM, "الصوت", message, now()))
    }

    fun stopListening() = app.voice.stopListening()

    fun stopSpeaking() = app.voice.stopSpeaking()

    private fun handle(event: AgentEvent) {
        when (event) {
            is AgentEvent.Answer -> {
                add(FeedItem(0, FeedKind.ANSWER, "النتيجة", event.text, now()))
                speakIfEnabled(event.text)
            }
            is AgentEvent.Log -> add(
                FeedItem(
                    0,
                    if (event.level == LogLevel.ERROR) FeedKind.ERROR else FeedKind.AGENT,
                    when (event.level) {
                        LogLevel.INFO -> "المساعد"
                        LogLevel.WARN -> "تنبيه"
                        LogLevel.ERROR -> "خطأ"
                    },
                    event.text,
                    now(),
                )
            )
            is AgentEvent.ToolStarted -> add(
                FeedItem(0, FeedKind.TOOL, "⚙ ${event.name}", event.args.take(600), now())
            )
            is AgentEvent.ToolFinished -> add(
                FeedItem(0, FeedKind.TOOL, "↳ ${event.name}", event.result.take(1200), now())
            )
            is AgentEvent.ConfirmNeeded -> _state.value = _state.value.copy(
                pending = PendingConfirmation(event.id, event.tool, event.args, event.risk)
            )
            is AgentEvent.RunningChanged -> {
                _state.value = _state.value.copy(running = event.running)
                if (!event.running) {
                    _state.value = _state.value.copy(pending = null)
                    refreshSettings()
                }
            }
        }
    }

    private fun add(item: FeedItem) {
        seq++
        val withId = item.copy(id = seq)
        _state.value = _state.value.copy(feed = (_state.value.feed + withId).takeLast(300))
    }

    private fun system(text: String) = add(FeedItem(0, FeedKind.SYSTEM, text, "", now()))

    private fun now() = clock.format(Date())

    fun submit(task: String) {
        if (task.isBlank()) return
        // The night shift decides idleness from this timestamp, so every real interaction
        // must move it forward — otherwise a phone in active use would be declared asleep.
        app.settings.lastUserInteractionAt = System.currentTimeMillis()
        if (_state.value.running) {
            system("المهمة السابقة لا تزال قيد التنفيذ. أوقفها أولًا.")
            return
        }
        add(FeedItem(0, FeedKind.USER, "أنت", task, now()))
        app.engine.submit(task)
    }

    fun stop() = app.engine.cancel()

    fun decide(approved: Boolean) {
        val pending = _state.value.pending ?: return
        app.permissions.resolve(pending.id, approved)
        add(
            FeedItem(
                0,
                FeedKind.SYSTEM,
                if (approved) "سمحت بـ ${pending.tool}" else "رفضت ${pending.tool}",
                "",
                now(),
            )
        )
        _state.value = _state.value.copy(pending = null)
    }

    fun clearFeed() {
        _state.value = _state.value.copy(feed = emptyList())
        system("تم تفريغ السجل.")
    }

    // ---- settings actions ----

    // ---- provider chain ----

    fun addOrUpdateProvider(presetId: String, label: String, baseUrl: String, model: String, key: String) {
        val existing = app.providers.load().firstOrNull { it.presetId == presetId }
        app.providers.upsert(
            ProviderSlot(
                presetId = presetId,
                label = label,
                baseUrl = baseUrl.trim(),
                model = model.trim(),
                key = key.trim().ifBlank { existing?.key.orEmpty() },
                enabled = true,
                priority = existing?.priority ?: app.providers.load().size,
            )
        )
        refreshSettings()
        system("تم حفظ مزوّد $label. سلسلة الطلب: ${app.client.describeChain()}")
    }

    /** "Why is it 404?" — shows the exact request shape that will be sent. */
    fun diagnose(presetId: String) {
        val slot = app.providers.load().firstOrNull { it.presetId == presetId } ?: return
        val fullUrl = "${slot.baseUrl.trimEnd('/')}/chat/completions"
        system(
            buildString {
                appendLine("تشخيص: ${slot.label}")
                appendLine("Base URL: ${slot.baseUrl}")
                appendLine("المسار الكامل: $fullUrl")
                appendLine("الموديل: ${slot.model}")
                appendLine(
                    "المفتاح: " + if (slot.key.isBlank()) "غير موجود!"
                    else "محفوظ (${slot.key.take(3)}… طوله ${slot.key.length})"
                )
                when {
                    !slot.baseUrl.startsWith("https://") && !slot.baseUrl.contains("192.168") ->
                        append("⚠ الـ Base URL لا يبدأ بـ https://")
                    fullUrl.contains("/v1/v1") ->
                        append("⚠ Base URL يحتوي /v1 مرتين — أزل النسخة الزائدة")
                    slot.model.isBlank() -> append("⚠ اسم الموديل فارغ")
                    else -> append("إن ظهر 404: تحقّق من المسار أعلاه، ثم استخدم «جلب الموديلات» لاختيار اسم صحيح.")
                }
            }
        )
    }

    /** Fetches the provider's live catalog so the user picks a name that exists now. */
    fun loadModels(presetId: String) {
        val slot = app.providers.load().firstOrNull { it.presetId == presetId } ?: return
        _state.value = _state.value.copy(modelLoadingFor = presetId, modelListError = null)
        viewModelScope.launch {
            app.client.listModels(slot).fold(
                onSuccess = { models ->
                    _state.value = _state.value.copy(
                        modelLoadingFor = null,
                        modelLists = _state.value.modelLists + (presetId to models),
                    )
                    system("جُلب ${models.size} موديلًا من ${slot.label}.")
                },
                onFailure = { err ->
                    val msg = err.message ?: "فشل جلب الموديلات"
                    _state.value = _state.value.copy(modelLoadingFor = null, modelListError = msg)
                    system("تعذّر جلب الموديلات: $msg")
                },
            )
        }
    }

    fun setProviderRole(presetId: String, role: AgentPhase) {
        app.providers.setRole(presetId, role)
        refreshSettings()
        system("دور المزوّد الآن: ${role.label()} — ${app.client.routingSummary()}")
    }

    fun setPlanModel(presetId: String, model: String) {
        app.providers.setPlanModel(presetId, model.trim())
        refreshSettings()
        system("موديل التخطيط: ${model.ifBlank { "(يستخدم الموديل الأساسي)" }}")
    }

    fun setModel(presetId: String, model: String) {
        val slot = app.providers.load().firstOrNull { it.presetId == presetId } ?: return
        app.providers.upsert(slot.copy(model = model))
        refreshSettings()
        system("موديل ${slot.label} الآن: $model")
    }

    /**
     * Auto-repair a retired model id: read the provider catalog, then try candidates
     * until one actually answers.
     */
    fun autoFixModel(presetId: String) {
        val slot = app.providers.load().firstOrNull { it.presetId == presetId } ?: return
        _state.value = _state.value.copy(modelLoadingFor = presetId)
        viewModelScope.launch {
            val catalog = app.client.listModels(slot).getOrNull().orEmpty()
            val preset = ai.djb.agent.core.ProviderPreset.byId(presetId)
            val candidates = buildList {
                preset?.let { add(it.defaultModel) }
                catalog.filterNot { id ->
                    val lower = id.lowercase()
                    listOf("whisper", "embed", "tts", "guard", "rerank", "moderation")
                        .any { lower.contains(it) }
                }.sortedBy { chatScore(it) }.forEach { add(it) }
            }.distinct()

            val working = app.client.resolveWorkingModel(slot, candidates.take(8))
            _state.value = _state.value.copy(modelLoadingFor = null)
            if (working != null) {
                app.providers.upsert(slot.copy(model = working))
                refreshSettings()
                system("تم إصلاح الموديل: $working (كان ${slot.model})")
            } else {
                system(
                    "لم أجد موديلًا يستجيب — راجع «تشخيص» للمسار، وتأكد أن المفتاح من نفس المزوّد، " +
                        "ثم اجلب الموديلات واختر واحدًا يدويًا."
                )
            }
        }
    }

    private fun chatScore(model: String): Int {
        val m = model.lowercase()
        var s = 0
        if (m.contains("instruct") || m.contains("chat")) s -= 2
        if (m.contains("free") || m.contains("flash")) s -= 1
        if (m.contains("mini") || m.contains("small")) s += 2
        if (m.contains("audio") || m.contains("vision")) s += 1
        s += m.length / 25
        return s
    }

    fun removeProvider(presetId: String, label: String) {
        app.providers.remove(presetId)
        refreshSettings()
        system("حُذف مزوّد $label.")
    }

    fun setProviderEnabled(presetId: String, enabled: Boolean) {
        app.providers.setEnabled(presetId, enabled)
        refreshSettings()
    }

    fun moveProvider(presetId: String, up: Boolean) {
        app.providers.move(presetId, up)
        refreshSettings()
    }

    fun testProvider(presetId: String) {
        val slot = app.providers.load().firstOrNull { it.presetId == presetId } ?: return
        _state.value = _state.value.copy(providerTesting = presetId, providerTestResult = null)
        viewModelScope.launch {
            val result = app.client.testProvider(slot)
            _state.value = _state.value.copy(providerTesting = null, providerTestResult = result)
            system(result)
        }
    }

    fun saveBehaviour(
        name: String,
        autonomy: Autonomy,
        selfImprove: Boolean,
        maxSteps: Int,
        extra: String,
        vision: Boolean,
        autoLearn: Boolean,
        speak: Boolean = false,
    ) {
        app.settings.agentName = name
        app.settings.autonomy = autonomy
        app.settings.selfImprove = selfImprove
        app.settings.maxSteps = maxSteps
        app.settings.extraInstruction = extra
        app.settings.visionEnabled = vision
        app.settings.autoLearn = autoLearn
        app.settings.speakReplies = speak
        // Turning speech off must silence the current utterance immediately, not after
        // it finishes talking to an empty room.
        if (!speak) app.voice.stopSpeaking()
        userPrefsSaved()
    }

    private fun userPrefsSaved() {
        refreshSettings()
        system("تم حفظ الإعدادات.")
    }

    fun deleteSkill(name: String) {
        val remaining = app.store.readSkills().filterNot { it.name == name }
        app.store.writeSkills(remaining)
        refreshSettings()
        system("حُذفت المهارة $name.")
    }

    fun clearMemory() {
        app.store.writeMemory(emptyMap())
        refreshSettings()
        system("تم تفريغ الذاكرة.")
    }

    fun clearRules() {
        app.store.writeRules(emptyList())
        refreshSettings()
        system("تم حذف كل القواعد.")
    }

    // ---- scheduled tasks ----

    fun addTask(title: String, prompt: String, hour: Int, minute: Int, repeat: Repeat) {
        val task = ScheduledTask(
            id = java.util.UUID.randomUUID().toString().take(8),
            title = title,
            prompt = prompt,
            hour = hour,
            minute = minute,
            repeat = repeat,
        ).let { it.copy(nextRunAt = it.computeNextRun()) }
        app.tasks.upsert(task)
        ai.djb.agent.services.TaskScheduler.scheduleOne(app, task)
        refreshSettings()
        system("جُدولت «$title». التشغيل القادم بعد ${((task.nextRunAt - System.currentTimeMillis()) / 60000)} دقيقة.")
    }

    fun toggleTask(id: String, enabled: Boolean) {
        val updated = app.tasks.toggle(id, enabled)
        updated.firstOrNull { it.id == id }?.let {
            if (enabled) ai.djb.agent.services.TaskScheduler.scheduleOne(app, it)
            else ai.djb.agent.services.TaskScheduler.cancel(app, id)
        }
        refreshSettings()
    }

    fun deleteTask(id: String) {
        app.tasks.remove(id)
        ai.djb.agent.services.TaskScheduler.cancel(app, id)
        refreshSettings()
        system("حُذفت المهمة $id.")
    }

    fun runTaskNow(id: String) {
        val task = app.tasks.load().firstOrNull { it.id == id } ?: return
        add(FeedItem(0, FeedKind.USER, "تشغيل يدوي", task.prompt, now()))
        app.engine.submit(task.prompt)
    }

    // ---- ADB ----

    fun adbConnect(host: String, port: Int) {
        _state.value = _state.value.copy(adbBusy = true, adbResult = null)
        viewModelScope.launch {
            val result = app.adb.connect(host, port)
            _state.value = _state.value.copy(adbBusy = false, adbResult = result)
            refreshSettings()
            system(result)
        }
    }

    fun adbDisconnect() {
        app.adb.disconnect()
        refreshSettings()
        system("أُغلقت جلسة ADB.")
    }

    fun adbProbe() {
        _state.value = _state.value.copy(adbBusy = true)
        viewModelScope.launch {
            val info = app.adb.deviceInfo()
            val size = app.adb.screenSize()
            val activity = app.adb.currentActivity()
            val text = buildString {
                appendLine(info?.trim() ?: "لا معلومات")
                size?.let { appendLine("الشاشة: ${it.first}x${it.second}") }
                appendLine(activity?.trim() ?: "")
            }
            _state.value = _state.value.copy(adbBusy = false, adbResult = text.trim())
            system(text.trim())
        }
    }

    fun refreshSoul() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val identity = app.soul.identity()
            if (identity == null) {
                _state.value = _state.value.copy(soul = SoulViewState(born = false))
                return@launch
            }
            _state.value = _state.value.copy(
                soul = SoulViewState(
                    born = true,
                    name = identity.name,
                    origin = identity.origin,
                    values = identity.values.joinToString(" · "),
                    voice = identity.voice,
                    ageDays = (System.currentTimeMillis() - identity.bornAt) / 86_400_000L,
                    autoReflect = app.settings.soulReflect,
                    diary = app.soul.diary().map { SoulDiaryView(it.at, it.kind, it.text) },
                    openPromises = app.soul.openPromises().map { SoulPromiseView(it.id, it.text) },
                    message = _state.value.soul.message,
                )
            )
        }
    }

    fun birthSoul(name: String, origin: String, values: String, voice: String) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            app.soul.birth(
                name = name,
                origin = origin,
                values = values.split("·", ",").map { it.trim() }.filter { it.isNotBlank() },
                voice = voice,
            )
            refreshSoul()
            _state.value = _state.value.copy(
                soul = _state.value.soul.copy(message = "وُلد «${app.soul.identity()?.name}».")
            )
        }
    }

    fun addDiaryEntry(text: String) {
        app.soul.addDiary("note", text)
        refreshSoul()
    }

    fun reflectNow() {
        _state.value = _state.value.copy(soul = _state.value.soul.copy(busy = true))
        viewModelScope.launch {
            val entry = app.lessons.reflect(app.soul)
            _state.value = _state.value.copy(
                soul = _state.value.soul.copy(
                    busy = false,
                    message = entry?.text ?: "لم أستطع التأمل الآن (موديل أو سجل غير كافٍ).",
                )
            )
            refreshSoul()
        }
    }

    fun keepPromise(id: String) {
        app.soul.keepPromise(id)
        refreshSoul()
    }

    fun setSoulReflect(enabled: Boolean) {
        app.settings.soulReflect = enabled
        refreshSoul()
    }

    fun refreshUpdate() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val next = app.installer.nextApk()
            val previous = app.installer.rollbackAvailable()
            val meta = app.installer.meta()
            _state.value = _state.value.copy(
                update = UpdateViewState(
                    installedVersion = ai.djb.agent.BuildConfig.VERSION_NAME,
                    installedCode = app.installer.installedVersionCode(),
                    pendingBytes = next?.length() ?: 0,
                    pendingSha = meta.lastSha256.take(16),
                    previousBytes = previous?.length() ?: 0,
                    canInstall = app.installer.canRequestInstall(),
                    busy = false,
                    message = _state.value.update.message,
                )
            )
        }
    }

    fun downloadSelfUpdate() {
        _state.value = _state.value.copy(update = _state.value.update.copy(busy = true))
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val asset = app.github.latestAsset()
            if (asset == null) {
                _state.value = _state.value.copy(
                    update = _state.value.update.copy(busy = false, message = "لا أجد نسخة منشورة — اضبط المستودع.")
                )
                return@launch
            }
            val result = app.installer.download(asset.url)
            _state.value = _state.value.copy(
                update = _state.value.update.copy(
                    busy = false,
                    message = result.fold(
                        onSuccess = { "نُزّلت ${it.length() / (1024 * 1024)} ميجابايت — جاهزة للتثبيت." },
                        onFailure = { "فشل التنزيل: ${it.message}" },
                    ),
                )
            )
            refreshUpdate()
        }
    }

    /** Launches the OS installer. The user still confirms; we only hand over the file. */
    fun installDownloaded() {
        val apk = app.installer.nextApk() ?: run {
            _state.value = _state.value.copy(
                update = _state.value.update.copy(message = "لا نسخة منزّلة.")
            )
            return
        }
        if (!app.installer.canRequestInstall()) {
            app.startActivity(
                app.installer.unknownSourcesSettingsIntent()
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            _state.value = _state.value.copy(
                update = _state.value.update.copy(
                    message = "افتح الإذن ثم عد واضغط التثبيت مرة أخرى."
                )
            )
            return
        }
        runCatching {
            app.startActivity(app.installer.installIntent(apk))
            _state.value = _state.value.copy(
                update = _state.value.update.copy(message = "فتحت مُثبّت النظام — أكّد التثبيت.")
            )
        }.onFailure { e ->
            _state.value = _state.value.copy(
                update = _state.value.update.copy(message = "تعذّر فتح المثبّت: ${e.message}")
            )
        }
        refreshUpdate()
    }

    /** Reinstalls the previous APK kept before the last update. */
    fun rollbackInstall() {
        val previous = app.installer.rollbackAvailable() ?: run {
            _state.value = _state.value.copy(
                update = _state.value.update.copy(message = "لا نسخة سابقة محفوظة.")
            )
            return
        }
        runCatching {
            app.startActivity(app.installer.installIntent(previous))
            _state.value = _state.value.copy(
                update = _state.value.update.copy(message = "فتحت مثبّت النظام بنسختك السابقة — أكّد.")
            )
        }
    }

    fun saveCloud(url: String, token: String, client: String) {
        app.settings.cloudUrl = url
        app.settings.cloudToken = token
        app.settings.cloudClientId = client
        _state.value = _state.value.copy(
            cloud = _state.value.cloud.copy(
                url = app.settings.cloudUrl,
                token = app.settings.cloudToken,
                clientId = app.settings.cloudClientId,
                message = "حُفظت الإعدادات.",
            ),
            cloudConfigured = app.cloud.isConfigured(),
        )
        // Configuring a cloud is the moment the promise starts. Arm the periodic worker
        // right away and run one sync now, so "configured" never means "will start
        // working at some unspecified later time".
        if (app.cloud.isConfigured()) {
            runCatching { ai.djb.agent.services.TaskScheduler.scheduleSync(app, app.settings.autoSync) }
            pushToCloud()
        }
    }

    fun saveGitHub(token: String, repo: String, branch: String) {
        app.settings.githubToken = token
        app.settings.githubRepo = repo
        app.settings.githubBranch = branch
        _state.value = _state.value.copy(
            cloud = _state.value.cloud.copy(
                githubToken = app.settings.githubToken,
                githubRepo = app.settings.githubRepo,
                githubBranch = app.settings.githubBranch,
                message = if (app.github.isConfigured()) {
                    "حُفظت إعدادات البناء. المستودع: ${app.settings.githubRepo}"
                } else {
                    "حُفظ، لكن البناء يحتاج توكنًا ومستودعًا معًا."
                },
            )
        )
    }

    fun probeCloud() {
        _state.value = _state.value.copy(cloud = _state.value.cloud.copy(busy = true))
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val health = app.cloud.health()
            val status = if (health == null) {
                "تعذّر الوصول. تحقّق من الرابط ومن أن العامل منشور."
            } else {
                buildString {
                    append(if (health.ok) "متاح" else "استجابة غير سليمة")
                    append(" · المخزن: ${health.storage}")
                    if (health.storage == "memory") append(" (مؤقت)")
                    append(" · موديل مضبوط: ${if (health.modelConfigured) "نعم" else "لا"}")
                }
            }
            _state.value = _state.value.copy(
                cloud = _state.value.cloud.copy(busy = false, status = status),
            )
        }
    }

    fun pushToCloud() {
        _state.value = _state.value.copy(cloud = _state.value.cloud.copy(busy = true))
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val report = ai.djb.agent.core.SyncEngine(app.store, app.settings, app.cloud).sync()
            _state.value = _state.value.copy(
                cloud = _state.value.cloud.copy(
                    busy = false,
                    message = report.message,
                    // Refresh the two facts the screen shows. Without this the card would
                    // keep saying "never synced" after a successful sync, which is the
                    // precise kind of stale reassurance this app keeps having to fix.
                    lastSyncAt = app.settings.lastSyncAt(),
                    revision = report.rev,
                )
            )
        }
    }

    /**
     * Turning automatic sync off must cancel the scheduled work, not merely be remembered:
     * a switch that changes a boolean nobody reads is the same defect as a constant.
     */
    /** Loads the stored revisions on demand — the list is a network call, not state. */
    fun loadRevisions() {
        _state.value = _state.value.copy(cloud = _state.value.cloud.copy(revisionsLoading = true))
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val engine = ai.djb.agent.core.SyncEngine(app.store, app.settings, app.cloud)
            val list = engine.revisions()
            _state.value = _state.value.copy(
                cloud = _state.value.cloud.copy(
                    revisionsLoading = false,
                    revisionsLoaded = true,
                    revisions = list,
                    message = if (list.isEmpty() && app.cloud.isConfigured()) {
                        "لا نسخ محفوظة بعد. تُحفظ نسخة عند كل مزامنة ناجحة."
                    } else null,
                )
            )
        }
    }

    /**
     * Restoring is deliberately not destructive: it merges the old revision in and pushes
     * forward, so undoing a bad merge never costs the learning that came after it.
     */
    fun restoreRevision(rev: Int) {
        _state.value = _state.value.copy(
            cloud = _state.value.cloud.copy(busy = true, message = "استرجاع النسخة $rev…"),
        )
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val engine = ai.djb.agent.core.SyncEngine(app.store, app.settings, app.cloud)
            val report = engine.restore(rev)
            _state.value = _state.value.copy(
                cloud = _state.value.cloud.copy(
                    busy = false,
                    message = report.message,
                    lastSyncAt = app.settings.lastSyncAt(),
                    revision = report.rev,
                )
            )
            // The restored files change what other screens show, so re-read them.
            refreshSettings()
            refreshSoul()
            refreshLearning()
        }
    }

    fun toggleAutoSync(enabled: Boolean) {
        app.settings.autoSync = enabled
        runCatching { ai.djb.agent.services.TaskScheduler.scheduleSync(app, enabled) }
        _state.value = _state.value.copy(
            cloud = _state.value.cloud.copy(
                autoSync = enabled,
                message = if (enabled) "المزامنة التلقائية مفعّلة." else "المزامنة التلقائية متوقفة.",
            )
        )
    }

    fun refreshLearning() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val stats = app.training.stats()
            _state.value = _state.value.copy(
                learning = _state.value.learning.copy(
                    autoLearn = app.settings.autoLearn,
                    lessons = app.lessons.lessons().takeLast(12).map { it.text },
                    examples = stats.optInt("examples"),
                    avgSteps = stats.optDouble("avg_steps"),
                )
            )
        }
    }

    fun learnLesson() {
        _state.value = _state.value.copy(learning = _state.value.learning.copy(busy = true))
        viewModelScope.launch {
            val lesson = app.lessons.learnFromLastRun()
            _state.value = _state.value.copy(
                learning = _state.value.learning.copy(
                    busy = false,
                    message = lesson?.let { "درس جديد: ${it.text}" }
                        ?: "لم أستخرج درسًا — المهمة الأخيرة قصيرة أو لا يوجد سجل.",
                )
            )
            refreshLearning()
        }
    }

    /** Exports fine-tuning JSONL and offers the share sheet. */
    fun exportTraining(limit: Int = 200) {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val examples = app.training.examples().takeLast(limit)
            if (examples.isEmpty()) {
                _state.value = _state.value.copy(
                    learning = _state.value.learning.copy(message = "لا أمثلة صالحة بعد.")
                )
                return@launch
            }
            val dir = java.io.File(app.cacheDir, "training").apply { mkdirs() }
            val file = java.io.File(dir, "djb-training.jsonl")
            file.writeText(app.training.toJsonl(examples, app.settings.agentName))

            withContext(kotlinx.coroutines.Dispatchers.Main) {
                val uri = androidx.core.content.FileProvider.getUriForFile(app, "ai.djb.agent.files", file)
                val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                    type = "application/jsonl"
                    putExtra(android.content.Intent.EXTRA_STREAM, uri)
                    addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                app.startActivity(
                    android.content.Intent.createChooser(intent, "مشاركة بيانات التدريب").apply {
                        addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                )
                _state.value = _state.value.copy(
                    learning = _state.value.learning.copy(
                        message = "جاهز: ${examples.size} مثالًا (${file.length() / 1024} كيلوبايت)",
                    )
                )
            }
            refreshLearning()
        }
    }

    fun clearLessons() {
        app.lessons.clear()
        refreshLearning()
    }

    fun refreshGrowth() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val a = app.growth.assess()
            val goal = ai.djb.agent.core.GrowthEngine.GRADUATE_MIN_RUNS.toFloat()
            val runProgress = (a.totalRuns / goal).coerceIn(0f, 1f)
            val reliabilityProgress = (a.reliability / ai.djb.agent.core.GrowthEngine.GRADUATE_MIN_RELIABILITY)
                .coerceIn(0f, 1f)
            _state.value = _state.value.copy(
                growth = _state.value.growth.copy(
                    autonomy = app.settings.autonomy.name,
                    skills = a.totalSkills,
                    runs = a.totalRuns,
                    reliability = a.reliability,
                    healthy = a.healthy,
                    failing = a.failing.map { "${it.name} (${(it.reliability * 100).toInt()}% من ${it.runs})" },
                    retired = a.retired.map { it.name },
                    evidence = a.evidence,
                    canGraduate = a.suggestedAutonomy != app.settings.autonomy &&
                        a.suggestedAutonomy.ordinal == app.settings.autonomy.ordinal + 1,
                    // The meter shows the weaker of the two requirements, because both
                    // must be met — showing the stronger one would overstate readiness.
                    progress = minOf(runProgress, reliabilityProgress),
                )
            )
        }
    }

    fun runGrowth(apply: Boolean) {
        _state.value = _state.value.copy(growth = _state.value.growth.copy(busy = true))
        viewModelScope.launch {
            val result = app.growth.grow(apply)
            _state.value = _state.value.copy(
                growth = _state.value.growth.copy(busy = false, message = result.note),
            )
            system(result.note)
            refreshGrowth()
        }
    }

    fun graduateSelf(apply: Boolean) {
        viewModelScope.launch {
            val outcome = app.growth.graduate(apply)
            val text = when {
                outcome.applied -> "ترقية الاستقلالية: ${outcome.from.name} ← ${outcome.to.name}"
                outcome.to != outcome.from -> "مؤهّل: ${outcome.from.name} ← ${outcome.to.name}"
                else -> "لا تغيير — ${outcome.why}"
            }
            _state.value = _state.value.copy(growth = _state.value.growth.copy(message = text))
            system(text)
            refreshGrowth()
        }
    }

    fun refreshUpgrade() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val st = app.upgrade.state()
            val versions = app.upgrade.history().map {
                UpgradeVersionView(it.id, it.label, it.createdAt, it.detail)
            }
            _state.value = _state.value.copy(
                upgradeState = _state.value.upgradeState.copy(
                    stableId = st.stableId,
                    candidateId = st.candidateId,
                    lastRollbackAt = st.lastRollbackAt,
                    lastRollbackReason = st.lastRollbackReason,
                    versions = versions,
                )
            )
        }
    }

    fun runHealthCheck() {
        viewModelScope.launch {
            val report = app.health.run()
            _state.value = _state.value.copy(
                upgradeState = _state.value.upgradeState.copy(
                    healthOk = report.ok,
                    healthSummary = report.summary(),
                )
            )
            refreshUpgrade()
        }
    }

    fun rollbackSelf(reason: String) {
        viewModelScope.launch {
            val ok = app.upgrade.rollback(reason)
            _state.value = _state.value.copy(
                selfCodeMessage = if (ok) "تمت الاستعادة إلى النسخة المستقرة." else "لا نسخة مستقرة محفوظة."
            )
            system(if (ok) "استعادة: $reason" else "لا نسخة مستقرة محفوظة.")
            refreshUpgrade()
        }
    }

    fun restoreVersion(id: String) {
        viewModelScope.launch {
            val ok = app.upgrade.restore(id)
            _state.value = _state.value.copy(
                selfCodeMessage = if (ok) "استُعيدت النسخة $id." else "تعذّرت استعادة $id.",
            )
            system(if (ok) "استعادة نسخة $id" else "فشل استعادة $id")
            refreshUpgrade()
        }
    }

    fun refreshSelfCode() {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            val miner = ai.djb.agent.core.PatternMiner(app.store)
            val patterns = miner.suggestions().map {
                PatternView(it.tools.joinToString(">"), it.tools, it.occurrences)
            }
            val patches = app.selfCode.listPatches().map { p ->
                PatchView(
                    id = p.id,
                    file = p.file,
                    reason = p.reason,
                    createdAt = p.createdAt,
                    applied = p.applied,
                    diff = app.selfCode.diffOf(p.id),
                )
            }
            val sources = app.selfCode.list().size
            _state.value = _state.value.copy(
                patterns = patterns,
                patches = patches,
                sourceCount = sources,
            )
        }
    }

    /** Turns a noticed pattern into a real skill, reusing the authoring path. */
    fun adoptPattern(pattern: PatternView) {
        viewModelScope.launch {
            val suggested = "auto_" + pattern.tools.last().removePrefix("adb_").take(24)
            val args = org.json.JSONObject().apply {
                put("name", suggested)
                put("approach", pattern.tools.joinToString(">"))
                put("description", "مهارة مستخرجة من ${pattern.occurrences} تشغيلات متشابهة.")
            }
            val registry = ai.djb.agent.core.ToolRegistryHolder.tools()
            val result = if (registry != null) {
                registry.invoke(
                    "mine_skill", args, ai.djb.agent.core.Autonomy.BALANCED,
                ) { _, _ -> true }
            } else {
                "ERROR: السجل غير جاهز."
            }
            _state.value = _state.value.copy(selfCodeMessage = result)
            refreshSelfCode()
            system(result)
        }
    }

    /** Shares a patch's diff file so it can be applied to the repository. */
    fun exportPatch(id: String) {
        val diff = app.selfCode.diffOf(id) ?: run {
            _state.value = _state.value.copy(selfCodeMessage = "الرقعة غير موجودة.")
            return
        }
        val file = java.io.File(app.cacheDir, "patches/$id.diff").apply {
            parentFile?.mkdirs()
            writeText(diff)
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(app, "ai.djb.agent.files", file)
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "text/x-diff"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(
            android.content.Intent.createChooser(intent, "مشاركة الرقعة").apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
        app.selfCode.markApplied(id)
    }

    fun refreshBackupCounts() {
        _state.value = _state.value.copy(
            backupCounts = BackupCounts(
                skills = app.store.readSkills().size,
                memory = app.store.readMemory().size,
                rules = app.store.readRules().size,
                tasks = app.tasks.load().size,
                providers = app.providers.load().size,
            )
        )
    }

    fun exportBackup(includeKeys: Boolean) {
        _state.value = _state.value.copy(backupBusy = true)
        viewModelScope.launch {
            val result = runCatching { app.backup.exportToCache(includeKeys) }
            result.onSuccess { file ->
                _state.value = _state.value.copy(
                    backupBusy = false,
                    lastBackupPath = file.absolutePath,
                    backupMessage = "صُدّرت نسخة (${file.length() / 1024} كيلوبايت)" +
                        if (includeKeys) " — تحتوي مفاتيح API." else " — بلا مفاتيح.",
                )
                system("نسخة احتياطية: ${file.absolutePath}")
            }.onFailure { e ->
                _state.value = _state.value.copy(backupBusy = false, backupMessage = "فشل التصدير: ${e.message}")
            }
        }
    }

    /** Opens the system share sheet for the last exported file. */
    fun shareBackup() {
        val path = _state.value.lastBackupPath ?: return
        val file = java.io.File(path)
        if (!file.exists()) {
            _state.value = _state.value.copy(backupMessage = "الملف لم يعد موجودًا، أعد التصدير.")
            return
        }
        val uri = androidx.core.content.FileProvider.getUriForFile(
            app, "ai.djb.agent.files", file,
        )
        val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
            type = "application/json"
            putExtra(android.content.Intent.EXTRA_STREAM, uri)
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        app.startActivity(
            android.content.Intent.createChooser(intent, "مشاركة النسخة").apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
        )
    }

    fun importBackup(uri: android.net.Uri) {
        _state.value = _state.value.copy(backupBusy = true)
        viewModelScope.launch {
            val doc = app.backup.readFrom(uri)
            if (doc == null) {
                _state.value = _state.value.copy(backupBusy = false, backupMessage = "تعذّرت قراءة الملف.")
                return@launch
            }
            val result = app.backup.import(doc)
            refreshBackupCounts()
            _state.value = _state.value.copy(backupBusy = false, backupMessage = result.message)
            system(result.message)
        }
    }

    fun adbReadScreen() {
        _state.value = _state.value.copy(adbBusy = true)
        viewModelScope.launch {
            val nodes = app.adb.describeScreenViaAdb()
            val text = if (nodes.isEmpty()) {
                "لا عناصر مقروءة (شاشة مقفلة أو تطبيق محمي)."
            } else {
                "(${nodes.size} عنصرًا)\n" + nodes.take(40).joinToString("\n") { it.describe() }
            }
            _state.value = _state.value.copy(adbBusy = false, adbResult = text)
            system(text.take(600))
        }
    }

    fun adbScreenshot() {
        _state.value = _state.value.copy(adbBusy = true)
        viewModelScope.launch {
            val path = app.adb.screenshot(java.io.File(app.filesDir, "agent/screens"))
            _state.value = _state.value.copy(
                adbBusy = false,
                adbResult = path?.let { "حُفظت اللقطة: $it" } ?: "تعذّر التقاط اللقطة.",
            )
            system(path?.let { "لقطة محفوظة: $it" } ?: "فشل التقاط اللقطة.")
        }
    }

    fun adbSavePort(host: String, port: Int) {
        val cfg = app.adb.config()
        app.adb.saveConfig(cfg.copy(host = host, port = port))
        system("حُفظ هدف ADB: $host:$port")
    }

    fun adbOpenWirelessSettings() {
        val intent = android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
        runCatching { app.startActivity(intent) }
            .onFailure { system("افتح الإعدادات ← خيارات المطوّر ← التصحيح اللاسلكي يدويًا.") }
    }

    fun skills(): List<ai.djb.agent.core.Skill> = app.store.readSkills()
    fun memory(): Map<String, String> = app.store.readMemory()
    fun rules(): List<String> = app.store.readRules()
    fun logs(): List<String> = app.store.readLog(300)

    fun clearLog() = app.store.clearLog()

    override fun onCleared() {
        super.onCleared()
        app.bus.emit(AgentEvent.RunningChanged(false))
        // A recogniser left alive keeps the microphone open after the screen is gone,
        // which any user would reasonably read as spyware. Release both engines here.
        app.voice.stopListening()
        app.voice.stopSpeaking()
    }
}
