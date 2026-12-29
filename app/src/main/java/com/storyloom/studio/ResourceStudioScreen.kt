package com.storyloom.studio

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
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
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDirection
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
private val RsRed = Color(0xFFFF6B6B)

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

data class StagedImage(
    val id: Long,
    val originalName: String,
    val tempFile: File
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

private fun isCharRefName(name: String): Boolean {
    return name.trim().lowercase().startsWith("char_ref")
}

private fun buildSfxUrl(query: String, site: String): String {
    val clean = query.trim().replace(Regex("\\s+"), " ").ifEmpty { "wind" }
    return if (site == "mixkit") {
        val slug = clean.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').ifEmpty { "wind" }
        "https://mixkit.co/free-sound-effects/$slug/"
    } else {
        // Use %20 instead of URLEncoder's '+' so Pixabay treats words separately
        val pct = clean.replace(" ", "%20")
        "https://pixabay.com/sound-effects/search/$pct/"
    }
}

private object ProjectWorkspace {
    fun rootDir(context: Context): File {
        val d = File(context.filesDir, "fc_workspace")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun imagesDir(context: Context): File = File(rootDir(context), "images").apply { if (!exists()) mkdirs() }
    fun stagingDir(context: Context): File = File(rootDir(context), "staging").apply { if (!exists()) mkdirs() }
    fun audioDir(context: Context): File = File(rootDir(context), "audio").apply { if (!exists()) mkdirs() }

    fun charRefFile(context: Context): File? {
        return imagesDir(context).listFiles()
            ?.firstOrNull { it.isFile && it.length() > 0 && isCharRefName(it.name) }
    }

    /** Returns only numbered scene images (excludes char_ref.png). */
    fun listImages(context: Context): List<Pair<String, Uri>> {
        val files = imagesDir(context).listFiles()
            ?.filter { it.isFile && it.length() > 0 && !isCharRefName(it.name) }
            ?: emptyList()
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
        imagesDir(context); stagingDir(context); audioDir(context)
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
- الصور بالترتيب التالي (كل صورة في لحظتها ومدّتها الدقيقة بحسب صوت الراوي — لا تُدخل char_ref.png ضمن المشاهد):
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
    var sfxSite by remember { mutableStateOf("pixabay") } // "pixabay" | "mixkit"
    var sfxQueryText by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("") }

    var savedImages by remember { mutableStateOf(ProjectWorkspace.listImages(context)) }
    var hasCharRef by remember { mutableStateOf(ProjectWorkspace.charRefFile(context) != null) }
    var stagedImages by remember { mutableStateOf<List<StagedImage>>(emptyList()) }
    var nextStageId by remember { mutableStateOf(1L) }
    var jumpTargetIdx by remember { mutableStateOf<Int?>(null) }
    var jumpTargetText by remember { mutableStateOf("") }

    var savedAudio by remember { mutableStateOf(ProjectWorkspace.listAudio(context)) }
    var currentWebUrl by remember { mutableStateOf("https://gemini.google.com") }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }

    fun refreshFiles() {
        savedImages = ProjectWorkspace.listImages(context)
        hasCharRef = ProjectWorkspace.charRefFile(context) != null
        savedAudio = ProjectWorkspace.listAudio(context)
    }

    // Separate picker for char_ref.png so it never mixes into scene numbering
    val planFileLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            try {
                val txt = context.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
                if (txt.isBlank()) {
                    status = "الملف فارغ."
                } else {
                    rawPlan = txt
                    try {
                        val parsed = ResourcePlan.parse(txt)
                        plan = parsed
                        imgIdx = 0; sfxIdx = 0
                        sfxQueryText = parsed.sfxQueries.firstOrNull()?.query ?: "cinematic wind"
                        step = 1
                        currentWebUrl = "https://gemini.google.com"
                        status = "تم استيراد الملف وتجهيز ${parsed.images.size} صورة و${parsed.sfxQueries.size} بحث صوتي"
                    } catch (e: Exception) {
                        status = "تم استيراد النص، لكن تعذّر التحليل: ${e.message ?: "تحقق من JSON"}"
                    }
                }
            } catch (e: Exception) {
                status = "تعذّر فتح الملف: ${e.message ?: "خطأ غير معروف"}"
            }
        }
    }

    val charRefPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            val dest = File(ProjectWorkspace.imagesDir(context), "char_ref.png")
            try {
                context.contentResolver.openInputStream(uri)?.use { inp ->
                    FileOutputStream(dest).use { out -> inp.copyTo(out) }
                }
                refreshFiles()
                status = "تم حفظ مرجع الشخصية باسم char_ref.png (مستثنى من ترقيم المشاهد)"
            } catch (e: Exception) {
                status = "فشل حفظ مرجع الشخصية: ${e.message ?: "خطأ"}"
            }
        }
    }

    // Multi-image picker for scene images -> staging list for reordering & renaming
    val multiImagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        val sDir = ProjectWorkspace.stagingDir(context)
        val added = mutableListOf<StagedImage>()
        var idCursor = nextStageId
        for (u in uris) {
            val origName = queryName(context, u, "img_${idCursor}.png")
            if (isCharRefName(origName)) {
                val dest = File(ProjectWorkspace.imagesDir(context), "char_ref.png")
                try {
                    context.contentResolver.openInputStream(u)?.use { inp ->
                        FileOutputStream(dest).use { out -> inp.copyTo(out) }
                    }
                } catch (_: Exception) {}
                continue
            }
            val tempF = File(sDir, "staged_${idCursor}_${System.currentTimeMillis()}.img")
            try {
                context.contentResolver.openInputStream(u)?.use { inp ->
                    FileOutputStream(tempF).use { out -> inp.copyTo(out) }
                }
                added.add(StagedImage(idCursor, origName, tempF))
                idCursor++
            } catch (_: Exception) {}
        }
        nextStageId = idCursor
        stagedImages = stagedImages + added
        refreshFiles()
        status = "تمت إضافة ${added.size} صورة لقائمة الترتيب. رتّبها ثم اضغط «اعتماد الترتيب وتسمية الصور»."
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

    fun searchSfx(q: String, site: String) {
        val url = buildSfxUrl(q, site)
        currentWebUrl = url
        webViewRef?.loadUrl(url)
    }

    // Jump-to-position dialog for quick reordering (e.g. move war.png from #3 to #1)
    jumpTargetIdx?.let { fromIdx ->
        val item = stagedImages.getOrNull(fromIdx)
        if (item != null) {
            AlertDialog(
                onDismissRequest = { jumpTargetIdx = null },
                containerColor = RsCard,
                title = { Text("نقل الصورة إلى موضع آخر", color = RsGold, fontSize = 16.sp, fontWeight = FontWeight.Bold) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            "${item.originalName} (حالياً #${fromIdx + 1} من ${stagedImages.size})",
                            color = RsCream,
                            fontSize = 12.sp
                        )
                        OutlinedTextField(
                            value = jumpTargetText,
                            onValueChange = { v -> jumpTargetText = v.filter { it.isDigit() } },
                            label = { Text("الرقم الجديد (1..${stagedImages.size})", color = RsMuted, fontSize = 12.sp) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            textStyle = androidx.compose.ui.text.TextStyle(color = RsCream, fontSize = 14.sp)
                        )
                    }
                },
                confirmButton = {
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                        onClick = {
                            val newPos = jumpTargetText.toIntOrNull()?.coerceIn(1, stagedImages.size)
                            if (newPos != null) {
                                val mutable = stagedImages.toMutableList()
                                val moved = mutable.removeAt(fromIdx)
                                mutable.add(newPos - 1, moved)
                                stagedImages = mutable
                                status = "تم نقل ${item.originalName} إلى الموضع #$newPos (${newPos}.png)"
                            }
                            jumpTargetIdx = null
                        }
                    ) { Text("نقل", fontWeight = FontWeight.Bold) }
                },
                dismissButton = {
                    TextButton(onClick = { jumpTargetIdx = null }) { Text("إلغاء", color = RsMuted) }
                }
            )
        } else {
            jumpTargetIdx = null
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
                                    val q = sfxQueryText.ifBlank { p.sfxQueries.getOrNull(sfxIdx)?.query ?: "cinematic wind" }
                                    sfxQueryText = q
                                    buildSfxUrl(q, sfxSite)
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
                            "تتضمن برومتات الصور المرقمة (char_ref.png ثم 1.png, 2.png...)، كلمات البحث الإنجليزية للمؤثرات، ونص Gemini TTS مع Style.",
                            color = RsMuted, fontSize = 12.sp
                        )
                        OutlinedButton(
                            modifier = Modifier.fillMaxWidth(),
                            border = BorderStroke(1.dp, RsGold.copy(alpha = 0.7f)),
                            onClick = { planFileLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                        ) { Text("📂 استيراد ملف قائمة الموارد (JSON / TXT)", color = RsGold, fontWeight = FontWeight.Bold, fontSize = 12.sp) }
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
                                    sfxQueryText = parsed.sfxQueries.firstOrNull()?.query ?: "cinematic wind"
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
                        stagedImages = emptyList()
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
                // Floating overlay launcher + multi-image import
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(14.dp),
                    colors = CardDefaults.cardColors(containerColor = RsCard),
                    border = BorderStroke(1.dp, accent)
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("توليد الصور في تطبيق Gemini بنافذة عائمة", color = RsGold, fontSize = 15.sp, fontWeight = FontWeight.Bold)
                        Text(
                            "شغّل النافذة العائمة فوق Gemini لتوليد الصور، ثم ارفع صور المشاهد دفعة واحدة ورتّبها قبل التسمية التلقائية.",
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
                                onClick = { multiImagePicker.launch(arrayOf("image/*")) }
                            ) { Text("استيراد صور متعددة", color = RsCream, fontSize = 12.sp) }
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

                // Separate pinned slot for char_ref.png so it never mixes into scene numbering
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = RsCard),
                    border = BorderStroke(1.dp, if (hasCharRef) RsGreen.copy(alpha = 0.7f) else RsCyan.copy(alpha = 0.5f))
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                "مرجع الشخصية (char_ref.png)" + if (hasCharRef) " ✓" else "",
                                color = if (hasCharRef) RsGreen else RsCyan,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                "مفصول تماماً عن ترقيم المشاهد (1.png, 2.png...)",
                                color = RsMuted,
                                fontSize = 11.sp
                            )
                        }
                        OutlinedButton(
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                            onClick = { charRefPicker.launch(arrayOf("image/*")) }
                        ) { Text(if (hasCharRef) "تبديل" else "رفع المرجع", color = RsCyan, fontSize = 11.sp) }
                    }
                }

                // Reorder & auto-rename staged images card
                if (stagedImages.isNotEmpty()) {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(14.dp),
                        colors = CardDefaults.cardColors(containerColor = RsCard),
                        border = BorderStroke(1.dp, RsCyan.copy(alpha = 0.7f))
                    ) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    "ترتيب الصور قبل التسمية (${stagedImages.size})",
                                    color = RsGold,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Bold
                                )
                                TextButton(
                                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                    onClick = {
                                        stagedImages.forEach { try { it.tempFile.delete() } catch (_: Exception) {} }
                                        stagedImages = emptyList()
                                    }
                                ) { Text("مسح القائمة", color = RsRed, fontSize = 11.sp) }
                            }

                            stagedImages.forEachIndexed { idx, img ->
                                Surface(
                                    modifier = Modifier.fillMaxWidth(),
                                    shape = RoundedCornerShape(10.dp),
                                    color = RsBg,
                                    border = BorderStroke(1.dp, RsMuted.copy(alpha = 0.28f))
                                ) {
                                    Column(
                                        modifier = Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        // Line 1: Full original filename + target numbered filename (forced LTR)
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                "${idx + 1}.png",
                                                color = RsGold,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Bold,
                                                style = androidx.compose.ui.text.TextStyle(textDirection = TextDirection.Ltr)
                                            )
                                            Text(
                                                img.originalName,
                                                color = RsCream,
                                                fontSize = 12.sp,
                                                fontWeight = FontWeight.Medium,
                                                maxLines = 2,
                                                overflow = TextOverflow.Ellipsis,
                                                style = androidx.compose.ui.text.TextStyle(textDirection = TextDirection.Ltr),
                                                modifier = Modifier.weight(1f).padding(start = 8.dp)
                                            )
                                        }
                                        // Line 2: Compact action pills (no Material3 64dp minWidth bloat)
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Surface(
                                                shape = RoundedCornerShape(7.dp),
                                                color = if (idx > 0) RsCard else RsBg,
                                                border = BorderStroke(1.dp, RsMuted.copy(alpha = if (idx > 0) 0.45f else 0.18f)),
                                                modifier = Modifier.clickable(enabled = idx > 0) {
                                                    val m = stagedImages.toMutableList()
                                                    val tmp = m[idx]
                                                    m[idx] = m[idx - 1]
                                                    m[idx - 1] = tmp
                                                    stagedImages = m
                                                }
                                            ) {
                                                Text(
                                                    "↑",
                                                    color = if (idx > 0) RsCream else RsMuted.copy(alpha = 0.4f),
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                                )
                                            }
                                            Surface(
                                                shape = RoundedCornerShape(7.dp),
                                                color = if (idx < stagedImages.lastIndex) RsCard else RsBg,
                                                border = BorderStroke(1.dp, RsMuted.copy(alpha = if (idx < stagedImages.lastIndex) 0.45f else 0.18f)),
                                                modifier = Modifier.clickable(enabled = idx < stagedImages.lastIndex) {
                                                    val m = stagedImages.toMutableList()
                                                    val tmp = m[idx]
                                                    m[idx] = m[idx + 1]
                                                    m[idx + 1] = tmp
                                                    stagedImages = m
                                                }
                                            ) {
                                                Text(
                                                    "↓",
                                                    color = if (idx < stagedImages.lastIndex) RsCream else RsMuted.copy(alpha = 0.4f),
                                                    fontSize = 13.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                                                )
                                            }
                                            Surface(
                                                shape = RoundedCornerShape(7.dp),
                                                color = RsCyan.copy(alpha = 0.14f),
                                                border = BorderStroke(1.dp, RsCyan.copy(alpha = 0.6f)),
                                                modifier = Modifier.clickable {
                                                    jumpTargetIdx = idx
                                                    jumpTargetText = (idx + 1).toString()
                                                }
                                            ) {
                                                Text(
                                                    "# نقل لرقم",
                                                    color = RsCyan,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                                )
                                            }
                                            Spacer(modifier = Modifier.weight(1f))
                                            Surface(
                                                shape = RoundedCornerShape(7.dp),
                                                color = RsRed.copy(alpha = 0.14f),
                                                border = BorderStroke(1.dp, RsRed.copy(alpha = 0.55f)),
                                                modifier = Modifier.clickable {
                                                    try { img.tempFile.delete() } catch (_: Exception) {}
                                                    stagedImages = stagedImages.toMutableList().also { it.removeAt(idx) }
                                                }
                                            ) {
                                                Text(
                                                    "✕",
                                                    color = RsRed,
                                                    fontSize = 11.sp,
                                                    fontWeight = FontWeight.Bold,
                                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }

                            Button(
                                modifier = Modifier.fillMaxWidth(),
                                colors = ButtonDefaults.buttonColors(containerColor = RsGreen, contentColor = RsBg),
                                onClick = {
                                    val dir = ProjectWorkspace.imagesDir(context)
                                    // Clear old numbered images only (never touch char_ref.png!)
                                    dir.listFiles()?.forEach { f ->
                                        if (f.isFile && !isCharRefName(f.name)) {
                                            try { f.delete() } catch (_: Exception) {}
                                        }
                                    }
                                    var savedCount = 0
                                    stagedImages.forEachIndexed { i, img ->
                                        val dest = File(dir, "${i + 1}.png")
                                        try {
                                            img.tempFile.inputStream().use { inp ->
                                                FileOutputStream(dest).use { out -> inp.copyTo(out) }
                                            }
                                            savedCount++
                                        } catch (_: Exception) {}
                                        try { img.tempFile.delete() } catch (_: Exception) {}
                                    }
                                    stagedImages = emptyList()
                                    refreshFiles()
                                    status = "تم اعتماد الترتيب وحفظ $savedCount صورة بأسماء (1.png .. $savedCount.png)"
                                }
                            ) { Text("اعتماد الترتيب وتسمية الصور", fontWeight = FontWeight.Bold) }
                        }
                    }
                } else if (savedImages.isNotEmpty()) {
                    Text(
                        "الصور المعتمدة حالياً: ${savedImages.size} (${savedImages.first().first} .. ${savedImages.last().first})",
                        color = RsGreen,
                        fontSize = 12.sp
                    )
                }

                // Numbered list of image prompts (with manual copy fallback)
                p.images.forEachIndexed { i, item ->
                    val saved = if (isCharRefName(item.file)) {
                        hasCharRef
                    } else {
                        savedImages.any { it.first == item.file }
                    }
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
                                Text(
                                    "${i + 1}. ${item.file}" + (if (saved) " ✓" else ""),
                                    color = if (saved) RsGreen else RsGold,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Bold
                                )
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
            // Compact control bar above the embedded browser
            Card(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = RsCard),
                border = BorderStroke(1.dp, accent.copy(alpha = 0.8f))
            ) {
                Column(modifier = Modifier.padding(10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (step == 2) {
                        // Quick suggestion chips from Gemini's sfx_queries
                        Row(
                            modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            p.sfxQueries.forEachIndexed { i, q ->
                                val sel = i == sfxIdx
                                Surface(
                                    modifier = Modifier.clickable {
                                        sfxIdx = i
                                        sfxQueryText = q.query
                                        searchSfx(q.query, sfxSite)
                                    },
                                    shape = RoundedCornerShape(10.dp),
                                    color = if (sel) RsCyan.copy(alpha = 0.25f) else RsBg,
                                    border = BorderStroke(1.dp, if (sel) RsCyan else RsMuted.copy(alpha = 0.4f))
                                ) {
                                    Text(
                                        q.label,
                                        color = if (sel) RsCyan else RsCream,
                                        fontSize = 11.sp,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }

                        // Site switcher: Pixabay | Mixkit
                        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("الموقع:", color = RsMuted, fontSize = 11.sp)
                            listOf("pixabay" to "Pixabay", "mixkit" to "Mixkit").forEach { (id, label) ->
                                val active = sfxSite == id
                                Surface(
                                    modifier = Modifier.clickable {
                                        sfxSite = id
                                        searchSfx(sfxQueryText, id)
                                    },
                                    shape = RoundedCornerShape(8.dp),
                                    color = if (active) accent else RsBg,
                                    border = BorderStroke(1.dp, if (active) accent else RsMuted.copy(alpha = 0.4f))
                                ) {
                                    Text(
                                        label,
                                        color = if (active) RsBg else RsCream,
                                        fontSize = 11.sp,
                                        fontWeight = if (active) FontWeight.Bold else FontWeight.Normal,
                                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                                    )
                                }
                            }
                        }

                        // Editable search box (no '+' encoding bug!)
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = sfxQueryText,
                                onValueChange = { sfxQueryText = it },
                                modifier = Modifier.weight(1f),
                                singleLine = true,
                                placeholder = { Text("اكتب كلمة بحث إنجليزية...", color = RsMuted, fontSize = 11.sp) },
                                textStyle = androidx.compose.ui.text.TextStyle(color = RsCream, fontSize = 12.sp)
                            )
                            Button(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                                colors = ButtonDefaults.buttonColors(containerColor = RsCyan, contentColor = RsBg),
                                onClick = { searchSfx(sfxQueryText, sfxSite) }
                            ) { Text("بحث", fontSize = 12.sp, fontWeight = FontWeight.Bold) }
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
                    } else {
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
                                val targetDir = if (mimeType?.startsWith("image/") == true) {
                                    ProjectWorkspace.imagesDir(ctx)
                                } else {
                                    ProjectWorkspace.audioDir(ctx)
                                }
                                val dest = File(targetDir, guessed)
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
                                            status = "تم حفظ $guessed داخل المشروع"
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
                        Text(
                            "الصور المعتمدة (${savedImages.size}): " +
                                (if (savedImages.size <= 12) savedImages.joinToString("، ") { it.first }
                                else "${savedImages.first().first} .. ${savedImages.last().first}"),
                            color = RsCream,
                            fontSize = 12.sp
                        )
                        if (hasCharRef) {
                            Text("مرجع الشخصية: char_ref.png (مستثنى تلقائياً من المشاهد)", color = RsCyan, fontSize = 11.sp)
                        }
                        Text("ملفات الصوت المحفوظة (${savedAudio.size}): " + savedAudio.joinToString("، ") { it.first }, color = RsCream, fontSize = 12.sp)

                        Button(
                            modifier = Modifier.fillMaxWidth(),
                            enabled = savedAudio.isNotEmpty(),
                            colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = RsBg),
                            onClick = {
                                thread(name = "rs-zip") {
                                    try {
                                        val (zipFile, brief) = ProjectWorkspace.buildZipBundle(context, p)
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