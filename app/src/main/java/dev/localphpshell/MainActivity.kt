package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.text.TextUtils
import android.util.Base64
import android.view.ViewGroup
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
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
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

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var activePort: Int = 0
    private var activeTitle: String = "MyApp"
    private var activeEntryPath: String = "app.php"
    private var pendingFolderPick: Boolean = false
    private var clearHistoryAfterLoad: Boolean = false
    private var allowExternalLinks: Boolean = true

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
                    val allowExternal = intent.getBooleanExtra(
                        ShellService.EXTRA_ALLOW_EXTERNAL_LINKS,
                        true
                    )
                    allowExternalLinks = allowExternal
                    activeEntryPath = entry.substringBefore('?').substringBefore('#')
                        .trimStart('/').ifEmpty { "app.php" }
                    if (!title.isNullOrBlank()) {
                        activeTitle = title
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

        WindowCompat.setDecorFitsSystemWindows(window, false)
        tts = TextToSpeech(this, this)

        rootContainer = FrameLayout(this)
        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
                WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, true)
            }

            addJavascriptInterface(ShellJsBridge(), "AndroidShellBridge")

            if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
                runCatching {
                    WebViewCompat.addDocumentStartJavaScript(
                        this,
                        POLYFILL_JS,
                        setOf("*")
                    )
                }
            }

            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                handleDownloadRequest(url, userAgent, contentDisposition, mimetype, null)
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val scheme = uri.scheme?.lowercase() ?: ""
                    if (scheme == "blob") {
                        confirmDownload("download.bin") {
                            val safeUrl = JSONObject.quote(uri.toString())
                            view?.evaluateJavascript(
                                "window.__androidDownloadBlob && window.__androidDownloadBlob($safeUrl, '');",
                                null
                            )
                        }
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
        rootContainer.addView(webView)
        setContentView(rootContainer)
        applySystemBarAppearance()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val safeInsets = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(
                safeInsets.left,
                safeInsets.top,
                safeInsets.right,
                safeInsets.bottom
            )
            insets
        }
        ViewCompat.requestApplyInsets(rootContainer)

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

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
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

    private fun applySystemBarAppearance() {
        val nightMode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val isDark = (nightMode == Configuration.UI_MODE_NIGHT_YES)
        val barBg = if (isDark) Color.parseColor("#121212") else Color.parseColor("#FFFFFF")
        rootContainer.setBackgroundColor(barBg)
        window.decorView.setBackgroundColor(barBg)
        @Suppress("DEPRECATION")
        window.statusBarColor = barBg
        @Suppress("DEPRECATION")
        window.navigationBarColor = barBg
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        controller.show(WindowInsetsCompat.Type.systemBars())
        controller.isAppearanceLightStatusBars = !isDark
        controller.isAppearanceLightNavigationBars = !isDark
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

                override fun onStop(utteranceId: String?, interrupted: Boolean) {
                    if (interrupted) {
                        notifyTtsEvent(utteranceId, "error", "interrupted")
                    } else {
                        notifyTtsEvent(utteranceId, "end", null)
                    }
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
                if (!isFinishing && !isDestroyed) {
                    injectPolyfills(webView)
                    webView.evaluateJavascript(
                        "window.__androidTtsVoicesChanged && window.__androidTtsVoicesChanged();",
                        null
                    )
                }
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

    private fun confirmDownload(displayFileName: String, onConfirmed: () -> Unit) {
        val cleanLabel = sanitizeFileName(displayFileName)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            AlertDialog.Builder(this)
                .setTitle("Download File")
                .setMessage("Save this file to Downloads?\n\n$cleanLabel")
                .setPositiveButton("Download") { _, _ ->
                    onConfirmed()
                }
                .setNegativeButton("Cancel", null)
                .show()
        }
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
        mimetype: String?,
        suggestedName: String?
    ) {
        val previewName = chooseFinalFileName(
            url = url,
            contentDisposition = contentDisposition,
            attrDownload = suggestedName,
            mimeType = mimetype ?: "application/octet-stream"
        )
        if (url.startsWith("blob:", ignoreCase = true)) {
            confirmDownload(previewName) {
                val safeUrl = JSONObject.quote(url)
                val safeName = JSONObject.quote(previewName)
                webView.evaluateJavascript(
                    "window.__androidDownloadBlob && window.__androidDownloadBlob($safeUrl, $safeName);",
                    null
                )
            }
            return
        }
        if (url.startsWith("data:", ignoreCase = true)) {
            confirmDownload(previewName) {
                ioExecutor.execute { saveDataUrlToDownloads(url, previewName) }
            }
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
        confirmDownload(previewName) {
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
                    val chosenName = chooseFinalFileName(
                        url = url,
                        contentDisposition = headerDisp,
                        attrDownload = suggestedName,
                        mimeType = headerMime
                    )
                    conn.inputStream.use { input ->
                        writeStreamToDownloads(chosenName, headerMime) { out ->
                            input.copyTo(out)
                        }
                    }
                    showToast("Saved to Downloads: $chosenName")
                } catch (e: Exception) {
                    showToast("Download failed: ${e.message ?: "error"}")
                } finally {
                    conn?.disconnect()
                }
            }
        }
    }

    private fun extractDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val utf8Match = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')([^;]+)""")
            .find(header)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
        if (!utf8Match.isNullOrBlank()) {
            return Uri.decode(utf8Match).substringAfterLast('/').substringAfterLast('\\')
                .takeIf { it.isNotBlank() }
        }
        val plainMatch = Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\s]+)""", RegexOption.IGNORE_CASE)
            .find(header)
        val raw = plainMatch?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: plainMatch?.groupValues?.getOrNull(2)?.takeIf { it.isNotBlank() }
        return raw?.trim('"')?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
    }

    private fun extractQueryFilename(uri: Uri): String? {
        val candidateKeys = listOf("file", "filename", "name", "download", "path")
        for (key in candidateKeys) {
            val value = uri.getQueryParameter(key)?.trim()
            if (!value.isNullOrBlank()) {
                val leaf = value.substringAfterLast('/').substringAfterLast('\\').trim()
                if (leaf.isNotBlank() && leaf != "." && leaf != "..") {
                    return leaf
                }
            }
        }
        return null
    }

    private fun chooseFinalFileName(
        url: String,
        contentDisposition: String?,
        attrDownload: String?,
        mimeType: String
    ): String {
        val fromHeader = extractDispositionFilename(contentDisposition)
        if (!fromHeader.isNullOrBlank()) {
            return sanitizeFileName(fromHeader)
        }
        val fromAttr = attrDownload?.trim()?.substringAfterLast('/')?.substringAfterLast('\\')
            ?.takeIf { it.isNotBlank() }
        if (!fromAttr.isNullOrBlank()) {
            return ensureExtension(sanitizeFileName(fromAttr), mimeType)
        }
        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val entryLeaf = activeEntryPath.substringAfterLast('/')
        val pathLeaf = uri?.lastPathSegment?.trim().orEmpty()
        if (uri != null) {
            val fromQuery = extractQueryFilename(uri)
            if (!fromQuery.isNullOrBlank() &&
                (pathLeaf.isEmpty() || pathLeaf.equals(entryLeaf, ignoreCase = true) ||
                    pathLeaf.endsWith(".php", ignoreCase = true))
            ) {
                return ensureExtension(sanitizeFileName(fromQuery), mimeType)
            }
        }
        if (pathLeaf.isNotBlank() &&
            !pathLeaf.equals(entryLeaf, ignoreCase = true) &&
            !pathLeaf.endsWith(".php", ignoreCase = true)
        ) {
            return ensureExtension(sanitizeFileName(pathLeaf), mimeType)
        }
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        if (!ext.isNullOrBlank() && !ext.equals("php", ignoreCase = true)) {
            return sanitizeFileName("download.$ext")
        }
        val guessed = URLUtil.guessFileName(url, contentDisposition, mimeType)
        return sanitizeFileName(guessed.ifBlank { "download.bin" })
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
        fun requestBlobDownload(blobUrl: String, suggestedName: String) {
            val preview = sanitizeFileName(suggestedName.ifBlank { "download.bin" })
            confirmDownload(preview) {
                val safeUrl = JSONObject.quote(blobUrl)
                val safeName = JSONObject.quote(preview)
                webView.evaluateJavascript(
                    "window.__androidDownloadBlob && window.__androidDownloadBlob($safeUrl, $safeName);",
                    null
                )
            }
        }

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
        fun downloadInternalUrl(url: String, suggestedName: String) {
            runOnUiThread {
                handleDownloadRequest(url, webView.settings.userAgentString, null, null, suggestedName)
            }
        }

        @JavascriptInterface
        fun notifyBlobError(message: String) {
            showToast("Download failed: $message")
        }

        @JavascriptInterface
        fun printPage() {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                val printManager = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@runOnUiThread
                val jobName = sanitizeFileName(webView.title?.takeIf { it.isNotBlank() } ?: activeTitle)
                val adapter = webView.createPrintDocumentAdapter(jobName)
                printManager.print(jobName, adapter, PrintAttributes.Builder().build())
            }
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
              if (!window.AndroidShellBridge) return;

              if (!window.__androidDownloadPolyfillInstalled) {
                window.__androidDownloadPolyfillInstalled = true;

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

                function isLocalHttpUrl(rawUrl) {
                  try {
                    var u = new URL(rawUrl, location.href);
                    return (u.protocol === 'http:' || u.protocol === 'https:') &&
                      (u.hostname === '127.0.0.1' || u.hostname === 'localhost');
                  } catch (e) {
                    return false;
                  }
                }

                document.addEventListener('click', function(ev) {
                  var el = ev.target;
                  while (el && el.tagName !== 'A') {
                    el = el.parentElement;
                  }
                  if (!el) return;
                  var rawHref = el.getAttribute('href') || '';
                  var resolvedHref = el.href || rawHref;
                  if (typeof resolvedHref === 'string' && resolvedHref.indexOf('blob:') === 0) {
                    ev.preventDefault();
                    ev.stopPropagation();
                    var dlName = el.getAttribute('download') || 'download.bin';
                    window.AndroidShellBridge.requestBlobDownload(resolvedHref, dlName);
                    return;
                  }
                  if (el.hasAttribute('download') && isLocalHttpUrl(resolvedHref)) {
                    ev.preventDefault();
                    ev.stopPropagation();
                    window.AndroidShellBridge.downloadInternalUrl(
                      resolvedHref,
                      el.getAttribute('download') || ''
                    );
                  }
                }, true);

                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                  var rawHref = this.getAttribute('href') || '';
                  var resolvedHref = this.href || rawHref;
                  if (typeof resolvedHref === 'string' && resolvedHref.indexOf('blob:') === 0) {
                    var dlName = this.getAttribute('download') || 'download.bin';
                    window.AndroidShellBridge.requestBlobDownload(resolvedHref, dlName);
                    return;
                  }
                  if (this.hasAttribute('download') && isLocalHttpUrl(resolvedHref)) {
                    window.AndroidShellBridge.downloadInternalUrl(
                      resolvedHref,
                      this.getAttribute('download') || ''
                    );
                    return;
                  }
                  return origAnchorClick.apply(this, arguments);
                };
              }

              if (!window.__androidPrintPolyfillInstalled) {
                window.__androidPrintPolyfillInstalled = true;
                window.print = function() {
                  window.AndroidShellBridge.printPage();
                };
              }

              if (!window.__androidTtsPolyfillInstalled) {
                window.__androidTtsPolyfillInstalled = true;

                var entries = {};
                var listeners = { voiceschanged: [] };
                var nextId = 1;

                function createSpeechEvent(type, u, elapsedSec, errCode) {
                  var ev = {
                    type: type,
                    utterance: u,
                    target: u,
                    currentTarget: u,
                    srcElement: u,
                    charIndex: 0,
                    charLength: (u && u.text) ? String(u.text).length : 0,
                    elapsedTime: elapsedSec,
                    name: '',
                    bubbles: false,
                    cancelable: false,
                    defaultPrevented: false,
                    timeStamp: (typeof performance !== 'undefined' && performance.now) ? performance.now() : Date.now(),
                    preventDefault: function() {},
                    stopPropagation: function() {},
                    stopImmediatePropagation: function() {}
                  };
                  if (type === 'error') {
                    ev.error = errCode || 'synthesis-failed';
                  }
                  return ev;
                }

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
                  this._listeners = {};
                }

                Utterance.prototype.addEventListener = function(type, cb) {
                  if (!type || typeof cb !== 'function') return;
                  if (!this._listeners[type]) this._listeners[type] = [];
                  if (this._listeners[type].indexOf(cb) === -1) {
                    this._listeners[type].push(cb);
                  }
                };

                Utterance.prototype.removeEventListener = function(type, cb) {
                  if (!type || !this._listeners[type]) return;
                  this._listeners[type] = this._listeners[type].filter(function(fn) {
                    return fn !== cb;
                  });
                };

                Utterance.prototype.dispatchEvent = function(ev) {
                  if (!ev || !ev.type) return true;
                  var prop = this['on' + ev.type];
                  if (typeof prop === 'function') {
                    try { prop.call(this, ev); } catch (e) {}
                  }
                  var list = this._listeners[ev.type];
                  if (list && list.length) {
                    var copy = list.slice();
                    for (var i = 0; i < copy.length; i++) {
                      try { copy[i].call(this, ev); } catch (e) {}
                    }
                  }
                  return !ev.defaultPrevented;
                };

                window.__androidTtsEvent = function(id, type, errCode) {
                  var rec = entries[id];
                  if (!rec) return;
                  var now = Date.now();
                  if (type === 'start') {
                    rec.startedAt = now;
                  }
                  var elapsedSec = rec.startedAt ? Math.max(0, (now - rec.startedAt) / 1000) : 0;
                  var ev = createSpeechEvent(type, rec.utterance, elapsedSec, errCode);
                  if (type === 'end' || type === 'error') {
                    delete entries[id];
                  }
                  rec.utterance.dispatchEvent(ev);
                };

                window.__androidTtsVoicesChanged = function() {
                  var ev = { type: 'voiceschanged', target: synth, currentTarget: synth };
                  if (typeof synth.onvoiceschanged === 'function') {
                    try { synth.onvoiceschanged.call(synth, ev); } catch (e) {}
                  }
                  var copy = listeners.voiceschanged.slice();
                  for (var i = 0; i < copy.length; i++) {
                    try { copy[i].call(synth, ev); } catch (e) {}
                  }
                };

                var synth = {
                  onvoiceschanged: null,
                  get speaking() {
                    return Object.keys(entries).length > 0;
                  },
                  get pending() {
                    return Object.keys(entries).length > 1;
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
                    var text = u.text == null ? '' : String(u.text);
                    entries[id] = { utterance: u, startedAt: 0 };
                    if (text.length === 0) {
                      setTimeout(function() {
                        window.__androidTtsEvent(id, 'start', null);
                        window.__androidTtsEvent(id, 'end', null);
                      }, 0);
                      return;
                    }
                    var voiceName = (u.voice && (u.voice.name || u.voice.voiceURI)) ? String(u.voice.name || u.voice.voiceURI) : '';
                    var lang = u.lang ? String(u.lang) : ((u.voice && u.voice.lang) ? String(u.voice.lang) : '');
                    var rate = typeof u.rate === 'number' ? u.rate : 1;
                    var pitch = typeof u.pitch === 'number' ? u.pitch : 1;
                    var volume = typeof u.volume === 'number' ? u.volume : 1;
                    window.AndroidShellBridge.ttsSpeak(id, text, lang, voiceName, rate, pitch, volume);
                  },
                  cancel: function() {
                    synth.paused = false;
                    var pendingIds = Object.keys(entries);
                    window.AndroidShellBridge.ttsCancel();
                    for (var i = 0; i < pendingIds.length; i++) {
                      window.__androidTtsEvent(pendingIds[i], 'error', 'canceled');
                    }
                  },
                  pause: function() {
                    synth.paused = true;
                  },
                  resume: function() {
                    synth.paused = false;
                  },
                  addEventListener: function(type, cb) {
                    if (type === 'voiceschanged' && typeof cb === 'function') {
                      if (listeners.voiceschanged.indexOf(cb) === -1) {
                        listeners.voiceschanged.push(cb);
                      }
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
