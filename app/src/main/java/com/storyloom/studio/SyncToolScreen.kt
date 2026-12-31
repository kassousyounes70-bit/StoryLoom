package com.storyloom.studio

import android.annotation.SuppressLint
import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.content.ClipData
import android.content.ClipboardManager
import android.provider.MediaStore
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import java.io.File

private const val SYNC_PREFS = "storyloom_sync_tool_prefs"
private const val KEY_HAS_PROJECT = "has_saved_project"

private fun syncTmpDir(context: Context): File =
    File(context.filesDir, "sl_sync_tmp").apply { if (!exists()) mkdirs() }

private fun wipeAllSyncProjectData(context: Context, webView: WebView?) {
    try {
        webView?.evaluateJavascript("if (window.SL_WIPE_ALL) window.SL_WIPE_ALL();", null)
    } catch (_: Exception) {}
    try {
        WebStorage.getInstance().deleteAllData()
    } catch (_: Exception) {}
    try {
        CookieManager.getInstance().removeAllCookies(null)
        CookieManager.getInstance().flush()
    } catch (_: Exception) {}
    try {
        webView?.clearCache(true)
        webView?.clearHistory()
        webView?.clearFormData()
    } catch (_: Exception) {}
    try {
        val tmp = File(context.filesDir, "sl_sync_tmp")
        if (tmp.exists()) tmp.deleteRecursively()
    } catch (_: Exception) {}
    try {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HAS_PROJECT, false).apply()
    } catch (_: Exception) {}
}

private fun saveExportedSyncJson(context: Context, filename: String, content: String): Boolean {
    return try {
        val safeName = if (filename.endsWith(".json", ignoreCase = true)) filename else "manual_sync.json"
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val cv = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, "application/json")
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/StoryLoom")
            }
            val uri = context.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv) ?: return false
            context.contentResolver.openOutputStream(uri)?.use { it.write(content.toByteArray(Charsets.UTF_8)) }
        } else {
            val outDir = File(context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS), "StoryLoom").apply { mkdirs() }
            File(outDir, safeName).writeText(content, Charsets.UTF_8)
        }
        true
    } catch (_: Exception) {
        false
    }
}

private class SyncExportBridge(private val context: Context) {
    @JavascriptInterface
    fun saveTextFile(filename: String, content: String) {
        val ok = saveExportedSyncJson(context, filename, content)
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            Toast.makeText(
                context,
                if (ok) "تم حفظ $filename في Downloads/StoryLoom" else "تعذّر حفظ الملف.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    @JavascriptInterface
    fun markProjectState(hasProject: Boolean) {
        context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_HAS_PROJECT, hasProject).apply()
    }
}

private fun Context.findActivity(): Activity? {
    var ctx: Context? = this
    while (ctx is ContextWrapper) {
        if (ctx is Activity) return ctx
        ctx = ctx.baseContext
    }
    return null
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
fun SyncToolScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val prefs = remember { context.getSharedPreferences(SYNC_PREFS, Context.MODE_PRIVATE) }
    var webViewRef by remember { mutableStateOf<WebView?>(null) }
    var showResumeDialog by remember {
        val hasSaved = prefs.getBoolean(KEY_HAS_PROJECT, false) ||
            (File(context.filesDir, "sl_sync_tmp").listFiles()?.isNotEmpty() == true)
        mutableStateOf(hasSaved)
    }
    var filePathCallback by remember { mutableStateOf<ValueCallback<Array<Uri>>?>(null) }
    var pendingWipeOnLoad by remember { mutableStateOf(false) }
    val blackBoxLogs = remember { mutableStateListOf<String>() }
    var hasBlackBoxError by remember { mutableStateOf(false) }
    var showBlackBox by remember { mutableStateOf(false) }

    fun bbLog(level: String, msg: String) {
        val ts = java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US).format(java.util.Date())
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            if (blackBoxLogs.size > 120) blackBoxLogs.removeAt(0)
            blackBoxLogs.add("[$ts] [$level] $msg")
            if (level == "ERR" || level == "JS-ERR") hasBlackBoxError = true
        }
    }

    val filePickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val cb = filePathCallback
        filePathCallback = null
        if (cb == null) return@rememberLauncherForActivityResult
        if (result.resultCode != Activity.RESULT_OK || result.data == null) {
            cb.onReceiveValue(null)
            return@rememberLauncherForActivityResult
        }
        val data = result.data!!
        val uris = ArrayList<Uri>()
        data.clipData?.let { clip ->
            for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris.add(it) }
        } ?: data.data?.let { uris.add(it) }
        cb.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
    }

    // Auto-switch to landscape for PowerDirector-style timeline editor & restore on exit
    DisposableEffect(Unit) {
        val activity = context.findActivity()
        val prevOrientation = activity?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        try {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } catch (_: Exception) {}
        onDispose {
            try {
                activity?.requestedOrientation = prevOrientation
            } catch (_: Exception) {}
            try {
                webViewRef?.evaluateJavascript("if (window.SL_HAS_PROJECT) window.SL_HAS_PROJECT(); else false;") { res ->
                    val has = res?.trim()?.equals("true", ignoreCase = true) == true
                    prefs.edit().putBoolean(KEY_HAS_PROJECT, has).apply()
                }
            } catch (_: Exception) {}
        }
    }

    if (showResumeDialog) {
        AlertDialog(
            onDismissRequest = { showResumeDialog = false },
            containerColor = Color(0xFF151929),
            title = {
                Text(
                    "مشروع مزامنة محفوظ",
                    color = Color(0xFFF3F6FC),
                    fontWeight = FontWeight.Bold,
                    fontSize = 16.sp
                )
            },
            text = {
                Text(
                    "يوجد مشروع محفوظ من جلسة سابقة. هل تريد إكمال العمل عليه أم بدء مشروع جديد وحذف جميع الملفات والبيانات المؤقتة بالكامل؟",
                    color = Color(0xFFBAC4DA),
                    fontSize = 13.sp
                )
            },
            confirmButton = {
                Button(
                    onClick = { showResumeDialog = false },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22C55E))
                ) { Text("إكمال المشروع الحالي") }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = {
                        showResumeDialog = false
                        pendingWipeOnLoad = true
                        wipeAllSyncProjectData(context, webViewRef)
                        webViewRef?.reload()
                        Toast.makeText(context, "تم مسح المشروع القديم وتنظيف كل الملفات المؤقتة.", Toast.LENGTH_SHORT).show()
                    }
                ) { Text("بدء مشروع جديد", color = Color(0xFFFCA5A5)) }
            }
        )
    }

    if (showBlackBox) {
        val fullText = if (blackBoxLogs.isEmpty()) "لا توجد سجلات بعد." else blackBoxLogs.joinToString("\n")
        AlertDialog(
            onDismissRequest = { showBlackBox = false },
            containerColor = Color(0xFF0E1320),
            title = {
                Text("الصندوق الأسود — سجل أداة المزامنة", color = Color(0xFFFDE68A), fontWeight = FontWeight.Bold, fontSize = 14.sp)
            },
            text = {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 120.dp, max = 260.dp)
                        .background(Color(0xFF05070C))
                        .padding(8.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(fullText, color = Color(0xFFCBD5E1), fontSize = 11.sp, lineHeight = 15.sp)
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("StoryLoom BlackBox", fullText))
                        Toast.makeText(context, "تم نسخ السجل!", Toast.LENGTH_SHORT).show()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF22D3EE))
                ) { Text("نسخ السجل", color = Color(0xFF041017), fontWeight = FontWeight.Bold) }
            },
            dismissButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = { blackBoxLogs.clear(); hasBlackBoxError = false }) {
                        Text("مسح", color = Color(0xFFFCA5A5))
                    }
                    TextButton(onClick = { showBlackBox = false }) {
                        Text("إغلاق", color = Color(0xFFCBD5E1))
                    }
                }
            }
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF0B0E17))
    ) {
        // Compact top bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color(0xFF121626))
                .padding(horizontal = 8.dp, vertical = 1.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(onClick = {
                webViewRef?.evaluateJavascript("if (window.SL_HAS_PROJECT) window.SL_HAS_PROJECT(); else false;") { res ->
                    val has = res?.trim()?.equals("true", ignoreCase = true) == true
                    prefs.edit().putBoolean(KEY_HAS_PROJECT, has).apply()
                    onBack()
                } ?: onBack()
            }) {
                Text("← حفظ ورجوع", color = Color(0xFFE5983E), fontWeight = FontWeight.SemiBold, fontSize = 12.sp)
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("أداة المزامنة", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 14.sp)
                TextButton(onClick = { showBlackBox = true }) {
                    Text(
                        if (hasBlackBoxError) "🐞 الصندوق (${blackBoxLogs.size})!" else "🐞 الصندوق (${blackBoxLogs.size})",
                        color = if (hasBlackBoxError) Color(0xFFF87171) else Color(0xFF94A3B8),
                        fontSize = 11.sp,
                        fontWeight = if (hasBlackBoxError) FontWeight.Bold else FontWeight.Normal
                    )
                }
            }
            TextButton(onClick = {
                wipeAllSyncProjectData(context, webViewRef)
                webViewRef?.reload()
                Toast.makeText(context, "تم بدء مشروع جديد وتنظيف البيانات.", Toast.LENGTH_SHORT).show()
            }) {
                Text("مشروع جديد", color = Color(0xFFFCA5A5), fontSize = 12.sp)
            }
        }

        AndroidView(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f),
            factory = { ctx ->
                syncTmpDir(ctx)
                try {
                    val sz = ctx.assets.open("storyloom_sync_tool.html").use { it.available() }
                    bbLog("INFO", "Asset OK: storyloom_sync_tool.html ($sz bytes)")
                } catch (e: Exception) {
                    bbLog("ERR", "ASSET MISSING: ${e.message}")
                }
                WebView(ctx).apply {
                    webViewRef = this
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(android.graphics.Color.parseColor("#0B0E17"))
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.allowFileAccess = true
                    settings.allowContentAccess = true
                    settings.useWideViewPort = true
                    settings.loadWithOverviewMode = true
                    @Suppress("DEPRECATION")
                    settings.allowFileAccessFromFileURLs = true
                    settings.cacheMode = WebSettings.LOAD_DEFAULT
                    settings.mediaPlaybackRequiresUserGesture = false
                    addJavascriptInterface(SyncExportBridge(ctx), "StoryLoomSync")

                    webViewClient = object : WebViewClient() {
                        override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                            super.onPageStarted(view, url, favicon)
                            bbLog("INFO", "PageStarted: $url")
                        }

                        override fun onReceivedError(view: WebView?, req: WebResourceRequest?, err: WebResourceError?) {
                            super.onReceivedError(view, req, err)
                            bbLog("ERR", "WebError ${err?.errorCode}: ${err?.description} (${req?.url})")
                        }

                        override fun onReceivedHttpError(view: WebView?, req: WebResourceRequest?, res: WebResourceResponse?) {
                            super.onReceivedHttpError(view, req, res)
                            bbLog("ERR", "HttpError ${res?.statusCode}: ${req?.url}")
                        }

                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            bbLog("INFO", "PageFinished: $url (h=${view?.height}, w=${view?.width})")
                            if (pendingWipeOnLoad) {
                                pendingWipeOnLoad = false
                                wipeAllSyncProjectData(ctx, view)
                            }
                            // Hook download blob clicks into Android Downloads/StoryLoom
                            val hookJs = """
                                (function(){
                                  if (window.__slDownloadHooked) return;
                                  window.__slDownloadHooked = true;
                                  const origClick = HTMLAnchorElement.prototype.click;
                                  HTMLAnchorElement.prototype.click = function() {
                                    if (this.download && this.href && this.href.startsWith('blob:')) {
                                      const fname = this.download;
                                      fetch(this.href).then(r => r.text()).then(txt => {
                                        if (window.StoryLoomSync) window.StoryLoomSync.saveTextFile(fname, txt);
                                      }).catch(()=>{});
                                      return;
                                    }
                                    return origClick.apply(this, arguments);
                                  };
                                  setInterval(() => {
                                    if (window.StoryLoomSync && window.SL_HAS_PROJECT) {
                                      window.StoryLoomSync.markProjectState(!!window.SL_HAS_PROJECT());
                                    }
                                  }, 3500);
                                })();
                            """.trimIndent()
                            view?.evaluateJavascript(hookJs, null)
                        }
                    }

                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(cm: ConsoleMessage?): Boolean {
                            if (cm != null) {
                                val lvl = if (cm.messageLevel() == ConsoleMessage.MessageLevel.ERROR) "JS-ERR" else "JS"
                                bbLog(lvl, "${cm.message()} (L${cm.lineNumber()})")
                            }
                            return super.onConsoleMessage(cm)
                        }
                        override fun onShowFileChooser(
                            webView: WebView?,
                            filePathCb: ValueCallback<Array<Uri>>?,
                            fileChooserParams: FileChooserParams?
                        ): Boolean {
                            filePathCallback?.onReceiveValue(null)
                            filePathCallback = filePathCb
                            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                                val acceptTypes = fileChooserParams?.acceptTypes?.filter { it.isNotBlank() }.orEmpty()
                                if (acceptTypes.size == 1 && !acceptTypes[0].contains(",")) {
                                    type = if (acceptTypes[0].startsWith(".")) "*/*" else acceptTypes[0]
                                }
                                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                                }
                            }
                            return try {
                                filePickerLauncher.launch(Intent.createChooser(intent, "اختر الملفات"))
                                true
                            } catch (_: Exception) {
                                filePathCallback = null
                                false
                            }
                        }
                    }

                    setDownloadListener { url, _, _, _, _ ->
                        if (url.startsWith("data:")) {
                            val idx = url.indexOf(",")
                            if (idx > 0) {
                                val meta = url.substring(5, idx)
                                val raw = url.substring(idx + 1)
                                val text = if (meta.contains("base64")) {
                                    String(Base64.decode(raw, Base64.DEFAULT), Charsets.UTF_8)
                                } else {
                                    Uri.decode(raw)
                                }
                                val ok = saveExportedSyncJson(ctx, "manual_sync.json", text)
                                Toast.makeText(
                                    ctx,
                                    if (ok) "تم حفظ manual_sync.json في Downloads/StoryLoom" else "تعذّر الحفظ.",
                                    Toast.LENGTH_LONG
                                ).show()
                            }
                        }
                    }

                    loadUrl("file:///android_asset/storyloom_sync_tool.html")
                }
            }
        )
    }
}
