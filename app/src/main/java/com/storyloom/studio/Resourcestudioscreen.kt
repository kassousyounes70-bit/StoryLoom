package com.storyloom.studio

import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.OpenableColumns
import android.provider.MediaStore
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.concurrent.thread

private val RsBg = Color(0xFF110D1E)
private val RsCard = Color(0xFF1D152E)
private val RsGold = Color(0xFFEECE78)
private val RsCyan = Color(0xFF76E0F0)
private val RsCream = Color(0xFFF6EDDA)
private val RsMuted = Color(0xFFB3A9C4)
private val RsGreen = Color(0xFF8BE28B)

data class ImagePromptItem(
    val file: String,
    val shot: String,
    val refNote: String,
    val prompt: String
)

data class SfxQueryItem(
    val label: String,
    val query: String
)

data class ResourcePlan(
    val title: String,
    val images: List<ImagePromptItem>,
    val sfxQueries: List<SfxQueryItem>,
    val ttsStyle: String,
    val ttsScript: String,
    val endQuote: String
) {
    companion object {
        fun parse(raw: String): ResourcePlan {
            val trimmed = raw.trim().let {
                val start = it.indexOf('{')
                val end = it.lastIndexOf('}')
                if (start >= 0 && end > start) it.substring(start, end + 1) else it
            }
            val root = JSONObject(trimmed)
            val title = root.optString("title", "قصة بدون عنوان")
            val endQuote = root.optString("end_quote", "")

            val imgs = mutableListOf<ImagePromptItem>()
            val imgArr: JSONArray? = root.optJSONArray("images")
            if (imgArr != null) {
                for (i in 0 until imgArr.length()) {
                    val o = imgArr.optJSONObject(i) ?: continue
                    val fname = o.optString("file", "${i + 1}.png").ifBlank { "${i + 1}.png" }
                    imgs.add(
                        ImagePromptItem(
                            file = fname,
                            shot = o.optString("shot", ""),
                            refNote = o.optString("ref_note", ""),
                            prompt = o.optString("prompt", "")
                        )
                    )
                }
            }

            val sfx = mutableListOf<SfxQueryItem>()
            val sfxArr: JSONArray? = root.optJSONArray("sfx_queries")
            if (sfxArr != null) {
                for (i in 0 until sfxArr.length()) {
                    val o = sfxArr.optJSONObject(i) ?: continue
                    val q = o.optString("query", "").trim()
                    if (q.isNotEmpty()) {
                        sfx.add(SfxQueryItem(label = o.optString("label", q), query = q))
                    }
                }
            }

            val ttsObj = root.optJSONObject("tts")
            val style = ttsObj?.optString("style", "") ?: ""
            val script = ttsObj?.optString("script", "") ?: ""

            return ResourcePlan(title, imgs, sfx, style, script, endQuote)
        }
    }
}

private object ProjectWorkspace {
    fun rootDir(context: Context): File {
        val d = File(context.filesDir, "fc_workspace")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun imagesDir(context: Context): File = File(rootDir(context), "images").apply { if (!exists()) mkdirs() }
    fun audioDir(context: Context): File = File(rootDir(context), "audio").apply { if (!exists()) mkdirs() }

    fun listImages(context: Context): List<Pair<String, Uri>> {
        val files = imagesDir(context).listFiles()?.filter { it.isFile && it.length() > 0 } ?: emptyList()
        return files.sortedWith(compareBy { f ->
            Regex("^(\\d+)").find(f.name)?.groupValues?.get(1)?.toIntOrNull() ?: Int.MAX_VALUE
        }).map { it.name to Uri.fromFile(it) }
    }

    fun listAudio(context: Context): List<Pair<String, Uri>> {
        val files = audioDir(context).listFiles()?.filter { it.isFile && it.length() > 0 } ?: emptyList()
        return files.sortedBy { it.name.lowercase() }.map { it.name to Uri.fromFile(it) }
    }

    fun clear(context: Context) {
        try { rootDir(context).deleteRecursively() } catch (_: Exception) {}
        imagesDir(context); audioDir(context)
    }

    fun buildGuidancePrompt(plan: ResourcePlan, imageNames: List<String>, audioNames: List<String>): String {
        val imgList = imageNames.mapIndexed { i, n ->
            val p = plan.images.find { it.file == n }
            val desc = if (p != null && p.shot.isNotBlank()) " (${p.shot})" else ""
            "${i + 1}. $n$desc"
        }.joinToString("\n")
        val audList = audioNames.joinToString("\n") { "- $it" }
        return """
أرفقت لك حزمة الصوتيات (التسجيل الصوتي + المؤثرات الصوتية) وقائمة الصور المرتبة لقصة: "${plan.title}".
استمع للتسجيل الصوتي لتحديد التوقيت الدقيق لكل جملة، ثم أعد لي ملف story_v2.json واحد فقط لأسلوب faceless-cinema (بدون أي كلام إضافي) يتضمن:
- الصور بالترتيب التالي (كل صورة في لحظتها ومدّتها الدقيقة بحسب صوت الراوي):
$imgList
- ملفات الصوت المتوفرة داخل الحزمة (ضعها في مصفوفة audio مع ضبط start/end/volume/loop/fade_in/fade_out/effect بدقة):
$audList
- الجملة الختامية: "${plan.endQuote}"
- استخدم mood وeffects (snow/rain/fog/dust/breath/searchlight/alarm_glow/sunrise_rays/vignette) وtransition_out (dissolve/fade_black/flash/cut) المناسبة لكل لقطة.
        """.trimIndent()
    }

    fun buildZipBundle(context: Context, plan: ResourcePlan): Pair<File, String> {
        val outZip = File(context.cacheDir, "faceless_cinema_bundle_${System.currentTimeMillis()}.zip")
        val imgs = listImages(context)
        val auds = listAudio(context)
        val brief = buildGuidancePrompt(plan, imgs.map { it.first }, auds.map { it.first })

        ZipOutputStream(FileOutputStream(outZip)).use { zos ->
            zos.putNextEntry(ZipEntry("project_brief.txt"))
            zos.write(brief.toByteArray(Charsets.UTF_8))
            zos.closeEntry()

            for ((name, uri) in auds) {
                val f = File(uri.path ?: continue)
                if (!f.exists()) continue
                zos.putNextEntry(ZipEntry(name))
                f.inputStream().use { inp -> inp.copyTo(zos) }
                zos.closeEntry()
            }
        }
        return outZip to brief
    }
}

private fun queryName(context: Context, uri: Uri, fallback: String): String {
    return try {
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (c.moveToFirst() && idx >= 0) c.getString(idx) else fallback
        } ?: fallback
    } catch (_: Exception) {
        fallback
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun ResourceStudioScreen(
    accent: Color = Color(0xFFE5983E),
    onBack: () -> Unit,
    onApplyAssets: (images: List<Pair<String, Uri>>, audio: List<Pair<String, Uri>>) -> Unit
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current

    var rawPlan by remember { mutableStateOf("") }
    var plan by remember { mutableStateOf<ResourcePlan?>(null) }
    var step by remember { mutableStateOf(0) } // 0=Plan, 1=Images, 2=SFX, 3=TTS, 4=Bundle
    var imgIdx by remember { mutableStateOf(0) }
    var sfxIdx by remember { mutableStateOf(0) }
    var status by remember { mutableStateOf("") }

    var savedImages by remember { mutableStateOf(ProjectWorkspace.listImages(context)) }
    var savedAudio by remember { mutableStateOf(ProjectWorkspace.listAudio(context)) }
    var currentWebUrl by remember { mutableStateOf("https://gemini.google.com") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun refreshFiles() {
        savedImages = ProjectWorkspace.listImages(context)
        savedAudio = ProjectWorkspace.listAudio(context)
    }

    val manualImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val p = plan ?: return@rememberLauncherForActivityResult
        if (uri != null && p.images.isNotEmpty()) {
            val item = p.images[imgIdx.coerceIn(0, p.images.lastIndex)]
            val dest = File(ProjectWorkspace.imagesDir(context), item.file)
            try {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
                refreshFiles()
                status = "تم حفظ الصورة باسم ${item.file}"
                if (imgIdx < p.images.lastIndex) imgIdx++
            } catch (e: Exception) {
                status = "فشل حفظ الصورة: ${e.message ?: "خطأ"}"
            }
        }
    }

    val manualAudioPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        var count = 0
        for (u in uris) {
            val n = queryName(context, u, "audio_${System.currentTimeMillis()}.mp3")
            val dest = File(ProjectWorkspace.audioDir(context), n)
            try {
                context.contentResolver.openInputStream(u)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
                count++
            } catch (_: Exception) {}
        }
        refreshFiles()
        status = "تم حفظ $count ملف صوت داخل مجلد المشروع"
    }

    fun openExternal(url: String) {
        try {
            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            Toast.makeText(context, "تعذر فتح المتصفح", Toast.LENGTH_SHORT).show()
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(RsBg)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("استوديو تجهيز الموارد", color = accent, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            TextButton(onClick = onBack) { Text("← رجوع", color = RsCream, fontSize = 13.sp) }
        }

        // Stage tabs
        if (plan != null) {
            Row(
                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                listOf("1) الصور", "2) المؤثرات", "3) الصوت", "4) الحزمة").forEachIndexed { idx, lbl ->
                    val target = idx + 1
                    val active = step == target
                    Surface(
                        modifier = Modifier.clickable {
                            step = target
                            val p = plan!!
                            currentWebUrl = when (target) {
                                1 -> "https://gemini.google.com"
                                2 -> {
                                    val q = p.sfxQueries.getOrNull(sfxIdx)?.query ?: "cinematic wind"
                                    "https://pixabay.com/sound-effects/search/" + URLEncoder.encode(q, "UTF-8") + "/"
                                }
                                3 -> "https://aistudio.google.com/generate-speech"
                                else -> currentWebUrl
                            }
                        },
                        shape = RoundedCornerShape(10.dp),
                        color = if (active) accent else RsCard,
                        border = BorderStroke(1.dp, accent.copy(alpha = if (active) 1f else 0.4f))
                    ) {
                        Text(
                            lbl,
                            color = if (active) RsBg else RsCream,
                            fontSize = 12.sp,
                            fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                }
            }
        }

        if (status.isNotBlank()) {
            Text(status, color = RsGreen, fontSize = 12.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        // Step 0: Paste Resource Plan JSON
        if (step == 0 || plan == null) {
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = RsCard),
                    border = BorderStroke(1.dp, accent.copy(alpha = 0.6f))
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("ألصق قائمة الموارد التي أنتجها Gemini", color = RsGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "تتضمن برومتات الصور المرقمة (1.png, 2.png...)، كلمات البحث الإنجليزية للمؤثرات، ونص Gemini TTS مع Style.",
                            color = RsMuted, fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = rawPlan,
                            onValueChange = { rawPlan = it },
                            modifier = Modifier.fillMaxWidth().height(200.dp),
                            placeholder = { Text("{ \"title\": \"...\", \"images\": [...], \"sfx_queries\": [...], \"tts\": {...} }", color = RsMuted, fontSize = 11.sp) },
                            textStyle = androidx.compose.ui.text.TextStyle(color = RsCream, fontSize = 12.sp)
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = rawPlan.isNotBlank(),
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                            onClick = {
                                try {
                                    val parsed = ResourcePlan.parse(rawPlan)
                                    plan = parsed
                                    imgIdx = 0; sfxIdx = 0
                                    step = 1
                                    currentWebUrl = "https://gemini.google.com"
                                    status = "تم تجهيز ${parsed.images.size} صورة و${parsed.sfxQueries.size} بحث صوتي"
                                } catch (e: Exception) {
                                    status = "تعذّر قراءة قائمة الموارد: ${e.message ?: "تأكد من صيغة JSON"}"
                                }
                            }
                        ) { Text("بدء الحصول على الموارد", fontWeight = FontWeight.Bold) }
                    }
                }
                OutlinedButton(
                    modifier = Modifier.fillMaxWidth(),
                    onClick = {
                        ProjectWorkspace.clear(context)
                        refreshFiles()
                        status = "تم مسح ملفات المشروع المؤقتة"
                    }
                ) { Text("مسح المشروع المؤقت (بدء قصة جديدة)", color = RsMuted, fontSize = 12.sp) }
            }
        } else if (step == 1) {
            val p = plan!!
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = RsCard),
                    border = BorderStroke(1.dp, accent)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("توليد الصور في تطبيق Gemini بنافذة عائمة", color = RsGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "اضغط الزر بالأسفل لإظهار نافذة عائمة قابلة للسحب فوق تطبيق Gemini، فيها زر نسخ البرومت وملاحظة المرجع والسابق/التالي. بعد توليد الصور استوردها هنا.",
                            color = RsMuted, fontSize = 12.sp
                        )
                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = p.images.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                            shape = RoundedCornerShape(12.dp),
                            onClick = {
                                val canDraw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                                    Settings.canDrawOverlays(context)
                                } else true
                                if (!canDraw) {
                                    try {
                                        val permIntent = Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                        context.startActivity(permIntent)
                                        status = "فعّل خيار «العرض فوق التطبيقات الأخرى» ثم اضغط الزر مرة أخرى"
                                    } catch (_: Exception) {
                                        status = "يرجى تفعيل إذن العرض فوق التطبيقات من الإعدادات"
                                    }
                                } else {
                                    FloatingPromptService.start(context, p.images)
                                    status = "تم تشغيل النافذة العائمة! افتح تطبيق Gemini الآن وابدأ توليد الصور."
                                    // Try opening Gemini app directly if installed
                                    val gm = context.packageManager.getLaunchIntentForPackage("com.google.android.apps.bard")
                                    if (gm != null) {
                                        try { context.startActivity(gm) } catch (_: Exception) {}
                                    } else {
                                        openExternal("https://gemini.google.com")
                                    }
                                }
                            }
                        ) { Text("تشغيل النافذة العائمة فوق Gemini", fontWeight = FontWeight.Bold) }

                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = { manualImagePicker.launch(arrayOf("image/*")) }
                            ) { Text("استيراد صورة (${savedImages.size})", color = RsCream, fontSize = 12.sp) }
                            OutlinedButton(
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    FloatingPromptService.stop(context)
                                    status = "تم إغلاق النافذة العائمة"
                                }
                            ) { Text("إغلاق العائمة", color = RsMuted, fontSize = 12.sp) }
                        }
                    }
                }

                // Numbered list of image prompts (with manual copy fallback)
                p.images.forEachIndexed { i, item ->
                    val saved = savedImages.any { it.first == item.file }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        colors = CardDefaults.cardColors(containerColor = RsCard),
                        border = BorderStroke(1.dp, if (saved) RsGreen.copy(alpha = 0.7f) else RsMuted.copy(alpha = 0.35f))
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text("${i + 1}. ${item.file}" + (if (saved) " ✓" else ""), color = if (saved) RsGreen else RsGold, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                                TextButton(
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                    onClick = {
                                        imgIdx = i
                                        clipboard.setText(AnnotatedString(item.prompt))
                                        status = "تم نسخ برومت ${item.file}"
                                    }
                                ) { Text("نسخ", color = RsCyan, fontSize = 11.sp) }
                            }
                            if (item.refNote.isNotBlank() || item.shot.isNotBlank()) {
                                Text(
                                    listOfNotNull(
                                        item.shot.takeIf { it.isNotBlank() },
                                        item.refNote.takeIf { it.isNotBlank() }?.let { "المرجع: $it" }
                                    ).joinToString(" · "),
                                    color = RsCyan, fontSize = 11.sp
                                )
                            }
                            Text(item.prompt, color = RsCream.copy(alpha = 0.85f), fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
        } else if (step in 2..3) {
            val p = plan!!
            // Floating compact control bar above the embedded browser
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = RsCard),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.8f))
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    when (step) {
                        1 -> {
                            val item = p.images.getOrNull(imgIdx)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    if (item != null) "صورة ${imgIdx + 1}/${p.images.size} · ${item.file}" else "لا توجد صور",
                                    color = RsGold, fontSize = 13.sp, fontWeight = FontWeight.Bold
                                )
                                Text("محفوظ: ${savedImages.size}", color = RsGreen, fontSize = 11.sp)
                            }
                            if (item != null) {
                                if (item.refNote.isNotBlank() || item.shot.isNotBlank()) {
                                    Text(
                                        listOfNotNull(
                                            item.shot.takeIf { it.isNotBlank() },
                                            item.refNote.takeIf { it.isNotBlank() }?.let { "المرجع: $it" }
                                        ).joinToString(" · "),
                                        color = RsCyan, fontSize = 11.sp
                                    )
                                }
                                Text(item.prompt, color = RsCream, fontSize = 11.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Button(
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                                        onClick = {
                                            clipboard.setText(AnnotatedString(item.prompt))
                                            status = "تم نسخ برومت ${item.file}"
                                        }
                                    ) { Text("نسخ البرومت", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                                    OutlinedButton(
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        onClick = { manualImagePicker.launch(arrayOf("image/*")) }
                                    ) { Text("استيراد", color = RsCream, fontSize = 11.sp) }
                                    OutlinedButton(
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        enabled = imgIdx > 0,
                                        onClick = { imgIdx-- }
                                    ) { Text("السابق", color = RsCream, fontSize = 11.sp) }
                                    OutlinedButton(
                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                        enabled = imgIdx < p.images.lastIndex,
                                        onClick = { imgIdx++ }
                                    ) { Text("التالي", color = RsCream, fontSize = 11.sp) }
                                }
                            }
                        }
                        2 -> {
                            Row(
                                modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                p.sfxQueries.forEachIndexed { i, q ->
                                    val sel = i == sfxIdx
                                    Surface(
                                        modifier = Modifier.clickable {
                                            sfxIdx = i
                                            val url = "https://pixabay.com/sound-effects/search/" + URLEncoder.encode(q.query, "UTF-8") + "/"
                                            currentWebUrl = url
                                            webViewRef?.loadUrl(url)
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        color = if (sel) RsCyan.copy(alpha = 0.25f) else RsBg,
                                        border = BorderStroke(1.dp, if (sel) RsCyan else RsMuted.copy(alpha = 0.4f))
                                    ) {
                                        Text(q.label, color = if (sel) RsCyan else RsCream, fontSize = 11.sp,
                                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp))
                                    }
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                                Text("أصوات محفوظة: ${savedAudio.size}", color = RsGreen, fontSize = 11.sp, modifier = Modifier.weight(1f))
                                OutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    onClick = { manualAudioPicker.launch(arrayOf("audio/*")) }
                                ) { Text("استيراد أصوات", color = RsCream, fontSize = 11.sp) }
                                OutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    onClick = { openExternal(currentWebUrl) }
                                ) { Text("فتح خارجياً", color = RsCyan, fontSize = 11.sp) }
                            }
                        }
                        3 -> {
                            Text("تسجيل صوت الراوي (Gemini TTS)", color = RsGold, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Button(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                                    onClick = {
                                        clipboard.setText(AnnotatedString(p.ttsStyle))
                                        status = "تم نسخ نص الـ Style"
                                    }
                                ) { Text("نسخ Style", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                                Button(
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                                    colors = ButtonDefaults.buttonColors(containerColor = RsCyan, contentColor = RsBg),
                                    onClick = {
                                        clipboard.setText(AnnotatedString(p.ttsScript))
                                        status = "تم نسخ النص الصوتي بالوسوم"
                                    }
                                ) { Text("نسخ السكربت", fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                                OutlinedButton(
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                                    onClick = { manualAudioPicker.launch(arrayOf("audio/*")) }
                                ) { Text("استيراد الصوت", color = RsCream, fontSize = 11.sp) }
                            }
                            TextButton(
                                contentPadding = PaddingValues(0.dp),
                                onClick = { openExternal(currentWebUrl) }
                            ) { Text("إن تعذّر تسجيل الدخول هنا، اضغط لفتح AI Studio في Chrome", color = RsCyan, fontSize = 11.sp) }
                        }
                    }
                }
            }

            // Embedded WebView Browser
            Card(
                modifier = Modifier.fillMaxWidth().weight(1f),
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, RsMuted.copy(alpha = 0.35f))
            ) {
                AndroidView(
                    factory = { ctx ->
                        WebView(ctx).apply {
                            settings.javaScriptEnabled = true
                            settings.domStorageEnabled = true
                            settings.allowFileAccess = true
                            settings.useWideViewPort = true
                            settings.loadWithOverviewMode = true
                            CookieManager.getInstance().setAcceptCookie(true)
                            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                            webChromeClient = WebChromeClient()
                            webViewClient = WebViewClient()
                            setDownloadListener(DownloadListener { dlUrl, _, contentDisposition, mimeType, _ ->
                                val guessed = URLUtil.guessFileName(dlUrl, contentDisposition, mimeType)
                                val targetDir = if (step == 1 || mimeType?.startsWith("image/") == true) {
                                    ProjectWorkspace.imagesDir(ctx)
                                } else {
                                    ProjectWorkspace.audioDir(ctx)
                                }
                                val targetName = if (step == 1) {
                                    p.images.getOrNull(imgIdx)?.file ?: "${savedImages.size + 1}.png"
                                } else guessed
                                val dest = File(targetDir, targetName)
                                thread(name = "rs-download") {
                                    try {
                                        val conn = (URL(dlUrl).openConnection() as HttpURLConnection).apply {
                                            connectTimeout = 15_000
                                            readTimeout = 30_000
                                            val ck = CookieManager.getInstance().getCookie(dlUrl)
                                            if (!ck.isNullOrBlank()) setRequestProperty("Cookie", ck)
                                        }
                                        conn.inputStream.use { inp ->
                                            FileOutputStream(dest).use { out -> inp.copyTo(out) }
                                        }
                                        conn.disconnect()
                                        (ctx as? android.app.Activity)?.runOnUiThread {
                                            refreshFiles()
                                            status = "تم حفظ $targetName داخل المشروع"
                                            if (step == 1 && imgIdx < p.images.lastIndex) imgIdx++
                                        }
                                    } catch (_: Exception) {
                                        (ctx as? android.app.Activity)?.runOnUiThread {
                                            Toast.makeText(ctx, "حمّله خارجياً ثم اضغط استيراد", Toast.LENGTH_SHORT).show()
                                        }
                                    }
                                }
                            })
                            loadUrl(currentWebUrl)
                            webViewRef = this
                        }
                    },
                    update = { wv ->
                        if (wv.url != currentWebUrl && currentWebUrl.startsWith("http")) {
                            wv.loadUrl(currentWebUrl)
                        }
                    },
                    modifier = Modifier.fillMaxSize()
                )
            }
        } else if (step == 4) {
            val p = plan!!
            Column(
                modifier = Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = RsCard),
                    border = BorderStroke(1.dp, accent)
                ) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("جاهز لتجهيز الحزمة وإرسالها لـ Gemini", color = RsGold, fontSize = 16.sp, fontWeight = FontWeight.Bold)
                        Text("الصور المحفوظة (${savedImages.size}): " + savedImages.joinToString("، ") { it.first }, color = RsCream, fontSize = 12.sp)
                        Text("ملفات الصوت المحفوظة (${savedAudio.size}): " + savedAudio.joinToString("، ") { it.first }, color = RsCream, fontSize = 12.sp)

                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = savedAudio.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                            onClick = {
                                thread(name = "rs-zip") {
                                    try {
                                        val (zipFile, brief) = ProjectWorkspace.buildZipBundle(context, p)
                                        // Save a copy to Downloads so user can easily attach it in Gemini
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                                            val cv = ContentValues().apply {
                                                put(MediaStore.Downloads.DISPLAY_NAME, zipFile.name)
                                                put(MediaStore.Downloads.MIME_TYPE, "application/zip")
                                                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/StoryLoom")
                                            }
                                            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                                            if (uri != null) {
                                                context.contentResolver.openOutputStream(uri)?.use { out ->
                                                    zipFile.inputStream().use { inp -> inp.copyTo(out) }
                                                }
                                            }
                                        }
                                        (context as? android.app.Activity)?.runOnUiThread {
                                            clipboard.setText(AnnotatedString(brief))
                                            status = "تم حفظ ${zipFile.name} في Downloads/StoryLoom ونسخ البرومت التوجيهي!"
                                        }
                                    } catch (e: Exception) {
                                        (context as? android.app.Activity)?.runOnUiThread {
                                            status = "فشل تجهيز الحزمة: ${e.message ?: "خطأ"}"
                                        }
                                    }
                                }
                            }
                        ) { Text("تجهيز الحزمة (.zip) + نسخ البرومت التوجيهي", fontWeight = FontWeight.Bold) }

                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            colors = ButtonDefaults.buttonColors(containerColor = RsGreen, contentColor = RsBg),
                            onClick = {
                                refreshFiles()
                                onApplyAssets(savedImages, savedAudio)
                            }
                        ) { Text("تحميل الموارد إلى صفحة التوليد", fontWeight = FontWeight.Bold) }
                    }
                }
            }
        }
    }
}