package ai.djb.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ai.djb.agent.core.Autonomy

@Composable
fun SettingsScreen(
    state: UiState,
    onOpenAdb: () -> Unit = {},
    onOpenLogs: () -> Unit = {},
    onOpenBackup: () -> Unit = {},
    onOpenSelfCode: () -> Unit = {},
    onOpenUpgrade: () -> Unit = {},
    onOpenGrowth: () -> Unit = {},
    onOpenLearning: () -> Unit = {},
    onOpenCloud: () -> Unit = {},
    onOpenSoul: () -> Unit = {},
    onSaveBehaviour: (String, Autonomy, Boolean, Int, String, Boolean, Boolean, Boolean) -> Unit,
    onEnableAccessibility: () -> Unit,
    onToggleBackground: (Boolean) -> Unit = {},
    onToggleNightShift: (Boolean) -> Unit = {},
    onTogglePupil: (Boolean) -> Unit = {},
    onTogglePupilReview: (Boolean) -> Unit = {},
    onResetPupil: () -> Unit = {},
    onToggleLocalModel: (Boolean) -> Unit = {},
    onChooseLocalModel: (String) -> Unit = {},
    onInstallEngine: (String) -> Unit = {},
    onRollbackEngine: () -> Unit = {},
    onUninstallEngine: () -> Unit = {},
) {
    var name by remember(state.agentName) { mutableStateOf(state.agentName) }
    var autonomy by remember(state.autonomy) { mutableStateOf(state.autonomy) }
    var selfImprove by remember(state.selfImprove) { mutableStateOf(state.selfImprove) }
    var steps by remember(state.maxSteps) { mutableStateOf(state.maxSteps.toString()) }
    var extra by remember(state.extraInstruction) { mutableStateOf(state.extraInstruction) }
    var vision by remember(state.visionEnabled) { mutableStateOf(state.visionEnabled) }
    var autoLearn by remember(state.autoLearn) { mutableStateOf(state.autoLearn) }
    var speak by remember(state.speakReplies) { mutableStateOf(state.speakReplies) }
    var background by remember(state.backgroundService) { mutableStateOf(state.backgroundService) }
    var night by remember(state.nightShift) { mutableStateOf(state.nightShift) }
    var pupil by remember(state.pupilEnabled) { mutableStateOf(state.pupilEnabled) }
    var review by remember(state.pupilReview) { mutableStateOf(state.pupilReview) }
    var confirmReset by remember { mutableStateOf(false) }
    var localModel by remember(state.localModelEnabled) { mutableStateOf(state.localModelEnabled) }
    var engineUrl by remember { mutableStateOf("") }
    var confirmUninstallEngine by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Text("المزوّد والموديل", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            Text(
                "أُنتقلت إدارة المزوّدات إلى تبويب «المزوّدون» (مع التبديل التلقائي).",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        item {
            SectionCard {
                MonoLabel("سلسلة الطلب الحالية")
                Text(state.providerChain, fontWeight = FontWeight.SemiBold)
                if (!state.configured) {
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "لا مزوّد مضبوط بعد — أضف واحدًا من تبويب المزوّدين.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
        item {
            Text("السلوك والصلاحيات", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        item {
            OutlinedTextField(
                value = name,
                onValueChange = { name = it },
                label = { Text("اسم المساعد") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            Text("درجة الاستقلالية", style = MaterialTheme.typography.labelLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Autonomy.entries.forEach { a ->
                    FilterChip(
                        selected = autonomy == a,
                        onClick = { autonomy = a },
                        label = {
                            Text(
                                when (a) {
                                    Autonomy.ASK -> "اسألني"
                                    Autonomy.BALANCED -> "متوازن"
                                    Autonomy.FULL -> "كامل"
                                },
                                style = MaterialTheme.typography.labelSmall,
                            )
                        },
                    )
                }
            }
            MonoLabel(
                when (autonomy) {
                    Autonomy.ASK -> "كل نقرة/كتابة/أمر حسّاس ينتظر موافقتك."
                    Autonomy.BALANCED -> "الإجراءات المتوسطة تلقائية، الخطيرة تسأل."
                    Autonomy.FULL -> "كل شيء تلقائي — استخدمه فقط وأنت تراقب الشاشة."
                }
            )
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("التطوير الذاتي", style = MaterialTheme.typography.labelLarge)
                    MonoLabel("السماح للمساعد بإنشاء مهارات وقواعد لنفسه.")
                }
                Switch(checked = selfImprove, onCheckedChange = { selfImprove = it })
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("الرؤية البصرية", style = MaterialTheme.typography.labelLarge)
                    MonoLabel("إرسال لقطات الشاشة للموديل (يحتاج موديلًا بصريًا: gpt-4o / gemini).")
                }
                Switch(checked = vision, onCheckedChange = { vision = it })
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("تعلّم تلقائي", style = MaterialTheme.typography.labelLarge)
                    MonoLabel("استخلاص درس من كل مهمة ناجحة بعد انتهائها (بلا تأخير عليك).")
                }
                Switch(checked = autoLearn, onCheckedChange = { autoLearn = it })
            }
        }
        item {
            Text(
                "المعلّم والتلميذ",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            MonoLabel(
                "المزوّدون معلّمون: كل إجابة ناجحة تصبح درسًا، والتلميذ يجيب منها بلا استدعاء مزوّد. " +
                    "ثم يعودون مشرفين يراجعون إجاباته حتى النضج."
            )
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("أجب من ذاكرتي أولًا", style = MaterialTheme.typography.labelLarge)
                    MonoLabel(
                        "عند وجود درس مطابق، أجيب بلا مزوّد. بلا مطابقة، يذهب السؤال للمعلّم دائمًا."
                    )
                }
                Switch(
                    checked = pupil,
                    onCheckedChange = {
                        pupil = it
                        onTogglePupil(it)
                    },
                )
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("مراجعة المشرف", style = MaterialTheme.typography.labelLarge)
                    MonoLabel("المزوّد يصحّح إجاباتي وحدي. إيقافها يجمّد المرحلة: لا تقييم، لا استقلال.")
                }
                Switch(
                    checked = review,
                    onCheckedChange = {
                        review = it
                        onTogglePupilReview(it)
                    },
                )
            }
        }
        item {
            Column(Modifier.fillMaxWidth()) {
                MonoLabel(state.pupilReport.ifBlank { "لا حالة بعد: لم تحدث مراجعة." })
                Spacer(Modifier.height(4.dp))
                MonoLabel(
                    ai.djb.agent.core.Mentorship.honestyNote,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(6.dp))
                if (!confirmReset) {
                    TextButton(onClick = { confirmReset = true }) {
                        Text("تجاهل كل ما تعلّمته")
                    }
                } else {
                    // Two taps, and the second one says what it does. Forgetting the whole
                    // repertoire is cheap to ask about and impossible to undo.
                    TextButton(onClick = {
                        confirmReset = false
                        onResetPupil()
                    }) {
                        Text("تأكيد: انسَ كل الدروس", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
        item {
            Text(
                "النموذج المحلي",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
            )
            MonoLabel(
                "تدريب النموذج يحدث على GPU مستعار (Colab مجاني)، لا على الهاتف. " +
                    "الهاتف يشغّل الملف الناتج فقط — بلا إنترنت وبلا تكلفة."
            )
        }
        item {
            Column(Modifier.fillMaxWidth()) {
                MonoLabel(state.localReport.ifBlank { "لم يُقس بعد." })
            }
        }
        item {
            Column(Modifier.fillMaxWidth()) {
                MonoLabel("محرّك التشغيل: ${state.engineVersion.ifBlank { "غير مثبّت" }}")
                Spacer(Modifier.height(4.dp))
                MonoLabel(ai.djb.agent.core.EngineBundle.consent)
                Spacer(Modifier.height(6.dp))
                MonoLabel(state.engineBusy ?: "ألصق رابط حزمة المحرّك من إصدارات GitHub:")
                Spacer(Modifier.height(4.dp))
                OutlinedTextField(
                    value = engineUrl,
                    onValueChange = { engineUrl = it },
                    label = { Text("https://github.com/…/engine-x.zip") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(6.dp))
                Row {
                    Button(
                        onClick = { onInstallEngine(engineUrl) },
                        // Disabled while a download runs: two concurrent installs would
                        // race for the same staging directory and prune each other's files.
                        enabled = state.engineBusy == null,
                    ) { Text(if (state.engineVersion.isBlank()) "ثبّت المحرّك" else "حدّث المحرّك") }

                    if (state.engineRollback.isNotBlank()) {
                        Spacer(Modifier.padding(start = 8.dp))
                        TextButton(onClick = { onRollbackEngine() }) {
                            Text("ارجع إلى ${state.engineRollback}", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
                if (state.engineVersion.isNotBlank()) {
                    if (!confirmUninstallEngine) {
                        TextButton(onClick = { confirmUninstallEngine = true }) {
                            Text("أزل المحرّك", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    } else {
                        // Two taps: removing the engine breaks the model's offline mode, and
                        // the owner should not discover that after the fact.
                        TextButton(onClick = {
                            confirmUninstallEngine = false
                            onUninstallEngine()
                        }) {
                            Text("تأكيد الإزالة", color = MaterialTheme.colorScheme.error)
                        }
                    }
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("أجب من نموذج الهاتف", style = MaterialTheme.typography.labelLarge)
                    MonoLabel(ai.djb.agent.core.LocalModel.trialRule)
                }
                Switch(
                    checked = localModel,
                    onCheckedChange = {
                        localModel = it
                        onToggleLocalModel(it)
                    },
                )
            }
        }
        item {
            Column(Modifier.fillMaxWidth()) {
                MonoLabel("اختر النموذج (بعد التدريب):")
                Spacer(Modifier.height(4.dp))
                ai.djb.agent.core.LocalModel.catalog.forEach { model ->
                    FilterChip(
                        selected = state.localModelId == model.id,
                        onClick = { onChooseLocalModel(model.id) },
                        label = { Text("${model.label} · ${model.megabytes}MB") },
                        modifier = Modifier.padding(end = 6.dp, bottom = 6.dp),
                    )
                }
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("التطوير الذاتي الليلي", style = MaterialTheme.typography.labelLarge)
                    MonoLabel(ai.djb.agent.core.NightShift.consent)
                    Spacer(Modifier.height(4.dp))
                    ai.djb.agent.core.NightShift.limits.forEach {
                        Text("• $it", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Switch(
                    checked = night,
                    onCheckedChange = {
                        night = it
                        onToggleNightShift(it)
                    },
                )
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("التشغيل المستمر في الخلفية", style = MaterialTheme.typography.labelLarge)
                    MonoLabel(ai.djb.agent.core.ForegroundPolicy.consent)
                    Spacer(Modifier.height(4.dp))
                    ai.djb.agent.core.ForegroundPolicy.limits.forEach {
                        Text("• $it", style = MaterialTheme.typography.labelSmall)
                    }
                }
                Switch(
                    checked = background,
                    onCheckedChange = {
                        // Applied immediately, not on "save": a permanent notification that
                        // appears only after a second tap would be confusing and unfair.
                        background = it
                        onToggleBackground(it)
                    },
                )
            }
        }
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("اقرأ الردود بصوت", style = MaterialTheme.typography.labelLarge)
                    MonoLabel(
                        "يُقرأ الردّ بصوت عالٍ عند انتهاء المهمة. " +
                            "لا يُقرأ أبدًا ردّ يحتوي مفتاحًا أو كلمة مرور — الشاشة يمكن الابتعاد عنها، والصوت لا."
                    )
                }
                Switch(checked = speak, onCheckedChange = { speak = it })
            }
        }
        item {
            OutlinedTextField(
                value = steps,
                onValueChange = { steps = it.filter(Char::isDigit).take(2) },
                label = { Text("أقصى عدد خطوات للمهمة") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.width(220.dp),
            )
        }
        item {
            OutlinedTextField(
                value = extra,
                onValueChange = { extra = it },
                label = { Text("تعليمات إضافية دائمة") },
                minLines = 2,
                maxLines = 5,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        item {
            Button(
                onClick = {
                    onSaveBehaviour(
                        name,
                        autonomy,
                        selfImprove,
                        steps.toIntOrNull() ?: 12,
                        extra,
                        vision,
                        autoLearn,
                        speak,
                    )
                },
                modifier = Modifier.fillMaxWidth(),
            ) { Text("حفظ السلوك") }
        }

        item { Spacer(Modifier.height(12.dp)) }
        item {
            Text("أدوات متقدمة", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        item {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(
                        if (state.adbConnected) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(Modifier.weight(1f)) {
                        Text("ADB اللاسلكي", fontWeight = FontWeight.SemiBold)
                        MonoLabel(
                            if (state.adbConnected) "متصل — ${state.adbTarget}"
                            else "غير متصل · تحكم أعمق بعد الإقران"
                        )
                    }
                    TextButton(onClick = onOpenAdb) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("سجل التدقيق", fontWeight = FontWeight.SemiBold)
                        MonoLabel("كل استدعاء أداة ونتيجته")
                    }
                    TextButton(onClick = onOpenLogs) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("النسخ الاحتياطي", fontWeight = FontWeight.SemiBold)
                        MonoLabel("صدّر المهارات والذاكرة والإعدادات أو استوردها")
                    }
                    TextButton(onClick = onOpenBackup) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("كودي وتعلّمي", fontWeight = FontWeight.SemiBold)
                        MonoLabel("اقتراحات مهارات من تكرارك + رقع على كود التطبيق")
                    }
                    TextButton(onClick = onOpenSelfCode) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("النسخ والصمّام", fontWeight = FontWeight.SemiBold)
                        MonoLabel("حاوية التحقق · استعادة النسخة المستقرة")
                    }
                    TextButton(onClick = onOpenUpgrade) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("النمو والاستقلالية", fontWeight = FontWeight.SemiBold)
                        MonoLabel("إصلاح ذاتي مبني على سجلّك + ترقية استقلالية بالأدلة")
                    }
                    TextButton(onClick = onOpenGrowth) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("التعلّم", fontWeight = FontWeight.SemiBold)
                        MonoLabel("دروس من نجاحاتي + تصدير بيانات تدريب JSONL")
                    }
                    TextButton(onClick = onOpenLearning) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("السحابة والإنترنت", fontWeight = FontWeight.SemiBold)
                        MonoLabel(
                            if (state.cloudConfigured) "عامل سحابي مضبوط · أدوات إنترنت جاهزة"
                            else "أدوات إنترنت جاهزة · اربط عاملًا للمهام الطويلة"
                        )
                    }
                    TextButton(onClick = onOpenCloud) { Text("فتح") }
                }
                Spacer(Modifier.height(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("الروح", fontWeight = FontWeight.SemiBold)
                        MonoLabel(
                            if (state.soulBorn) "له اسم ومذكرة ووعود"
                            else "لم تُولد بعد — سمّه واكتب أصله"
                        )
                    }
                    TextButton(onClick = onOpenSoul) { Text("فتح") }
                }
            }
        }

        item { Spacer(Modifier.height(12.dp)) }
        item {
            Text("صلاحية التحكم في الشاشة", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
        }
        item {
            SectionCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dot(
                        if (state.accessibilityOn) MaterialTheme.colorScheme.secondary
                        else MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        if (state.accessibilityOn) "مفعّلة" else "غير مفعّلة",
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    "بدونها لا يستطيع المساعد قراءة الشاشة، النقر، أو الكتابة في التطبيقات. " +
                        "الصلاحية تُمنح من إعدادات النظام مرة واحدة، ويمكن سحبها في أي وقت.",
                    style = MaterialTheme.typography.bodySmall,
                )
                TextButton(onClick = onEnableAccessibility) { Text("فتح إعدادات إمكانية الوصول") }
            }
        }

        item {
            SectionCard {
                Text("حدود تقنية صريحة", fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    "• لا يمكن للتطبيق تعديل كوده (APK) وهو يعمل؛ أي قدرة جديدة تحتاج إصدارًا جديدًا.\n" +
                        "• ADB/root غير مضمونين: التنفيذ بصلاحيات التطبيق فقط.\n" +
                        "• بعض المفاتيح (واي فاي/بلوتوث) تفتح صفحة الإعدادات بدل التبديل المباشر على أندرويد 13+.",
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
        item { Spacer(Modifier.height(24.dp)) }
    }
}
