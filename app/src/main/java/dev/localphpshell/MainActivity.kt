package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), TextToSpeech.OnInitListener {

    private lateinit var webView: WebView
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var activePort: Int = 0
    private var pendingFolderPick: Boolean = false
    private var clearHistoryAfterLoad: Boolean = false
    private var allowExternalLinks: Boolean = true
    private var isFullscreen: Boolean = false

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false

    private val serverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ShellService.ACTION_SERVER_READY -> {
                    val port = intent.getIntExtra(ShellService.EXTRA_PORT, 0)
                    val entry = intent.getStringExtra("entry") ?: "app.php"
                    val title = intent.getStringExtra("title")
                    val fullscreen = intent.getBooleanExtra(ShellService.EXTRA_FULLSCREEN, false)
                    val allowExternal = intent.getBooleanExtra(
                        ShellService.EXTRA_ALLOW_EXTERNAL_LINKS,
                        true
                    )
                    allowExternalLinks = allowExternal
                    applyFullscreenMode(fullscreen)
                    if (!title.isNullOrBlank()) {
                        setTitle(title)
                    }
                    if (port > 0) {
                        val targetUrl = "http://127.0.0.1:$port/$entry"
                        val alreadyLoaded = (activePort == port &&
                            webView.url?.startsWith("http://127.0.0.1:$port/") == true)
                        activePort = port
                        if (!alreadyLoaded) {
                            clearHistoryAfterLoad = true
                            webView.loadUrl(targetUrl)
                        }
                    }
                }
                ShellService.ACTION_SERVER_ERROR -> {
                    val msg = intent.getStringExtra(ShellService.EXTRA_ERROR)
                        ?: "Failed to start local PHP server."
                    showStatusHtml("Server Error", msg)
                }
                ShellService.ACTION_CLOSE_APP -> {
                    finishAndRemoveTask()
                }
            }
        }
    }

    private val notifPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        ensureStorageAndStart()
    }

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        ensureStorageAndStart()
    }

    private val allFilesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ensureStorageAndStart()
    }

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val treeUri = result.data?.data
        if (treeUri != null) {
            val resolved = resolveTreeUriToPath(treeUri)
            if (resolved != null) {
                ShellService.saveRootPath(this, resolved)
                startShellService(resolved, ShellService.ACTION_RESTART)
            } else {
                showStatusHtml(
                    "Unsupported Folder",
                    "Please choose a directory inside internal storage (/storage/emulated/0/...)."
                )
            }
        } else if (ShellService.getSavedRootPath(this).isNullOrBlank()) {
            showStatusHtml(
                "Folder Not Selected",
                "Select a root folder containing app.ini and your project directory."
            )
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = filePathCallback
        filePathCallback = null
        if (callback != null) {
            val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
            callback.onReceiveValue(uris)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        tts = TextToSpeech(this, this)

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            addJavascriptInterface(ShellJsBridge(), "AndroidShellBridge")

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                handleDownloadRequest(url, userAgent, contentDisposition, mimetype)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: ""
                    if (scheme == "blob") {
                        val safeUrl = JSONObject.quote(uri.toString())
                        view?.evaluateJavascript(
                            "window.__androidDownloadBlob && window.__androidDownloadBlob($safeUrl, '');",
                            null
                        )
                        return true
                    }
                    val host = uri.host?.lowercase() ?: ""
                    if (host == "127.0.0.1" || host == "localhost") {
                        return false
                    }
                    if ((scheme == "http" || scheme == "https") && allowExternalLinks) {
                        confirmAndOpenExternalUrl(uri)
                    }
                    return true
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    injectPolyfills(view)
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectPolyfills(view)
                    if (clearHistoryAfterLoad && url != null && url.startsWith("http://127.0.0.1:")) {
                        clearHistoryAfterLoad = false
                        view?.clearHistory()
                    }
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    this@MainActivity.filePathCallback?.onReceiveValue(null)
                    this@MainActivity.filePathCallback = filePathCallback
                    return try {
                        val chooserIntent = fileChooserParams?.createIntent()
                            ?: Intent(Intent.ACTION_GET_CONTENT).apply {
                                addCategory(Intent.CATEGORY_OPENABLE)
                                type = "*/*"
                            }
                        fileChooserLauncher.launch(chooserIntent)
                        true
                    } catch (e: Exception) {
                        this@MainActivity.filePathCallback = null
                        false
                    }
                }
            }
        }
        setContentView(webView)

        ViewCompat.setOnApplyWindowInsetsListener(webView) { view, insets ->
            if (isFullscreen) {
                view.setPadding(0, 0, 0, 0)
            } else {
                val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }
        applyFullscreenMode(false)

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.canGoBack()) {
                    val list = webView.copyBackForwardList()
                    val prevUrl = if (list.currentIndex > 0) {
                        list.getItemAtIndex(list.currentIndex - 1)?.url
                    } else {
                        null
                    }
                    if (prevUrl != null && prevUrl.startsWith("http://127.0.0.1:")) {
                        webView.goBack()
                        return
                    }
                }
                moveTaskToBack(true)
            }
        })

        val filter = IntentFilter().apply {
            addAction(ShellService.ACTION_SERVER_READY)
            addAction(ShellService.ACTION_SERVER_ERROR)
            addAction(ShellService.ACTION_CLOSE_APP)
        }
        ContextCompat.registerReceiver(
            this,
            serverReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )

        pendingFolderPick = intent?.getBooleanExtra(ShellService.EXTRA_PICK_FOLDER, false) == true
        requestNotificationThenContinue()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isFullscreen) {
            applyFullscreenMode(true)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(ShellService.EXTRA_PICK_FOLDER, false)) {
            pendingFolderPick = true
            ensureStorageAndStart()
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(serverReceiver) }
        runCatching {
            tts?.stop()
            tts?.shutdown()
        }
        tts = null
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    override fun onInit(status: Int) {
        ttsReady = (status == TextToSpeech.SUCCESS)
        if (ttsReady) {
            tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                override fun onStart(utteranceId: String?) {
                    notifyTtsEvent(utteranceId, "start", null)
                }

                override fun onDone(utteranceId: String?) {
                    notifyTtsEvent(utteranceId, "end", null)
                }

                @Deprecated("Deprecated in Java")
                override fun onError(utteranceId: String?) {
                    notifyTtsEvent(utteranceId, "error", "synthesis-failed")
                }

                override fun onError(utteranceId: String?, errorCode: Int) {
                    notifyTtsEvent(utteranceId, "error", "error-$errorCode")
                }
            })
            runOnUiThread {
                webView.evaluateJavascript(
                    "window.__androidTtsVoicesChanged && window.__androidTtsVoicesChanged();",
                    null
                )
            }
        }
    }

    private fun notifyTtsEvent(utteranceId: String?, eventType: String, errorCode: String?) {
        val safeId = JSONObject.quote(utteranceId ?: "")
        val safeType = JSONObject.quote(eventType)
        val safeErr = if (errorCode != null) JSONObject.quote(errorCode) else "null"
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                webView.evaluateJavascript(
                    "window.__androidTtsEvent && window.__androidTtsEvent($safeId, $safeType, $safeErr);",
                    null
                )
            }
        }
    }

    private fun applyFullscreenMode(fullscreen: Boolean) {
        isFullscreen = fullscreen
        WindowCompat.setDecorFitsSystemWindows(window, !fullscreen)
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
        ViewCompat.requestApplyInsets(webView)
    }

    private fun confirmAndOpenExternalUrl(uri: Uri) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            AlertDialog.Builder(this)
                .setTitle("Open External Link")
                .setMessage("Open this link in your default browser?\n\n$uri")
                .setPositiveButton("Open") { _, _ ->
                    openInDefaultBrowser(uri)
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun openInDefaultBrowser(uri: Uri) {
        val probeIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val resolvedBrowser = packageManager.resolveActivity(
            probeIntent,
            PackageManager.MATCH_DEFAULT_ONLY
        )
        val browserPkg = resolvedBrowser?.activityInfo?.packageName
        val openIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (!browserPkg.isNullOrBlank() && browserPkg != "android" && browserPkg != packageName) {
                setPackage(browserPkg)
            }
        }
        val started = runCatching {
            startActivity(openIntent)
            true
        }.getOrDefault(false)
        if (!started) {
            runCatching {
                val fallback = Intent(Intent.ACTION_VIEW, uri).apply {
                    addCategory(Intent.CATEGORY_BROWSABLE)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(fallback)
            }.onFailure {
                Toast.makeText(this, "No browser found to open link", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun handleDownloadRequest(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?
    ) {
        val guessedName = URLUtil.guessFileName(url, contentDisposition, mimetype)
            .ifBlank { "download.bin" }
        if (url.startsWith("blob:", ignoreCase = true)) {
            val safeUrl = JSONObject.quote(url)
            val safeName = JSONObject.quote(guessedName)
            webView.evaluateJavascript(
                "window.__androidDownloadBlob && window.__androidDownloadBlob($safeUrl, $safeName);",
                null
            )
            return
        }
        if (url.startsWith("data:", ignoreCase = true)) {
            ioExecutor.execute { saveDataUrlToDownloads(url, guessedName) }
            return
        }
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val host = parsed.host?.lowercase() ?: ""
        if (host != "127.0.0.1" && host != "localhost") {
            if (allowExternalLinks) {
                confirmAndOpenExternalUrl(parsed)
            }
            return
        }
        val cookie = CookieManager.getInstance().getCookie(url)
        ioExecutor.execute {
            var conn: HttpURLConnection? = null
            try {
                conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 30000
                    instanceFollowRedirects = true
                    if (!userAgent.isNullOrBlank()) setRequestProperty("User-Agent", userAgent)
                    if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
                }
                conn.connect()
                val headerDisp = conn.getHeaderField("Content-Disposition") ?: contentDisposition
                val headerMime = conn.contentType?.substringBefore(';')?.trim()
                    ?.takeIf { it.isNotBlank() } ?: mimetype ?: "application/octet-stream"
                val finalName = sanitizeFileName(URLUtil.guessFileName(url, headerDisp, headerMime))
                conn.inputStream.use { input ->
                    writeStreamToDownloads(finalName, headerMime) { out ->
                        input.copyTo(out)
                    }
                }
                showToast("Saved to Downloads: $finalName")
            } catch (e: Exception) {
                showToast("Download failed: ${e.message ?: "error"}")
            } finally {
                conn?.disconnect()
            }
        }
    }

    private fun saveDataUrlToDownloads(dataUrl: String, requestedName: String) {
        try {
            val comma = dataUrl.indexOf(',')
            if (comma <= 5) throw IllegalArgumentException("Invalid data URL")
            val meta = dataUrl.substring(5, comma)
            val payload = dataUrl.substring(comma + 1)
            val mime = meta.substringBefore(';').trim().ifEmpty { "application/octet-stream" }
            val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                Uri.decode(payload).toByteArray(Charsets.UTF_8)
            }
            val finalName = ensureExtension(sanitizeFileName(requestedName), mime)
            writeStreamToDownloads(finalName, mime) { out ->
                out.write(bytes)
            }
            showToast("Saved to Downloads: $finalName")
        } catch (e: Exception) {
            showToast("Download failed: ${e.message ?: "error"}")
        }
    }

    private fun writeStreamToDownloads(
        fileName: String,
        mimeType: String,
        writer: (OutputStream) -> Unit
    ) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val resolver = contentResolver
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, mimeType)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("Cannot create entry in Downloads")
            try {
                resolver.openOutputStream(itemUri)?.use(writer)
                    ?: throw IllegalStateException("Cannot open Downloads output stream")
                values.clear()
                values.put(MediaStore.Downloads.IS_PENDING, 0)
                resolver.update(itemUri, values, null, null)
            } catch (e: Exception) {
                resolver.delete(itemUri, null, null)
                throw e
            }
        } else {
            @Suppress("DEPRECATION")
            val downloadsDir = Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_DOWNLOADS
            )
            if (!downloadsDir.exists()) downloadsDir.mkdirs()
            val target = uniqueFile(downloadsDir, fileName)
            FileOutputStream(target).use(writer)
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val dot = name.lastIndexOf('.')
        val stem = if (dot > 0) name.substring(0, dot) else name
        val ext = if (dot > 0) name.substring(dot) else ""
        var index = 1
        while (candidate.exists()) {
            candidate = File(dir, "$stem ($index)$ext")
            index++
        }
        return candidate
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.trim()
            .replace(Regex("""[\\/:*?"<>|\r\n]"""), "_")
            .trim('.')
        return cleaned.ifBlank { "download.bin" }
    }

    private fun ensureExtension(name: String, mime: String): String {
        if (name.contains('.') && !name.endsWith(".bin", ignoreCase = true)) return name
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mime)
        if (ext.isNullOrBlank()) return name
        val base = name.removeSuffix(".bin")
        return "$base.$ext"
    }

    private fun showToast(text: String) {
        runOnUiThread {
            if (!isFinishing && !isDestroyed) {
                Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private inner class ShellJsBridge {
        @JavascriptInterface
        fun saveBase64File(fileName: String, mimeType: String, base64Data: String) {
            ioExecutor.execute {
                try {
                    val mime = mimeType.trim().ifEmpty { "application/octet-stream" }
                    val cleanName = ensureExtension(sanitizeFileName(fileName), mime)
                    val bytes = Base64.decode(base64Data, Base64.DEFAULT)
                    writeStreamToDownloads(cleanName, mime) { out ->
                        out.write(bytes)
                    }
                    showToast("Saved to Downloads: $cleanName")
                } catch (e: Exception) {
                    showToast("Download failed: ${e.message ?: "error"}")
                }
            }
        }

        @JavascriptInterface
        fun notifyBlobError(message: String) {
            showToast("Download failed: $message")
        }

        @JavascriptInterface
        fun ttsGetVoices(): String {
            val engine = tts
            if (!ttsReady || engine == null) return "[]"
            val arr = JSONArray()
            val voices = runCatching { engine.voices }.getOrNull()
            if (!voices.isNullOrEmpty()) {
                val defaultName = runCatching { engine.defaultVoice?.name }.getOrNull()
                for (v in voices) {
                    val obj = JSONObject()
                    obj.put("name", v.name)
                    obj.put("voiceURI", v.name)
                    obj.put("lang", v.locale.toLanguageTag())
                    obj.put("localService", !v.isNetworkConnectionRequired)
                    obj.put("default", v.name == defaultName)
                    arr.put(obj)
                }
            } else {
                val loc = runCatching { engine.language }.getOrNull() ?: Locale.getDefault()
                val obj = JSONObject()
                obj.put("name", "Android TTS")
                obj.put("voiceURI", "default")
                obj.put("lang", loc.toLanguageTag())
                obj.put("localService", true)
                obj.put("default", true)
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun ttsSpeak(
            utteranceId: String,
            text: String,
            lang: String,
            voiceName: String,
            rate: Double,
            pitch: Double,
            volume: Double
        ) {
            val engine = tts
            if (!ttsReady || engine == null) {
                notifyTtsEvent(utteranceId, "error", "synthesis-unavailable")
                return
            }
            runOnUiThread {
                try {
                    if (voiceName.isNotBlank()) {
                        val match = engine.voices?.firstOrNull {
                            it.name == voiceName
                        }
                        if (match != null) {
                            engine.voice = match
                        }
                    } else if (lang.isNotBlank()) {
                        val loc = Locale.forLanguageTag(lang)
                        if (loc.language.isNotBlank()) {
                            engine.language = loc
                        }
                    }
                    engine.setSpeechRate(rate.toFloat().coerceIn(0.1f, 4.0f))
                    engine.setPitch(pitch.toFloat().coerceIn(0.1f, 2.0f))
                    val params = Bundle().apply {
                        putFloat(
                            TextToSpeech.Engine.KEY_PARAM_VOLUME,
                            volume.toFloat().coerceIn(0.0f, 1.0f)
                        )
                    }
                    val res = engine.speak(text, TextToSpeech.QUEUE_ADD, params, utteranceId)
                    if (res != TextToSpeech.SUCCESS) {
                        notifyTtsEvent(utteranceId, "error", "synthesis-failed")
                    }
                } catch (e: Exception) {
                    notifyTtsEvent(utteranceId, "error", "synthesis-failed")
                }
            }
        }

        @JavascriptInterface
        fun ttsCancel() {
            runOnUiThread {
                runCatching { tts?.stop() }
            }
        }
    }

    private fun injectPolyfills(view: WebView?) {
        view?.evaluateJavascript(POLYFILL_JS, null)
    }

    private fun requestNotificationThenContinue() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            ensureStorageAndStart()
        }
    }

    private fun ensureStorageAndStart() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            if (!Environment.isExternalStorageManager()) {
                val manageIntent = Intent(
                    Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                    Uri.parse("package:$packageName")
                )
                allFilesLauncher.launch(manageIntent)
                return
            }
        } else if (ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            storagePermissionLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }

        val saved = ShellService.getSavedRootPath(this)
        if (pendingFolderPick || saved.isNullOrBlank() || !File(saved).isDirectory) {
            pendingFolderPick = false
            openFolderPicker()
            return
        }
        startShellService(saved, ShellService.ACTION_START)
    }

    private fun openFolderPicker() {
        val pickIntent = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        folderPickerLauncher.launch(pickIntent)
    }

    private fun startShellService(rootPath: String, action: String) {
        val serviceIntent = Intent(this, ShellService::class.java)
            .setAction(action)
            .putExtra(ShellService.EXTRA_ROOT_DIR, rootPath)
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        return runCatching {
            val docId = DocumentsContract.getTreeDocumentId(treeUri)
            val parts = docId.split(":")
            val volume = parts[0]
            val rel = if (parts.size > 1) parts[1] else ""
            if (volume.equals("primary", ignoreCase = true)) {
                val base = Environment.getExternalStorageDirectory().absolutePath
                if (rel.isEmpty()) base else "$base/$rel"
            } else {
                null
            }
        }.getOrNull()
    }

    private fun showStatusHtml(heading: String, details: String) {
        val safeHeading = TextUtils.htmlEncode(heading)
        val safeDetails = TextUtils.htmlEncode(details).replace("\n", "<br>")
        val html = """
            <!doctype html>
            <html lang="en">
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <style>
                body { font-family: sans-serif; padding: 20px; line-height: 1.5; }
                h2 { margin-top: 0; }
                pre { white-space: pre-wrap; word-break: break-word; font-size: 13px; }
              </style>
            </head>
            <body>
              <h2>$safeHeading</h2>
              <pre>$safeDetails</pre>
            </body>
            </html>
        """.trimIndent()
        webView.loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    companion object {
        private val POLYFILL_JS = """
            (function() {
              if (window.__androidShellPolyfillsInstalled) return;
              window.__androidShellPolyfillsInstalled = true;

              window.__androidDownloadBlob = function(url, suggestedName) {
                if (!url || !window.AndroidShellBridge) return;
                fetch(url).then(function(res) {
                  return res.blob();
                }).then(function(blob) {
                  var reader = new FileReader();
                  reader.onloadend = function() {
                    var result = String(reader.result || '');
                    var idx = result.indexOf(',');
                    var b64 = idx >= 0 ? result.slice(idx + 1) : '';
                    var mime = blob.type || 'application/octet-stream';
                    var name = (suggestedName && suggestedName.trim()) ? suggestedName.trim() : 'download.bin';
                    window.AndroidShellBridge.saveBase64File(name, mime, b64);
                  };
                  reader.readAsDataURL(blob);
                }).catch(function(err) {
                  window.AndroidShellBridge.notifyBlobError(String(err || 'blob error'));
                });
              };

              document.addEventListener('click', function(ev) {
                var el = ev.target;
                while (el && el.tagName !== 'A') {
                  el = el.parentElement;
                }
                if (!el) return;
                var href = el.getAttribute('href') || el.href || '';
                if (typeof href === 'string' && href.indexOf('blob:') === 0) {
                  ev.preventDefault();
                  ev.stopPropagation();
                  var dlName = el.getAttribute('download') || 'download.bin';
                  window.__androidDownloadBlob(href, dlName);
                }
              }, true);

              var origAnchorClick = HTMLAnchorElement.prototype.click;
              HTMLAnchorElement.prototype.click = function() {
                var href = this.getAttribute('href') || this.href || '';
                if (typeof href === 'string' && href.indexOf('blob:') === 0) {
                  var dlName = this.getAttribute('download') || 'download.bin';
                  window.__androidDownloadBlob(href, dlName);
                  return;
                }
                return origAnchorClick.apply(this, arguments);
              };

              var hasNativeVoices = false;
              try {
                hasNativeVoices = !!(window.speechSynthesis &&
                  typeof window.speechSynthesis.getVoices === 'function' &&
                  window.speechSynthesis.getVoices().length > 0);
              } catch (e) {
                hasNativeVoices = false;
              }

              if (!hasNativeVoices && window.AndroidShellBridge) {
                var utterances = {};
                var listeners = { voiceschanged: [] };
                var nextId = 1;

                function Utterance(text) {
                  this.text = text == null ? '' : String(text);
                  this.lang = '';
                  this.voice = null;
                  this.volume = 1;
                  this.rate = 1;
                  this.pitch = 1;
                  this.onstart = null;
                  this.onend = null;
                  this.onerror = null;
                  this.onpause = null;
                  this.onresume = null;
                  this.onmark = null;
                  this.onboundary = null;
                }

                window.__androidTtsEvent = function(id, type, errCode) {
                  var u = utterances[id];
                  if (!u) return;
                  var ev = { type: type, utterance: u, error: errCode || undefined };
                  if (type === 'start' && typeof u.onstart === 'function') {
                    u.onstart(ev);
                  } else if (type === 'end') {
                    delete utterances[id];
                    if (typeof u.onend === 'function') u.onend(ev);
                  } else if (type === 'error') {
                    delete utterances[id];
                    if (typeof u.onerror === 'function') u.onerror(ev);
                  }
                };

                window.__androidTtsVoicesChanged = function() {
                  var ev = { type: 'voiceschanged' };
                  if (typeof synth.onvoiceschanged === 'function') {
                    synth.onvoiceschanged(ev);
                  }
                  for (var i = 0; i < listeners.voiceschanged.length; i++) {
                    try { listeners.voiceschanged[i](ev); } catch (e) {}
                  }
                };

                var synth = {
                  onvoiceschanged: null,
                  get speaking() {
                    return Object.keys(utterances).length > 0;
                  },
                  get pending() {
                    return Object.keys(utterances).length > 1;
                  },
                  paused: false,
                  getVoices: function() {
                    try {
                      return JSON.parse(window.AndroidShellBridge.ttsGetVoices() || '[]');
                    } catch (e) {
                      return [];
                    }
                  },
                  speak: function(u) {
                    if (!u) return;
                    var id = 'utt_' + (nextId++);
                    utterances[id] = u;
                    var voiceName = (u.voice && (u.voice.name || u.voice.voiceURI)) ? String(u.voice.name || u.voice.voiceURI) : '';
                    var lang = u.lang ? String(u.lang) : ((u.voice && u.voice.lang) ? String(u.voice.lang) : '');
                    var rate = typeof u.rate === 'number' ? u.rate : 1;
                    var pitch = typeof u.pitch === 'number' ? u.pitch : 1;
                    var volume = typeof u.volume === 'number' ? u.volume : 1;
                    window.AndroidShellBridge.ttsSpeak(id, String(u.text || ''), lang, voiceName, rate, pitch, volume);
                  },
                  cancel: function() {
                    utterances = {};
                    synth.paused = false;
                    window.AndroidShellBridge.ttsCancel();
                  },
                  pause: function() {
                    synth.paused = true;
                  },
                  resume: function() {
                    synth.paused = false;
                  },
                  addEventListener: function(type, cb) {
                    if (type === 'voiceschanged' && typeof cb === 'function') {
                      listeners.voiceschanged.push(cb);
                    }
                  },
                  removeEventListener: function(type, cb) {
                    if (type === 'voiceschanged') {
                      listeners.voiceschanged = listeners.voiceschanged.filter(function(fn) { return fn !== cb; });
                    }
                  },
                  dispatchEvent: function() { return true; }
                };

                try {
                  Object.defineProperty(window, 'speechSynthesis', {
                    value: synth,
                    configurable: true,
                    writable: true
                  });
                } catch (e) {
                  window.speechSynthesis = synth;
                }
                window.SpeechSynthesisUtterance = Utterance;
              }
            })();
        """.trimIndent()
    }
}
