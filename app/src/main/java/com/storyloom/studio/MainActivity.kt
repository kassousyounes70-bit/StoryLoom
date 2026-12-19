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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

private val ObsidianBg = Color(0xFF110D1E)
private val CardBg = Color(0xFF1D152E)
private val FieldBg = Color(0xFF140E22)
private val GoldAccent = Color(0xFFEECE78)
private val CyanGlow = Color(0xFF76E0F0)
private val CreamText = Color(0xFFF6EDDA)
private val MutedText = Color(0xFFB3A9C4)
private val ErrorRed = Color(0xFFFF7A7A)
private val SuccessGreen = Color(0xFF6BE5A0)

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
        context.assets.open(path).bufferedReader().use { it.readText() }
    } catch (_: Exception) {
        null
    }
}

private fun buildFullSkillPrompt(context: Context, styleId: String): String? {
    val skillMd = readAssetText(context, "styles/$styleId/SKILL.md") ?: return null
    val schemaMd = readAssetText(context, "styles/$styleId/references/story_schema.md")
    return buildString {
        append(skillMd.trim())
        if (!schemaMd.isNullOrBlank()) {
            append("\n\n---\n\n")
            append(schemaMd.trim())
        }
        append("\n\n---\n\nأرجع لي ملف JSON نهائي فقط متوافق مع هذا الأسلوب بعد أن تسألني عن: القصة، المدة بالثواني، اتجاه الشاشة (16:9 أو 9:16 أو 1:1)، والجودة (720p أو 1080p).")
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
    val skillText = remember(style.id) { buildFullSkillPrompt(context, style.id) }
    var jsonInput by remember { mutableStateOf("") }
    var statusMsg by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    val jsonPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            try {
                val content = context.contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                jsonInput = content
                statusMsg = "تم استيراد ملف JSON بنجاح."
                statusIsError = false
            } catch (e: Exception) {
                statusMsg = "تعذّر قراءة الملف: ${e.message}"
                statusIsError = true
            }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) {
            Text(text = "العودة إلى الأساليب →", color = CyanGlow, fontSize = 14.sp)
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
            fontSize = 14.sp,
            lineHeight = 21.sp
        )

        // Skill status indicator
        Surface(
            shape = RoundedCornerShape(10.dp),
            color = if (skillText != null) SuccessGreen.copy(alpha = 0.14f) else ErrorRed.copy(alpha = 0.14f),
            border = BorderStroke(1.dp, if (skillText != null) SuccessGreen.copy(alpha = 0.5f) else ErrorRed.copy(alpha = 0.5f))
        ) {
            Text(
                text = if (skillText != null)
                    "ملف المهارة مدمج وجاهز داخل التطبيق."
                else
                    "تعذّر العثور على styles/${style.id}/SKILL.md داخل assets.",
                color = if (skillText != null) SuccessGreen else ErrorRed,
                fontSize = 13.sp,
                modifier = Modifier.padding(12.dp)
            )
        }

        Spacer(modifier = Modifier.height(4.dp))

        // 1. Copy Skill to Clipboard
        Button(
            onClick = {
                if (skillText == null) {
                    Toast.makeText(context, "ملف المهارة غير موجود", Toast.LENGTH_SHORT).show()
                } else {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cb.setPrimaryClip(ClipData.newPlainText(style.name, skillText))
                    Toast.makeText(context, "تم نسخ ملف المهارة — الصقه في أي نموذج ذكاء اصطناعي", Toast.LENGTH_LONG).show()
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = ObsidianBg)
        ) {
            Text("نسخ ملف المهارة للنموذج", fontWeight = FontWeight.Bold)
        }

        // 2. Share Skill Text to Gemini / Claude / ChatGPT / Files
        OutlinedButton(
            onClick = {
                if (skillText == null) {
                    Toast.makeText(context, "ملف المهارة غير موجود", Toast.LENGTH_SHORT).show()
                } else {
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(Intent.EXTRA_SUBJECT, "${style.name} - Skill")
                        putExtra(Intent.EXTRA_TEXT, skillText)
                    }
                    context.startActivity(Intent.createChooser(intent, "مشاركة ملف المهارة"))
                }
            },
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.8f))
        ) {
            Text("مشاركة ملف المهارة إلى تطبيق آخر", color = GoldAccent)
        }

        HorizontalDivider(
            color = MutedText.copy(alpha = 0.25f),
            modifier = Modifier.padding(vertical = 8.dp)
        )

        Text(
            text = "استيراد ملف القصة (JSON)",
            color = CyanGlow,
            fontSize = 17.sp,
            fontWeight = FontWeight.Bold
        )

        OutlinedTextField(
            value = jsonInput,
            onValueChange = { jsonInput = it },
            modifier = Modifier
                .fillMaxWidth()
                .height(170.dp),
            placeholder = { Text("الصق هنا كود JSON القادم من النموذج...", color = MutedText, fontSize = 13.sp) },
            textStyle = LocalTextStyle.current.copy(
                color = CreamText,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp
            ),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = FieldBg,
                unfocusedContainerColor = FieldBg,
                focusedBorderColor = CyanGlow,
                unfocusedBorderColor = MutedText.copy(alpha = 0.4f)
            )
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            OutlinedButton(
                onClick = {
                    val cb = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cb.primaryClip?.getItemAt(0)?.text?.toString()
                    if (!clip.isNullOrBlank()) {
                        jsonInput = clip
                        statusMsg = "تم لصق النص من الحافظة."
                        statusIsError = false
                    } else {
                        Toast.makeText(context, "الحافظة فارغة", Toast.LENGTH_SHORT).show()
                    }
                },
                modifier = Modifier.weight(1f),
                border = BorderStroke(1.dp, MutedText.copy(alpha = 0.6f))
            ) {
                Text("لصق", color = CreamText)
            }
            OutlinedButton(
                onClick = { jsonPicker.launch("application/json") },
                modifier = Modifier.weight(1f),
                border = BorderStroke(1.dp, CyanGlow)
            ) {
                Text("اختيار ملف", color = CyanGlow)
            }
        }

        Button(
            onClick = {
                try {
                    val obj = JSONObject(jsonInput.trim())
                    val title = obj.optString("title", "بدون عنوان")
                    val dur = obj.optDouble("duration", 30.0)
                    val orient = obj.optString("orientation", "16:9")
                    val quality = obj.optString("quality", "720p")
                    val count = obj.optJSONArray("puppets")?.length() ?: 0
                    statusMsg = "ملف JSON سليم!\nالعنوان: $title\nالمدة: ${dur.toInt()}ث | المقاس: $orient | الجودة: $quality | عدد الدمى: $count\n(الخطوة التالية: ربط محرّك التصيير المحلي)."
                    statusIsError = false
                } catch (e: Exception) {
                    statusMsg = "صيغة JSON غير صحيحة: ${e.message}"
                    statusIsError = true
                }
            },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = ObsidianBg)
        ) {
            Text("التحقق من ملف JSON وتجهيز القصة", fontWeight = FontWeight.Bold)
        }

        if (statusMsg != null) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (statusIsError) ErrorRed.copy(alpha = 0.14f) else SuccessGreen.copy(alpha = 0.14f),
                border = BorderStroke(1.dp, if (statusIsError) ErrorRed.copy(alpha = 0.5f) else SuccessGreen.copy(alpha = 0.5f))
            ) {
                Text(
                    text = statusMsg!!,
                    color = if (statusIsError) ErrorRed else SuccessGreen,
                    fontSize = 13.sp,
                    lineHeight = 20.sp,
                    modifier = Modifier.padding(14.dp)
                )
            }
        }
    }
}
