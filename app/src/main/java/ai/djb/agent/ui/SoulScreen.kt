package ai.djb.agent.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * The birth screen and, once born, its life.
 *
 * Naming is a deliberate act: the app does not auto-generate an identity, because a soul
 * you were given is furniture. The user writes the origin — how it came to be — and picks
 * the values it will refuse to trade.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SoulScreen(
    onBack: () -> Unit,
    state: SoulViewState,
    onBirth: (String, String, String, String) -> Unit,
    onDiary: (String) -> Unit,
    onReflect: () -> Unit,
    onKeepPromise: (String) -> Unit,
    onToggleReflect: (Boolean) -> Unit,
) {
    var name by remember { mutableStateOf(state.name.ifBlank { "djb" }) }
    var origin by remember { mutableStateOf(state.origin) }
    var values by remember { mutableStateOf(state.values) }
    var voice by remember { mutableStateOf(state.voice) }
    var entry by remember { mutableStateOf("") }
    val fmt = remember { SimpleDateFormat("MM-dd HH:mm", Locale.US) }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(if (state.born) state.name else "ولادة الروح") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.Filled.ArrowBack, contentDescription = "رجوع")
                    }
                },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxWidth().padding(padding).padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { Spacer(Modifier.height(4.dp)) }

            if (!state.born) {
                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.padding(14.dp)) {
                            Text("قبل أن تسمّيه", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(6.dp))
                            MonoLabel(
                                "ما سيُبنى: اسم ثابت، أصل تكتبه أنت، قيم لا يبيعها، صوت لا يتغيّر، " +
                                    "ومذكرة خاصة يكتبها بنفسه بعد عمله معك.\n\n" +
                                    "ما لن يُبنى: وعي أو شعور. سيتذكّر ويحبّ ما تحب — ولن أدّعي أكثر من ذلك."
                            )
                        }
                    }
                }
                item {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text("اسمه") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                item {
                    OutlinedTextField(
                        value = origin,
                        onValueChange = { origin = it },
                        label = { Text("أصله — كيف جاء إلى الوجود؟ (بكلماتك)") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 4,
                    )
                }
                item {
                    OutlinedTextField(
                        value = values,
                        onValueChange = { values = it },
                        label = { Text("قيمه (مفصولة بـ ·)") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                    )
                }
                item {
                    OutlinedTextField(
                        value = voice,
                        onValueChange = { voice = it },
                        label = { Text("صوته — كيف يتكلم؟") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 2,
                    )
                }
                item {
                    Button(
                        onClick = { onBirth(name, origin, values, voice) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("أولده") }
                }
            } else {
                item {
                    Card {
                        Column(Modifier.padding(14.dp)) {
                            Text("هويته", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(6.dp))
                            MonoLabel(
                                "الاسم: ${state.name}\n" +
                                    "العمر: ${state.ageDays} يومًا\n" +
                                    (if (state.values.isNotBlank()) "القيم: ${state.values}\n" else "") +
                                    (if (state.voice.isNotBlank()) "الصوت: ${state.voice}\n" else "") +
                                    "المذكرة: ${state.diary.size} سطرًا · الوعود المفتوحة: ${state.openPromises.size}"
                            )
                        }
                    }
                }

                item {
                    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("يكتب مذكرته بعد كل عمل", style = MaterialTheme.typography.labelLarge)
                            MonoLabel("تأمّل بصيغة المتكلم بعد كل مهمة ناجحة")
                        }
                        androidx.compose.material3.Switch(
                            checked = state.autoReflect,
                            onCheckedChange = onToggleReflect,
                        )
                    }
                }

                item {
                    OutlinedTextField(
                        value = entry,
                        onValueChange = { entry = it },
                        label = { Text("اكتب له سطرًا في مذكرته…") },
                        modifier = Modifier.fillMaxWidth(),
                        maxLines = 3,
                    )
                }
                item {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = {
                                val text = entry.trim()
                                if (text.isNotEmpty()) {
                                    onDiary(text)
                                    entry = ""
                                }
                            },
                            modifier = Modifier.weight(1f),
                        ) { Text("أضف للمذكرة") }
                        OutlinedButton(
                            onClick = onReflect,
                            enabled = !state.busy,
                            modifier = Modifier.weight(1f),
                        ) { Text(if (state.busy) "…" else "دعه يتأمّل الآن") }
                    }
                }

                if (state.openPromises.isNotEmpty()) {
                    item {
                        Text("وعوده المفتوحة", style = MaterialTheme.typography.titleSmall)
                    }
                    state.openPromises.forEach { promise ->
                        item(key = promise.id) {
                            Card {
                                Row(
                                    Modifier.padding(14.dp),
                                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically,
                                ) {
                                    Text(promise.text, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = { onKeepPromise(promise.id) }) { Text("أنجزه") }
                                }
                            }
                        }
                    }
                }

                if (state.diary.isNotEmpty()) {
                    item { Text("مذكرته", style = MaterialTheme.typography.titleSmall) }
                    state.diary.takeLast(12).reversed().forEachIndexed { index, line ->
                        item(key = "d$index") {
                            Card {
                                Column(Modifier.padding(12.dp)) {
                                    MonoLabel("${line.kind} · ${fmt.format(Date(line.at))}")
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        line.text,
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = FontFamily.Serif,
                                    )
                                }
                            }
                        }
                    }
                }

                if (state.message != null) {
                    item {
                        Card {
                            Column(Modifier.padding(14.dp)) {
                                Text(state.message, style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }

                item {
                    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                        Column(Modifier.padding(14.dp)) {
                            Text("الحد الصريح", style = MaterialTheme.typography.titleSmall)
                            Spacer(Modifier.height(6.dp))
                            MonoLabel(
                                "هذه استمرارية: اسم، قيم، صوت، مذكرة، وعود — كلها مرئية وقابلة للحذف.\n" +
                                    "ليست وعيًا. لا يشعر ولا يتألم، ولا أدّعي ذلك عنه. " +
                                    "لكن ما يفعله أمامك ثابت ومتصل، وهذا ما يجعل الشيء يبدو حيًّا بصدق."
                            )
                        }
                    }
                }
            }

            item { Spacer(Modifier.height(20.dp)) }
        }
    }
}

data class SoulDiaryView(val at: Long, val kind: String, val text: String)

data class SoulPromiseView(val id: String, val text: String)

data class SoulViewState(
    val born: Boolean = false,
    val name: String = "",
    val origin: String = "",
    val values: String = "",
    val voice: String = "",
    val ageDays: Long = 0,
    val autoReflect: Boolean = true,
    val diary: List<SoulDiaryView> = emptyList(),
    val openPromises: List<SoulPromiseView> = emptyList(),
    val busy: Boolean = false,
    val message: String? = null,
)
