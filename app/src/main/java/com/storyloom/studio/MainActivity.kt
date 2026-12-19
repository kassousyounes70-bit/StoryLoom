package com.storyloom.studio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import kotlin.concurrent.thread

private val ObsidianBg = Color(0xFF110D1E)
private val CardBg = Color(0xFF1D152E)
private val GoldAccent = Color(0xFFEECE78)
private val CyanGlow = Color(0xFF76E0F0)
private val CreamText = Color(0xFFF6EDDA)
private val MutedText = Color(0xFFB3A9C4)
private val ErrorRed = Color(0xFFFF7B7B)
private val OkGreen = Color(0xFF8BE28B)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
                StoryLoomApp()
            }
        }
    }
}

private fun readAssetText(context: Context, path: String): String? {
    return try {
        context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }
}

private fun buildFullSkillPrompt(context: Context, styleId: String): String {
    val skillMd = readAssetText(context, "styles/$styleId/SKILL.md") ?: ""
    val schemaV2 = readAssetText(context, "styles/$styleId/references/story_schema_v2.md")
        ?: readAssetText(context, "styles/$styleId/references/story_schema.md")
        ?: ""
    val exampleJson = readAssetText(context, "styles/$styleId/examples/the_last_night_v2.json") ?: ""
    return buildString {
        if (skillMd.isNotBlank()) {
            appendLine(skillMd.trim())
            appendLine()
        }
        if (schemaV2.isNotBlank()) {
            appendLine("---")
            appendLine(schemaV2.trim())
            appendLine()
        }
        if (exampleJson.isNotBlank()) {
            appendLine("---")
            appendLine("مثال مرجعي لملف story_v2.json:")
            appendLine("```json")
            appendLine(exampleJson.trim())
            appendLine("```")
        }
    }.trim()
}

private fun copyToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "تم نسخ $label", Toast.LENGTH_SHORT).show()
}

private fun shareText(context: Context, title: String, text: String) {
    val intent = Intent(Intent.ACTION_SEND).apply {
        type = "text/plain"
        putExtra(Intent.EXTRA_SUBJECT, title)
        putExtra(Intent.EXTRA_TEXT, text)
    }
    context.startActivity(Intent.createChooser(intent, "مشاركة المهارة"))
}

private fun openVideo(context: Context, uri: Uri) {
    try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "video/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "تشغيل الفيديو"))
    } catch (_: Exception) {
        Toast.makeText(context, "الفيديو محفوظ في مجلد Movies/StoryLoom", Toast.LENGTH_LONG).show()
    }
}

private fun shareVideo(context: Context, uri: Uri) {
    try {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "video/mp4"
            putExtra(Intent.EXTRA_STREAM, uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "مشاركة الفيديو"))
    } catch (_: Exception) {
        Toast.makeText(context, "تعذّرت مشاركة الفيديو، يمكنك العثور عليه في Movies/StoryLoom", Toast.LENGTH_LONG).show()
    }
}

private fun validateStoryJson(raw: String): String? {
    if (raw.isBlank()) return "ألصق أو استورد ملف JSON أولاً."
    return try {
        val obj = JSONObject(raw)
        val hasV2 = obj.has("scenes") && obj.optJSONArray("scenes")?.length() ?: 0 > 0
        val hasV1 = obj.has("puppets")
        if (!hasV2 && !hasV1) {
            "الملف صالح كـ JSON لكنه لا يحتوي على قسم scenes (الإصدار v2.0)."
        } else {
            null
        }
    } catch (e: Exception) {
        "صيغة JSON غير صحيحة: ${e.message ?: "تحقق من الأقواس والفواصل"}"
    }
}

@Composable
fun StoryLoomApp() {
    val context = LocalContext.current
    val styles = remember { ManifestLoader.load(context) }
    var selected by remember { mutableStateOf<StylePack?>(null) }

    Surface(modifier = Modifier.fillMaxSize(), color = ObsidianBg) {
        if (selected == null) {
            GalleryScreen(styles = styles, onSelect = { selected = it })
        } else {
            StyleDetailScreen(style = selected!!, onBack = { selected = null })
        }
    }
}

@Composable
fun GalleryScreen(styles: List<StylePack>, onSelect: (StylePack) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .padding(20.dp)
    ) {
        Text(
            text = "StoryLoom",
            color = GoldAccent,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "اختر أسلوب التحريك للبدء (يعمل بدون إنترنت)",
            color = MutedText,
            fontSize = 14.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 20.dp)
        )

        if (styles.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.4f))
            ) {
                Text(
                    text = "لم يتم العثور على حزم أساليب مدمجة. تأكد من تشغيل خط البناء unpack_styles.py.",
                    color = CreamText,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(styles) { style ->
                    StyleCard(style = style, onClick = { onSelect(style) })
                }
            }
        }
    }
}

@Composable
fun StyleCard(style: StylePack, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.6f))
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = style.name,
                    color = GoldAccent,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Surface(
                    color = CyanGlow.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text(
                        text = "v${style.version}",
                        color = CyanGlow,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = style.description,
                color = CreamText,
                fontSize = 14.sp,
                lineHeight = 21.sp
            )
        }
    }
}

@Composable
fun StyleDetailScreen(style: StylePack, onBack: () -> Unit) {
    val context = LocalContext.current
    val scroll = rememberScrollState()

    var showSkillPanel by remember { mutableStateOf(true) }
    var jsonInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var isRendering by remember { mutableStateOf(false) }
    var progressPct by remember { mutableIntStateOf(0) }
    var progressLabel by remember { mutableStateOf("") }
    var lastResult by remember { mutableStateOf<KaragozRenderer.RenderResult?>(null) }

    val jsonPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val text = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader(Charsets.UTF_8)
                    ?.use { it.readText() } ?: ""
                jsonInput = text
                val err = validateStoryJson(text)
                if (err == null) {
                    isError = false
                    statusMessage = "تم استيراد ملف JSON بنجاح."
                } else {
                    isError = true
                    statusMessage = err
                }
            } catch (e: Exception) {
                isError = true
                statusMessage = "تعذّرت قراءة الملف: ${e.message}"
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .verticalScroll(scroll)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack, enabled = !isRendering) {
            Text(text = "العودة إلى الأساليب ←", color = CyanGlow)
        }

        Text(
            text = style.name,
            color = GoldAccent,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "الإصدار v${style.version} — ${style.description}",
            color = CreamText,
            fontSize = 13.sp,
            lineHeight = 20.sp
        )

        Card(
            colors = CardDefaults.cardColors(containerColor = CardBg),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CyanGlow.copy(alpha = 0.45f))
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text(
                    text = "1) أرسل المهارة لأي نموذج ذكاء اصطناعي",
                    color = GoldAccent,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = "انسخ أو شارك ملف المهارة مع المخطط story_schema_v2.md، ثم اطلب قصتك ليعطيك ملف story_v2.json واحد.",
                    color = MutedText,
                    fontSize = 12.sp,
                    lineHeight = 18.sp
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val prompt = buildFullSkillPrompt(context, style.id)
                            if (prompt.isBlank()) {
                                isError = true
                                statusMessage = "ملف المهارة غير موجود داخل assets/styles/${style.id}/"
                            } else {
                                copyToClipboard(context, "ملف المهارة v${style.version}", prompt)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = ObsidianBg)
                    ) {
                        Text("نسخ المهارة", fontWeight = FontWeight.Bold)
                    }
                    OutlinedButton(
                        onClick = {
                            val prompt = buildFullSkillPrompt(context, style.id)
                            if (prompt.isBlank()) {
                                isError = true
                                statusMessage = "ملف المهارة غير موجود داخل assets/styles/${style.id}/"
                            } else {
                                shareText(context, "StoryLoom Skill - ${style.name}", prompt)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, CyanGlow)
                    ) {
                        Text("مشاركة", color = CyanGlow)
                    }
                }
            }
        }

        if (showSkillPanel) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.45f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "2) الصق أو استورد ملف story_v2.json",
                        color = GoldAccent,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = { jsonPicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                            modifier = Modifier.weight(1f),
                            enabled = !isRendering,
                            border = BorderStroke(1.dp, CyanGlow)
                        ) {
                            Text("استيراد ملف", color = CyanGlow, fontSize = 12.sp)
                        }
                        OutlinedButton(
                            onClick = {
                                val ex = readAssetText(context, "styles/${style.id}/examples/the_last_night_v2.json")
                                if (!ex.isNullOrBlank()) {
                                    jsonInput = ex
                                    isError = false
                                    statusMessage = "تم تحميل المثال المرجعي v2.0 (4 مشاهد)."
                                } else {
                                    isError = true
                                    statusMessage = "المثال المرجعي غير متوفر."
                                }
                            },
                            modifier = Modifier.weight(1f),
                            enabled = !isRendering,
                            border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.7f))
                        ) {
                            Text("تجربة المثال", color = GoldAccent, fontSize = 12.sp)
                        }
                    }

                    OutlinedTextField(
                        value = jsonInput,
                        onValueChange = { jsonInput = it },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(170.dp),
                        enabled = !isRendering,
                        placeholder = {
                            Text(
                                "ألصق هنا محتوى ملف story_v2.json...",
                                color = MutedText,
                                fontSize = 12.sp
                            )
                        },
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = CyanGlow,
                            unfocusedBorderColor = MutedText.copy(alpha = 0.4f),
                            focusedTextColor = CreamText,
                            unfocusedTextColor = CreamText
                        )
                    )

                    if (statusMessage != null) {
                        Text(
                            text = statusMessage!!,
                            color = if (isError) ErrorRed else OkGreen,
                            fontSize = 12.sp
                        )
                    }

                    if (isRendering) {
                        LinearProgressIndicator(
                            progress = { (progressPct / 100f).coerceIn(0f, 1f) },
                            modifier = Modifier.fillMaxWidth(),
                            color = GoldAccent,
                            trackColor = MutedText.copy(alpha = 0.25f)
                        )
                        Text(
                            text = "$progressPct% — $progressLabel",
                            color = CyanGlow,
                            fontSize = 12.sp
                        )
                    }

                    Button(
                        onClick = {
                            val err = validateStoryJson(jsonInput)
                            if (err != null) {
                                isError = true
                                statusMessage = err
                                return@Button
                            }
                            isRendering = true
                            isError = false
                            progressPct = 0
                            progressLabel = "جارٍ تجهيز المشاهد..."
                            statusMessage = null
                            lastResult = null

                            val payload = jsonInput
                            thread(name = "karagoz-render") {
                                try {
                                    val result = KaragozRenderer.render(
                                        context = context,
                                        storyJson = payload,
                                        onProgress = { pct, label ->
                                            (context as? ComponentActivity)?.runOnUiThread {
                                                progressPct = pct
                                                progressLabel = label
                                            }
                                        }
                                    )
                                    (context as? ComponentActivity)?.runOnUiThread {
                                        isRendering = false
                                        progressPct = 100
                                        lastResult = result
                                        isError = false
                                        statusMessage = "تم إنشاء الفيديو: ${result.fileName} (${result.width}x${result.height})"
                                    }
                                } catch (e: Exception) {
                                    (context as? ComponentActivity)?.runOnUiThread {
                                        isRendering = false
                                        isError = true
                                        statusMessage = "فشل التوليد: ${e.message ?: "خطأ غير معروف"}"
                                    }
                                }
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                        enabled = !isRendering,
                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = ObsidianBg)
                    ) {
                        Text(
                            if (isRendering) "جارٍ التوليد..." else "توليد الفيديو الآن (بدون إنترنت)",
                            fontWeight = FontWeight.Bold
                        )
                    }
                }
            }
        }

        if (lastResult != null) {
            val res = lastResult!!
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, OkGreen.copy(alpha = 0.6f))
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = "الفيديو جاهز",
                        color = OkGreen,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold
                    )
                    Text(
                        text = "${res.fileName} — ${res.durationSec.toInt()} ثانية",
                        color = CreamText,
                        fontSize = 12.sp
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { openVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = ObsidianBg)
                        ) {
                            Text("تشغيل", fontWeight = FontWeight.Bold)
                        }
                        OutlinedButton(
                            onClick = { shareVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, GoldAccent)
                        ) {
                            Text("مشاركة", color = GoldAccent)
                        }
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(16.dp))
    }
}
