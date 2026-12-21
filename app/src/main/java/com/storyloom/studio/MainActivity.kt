package com.storyloom.studio

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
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
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import kotlinx.coroutines.delay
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
    val clean = path.removePrefix("styles/")
    val slash = clean.indexOf('/')
    if (slash > 0) {
        val sid = clean.substring(0, slash)
        val rel = clean.substring(slash + 1)
        return CatalogClient.readInstalledFile(context, sid, rel)
    }
    return try {
        context.assets.open(path).bufferedReader(Charsets.UTF_8).use { it.readText() }
    } catch (_: Exception) {
        null
    }
}

private fun exampleFileFor(styleId: String): String =
    if (styleId == "storybook-pencil") "cottage_lantern_v2.json" else "the_last_night_v2.json"

private fun buildFullSkillPrompt(context: Context, styleId: String): String {
    val skillMd = readAssetText(context, "styles/$styleId/SKILL.md") ?: ""
    val schemaV2 = readAssetText(context, "styles/$styleId/references/story_schema_v2.md")
        ?: readAssetText(context, "styles/$styleId/references/story_schema.md")
        ?: ""
    val exampleJson = readAssetText(context, "styles/$styleId/examples/${exampleFileFor(styleId)}") ?: ""
    return buildString {
        if (skillMd.isNotBlank()) { appendLine(skillMd.trim()); appendLine() }
        if (schemaV2.isNotBlank()) { appendLine("---"); appendLine(schemaV2.trim()); appendLine() }
        if (exampleJson.isNotBlank()) {
            appendLine("---")
            appendLine("مثال مرجعي لملف story_v2.json:")
            appendLine("```json")
            appendLine(exampleJson.trim())
            appendLine("```")
        }
    }.trim()
}

private fun queryDisplayName(context: Context, uri: Uri): String {
    return try {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: uri.lastPathSegment ?: "audio_file"
    } catch (_: Exception) {
        uri.lastPathSegment ?: "audio_file"
    }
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
    if (raw.isBlank()) return "ألصق أو استورد ملف story_v2.json أولاً."
    return try {
        val obj = JSONObject(raw)
        val hasV2 = obj.has("scenes") && (obj.optJSONArray("scenes")?.length() ?: 0) > 0
        val hasV1 = obj.has("puppets")
        if (!hasV2 && !hasV1) "الملف صالح كـ JSON لكنه لا يحتوي على قسم scenes." else null
    } catch (e: Exception) {
        "صيغة JSON غير صحيحة: ${e.message ?: "تحقق من الأقواس والفواصل"}"
    }
}

@Composable
fun StoryLoomApp() {
    val context = LocalContext.current
    val styles = remember { ManifestLoader.load(context) }
    var selected by remember { mutableStateOf<StylePack?>(null) }
    var selectedPlugin by remember { mutableStateOf<PluginManager.PluginInfo?>(null) }
    var installedPlugins by remember { mutableStateOf(PluginManager.listInstalledPlugins(context)) }
    var onlineStatus by remember { mutableStateOf("جارٍ التحقق من Vercel...") }
    var appUpdate by remember { mutableStateOf<CatalogClient.AppUpdateInfo?>(null) }
    var remoteStyles by remember { mutableStateOf<List<CatalogClient.RemoteStyle>>(emptyList()) }

    // زر الرجوع يعود إلى الصفحة الرئيسية بدلاً من إغلاق التطبيق
    BackHandler(enabled = selectedPlugin != null || selected != null) {
        selectedPlugin = null
        selected = null
    }

    // فحص تحديثات التطبيق والإضافات تلقائياً كل 5 دقائق
    LaunchedEffect(Unit) {
        while (true) {
            thread(name = "catalog-fetch") {
                try {
                    val cat = CatalogClient.fetchCatalog()
                    val upd = cat.androidUpdate
                    (context as? ComponentActivity)?.runOnUiThread {
                        remoteStyles = cat.styles
                        appUpdate = if (upd != null && CatalogClient.isNewerVersion(upd.latest, CatalogClient.APP_VERSION)) upd else null
                        onlineStatus = "متصل بـ Vercel · v${CatalogClient.APP_VERSION}"
                    }
                } catch (_: Exception) {
                    (context as? ComponentActivity)?.runOnUiThread {
                        onlineStatus = "وضع بدون إنترنت · v${CatalogClient.APP_VERSION}"
                    }
                }
            }
            delay(5 * 60_000L)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = ObsidianBg) {
        when {
            selectedPlugin != null -> PluginDetailScreen(
                plugin = selectedPlugin!!,
                onBack = { selectedPlugin = null }
            )
            selected != null -> StyleDetailScreen(style = selected!!, onBack = { selected = null })
            else -> GalleryScreen(
                styles = styles,
                installedPlugins = installedPlugins,
                remoteStyles = remoteStyles,
                onlineStatus = onlineStatus,
                appUpdate = appUpdate,
                onSelect = { selected = it },
                onSelectPlugin = { selectedPlugin = it },
                onPluginsChanged = { installedPlugins = PluginManager.listInstalledPlugins(context) }
            )
        }
    }
}

@Composable
fun GalleryScreen(
    styles: List<StylePack>,
    installedPlugins: List<PluginManager.PluginInfo> = emptyList(),
    remoteStyles: List<CatalogClient.RemoteStyle> = emptyList(),
    onlineStatus: String = "",
    appUpdate: CatalogClient.AppUpdateInfo? = null,
    onSelect: (StylePack) -> Unit,
    onSelectPlugin: (PluginManager.PluginInfo) -> Unit = {},
    onPluginsChanged: () -> Unit = {}
) {
    val context = LocalContext.current
    var dlMsg by remember { mutableStateOf<String?>(null) }
    var downloadingId by remember { mutableStateOf<String?>(null) }
    val knownIds = remember(styles, installedPlugins) {
        (styles.map { it.id } + installedPlugins.map { it.id }).toSet()
    }
    val downloadableStyles = remember(remoteStyles, knownIds) {
        remoteStyles.filter { it.id !in knownIds }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .padding(20.dp)
    ) {
        Text(text = "StoryLoom", color = GoldAccent, fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Text(
            text = if (onlineStatus.isBlank()) "اختر أسلوب التحريك للبدء" else onlineStatus,
            color = MutedText,
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 12.dp)
        )
        if (appUpdate != null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF2C213D)),
                border = BorderStroke(1.dp, GoldAccent)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("يتوفر تحديث للتطبيق: v${appUpdate.latest}", color = GoldAccent, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                    if (appUpdate.url.isNotBlank()) {
                        TextButton(onClick = {
                            try {
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(appUpdate.url)))
                            } catch (_: Exception) {}
                        }) { Text("تحديث", color = CyanGlow) }
                    }
                }
            }
        }
        if (dlMsg != null) {
            Text(dlMsg!!, color = OkGreen, fontSize = 12.sp, modifier = Modifier.padding(bottom = 8.dp))
        }

        LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
            items(styles) { style ->
                val accent = when (style.id) { "storybook-pencil" -> CyanGlow; else -> GoldAccent }
                StyleCard(style = style, accent = accent, onClick = { onSelect(style) })
            }
            items(installedPlugins) { plugin ->
                val accent = try { Color(android.graphics.Color.parseColor(plugin.accentHex)) } catch (_: Exception) { Color(0xFF2563EB) }
                Card(
                    modifier = Modifier.fillMaxWidth().clickable { onSelectPlugin(plugin) },
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = CardBg),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.8f))
                ) {
                    Column(modifier = Modifier.padding(18.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(text = plugin.name, color = accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                            Surface(color = OkGreen.copy(alpha = 0.16f), shape = RoundedCornerShape(20.dp)) {
                                Text("إضافة · v${plugin.version}", color = OkGreen, fontSize = 11.sp,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                            }
                        }
                        if (plugin.description.isNotBlank()) {
                            Text(text = plugin.description, color = CreamText.copy(alpha = 0.88f), fontSize = 13.sp,
                                modifier = Modifier.padding(top = 8.dp))
                        }
                        val remoteMatch = remoteStyles.find { it.id == plugin.id }
                        val hasUpdate = remoteMatch != null && CatalogClient.isNewerVersion(remoteMatch.version, plugin.version)
                        val previewUrl = remoteMatch?.previewUrl.orEmpty()
                        if ((hasUpdate && remoteMatch != null) || previewUrl.isNotBlank()) {
                            Spacer(modifier = Modifier.height(10.dp))
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (hasUpdate && remoteMatch != null) {
                                    val isUpdating = downloadingId == plugin.id
                                    Button(
                                        enabled = !isUpdating,
                                        onClick = {
                                            downloadingId = remoteMatch.id
                                            dlMsg = "جارٍ تحديث ${remoteMatch.name} إلى v${remoteMatch.version}..."
                                            thread(name = "style-upd-${remoteMatch.id}") {
                                                try {
                                                    CatalogClient.downloadAndInstallStyle(context, remoteMatch)
                                                    (context as? ComponentActivity)?.runOnUiThread {
                                                        downloadingId = null
                                                        dlMsg = "تم تحديث ${remoteMatch.name} إلى v${remoteMatch.version} بنجاح!"
                                                        onPluginsChanged()
                                                    }
                                                } catch (e: Exception) {
                                                    (context as? ComponentActivity)?.runOnUiThread {
                                                        downloadingId = null
                                                        dlMsg = "فشل التحديث: ${e.message ?: "خطأ"}"
                                                    }
                                                }
                                            }
                                        },
                                        colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = ObsidianBg),
                                        shape = RoundedCornerShape(10.dp)
                                    ) {
                                        Text(
                                            if (isUpdating) "جارٍ التحديث..." else "تحديث إلى v${remoteMatch.version}",
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                if (previewUrl.isNotBlank()) {
                                    OutlinedButton(onClick = {
                                        try {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(previewUrl)))
                                        } catch (_: Exception) {}
                                    }) {
                                        Text("معاينة", color = CyanGlow)
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (downloadableStyles.isNotEmpty()) {
                item {
                    Text(
                        text = "أساليب متاحة للتحميل (Vercel)",
                        color = GoldAccent,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(top = 8.dp)
                    )
                }
                items(downloadableStyles) { rs ->
                    val isBusy = downloadingId == rs.id
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        colors = CardDefaults.cardColors(containerColor = CardBg.copy(alpha = 0.85f)),
                        border = BorderStroke(1.dp, Color(0xFF2563EB).copy(alpha = 0.6f))
                    ) {
                        Column(modifier = Modifier.padding(16.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(rs.name, color = CreamText, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                                Surface(color = Color(0xFF2563EB).copy(alpha = 0.18f), shape = RoundedCornerShape(20.dp)) {
                                    Text("v${rs.version}", color = CyanGlow, fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                                }
                            }
                            if (rs.description.isNotBlank()) {
                                Text(rs.description, color = MutedText, fontSize = 13.sp,
                                    modifier = Modifier.padding(top = 6.dp, bottom = 10.dp))
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Button(
                                    enabled = !isBusy,
                                    onClick = {
                                        downloadingId = rs.id
                                        dlMsg = "جارٍ تحميل ${rs.name}..."
                                        thread(name = "style-dl-${rs.id}") {
                                            try {
                                                CatalogClient.downloadAndInstallStyle(context, rs)
                                                (context as? ComponentActivity)?.runOnUiThread {
                                                    downloadingId = null
                                                    dlMsg = "تم تحميل ${rs.name} بنجاح!"
                                                    onPluginsChanged()
                                                }
                                            } catch (e: Exception) {
                                                (context as? ComponentActivity)?.runOnUiThread {
                                                    downloadingId = null
                                                    dlMsg = "فشل التحميل: ${e.message ?: "خطأ"}"
                                                }
                                            }
                                        }
                                    },
                                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF2563EB))
                                ) {
                                    Text(if (isBusy) "جارٍ التحميل..." else "تحميل الأسلوب", color = Color.White)
                                }
                                if (rs.previewUrl.isNotBlank()) {
                                    OutlinedButton(onClick = {
                                        try {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(rs.previewUrl)))
                                        } catch (_: Exception) {}
                                    }) {
                                        Text("معاينة", color = CyanGlow)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun StyleCard(style: StylePack, accent: Color, onClick: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.7f))
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(text = style.name, color = accent, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                Surface(color = accent.copy(alpha = 0.16f), shape = RoundedCornerShape(20.dp)) {
                    Text(
                        text = "v${style.version}",
                        color = accent,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(text = style.description, color = CreamText, fontSize = 13.sp, lineHeight = 20.sp)
        }
    }
}

@Composable
fun StyleDetailScreen(style: StylePack, onBack: () -> Unit) {
    val context = LocalContext.current
    val scroll = rememberScrollState()
    val accent = when (style.id) { "storybook-pencil" -> CyanGlow; "whiteboard-marker" -> Color(0xFF2563EB); else -> GoldAccent }

    var jsonInput by remember { mutableStateOf("") }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var isError by remember { mutableStateOf(false) }
    var isRendering by remember { mutableStateOf(false) }
    var progressPct by remember { mutableIntStateOf(0) }
    var progressLabel by remember { mutableStateOf("") }
    var qualityOverride by remember { mutableStateOf("auto") }
    var audioNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var audioMap by remember { mutableStateOf<Map<String, Uri>>(emptyMap()) }
    var lastResult by remember { mutableStateOf<KaragozRenderer.RenderResult?>(null) }

    val jsonPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            try {
                val text = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                jsonInput = text
                val err = validateStoryJson(text)
                isError = err != null
                statusMessage = err ?: "تم استيراد ملف JSON بنجاح."
            } catch (e: Exception) {
                isError = true
                statusMessage = "تعذّرت قراءة الملف: ${e.message}"
            }
        }
    }

    val audioPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty()) {
            val pairs = uris.map { u -> queryDisplayName(context, u) to u }
            audioNames = pairs.map { it.first }
            audioMap = pairs.toMap()
            isError = false
            statusMessage = "تم اختيار ${audioNames.size} ملف صوت. انسخ أسماءها لإرسالها للنموذج."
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

        Text(text = style.name, color = accent, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        Text(text = "الإصدار v${style.version} — ${style.description}", color = CreamText, fontSize = 13.sp, lineHeight = 19.sp)

        // 1) Skill Export Card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardBg),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, CyanGlow.copy(alpha = 0.45f))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("1) أرسل مهارة الأسلوب لنموذج الذكاء الاصطناعي", color = accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Text("تتضمن المهارة دعم الكتابة العربية، الأصوات المتعددة، والمفاصل الهرمية (rig_engine).", color = MutedText, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(
                        onClick = {
                            val prompt = buildFullSkillPrompt(context, style.id)
                            if (prompt.isBlank()) { isError = true; statusMessage = "ملف المهارة غير موجود." }
                            else copyToClipboard(context, "مهارة ${style.name}", prompt)
                        },
                        modifier = Modifier.weight(1f),
                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = ObsidianBg)
                    ) { Text("نسخ المهارة", fontWeight = FontWeight.Bold) }
                    OutlinedButton(
                        onClick = {
                            val prompt = buildFullSkillPrompt(context, style.id)
                            if (prompt.isBlank()) { isError = true; statusMessage = "ملف المهارة غير موجود." }
                            else shareText(context, "StoryLoom Skill - ${style.name}", prompt)
                        },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, CyanGlow)
                    ) { Text("مشاركة", color = CyanGlow) }
                }
            }
        }

        // 2) Audio files card (matching Windows audio/ workflow)
        Card(
            colors = CardDefaults.cardColors(containerColor = CardBg),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.35f))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("2) أصوات القصة (اختياري)", color = GoldAccent, fontSize = 14.sp, fontWeight = FontWeight.Bold)
                val info = if (audioNames.isEmpty()) "لم يتم اختيار ملفات صوت بعد." else "جاهزة (${audioNames.size}): ${audioNames.joinToString("، ")}"
                Text(info, color = MutedText, fontSize = 12.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { audioPicker.launch(arrayOf("audio/*")) },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, CyanGlow)
                    ) { Text("اختيار أصوات", color = CyanGlow, fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = {
                            if (audioNames.isEmpty()) {
                                Toast.makeText(context, "اختر ملفات الصوت أولاً", Toast.LENGTH_SHORT).show()
                            } else {
                                val msg = "ملفات الصوت المتاحة لدي لاستخدامها داخل قسم audio في story_v2.json:\n" + audioNames.joinToString("\n") { "- $it" }
                                copyToClipboard(context, "أسماء الأصوات", msg)
                            }
                        },
                        modifier = Modifier.weight(1f),
                        border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.7f))
                    ) { Text("نسخ الأسماء", color = GoldAccent, fontSize = 12.sp) }
                }
            }
        }

        // 3) JSON input & Render card
        Card(
            colors = CardDefaults.cardColors(containerColor = CardBg),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.5f))
        ) {
            Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("3) الصق أو استورد ملف story_v2.json", color = accent, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = { jsonPicker.launch(arrayOf("application/json", "text/plain", "*/*")) },
                        modifier = Modifier.weight(1f),
                        enabled = !isRendering,
                        border = BorderStroke(1.dp, CyanGlow)
                    ) { Text("استيراد ملف", color = CyanGlow, fontSize = 12.sp) }
                    OutlinedButton(
                        onClick = {
                            val ex = readAssetText(context, "styles/${style.id}/examples/${exampleFileFor(style.id)}")
                            if (!ex.isNullOrBlank()) {
                                jsonInput = ex; isError = false; statusMessage = "تم تحميل المثال المرجعي."
                            } else {
                                isError = true; statusMessage = "المثال المرجعي غير متوفر."
                            }
                        },
                        modifier = Modifier.weight(1f),
                        enabled = !isRendering,
                        border = BorderStroke(1.dp, accent.copy(alpha = 0.7f))
                    ) { Text("تجربة المثال", color = accent, fontSize = 12.sp) }
                }

                // Quality chips
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("الجودة:", color = MutedText, fontSize = 12.sp)
                    listOf("auto", "480p", "720p", "1080p").forEach { q ->
                        FilterChip(
                            selected = qualityOverride == q,
                            onClick = { qualityOverride = q },
                            label = { Text(q, fontSize = 11.sp) }
                        )
                    }
                }

                OutlinedTextField(
                    value = jsonInput,
                    onValueChange = { jsonInput = it },
                    modifier = Modifier.fillMaxWidth().height(165.dp),
                    enabled = !isRendering,
                    placeholder = { Text("ألصق هنا محتوى story_v2.json...", color = MutedText, fontSize = 12.sp) },
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = CyanGlow,
                        unfocusedBorderColor = MutedText.copy(alpha = 0.4f),
                        focusedTextColor = CreamText,
                        unfocusedTextColor = CreamText
                    )
                )

                if (statusMessage != null) {
                    Text(statusMessage!!, color = if (isError) ErrorRed else OkGreen, fontSize = 12.sp)
                }

                if (isRendering) {
                    LinearProgressIndicator(
                        progress = { (progressPct / 100f).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                        color = accent,
                        trackColor = MutedText.copy(alpha = 0.25f)
                    )
                    Text("$progressPct% — $progressLabel", color = CyanGlow, fontSize = 12.sp)
                }

                Button(
                    onClick = {
                        val err = validateStoryJson(jsonInput)
                        if (err != null) { isError = true; statusMessage = err; return@Button }
                        val patchedJson = try {
                            if (qualityOverride != "auto") {
                                val root = JSONObject(jsonInput)
                                val meta = root.optJSONObject("meta") ?: JSONObject().also { root.put("meta", it) }
                                meta.put("quality", qualityOverride)
                                root.toString()
                            } else jsonInput
                        } catch (_: Exception) { jsonInput }

                        isRendering = true; isError = false; progressPct = 0; progressLabel = "جارٍ تجهيز المشاهد..."; statusMessage = null; lastResult = null
                        val sid = style.id
                        thread(name = "storyloom-render") {
                            try {
                                val cb: (Int, String) -> Unit = { pct, lbl ->
                                    (context as? ComponentActivity)?.runOnUiThread { progressPct = pct; progressLabel = lbl }
                                }
                                val pluginInfo = PluginManager.getPlugin(context, sid)
                                val rawResult = when {
                                    pluginInfo != null -> PluginWebViewRenderer.render(context, pluginInfo, patchedJson, cb)
                                    sid == "storybook-pencil" -> StorybookPencilRenderer.render(context, patchedJson, cb)
                                    else -> KaragozRenderer.render(context, patchedJson, cb)
                                }
                                val result = AudioMuxerHelper.muxAudioIfPresent(context, rawResult, patchedJson, audioMap, cb)
                                (context as? ComponentActivity)?.runOnUiThread {
                                    isRendering = false; progressPct = 100; lastResult = result; isError = false
                                    statusMessage = "تم إنشاء الفيديو: ${result.fileName} (${result.width}x${result.height})"
                                }
                            } catch (e: Exception) {
                                (context as? ComponentActivity)?.runOnUiThread {
                                    isRendering = false; isError = true
                                    statusMessage = "فشل التوليد: ${e.message ?: "خطأ غير معروف"}"
                                }
                            }
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                    enabled = !isRendering,
                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = ObsidianBg)
                ) {
                    Text(if (isRendering) "جارٍ التوليد..." else "توليد الفيديو الآن (بدون إنترنت)", fontWeight = FontWeight.Bold)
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
                Column(modifier = Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("الفيديو جاهز", color = OkGreen, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("${res.fileName} — ${res.durationSec.toInt()} ثانية", color = CreamText, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { openVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = ObsidianBg)
                        ) { Text("تشغيل", fontWeight = FontWeight.Bold) }
                        OutlinedButton(
                            onClick = { shareVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, GoldAccent)
                        ) { Text("مشاركة", color = GoldAccent) }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}


@Composable
fun PluginDetailScreen(plugin: PluginManager.PluginInfo, onBack: () -> Unit) {
    val context = LocalContext.current
    val accent = try { Color(android.graphics.Color.parseColor(plugin.accentHex)) } catch (_: Exception) { Color(0xFF2563EB) }
    val scroll = rememberScrollState()
    val clipboard = LocalClipboardManager.current

    var status by remember { mutableStateOf("جاهز لتوليد الفيديو من ملف story_v2.json") }
    var progress by remember { mutableStateOf(0) }
    var isRendering by remember { mutableStateOf(false) }
    var quality by remember { mutableStateOf("auto") }
    var selectedAudioNames by remember { mutableStateOf<List<String>>(emptyList()) }
    var selectedAudioMap by remember { mutableStateOf<Map<String, Uri>>(emptyMap()) }
    var customJson by remember { mutableStateOf("") }
    var lastResult by remember { mutableStateOf<KaragozRenderer.RenderResult?>(null) }

    val skillText = remember(plugin.id) {
        try {
            java.io.File(plugin.dir, "SKILL.md").takeIf { it.exists() }?.readText(Charsets.UTF_8) ?: ""
        } catch (_: Exception) { "" }
    }

    val jsonPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    customJson = stream.bufferedReader(Charsets.UTF_8).readText()
                    status = "تم استيراد ملف story_v2.json بنجاح"
                }
            } catch (e: Exception) {
                status = "تعذر قراءة الملف: ${e.message ?: "خطأ"}"
            }
        }
    }

    val audioPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            val pairs = uris.mapNotNull { u ->
                val n = try {
                    context.contentResolver.query(u, null, null, null, null)?.use { c ->
                        val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                        if (c.moveToFirst() && idx >= 0) c.getString(idx) else u.lastPathSegment
                    } ?: u.lastPathSegment
                } catch (_: Exception) { u.lastPathSegment }
                n?.let { it to u }
            }
            selectedAudioNames = pairs.map { it.first }
            selectedAudioMap = pairs.toMap()
            status = "تم اختيار ${selectedAudioNames.size} ملف صوت"
        }
    }

    fun patchQuality(raw: String, q: String): String {
        if (q == "auto") return raw
        return try {
            val obj = org.json.JSONObject(raw)
            val meta = obj.optJSONObject("meta") ?: org.json.JSONObject().also { obj.put("meta", it) }
            when (q) {
                "480p" -> { meta.put("width", 854); meta.put("height", 480) }
                "720p" -> { meta.put("width", 1280); meta.put("height", 720) }
                "1080p" -> { meta.put("width", 1920); meta.put("height", 1080) }
            }
            obj.toString()
        } catch (_: Exception) { raw }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .verticalScroll(scroll)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        TextButton(onClick = onBack, enabled = !isRendering) {
            Text("العودة إلى الأساليب ←", color = CreamText, fontSize = 14.sp)
        }
        Text(plugin.name, color = accent, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        Text(
            "الإصدار v${plugin.version} — ${plugin.description}",
            color = CreamText.copy(alpha = 0.88f),
            fontSize = 13.sp
        )

        // Card 1: Skill copy & share
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = CardBg),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.55f))
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("1) أرسل مهارة الأسلوب لنموذج الذكاء الاصطناعي", color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    "تتضمن المهارة قواعد رسم هذا الأسلوب وبنية ملف story_v2.json.",
                    color = MutedText,
                    fontSize = 12.sp
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        modifier = Modifier.weight(1f),
                        enabled = skillText.isNotBlank(),
                        onClick = {
                            clipboard.setText(AnnotatedString(skillText))
                            status = "تم نسخ مهارة ${plugin.name} إلى الحافظة"
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = accent)
                    ) { Text("نسخ المهارة", color = Color.White) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = skillText.isNotBlank(),
                        border = BorderStroke(1.dp, accent.copy(alpha = 0.7f)),
                        onClick = {
                            try {
                                val send = Intent(Intent.ACTION_SEND).apply {
                                    type = "text/plain"
                                    putExtra(Intent.EXTRA_SUBJECT, "${plugin.name} SKILL.md")
                                    putExtra(Intent.EXTRA_TEXT, skillText)
                                }
                                context.startActivity(Intent.createChooser(send, "مشاركة المهارة"))
                            } catch (_: Exception) {}
                        }
                    ) { Text("مشاركة", color = CreamText) }
                }
            }
        }

        // Card 2: Optional story audio picker
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = CardBg),
            border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.45f))
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("2) أصوات القصة (اختياري)", color = GoldAccent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (selectedAudioNames.isEmpty()) "لم يتم اختيار ملفات صوت بعد."
                    else selectedAudioNames.joinToString(" ، "),
                    color = MutedText,
                    fontSize = 12.sp
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { audioPicker.launch(arrayOf("audio/*")) }
                    ) { Text("اختيار أصوات", color = CreamText) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        enabled = selectedAudioNames.isNotEmpty(),
                        onClick = {
                            clipboard.setText(AnnotatedString(selectedAudioNames.joinToString("\n")))
                            status = "تم نسخ أسماء ملفات الصوت"
                        }
                    ) { Text("نسخ الأسماء", color = GoldAccent) }
                }
            }
        }

        // Card 3: Import / Sample / Quality / Paste story_v2.json
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = CardBg),
            border = BorderStroke(1.dp, accent.copy(alpha = 0.45f))
        ) {
            Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("3) الصق أو استورد ملف story_v2.json", color = accent, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = { jsonPicker.launch(arrayOf("application/json", "text/*")) }
                    ) { Text("استيراد ملف", color = CreamText) }
                    OutlinedButton(
                        modifier = Modifier.weight(1f),
                        onClick = {
                            try {
                                val sf = java.io.File(plugin.dir, plugin.sampleFile)
                                if (sf.exists()) {
                                    customJson = sf.readText(Charsets.UTF_8)
                                    status = "تم تحميل المثال: ${plugin.sampleFile}"
                                } else {
                                    status = "ملف المثال غير موجود في الحزمة"
                                }
                            } catch (e: Exception) {
                                status = "تعذر تحميل المثال: ${e.message ?: "خطأ"}"
                            }
                        }
                    ) { Text("تجربة المثال", color = CyanGlow) }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("الجودة:", color = MutedText, fontSize = 12.sp)
                    listOf("auto", "480p", "720p", "1080p").forEach { q ->
                        val active = quality == q
                        Surface(
                            modifier = Modifier.clickable { quality = q },
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) Color.White else Color.Transparent,
                            border = BorderStroke(1.dp, if (active) Color.White else MutedText.copy(alpha = 0.5f))
                        ) {
                            Text(
                                q,
                                color = if (active) ObsidianBg else CreamText,
                                fontSize = 12.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                            )
                        }
                    }
                }

                OutlinedTextField(
                    value = customJson,
                    onValueChange = { customJson = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 160.dp, max = 260.dp),
                    placeholder = { Text("ألصق هنا محتوى story_v2.json...", color = MutedText) },
                    textStyle = androidx.compose.ui.text.TextStyle(color = CreamText, fontSize = 12.sp)
                )
            }
        }

        if (isRendering) {
            LinearProgressIndicator(
                progress = { (progress / 100f).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
                color = accent
            )
        }
        Text(status, color = MutedText, fontSize = 12.sp)

        Button(
            enabled = !isRendering && customJson.isNotBlank(),
            modifier = Modifier.fillMaxWidth().height(52.dp),
            shape = RoundedCornerShape(14.dp),
            onClick = {
                isRendering = true
                progress = 0
                lastResult = null
                status = "جارٍ التوليد..."
                val patched = patchQuality(customJson, quality)
                thread(name = "plugin-render") {
                    try {
                        val progressCb: (Int, String) -> Unit = { pct, lbl ->
                            (context as? ComponentActivity)?.runOnUiThread {
                                progress = pct
                                status = "$lbl ($pct%)"
                            }
                        }
                        val rawRes = PluginWebViewRenderer.render(context, plugin, patched, progressCb)
                        val res = AudioMuxerHelper.muxAudioIfPresent(context, rawRes, patched, selectedAudioMap, progressCb)
                        (context as? ComponentActivity)?.runOnUiThread {
                            isRendering = false
                            progress = 100
                            lastResult = res
                            status = "تم حفظ الفيديو في Movies/StoryLoom: ${res.fileName}"
                        }
                    } catch (e: Exception) {
                        (context as? ComponentActivity)?.runOnUiThread {
                            isRendering = false
                            status = "خطأ أثناء التوليد: ${e.message ?: "خطأ"}"
                        }
                    }
                }
            },
            colors = ButtonDefaults.buttonColors(containerColor = accent)
        ) {
            Text(if (isRendering) "جارٍ التوليد ($progress%)..." else "توليد الفيديو الآن (MP4)", color = Color.White, fontWeight = FontWeight.Bold)
        }

        if (lastResult != null) {
            val res = lastResult!!
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, OkGreen.copy(alpha = 0.6f))
            ) {
                Column(
                    modifier = Modifier.fillMaxWidth().padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("الفيديو جاهز", color = OkGreen, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                    Text("${res.fileName} — ${res.durationSec.toInt()} ثانية", color = CreamText, fontSize = 12.sp)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(
                            onClick = { openVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            colors = ButtonDefaults.buttonColors(containerColor = CyanGlow, contentColor = ObsidianBg)
                        ) { Text("تشغيل", fontWeight = FontWeight.Bold) }
                        OutlinedButton(
                            onClick = { shareVideo(context, res.uri) },
                            modifier = Modifier.weight(1f),
                            border = BorderStroke(1.dp, GoldAccent)
                        ) { Text("مشاركة", color = GoldAccent) }
                    }
                }
            }
        }
        Spacer(modifier = Modifier.height(16.dp))
    }
}