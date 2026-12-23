package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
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
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    companion object {
        internal const val MAX_CLIPBOARD_IMAGE_BYTES = 16L * 1024L * 1024L
        internal const val DOWNLOAD_BATCH_WINDOW_MS = 200L
        internal const val STALE_CACHE_AGE_MS = 3600_000L
        internal const val ISOLATED_HTML_HOST = "lps-isolated.local"
        internal const val ISOLATED_HTML_URL = "https://lps-isolated.local"
    }

    internal lateinit var rootContainer: FrameLayout
    internal var webView: WebView? = null
    internal val mainHandler = Handler(Looper.getMainLooper())
    internal val ioExecutor = Executors.newCachedThreadPool()

    internal var currentPort: Int = 0
    internal var currentEntry: String = "app.php"
    internal var currentTitle: String = "MyApp"
    internal var currentUrl: String? = null
    internal var allowExternalLinks: Boolean = true
    internal var clearHistoryOnNextFinish: Boolean = false
    internal var waitingForStoragePermission: Boolean = false

    internal var pendingProcessText: String? = null
    internal var pendingOpenLpsFile: Pair<String, String>? = null
    @Volatile
    internal var isolatedHtmlUri: Uri? = null
    internal var pendingIsolatedHtmlLoad: Boolean = false
    internal var isLocalPageLoaded: Boolean = false

    internal var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    internal var pendingChooserCallback: ValueCallback<Array<Uri>>? = null
    internal var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    internal var pendingPhotoFile: File? = null
    internal var pendingPhotoUri: Uri? = null
    internal var pendingVideoFile: File? = null
    internal var pendingVideoUri: Uri? = null
    internal var pendingMediaRequest: PermissionRequest? = null

    internal data class TtsUtteranceTask(
        val id: String,
        val chunks: MutableList<String>,
        val lang: String,
        val voiceId: String,
        val rate: Float,
        val pitch: Float,
        val volume: Float,
        var started: Boolean = false,
        var startTimeMs: Long = 0L
    )

    internal var tts: TextToSpeech? = null
    @Volatile
    internal var ttsReady: Boolean = false
    @Volatile
    internal var ttsPaused: Boolean = false
    internal val ttsQueue = ConcurrentLinkedQueue<TtsUtteranceTask>()
    internal val ttsActiveTasks = ConcurrentHashMap<String, TtsUtteranceTask>()
    @Volatile
    internal var ttsCurrentTask: TtsUtteranceTask? = null

    internal val polyfillJs: String by lazy {
        runCatching {
            assets.open("polyfill.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
    }

    internal data class ChunkedTransfer(
        val fileName: String,
        val mimeType: String,
        val outputStream: OutputStream,
        val mediaUri: Uri?,
        val legacyFile: File?,
        val batchId: String? = null
    )

    internal data class ClipboardWriteTransfer(
        val file: File,
        val outputStream: FileOutputStream,
        val mimeType: String,
        val expectedBytes: Long,
        var writtenBytes: Long = 0L
    )

    internal data class ClipboardReadTransfer(
        val inputStream: InputStream,
        val mimeType: String,
        var readBytes: Long = 0L
    )

    internal data class ChooserEntry(
        val label: String,
        val intent: Intent
    )

    internal enum class DownloadKind {
        BLOB,
        DATA,
        HTTP
    }

    internal data class PendingDownloadItem(
        val kind: DownloadKind,
        val url: String,
        val displayName: String,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val mimeType: String? = null,
        val explicitName: String? = null
    )

    internal class ActiveDownloadBatch(
        val id: String,
        val totalCount: Int,
        val blobQueue: ArrayDeque<PendingDownloadItem> = ArrayDeque(),
        val completedCount: AtomicInteger = AtomicInteger(0),
        val failedCount: AtomicInteger = AtomicInteger(0),
        @Volatile var lastSavedName: String = ""
    )

    internal val pendingDownloadBuffer = mutableListOf<PendingDownloadItem>()
    internal val activeDownloadBatches = ConcurrentHashMap<String, ActiveDownloadBatch>()
    internal val flushDownloadBatchRunnable = Runnable { showBatchedDownloadDialog() }

    internal val chunkedTransfers = ConcurrentHashMap<String, ChunkedTransfer>()
    internal val clipboardWriteTransfers = ConcurrentHashMap<String, ClipboardWriteTransfer>()
    internal val clipboardReadTransfers = ConcurrentHashMap<String, ClipboardReadTransfer>()

    internal val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val resolved = resolveTreeUriToPath(treeUri)
            if (!resolved.isNullOrBlank() && File(resolved).isDirectory) {
                if (ensureMyAppScaffold(resolved)) {
                    ShellService.saveRootPath(this, resolved)
                    setComponentEnabled("dev.localphpshell.OpenHtmlAlias", true)
                    startShellService(resolved, restart = true)
                } else {
                    showFolderErrorDialog("Could not create myapp/app.php in the selected folder.")
                }
            } else {
                showFolderErrorDialog("Could not resolve selected folder to a direct file path.")
            }
        } else if (ShellService.getSavedRootPath(this).isNullOrBlank()) {
            showFolderErrorDialog("A project root folder is required to start the local PHP server.")
        }
    }

    internal val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileChooserCallback
        fileChooserCallback = null
        val photoFile = pendingPhotoFile
        val photoUri = pendingPhotoUri
        val videoFile = pendingVideoFile
        val videoUri = pendingVideoUri
        pendingPhotoFile = null
        pendingPhotoUri = null
        pendingVideoFile = null
        pendingVideoUri = null

        if (callback == null) {
            runCatching { photoFile?.delete() }
            runCatching { videoFile?.delete() }
            return@registerForActivityResult
        }

        if (result.resultCode != Activity.RESULT_OK) {
            runCatching { photoFile?.delete() }
            runCatching { videoFile?.delete() }
            callback.onReceiveValue(null)
            return@registerForActivityResult
        }

        val collected = mutableListOf<Uri>()
        val data = result.data
        val clip = data?.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { collected.add(it) }
            }
        } else if (data?.data != null) {
            collected.add(data.data!!)
        }

        if (collected.isEmpty()) {
            if (photoFile != null && photoUri != null && photoFile.exists() && photoFile.length() > 0L) {
                collected.add(photoUri)
                runCatching { videoFile?.delete() }
            } else if (videoFile != null && videoUri != null && videoFile.exists() && videoFile.length() > 0L) {
                collected.add(videoUri)
                runCatching { photoFile?.delete() }
            } else {
                runCatching { photoFile?.delete() }
                runCatching { videoFile?.delete() }
            }
        } else {
            if (photoFile != null && (photoUri == null || !collected.contains(photoUri))) {
                runCatching { photoFile.delete() }
            }
            if (videoFile != null && (videoUri == null || !collected.contains(videoUri))) {
                runCatching { videoFile.delete() }
            }
        }

        callback.onReceiveValue(if (collected.isEmpty()) null else collected.toTypedArray())
    }

    internal val chooserCameraPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val callback = pendingChooserCallback
        val params = pendingChooserParams
        pendingChooserCallback = null
        pendingChooserParams = null
        if (callback != null) {
            launchFileChooserWithCameraState(callback, params, includeCamera = granted)
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        ensureStorageAndFolder()
    }

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val request = pendingMediaRequest
        pendingMediaRequest = null
        if (request == null) return@registerForActivityResult
        showMediaCaptureConfirmDialog(request, grants)
    }

    private val shellReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ShellService.ACTION_SERVER_READY -> {
                    val port = intent.getIntExtra(ShellService.EXTRA_PORT, 0)
                    val entry = intent.getStringExtra("entry")?.takeIf { it.isNotBlank() } ?: "app.php"
                    val title = intent.getStringExtra("title")?.takeIf { it.isNotBlank() } ?: "MyApp"
                    allowExternalLinks = intent.getBooleanExtra(
                        ShellService.EXTRA_ALLOW_EXTERNAL_LINKS,
                        true
                    )
                    val lpsMenu = intent.getBooleanExtra(ShellService.EXTRA_LPS_MENU, false)
                    val lpsOpen = intent.getBooleanExtra(ShellService.EXTRA_LPS_OPEN, false)
                    updateExternalEntryPoints(hasRoot = true, lpsMenu = lpsMenu, lpsOpen = lpsOpen)

                    if (port > 0) {
                        currentPort = port
                        currentEntry = entry
                        currentTitle = title
                        setTaskDescription(ActivityManager.TaskDescription(title))
                        val url = "http://127.0.0.1:$port/$entry"
                        currentUrl = url

                        val wv = ensureWebView()
                        if (pendingIsolatedHtmlLoad && isolatedHtmlUri != null) {
                            pendingIsolatedHtmlLoad = false
                            clearHistoryOnNextFinish = true
                            wv.loadUrl(ISOLATED_HTML_URL)
                        } else if (!isLocalPageLoaded || pendingOpenLpsFile != null || pendingProcessText != null) {
                            clearHistoryOnNextFinish = true
                            isLocalPageLoaded = false
                            wv.loadUrl(url)
                        }
                    }
                }
                ShellService.ACTION_SERVER_ERROR -> {
                    val err = intent.getStringExtra(ShellService.EXTRA_ERROR) ?: "Unknown PHP server error"
                    showInlineError(err)
                }
                ShellService.ACTION_CLOSE_APP -> {
                    finishAndRemoveTask()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        applySystemBarAppearance()

        rootContainer = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }
        setContentView(rootContainer)
        applySystemBarBackground()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime()
            )
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }

        cleanupStaleCacheFilesAsync()
        ensureWebView()
        initTts()
        registerShellReceiver()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (wv?.url?.startsWith("https://$ISOLATED_HTML_HOST") == true && currentUrl != null) {
                    isolatedHtmlUri = null
                    clearHistoryOnNextFinish = true
                    wv.loadUrl(currentUrl!!)
                } else {
                    moveTaskToBack(true)
                }
            }
        })

        handleIncomingProcessText(intent)
        handleIncomingViewIntent(intent)

        val forcePick = shouldPickFolder(intent)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            ensureStorageAndFolder(forcePick)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingProcessText(intent)
        handleIncomingViewIntent(intent)
        if (shouldPickFolder(intent)) {
            ensureStorageAndFolder(forcePick = true)
        }
    }

    override fun onResume() {
        super.onResume()
        applySystemBarAppearance()
        applySystemBarBackground()
        if (waitingForStoragePermission && hasStorageAccess()) {
            waitingForStoragePermission = false
            ensureStorageAndFolder(forcePick = shouldPickFolder(intent))
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        applySystemBarBackground()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(shellReceiver) }
        mainHandler.removeCallbacks(flushDownloadBatchRunnable)
        pendingDownloadBuffer.clear()
        activeDownloadBatches.clear()
        abortAllChunkedTransfers()
        shutdownTts()
        destroyWebView()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }

    private fun handleIncomingProcessText(incoming: Intent?) {
        val text = incoming?.getStringExtra(ProcessTextActivity.EXTRA_LPS_PROCESS_TEXT) ?: return
        incoming.removeExtra(ProcessTextActivity.EXTRA_LPS_PROCESS_TEXT)
        if (text.isEmpty()) return

        val savedRoot = ShellService.getSavedRootPath(this)
        if (savedRoot.isNullOrBlank() || !File(savedRoot).isDirectory) {
            pendingProcessText = null
            return
        }

        val wv = webView
        if (isLocalPageLoaded && wv != null && wv.url?.startsWith("http://127.0.0.1:") == true) {
            dispatchProcessTextEvent(wv, text)
        } else {
            pendingProcessText = text
        }
    }

    private fun handleIncomingViewIntent(incoming: Intent?) {
        if (incoming?.action != Intent.ACTION_VIEW) return
        val uri = incoming.data ?: return
        incoming.data = null

        val savedRoot = ShellService.getSavedRootPath(this)
        if (savedRoot.isNullOrBlank() || !File(savedRoot).isDirectory) {
            isolatedHtmlUri = null
            pendingIsolatedHtmlLoad = false
            pendingOpenLpsFile = null
            return
        }

        val displayName = resolveUriDisplayName(uri)
        val lowerName = displayName.lowercase(Locale.ROOT)
        val mime = (incoming.type ?: contentResolver.getType(uri))?.lowercase(Locale.ROOT).orEmpty()

        val isLps = lowerName.endsWith(".lps")
        val isHtml = !isLps && (
            lowerName.endsWith(".html") ||
                lowerName.endsWith(".htm") ||
                mime == "text/html"
            )

        if (isHtml) {
            isolatedHtmlUri = uri
            val wv = webView
            if (wv != null && currentPort > 0) {
                pendingIsolatedHtmlLoad = false
                wv.loadUrl(ISOLATED_HTML_URL)
            } else {
                pendingIsolatedHtmlLoad = true
            }
            return
        }

        if (isLps) {
            val filePath = resolveContentOrFileUriToPath(uri)
            if (filePath.isNullOrBlank()) {
                showToast("Unable to resolve local file path for .lps")
                return
            }
            val wv = webView
            if (isLocalPageLoaded && wv != null && wv.url?.startsWith("http://127.0.0.1:") == true) {
                dispatchOpenLpsEvent(wv, filePath, displayName)
            } else {
                pendingOpenLpsFile = filePath to displayName
                if (wv != null && currentPort > 0 && wv.url?.startsWith("https://$ISOLATED_HTML_HOST") == true) {
                    isolatedHtmlUri = null
                    clearHistoryOnNextFinish = true
                    wv.loadUrl("http://127.0.0.1:$currentPort/$currentEntry")
                }
            }
        }
    }

    private fun dispatchProcessTextEvent(view: WebView, text: String) {
        val quoted = JSONObject.quote(text)
        val js = """
            (function() {
                var ev = new Event('lpsProcessText');
                ev.text = $quoted;
                window.dispatchEvent(ev);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun dispatchOpenLpsEvent(view: WebView, filePath: String, fileName: String) {
        val quotedPath = JSONObject.quote(filePath)
        val quotedName = JSONObject.quote(fileName)
        val js = """
            (function() {
                var ev = new Event('lpsOpenFile');
                ev.path = $quotedPath;
                ev.name = $quotedName;
                window.dispatchEvent(ev);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun updateExternalEntryPoints(hasRoot: Boolean, lpsMenu: Boolean, lpsOpen: Boolean) {
        setComponentEnabled("dev.localphpshell.OpenHtmlAlias", hasRoot)
        setComponentEnabled("dev.localphpshell.ProcessTextActivity", hasRoot && lpsMenu)
        setComponentEnabled("dev.localphpshell.OpenLpsAlias", hasRoot && lpsOpen)
    }

    private fun setComponentEnabled(className: String, enabled: Boolean) {
        runCatching {
            val component = ComponentName(this, className)
            val targetState = if (enabled) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            if (packageManager.getComponentEnabledSetting(component) != targetState) {
                packageManager.setComponentEnabledSetting(
                    component,
                    targetState,
                    PackageManager.DONT_KILL_APP
                )
            }
        }
    }


    private fun cleanupStaleCacheFilesAsync() {
        ioExecutor.execute {
            val now = System.currentTimeMillis()
            for (subDirName in listOf("camera_captures", "clipboard_media")) {
                val dir = File(cacheDir, subDirName)
                if (!dir.isDirectory) continue
                dir.listFiles()?.forEach { file ->
                    if (file.isFile && now - file.lastModified() > STALE_CACHE_AGE_MS) {
                        runCatching { file.delete() }
                    }
                }
            }
        }
    }

    private fun shouldPickFolder(intent: Intent?): Boolean {
        if (intent == null) return false
        if (intent.getBooleanExtra(ShellService.EXTRA_PICK_FOLDER, false)) return true
        return intent.getStringExtra(ShellService.EXTRA_PICK_FOLDER)?.equals("true", ignoreCase = true) == true
    }

    private fun isDarkMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    @Suppress("DEPRECATION")
    private fun applySystemBarAppearance() {
        val lightBars = !isDarkMode()
        val barColor = if (lightBars) Color.parseColor("#FFFFFF") else Color.parseColor("#121212")
        window.statusBarColor = barColor
        window.navigationBarColor = barColor
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    private fun applySystemBarBackground() {
        val bgColor = if (isDarkMode()) Color.parseColor("#121212") else Color.parseColor("#FFFFFF")
        window.decorView.setBackgroundColor(bgColor)
        rootContainer.setBackgroundColor(bgColor)
    }

    private fun hasStorageAccess(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Environment.isExternalStorageManager()
        } else {
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.WRITE_EXTERNAL_STORAGE
            ) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun ensureStorageAndFolder(forcePick: Boolean = false) {
        if (!hasStorageAccess()) {
            waitingForStoragePermission = true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching {
                    val req = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    startActivity(req)
                }.onFailure {
                    startActivity(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
                }
            } else {
                requestPermissions(
                    arrayOf(
                        Manifest.permission.READ_EXTERNAL_STORAGE,
                        Manifest.permission.WRITE_EXTERNAL_STORAGE
                    ),
                    2001
                )
            }
            return
        }

        val saved = ShellService.getSavedRootPath(this)
        if (forcePick || saved.isNullOrBlank() || !File(saved).isDirectory) {
            pendingProcessText = null
            pendingOpenLpsFile = null
            isolatedHtmlUri = null
            pendingIsolatedHtmlLoad = false
            updateExternalEntryPoints(hasRoot = false, lpsMenu = false, lpsOpen = false)
            intent?.removeExtra(ShellService.EXTRA_PICK_FOLDER)
            folderPickerLauncher.launch(null)
        } else {
            setComponentEnabled("dev.localphpshell.OpenHtmlAlias", true)
            ensureMyAppScaffold(saved)
            startShellService(saved, restart = false)
        }
    }

    private fun startShellService(rootPath: String, restart: Boolean) {
        val svc = Intent(this, ShellService::class.java).apply {
            action = if (restart) ShellService.ACTION_RESTART else ShellService.ACTION_START
            putExtra(ShellService.EXTRA_ROOT_DIR, rootPath)
        }
        ContextCompat.startForegroundService(this, svc)
    }

    private fun registerShellReceiver() {
        val filter = IntentFilter().apply {
            addAction(ShellService.ACTION_SERVER_READY)
            addAction(ShellService.ACTION_SERVER_ERROR)
            addAction(ShellService.ACTION_CLOSE_APP)
        }
        ContextCompat.registerReceiver(
            this,
            shellReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    internal fun ensureWebView(): WebView {
        webView?.let { return it }

        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(if (isDarkMode()) Color.parseColor("#121212") else Color.parseColor("#FFFFFF"))
        }

        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = true
        settings.mediaPlaybackRequiresUserGesture = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
        }

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(wv, true)
        }

        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        wv.addJavascriptInterface(ShellJsBridge(this), "AndroidShellBridge")

        val jsPolyfill = polyfillJs
        if (jsPolyfill.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, jsPolyfill, setOf("*"))
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleDownloadRequest(url, userAgent, contentDisposition, mimetype, explicitName = null)
        }

        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isLocalPageLoaded = false
                activeDownloadBatches.clear()
                abortAllChunkedTransfers()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val uri = request?.url ?: return super.shouldInterceptRequest(view, request)
                val host = uri.host?.lowercase(Locale.ROOT) ?: ""

                // Изолированный потоковый рендер .html (без загрузки в RAM и без доступа к соседним файлам)
                if (host == ISOLATED_HTML_HOST) {
                    val path = uri.path ?: ""
                    val isRootDoc = request.isForMainFrame && (path.isEmpty() || path == "/")
                    if (isRootDoc) {
                        val targetUri = isolatedHtmlUri
                        if (targetUri != null) {
                            val stream = runCatching { contentResolver.openInputStream(targetUri) }.getOrNull()
                            if (stream != null) {
                                return WebResourceResponse("text/html", "UTF-8", stream)
                            }
                        }
                    }
                    // Блокируем любые внешние/связанные локальные ресурсы внутри изолированного HTML
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Forbidden",
                        mapOf("Cache-Control" to "no-store"),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                // Если открыт изолированный HTML — запрещаем ему обращаться к локальному PHP-серверу
                val currentWvUrl = currentUrl
                if (isolatedHtmlUri != null && (host == "127.0.0.1" || host == "localhost") &&
                    !request.isForMainFrame && currentWvUrl != null
                ) {
                    return WebResourceResponse(
                        "text/plain",
                        "UTF-8",
                        403,
                        "Forbidden",
                        emptyMap(),
                        ByteArrayInputStream(ByteArray(0))
                    )
                }

                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase(Locale.ROOT) ?: return false
                if (scheme == "blob" || scheme == "data" || scheme == "about") {
                    return false
                }
                if (scheme == "http" || scheme == "https") {
                    val host = uri.host?.lowercase(Locale.ROOT) ?: ""
                    if (host == ISOLATED_HTML_HOST) {
                        return false
                    }
                    if (host == "127.0.0.1" || host == "localhost") {
                        isolatedHtmlUri = null
                        return false
                    }
                    if (!allowExternalLinks) {
                        Toast.makeText(
                            this@MainActivity,
                            "External links are disabled in app.ini",
                            Toast.LENGTH_SHORT
                        ).show()
                        return true
                    }
                    showExternalLinkConfirmDialog(uri)
                    return true
                }

                if (!allowExternalLinks) {
                    Toast.makeText(
                        this@MainActivity,
                        "External links are disabled in app.ini",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }

                if (scheme == "intent") {
                    runCatching {
                        val parsed = Intent.parseUri(uri.toString(), Intent.URI_INTENT_SCHEME).apply {
                            addCategory(Intent.CATEGORY_BROWSABLE)
                            component = null
                            selector = null
                        }
                        try {
                            startActivity(parsed)
                        } catch (_: ActivityNotFoundException) {
                            val fallback = parsed.getStringExtra("browser_fallback_url")
                            if (!fallback.isNullOrBlank()) {
                                val fbUri = Uri.parse(fallback)
                                if (fbUri.scheme == "http" || fbUri.scheme == "https") {
                                    showExternalLinkConfirmDialog(fbUri)
                                }
                            } else {
                                Toast.makeText(
                                    this@MainActivity,
                                    "No app found to handle intent",
                                    Toast.LENGTH_SHORT
                                ).show()
                            }
                        }
                    }.onFailure {
                        Toast.makeText(
                            this@MainActivity,
                            "Invalid intent URI",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    return true
                }

                runCatching {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                }.onFailure {
                    Toast.makeText(
                        this@MainActivity,
                        "No app found to handle $scheme:",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (polyfillJs.isNotEmpty()) {
                    view?.evaluateJavascript(polyfillJs, null)
                }
                if (url != null && url.startsWith("https://$ISOLATED_HTML_HOST")) {
                    if (clearHistoryOnNextFinish) {
                        clearHistoryOnNextFinish = false
                        view?.clearHistory()
                    }
                    return
                }
                if (url != null && url.startsWith("http://127.0.0.1:")) {
                    isLocalPageLoaded = true
                    if (clearHistoryOnNextFinish) {
                        clearHistoryOnNextFinish = false
                        view?.clearHistory()
                    }
                    val textToDeliver = pendingProcessText
                    if (textToDeliver != null && view != null) {
                        pendingProcessText = null
                        dispatchProcessTextEvent(view, textToDeliver)
                    }
                    val lpsToDeliver = pendingOpenLpsFile
                    if (lpsToDeliver != null && view != null) {
                        pendingOpenLpsFile = null
                        dispatchOpenLpsEvent(view, lpsToDeliver.first, lpsToDeliver.second)
                    }
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                mainHandler.post {
                    isLocalPageLoaded = false
                    activeDownloadBatches.clear()
                    abortAllChunkedTransfers()
                    val reloadUrl = currentUrl ?: if (currentPort > 0) {
                        "http://127.0.0.1:$currentPort/$currentEntry"
                    } else {
                        null
                    }
                    destroyWebView()
                    val recreated = ensureWebView()
                    if (isolatedHtmlUri != null) {
                        clearHistoryOnNextFinish = true
                        recreated.loadUrl(ISOLATED_HTML_URL)
                    } else if (!reloadUrl.isNullOrBlank()) {
                        clearHistoryOnNextFinish = true
                        recreated.loadUrl(reloadUrl)
                    } else {
                        val saved = ShellService.getSavedRootPath(this@MainActivity)
                        if (!saved.isNullOrBlank()) {
                            startShellService(saved, restart = false)
                        }
                    }
                    Toast.makeText(
                        this@MainActivity,
                        "Web view recovered after renderer restart",
                        Toast.LENGTH_SHORT
                    ).show()
                }
                return true
            }
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                return openFileChooser(filePathCallback, fileChooserParams)
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(currentTitle)
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(currentTitle)
                    .setMessage(message ?: "")
                    .setPositiveButton("OK") { _, _ -> result?.confirm() }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                if (isFinishing || isDestroyed) {
                    result?.cancel()
                    return true
                }
                val input = EditText(this@MainActivity).apply {
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle(currentTitle)
                    .setMessage(message ?: "")
                    .setView(input)
                    .setPositiveButton("OK") { _, _ -> result?.confirm(input.text.toString()) }
                    .setNegativeButton("Cancel") { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onPermissionRequest(request: PermissionRequest?) {
                if (request == null) return
                mainHandler.post {
                    handleMediaPermissionRequest(request)
                }
            }
        }

        rootContainer.removeAllViews()
        rootContainer.addView(wv)
        webView = wv
        return wv
    }

    private fun destroyWebView() {
        val wv = webView ?: return
        webView = null
        isLocalPageLoaded = false
        rootContainer.removeView(wv)
        runCatching {
            wv.stopLoading()
            wv.destroy()
        }
    }

    private fun handleMediaPermissionRequest(request: PermissionRequest) {
        val resources = request.resources ?: emptyArray()
        val wantsCamera = resources.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
        val wantsMic = resources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
        if (!wantsCamera && !wantsMic) {
            request.deny()
            return
        }

        val needed = mutableListOf<String>()
        if (wantsCamera && ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.CAMERA)
        }
        if (wantsMic && ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            needed.add(Manifest.permission.RECORD_AUDIO)
        }

        if (needed.isNotEmpty()) {
            pendingMediaRequest?.deny()
            pendingMediaRequest = request
            mediaPermissionLauncher.launch(needed.toTypedArray())
        } else {
            val existing = mutableMapOf<String, Boolean>()
            if (wantsCamera) existing[Manifest.permission.CAMERA] = true
            if (wantsMic) existing[Manifest.permission.RECORD_AUDIO] = true
            showMediaCaptureConfirmDialog(request, existing)
        }
    }

    private fun showMediaCaptureConfirmDialog(
        request: PermissionRequest,
        grants: Map<String, Boolean>
    ) {
        val allowedResources = mutableListOf<String>()
        val labels = mutableListOf<String>()
        val requested = request.resources ?: emptyArray()

        if (requested.contains(PermissionRequest.RESOURCE_VIDEO_CAPTURE)) {
            val ok = grants[Manifest.permission.CAMERA] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
            if (ok) {
                allowedResources.add(PermissionRequest.RESOURCE_VIDEO_CAPTURE)
                labels.add("Camera")
            }
        }
        if (requested.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
            val ok = grants[Manifest.permission.RECORD_AUDIO] == true ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
                PackageManager.PERMISSION_GRANTED
            if (ok) {
                allowedResources.add(PermissionRequest.RESOURCE_AUDIO_CAPTURE)
                labels.add("Microphone")
            }
        }

        if (allowedResources.isEmpty() || isFinishing || isDestroyed) {
            request.deny()
            return
        }

        AlertDialog.Builder(this)
            .setTitle("Device Access")
            .setMessage("Allow this page to access: ${labels.joinToString(", ")}?")
            .setPositiveButton("Allow") { _, _ ->
                if (allowedResources.contains(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) {
                    runCatching {
                        val audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                        audioManager?.mode = AudioManager.MODE_NORMAL
                    }
                }
                request.grant(allowedResources.toTypedArray())
            }
            .setNegativeButton("Deny") { _, _ ->
                request.deny()
            }
            .setOnCancelListener {
                request.deny()
            }
            .show()
    }

    private fun showExternalLinkConfirmDialog(uri: Uri) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Open External Link")
            .setMessage("Open in default browser?\n\n$uri")
            .setPositiveButton("Open") { _, _ ->
                openInDefaultBrowser(uri)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun openInDefaultBrowser(uri: Uri) {
        val viewIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }
        val defaultBrowser = packageManager.resolveActivity(probe, PackageManager.MATCH_DEFAULT_ONLY)
        val pkg = defaultBrowser?.activityInfo?.packageName
        if (!pkg.isNullOrBlank() && pkg != packageName && pkg != "android") {
            viewIntent.setPackage(pkg)
        }
        runCatching {
            startActivity(viewIntent)
        }.onFailure {
            runCatching {
                startActivity(
                    Intent(Intent.ACTION_VIEW, uri).apply {
                        addCategory(Intent.CATEGORY_BROWSABLE)
                    }
                )
            }
        }
    }

    internal fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
    }

    private fun showInlineError(message: String) {
        val escaped = message
            .replace("&", "&amp;")
            .replace("<", "&lt;")
            .replace(">", "&gt;")
        val html = """
            <!doctype html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <title>Server Error</title>
            </head>
            <body style="font-family:sans-serif;padding:16px;line-height:1.45;">
              <h2 style="margin-top:0;">Server Error</h2>
              <pre style="white-space:pre-wrap;word-break:break-word;">$escaped</pre>
            </body>
            </html>
        """.trimIndent()
        ensureWebView().loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
    }

    private fun showFolderErrorDialog(message: String) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("Project Folder")
            .setMessage(message)
            .setPositiveButton("Choose folder") { _, _ ->
                folderPickerLauncher.launch(null)
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun resolveUriDisplayName(uri: Uri): String {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                    if (c.moveToFirst()) c.getString(0) else null
                }
            }.getOrNull()
            if (!queried.isNullOrBlank()) return queried
        }
        return uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: ""
    }

    private fun resolveContentOrFileUriToPath(uri: Uri): String? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path
        }
        if (DocumentsContract.isDocumentUri(this, uri)) {
            val authority = uri.authority.orEmpty()
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull() ?: return null
            if (authority == "com.android.externalstorage.documents") {
                val parts = docId.split(":", limit = 2)
                val volume = parts.getOrNull(0) ?: return null
                val rel = parts.getOrNull(1)?.trimStart('/') ?: ""
                return if (volume.equals("primary", ignoreCase = true)) {
                    val base = Environment.getExternalStorageDirectory().absolutePath
                    if (rel.isEmpty()) base else "$base/$rel"
                } else {
                    File("/storage/$volume", rel).absolutePath
                }
            }
            if (authority == "com.android.providers.downloads.documents") {
                if (docId.startsWith("raw:")) {
                    return docId.removePrefix("raw:")
                }
            }
        }
        val path = uri.path ?: return null
        val storageIdx = path.indexOf("/storage/")
        if (storageIdx >= 0) {
            val candidate = File(path.substring(storageIdx))
            if (candidate.exists()) return candidate.absolutePath
        }
        val rootIdx = path.indexOf("/root/")
        if (rootIdx >= 0) {
            val candidate = File(path.substring(rootIdx + "/root".length))
            if (candidate.exists()) return candidate.absolutePath
        }
        return null
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        val docId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val parts = docId.split(":", limit = 2)
        val volume = parts.getOrNull(0) ?: return null
        val rel = parts.getOrNull(1)?.trimStart('/') ?: ""
        if (volume.equals("primary", ignoreCase = true)) {
            val base = Environment.getExternalStorageDirectory().absolutePath
            return if (rel.isEmpty()) base else "$base/$rel"
        }
        val candidate = File("/storage/$volume", rel)
        return candidate.absolutePath
    }

    private fun ensureMyAppScaffold(rootPath: String): Boolean {
        return runCatching {
            val myAppDir = File(rootPath, "myapp")
            if (!myAppDir.exists() && !myAppDir.mkdirs()) {
                return false
            }
            if (!myAppDir.isDirectory) return false

            val appPhp = File(myAppDir, "app.php")
            if (!appPhp.exists()) {
                val defaultContent = runCatching {
                    assets.open("app.php").bufferedReader(Charsets.UTF_8).use { it.readText() }
                }.getOrElse {
                    "<?php\necho 'PHP ' . PHP_VERSION . ' is working';\n"
                }
                appPhp.writeText(defaultContent, Charsets.UTF_8)
            }
            true
        }.getOrDefault(false)
    }
}
