package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Base64
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.MimeTypeMap
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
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
import androidx.core.content.FileProvider
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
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
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var rootContainer: FrameLayout
    private var webView: WebView? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool()

    private var currentPort: Int = 0
    private var currentEntry: String = "app.php"
    private var currentTitle: String = "MyApp"
    private var currentUrl: String? = null
    private var allowExternalLinks: Boolean = true
    private var clearHistoryOnNextFinish: Boolean = false
    private var waitingForStoragePermission: Boolean = false

    private var fileChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingChooserCallback: ValueCallback<Array<Uri>>? = null
    private var pendingChooserParams: WebChromeClient.FileChooserParams? = null
    private var pendingPhotoFile: File? = null
    private var pendingPhotoUri: Uri? = null
    private var pendingVideoFile: File? = null
    private var pendingVideoUri: Uri? = null
    private var pendingMediaRequest: PermissionRequest? = null

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false
    private val ttsStartTimes = ConcurrentHashMap<String, Long>()

    private data class ChunkedTransfer(
        val fileName: String,
        val mimeType: String,
        val outputStream: OutputStream,
        val mediaUri: Uri?,
        val legacyFile: File?
    )

    private data class ChooserEntry(
        val label: String,
        val intent: Intent
    )

    private val chunkedTransfers = ConcurrentHashMap<String, ChunkedTransfer>()

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val resolved = resolveTreeUriToPath(treeUri)
            if (!resolved.isNullOrBlank() && File(resolved).isDirectory) {
                if (ensureMyAppScaffold(resolved)) {
                    ShellService.saveRootPath(this, resolved)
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

    private val fileChooserLauncher = registerForActivityResult(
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

    private val chooserCameraPermissionLauncher = registerForActivityResult(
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
                    if (port > 0) {
                        currentPort = port
                        currentEntry = entry
                        currentTitle = title
                        setTaskDescription(ActivityManager.TaskDescription(title))
                        val url = "http://127.0.0.1:$port/$entry"
                        currentUrl = url
                        clearHistoryOnNextFinish = true
                        ensureWebView().loadUrl(url)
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

        ensureWebView()
        initTts()
        registerShellReceiver()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    moveTaskToBack(true)
                }
            }
        })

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
        abortAllChunkedTransfers()
        tts?.stop()
        tts?.shutdown()
        tts = null
        destroyWebView()
        ioExecutor.shutdownNow()
        super.onDestroy()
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
            intent?.removeExtra(ShellService.EXTRA_PICK_FOLDER)
            folderPickerLauncher.launch(null)
        } else {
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

    private fun openFileChooser(
        filePathCallback: ValueCallback<Array<Uri>>?,
        params: WebChromeClient.FileChooserParams?
    ): Boolean {
        if (filePathCallback == null) return false

        val normalizedTypes = normalizeAcceptTypes(params?.acceptTypes)
        val allowAny = normalizedTypes.isEmpty() || normalizedTypes.contains("*/*")
        val acceptsMedia = allowAny || normalizedTypes.any {
            it.startsWith("image/") || it.startsWith("video/") ||
                it == ".jpg" || it == ".jpeg" || it == ".png" || it == ".webp" ||
                it == ".mp4" || it == ".webm" || it == ".mov" || it == ".3gp"
        }

        if (acceptsMedia &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            pendingChooserCallback?.onReceiveValue(null)
            pendingChooserCallback = filePathCallback
            pendingChooserParams = params
            chooserCameraPermissionLauncher.launch(Manifest.permission.CAMERA)
            return true
        }

        return launchFileChooserWithCameraState(filePathCallback, params, includeCamera = acceptsMedia)
    }


    private fun queryResolvedEntries(
        template: Intent,
        seenComponents: MutableSet<String>
    ): List<ChooserEntry> {
        val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packageManager.queryIntentActivities(
                template,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
            )
        } else {
            @Suppress("DEPRECATION")
            packageManager.queryIntentActivities(template, PackageManager.MATCH_ALL)
        }
        val collected = mutableListOf<ChooserEntry>()
        for (ri in matches) {
            val ai = ri.activityInfo ?: continue
            val pkg = ai.packageName ?: continue
            val cls = ai.name ?: continue
            if (pkg == packageName || pkg == "android") continue
            val key = "$pkg/$cls"
            if (!seenComponents.add(key)) continue
            val appLabel = runCatching { ri.loadLabel(packageManager)?.toString() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: pkg
            val explicit = Intent(template).apply { setClassName(pkg, cls) }
            collected.add(ChooserEntry(appLabel, explicit))
        }
        return collected
    }

    private fun cancelPendingFileChooser() {
        val cb = fileChooserCallback
        fileChooserCallback = null
        runCatching { pendingPhotoFile?.delete() }
        runCatching { pendingVideoFile?.delete() }
        pendingPhotoFile = null
        pendingPhotoUri = null
        pendingVideoFile = null
        pendingVideoUri = null
        cb?.onReceiveValue(null)
    }

    private fun launchFileChooserWithCameraState(
        filePathCallback: ValueCallback<Array<Uri>>,
        params: WebChromeClient.FileChooserParams?,
        includeCamera: Boolean
    ): Boolean {
        cancelPendingFileChooser()
        fileChooserCallback = filePathCallback

        val normalizedTypes = normalizeAcceptTypes(params?.acceptTypes)
        val allowAny = normalizedTypes.isEmpty() || normalizedTypes.contains("*/*")
        val acceptsImage = allowAny || normalizedTypes.any {
            it.startsWith("image/") || it == ".jpg" || it == ".jpeg" || it == ".png" || it == ".webp"
        }
        val acceptsVideo = allowAny || normalizedTypes.any {
            it.startsWith("video/") || it == ".mp4" || it == ".webm" || it == ".mov" || it == ".3gp"
        }
        val allowMultiple = params?.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        val captureEnabled = params?.isCaptureEnabled == true

        val captureDir = File(cacheDir, "camera_captures").apply { mkdirs() }
        val authority = "$packageName.fileprovider"
        val entries = mutableListOf<ChooserEntry>()
        val cameraIntents = mutableListOf<Intent>()

        if (includeCamera && acceptsImage) {
            val photoIntent = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
            if (photoIntent.resolveActivity(packageManager) != null) {
                val file = File(captureDir, "photo_${System.currentTimeMillis()}.jpg")
                val uri = runCatching { FileProvider.getUriForFile(this, authority, file) }.getOrNull()
                if (uri != null) {
                    pendingPhotoFile = file
                    pendingPhotoUri = uri
                    photoIntent.putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    photoIntent.clipData = ClipData.newRawUri("output", uri)
                    photoIntent.addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    cameraIntents.add(photoIntent)
                    entries.add(ChooserEntry("Camera (Photo)", photoIntent))
                }
            }
        }

        if (includeCamera && acceptsVideo) {
            val videoIntent = Intent(MediaStore.ACTION_VIDEO_CAPTURE)
            if (videoIntent.resolveActivity(packageManager) != null) {
                val file = File(captureDir, "video_${System.currentTimeMillis()}.mp4")
                val uri = runCatching { FileProvider.getUriForFile(this, authority, file) }.getOrNull()
                if (uri != null) {
                    pendingVideoFile = file
                    pendingVideoUri = uri
                    videoIntent.putExtra(MediaStore.EXTRA_OUTPUT, uri)
                    videoIntent.clipData = ClipData.newRawUri("output", uri)
                    videoIntent.addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    )
                    cameraIntents.add(videoIntent)
                    entries.add(ChooserEntry("Camera (Video)", videoIntent))
                }
            }
        }

        if (captureEnabled && cameraIntents.isNotEmpty()) {
            return try {
                fileChooserLauncher.launch(cameraIntents.first())
                true
            } catch (_: ActivityNotFoundException) {
                cancelPendingFileChooser()
                false
            }
        }

        val mimeTypes = normalizedTypes.filter { it.contains("/") && it != "*/*" }.distinct()
        val resolvedType = if (mimeTypes.size == 1) mimeTypes.first() else "*/*"

        val openDocumentIntent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = resolvedType
            if (mimeTypes.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            }
            if (allowMultiple) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }
        entries.add(ChooserEntry("Files", openDocumentIntent))

        val contentIntent = Intent(Intent.ACTION_GET_CONTENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = resolvedType
            if (mimeTypes.size > 1) {
                putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            }
            if (allowMultiple) {
                putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            }
        }

        val seenComponents = mutableSetOf<String>()
        val seenLabels = entries.map { it.label.lowercase(Locale.ROOT) }.toMutableSet()
        val resolvedApps = mutableListOf<ChooserEntry>()
        resolvedApps.addAll(queryResolvedEntries(contentIntent, seenComponents))
        resolvedApps.addAll(queryResolvedEntries(openDocumentIntent, seenComponents))
        for (app in resolvedApps) {
            val labelKey = app.label.lowercase(Locale.ROOT)
            if (seenLabels.add(labelKey)) {
                entries.add(app)
            }
        }

        if (entries.isEmpty() || isFinishing || isDestroyed) {
            return try {
                fileChooserLauncher.launch(contentIntent)
                true
            } catch (_: ActivityNotFoundException) {
                cancelPendingFileChooser()
                false
            }
        }

        val labels = entries.map { it.label }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Choose action")
            .setItems(labels) { _, which ->
                val chosen = entries[which].intent
                try {
                    fileChooserLauncher.launch(chosen)
                } catch (_: ActivityNotFoundException) {
                    try {
                        fileChooserLauncher.launch(contentIntent)
                    } catch (_: ActivityNotFoundException) {
                        cancelPendingFileChooser()
                    }
                }
            }
            .setNegativeButton("Cancel") { _, _ ->
                cancelPendingFileChooser()
            }
            .setOnCancelListener {
                cancelPendingFileChooser()
            }
            .show()

        return true
    }

    private fun normalizeAcceptTypes(rawTypes: Array<String>?): List<String> {
        if (rawTypes == null) return emptyList()
        val out = mutableListOf<String>()
        for (raw in rawTypes) {
            for (part in raw.split(",")) {
                val token = part.trim().lowercase(Locale.ROOT)
                if (token.isEmpty()) continue
                if (token.startsWith(".")) {
                    out.add(token)
                    val mapped = MimeTypeMap.getSingleton()
                        .getMimeTypeFromExtension(token.removePrefix("."))
                    if (!mapped.isNullOrBlank()) {
                        out.add(mapped.lowercase(Locale.ROOT))
                    }
                } else {
                    out.add(token)
                }
            }
        }
        return out.distinct()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun ensureWebView(): WebView {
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

        wv.addJavascriptInterface(ShellJsBridge(), "AndroidShellBridge")

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, POLYFILL_JS, setOf("*"))
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            handleDownloadRequest(url, userAgent, contentDisposition, mimetype, explicitName = null)
        }

        wv.webViewClient = object : WebViewClient() {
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
                    if (host == "127.0.0.1" || host == "localhost") {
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
                view?.evaluateJavascript(POLYFILL_JS, null)
                if (clearHistoryOnNextFinish && url != null && url.startsWith("http://127.0.0.1:")) {
                    clearHistoryOnNextFinish = false
                    view?.clearHistory()
                }
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                mainHandler.post {
                    val reloadUrl = currentUrl ?: if (currentPort > 0) {
                        "http://127.0.0.1:$currentPort/$currentEntry"
                    } else {
                        null
                    }
                    destroyWebView()
                    val recreated = ensureWebView()
                    if (!reloadUrl.isNullOrBlank()) {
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

    private fun handleDownloadRequest(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimetype: String?,
        explicitName: String?
    ) {
        if (url.startsWith("blob:")) {
            webView?.evaluateJavascript(
                "window.__androidDownloadBlob && window.__androidDownloadBlob(${JSONObject.quote(url)}, ${JSONObject.quote(explicitName ?: "")});",
                null
            )
            return
        }
        if (url.startsWith("data:")) {
            val fallbackName = run {
                val dataMime = url.substringAfter("data:", "").substringBefore(',').substringBefore(';').trim()
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(dataMime)
                if (!ext.isNullOrBlank()) "download.$ext" else "download"
            }
            val fileName = sanitizeFileName(
                explicitName?.takeIf { it.isNotBlank() } ?: fallbackName
            )
            confirmDownload(fileName) {
                ioExecutor.execute { saveDataUrl(url, fileName) }
            }
            return
        }

        val initialName = chooseDownloadFileName(
            url = url,
            contentDisposition = contentDisposition,
            mimeType = mimetype,
            explicitName = explicitName
        )
        confirmDownload(initialName) {
            ioExecutor.execute {
                downloadHttpToDownloads(
                    url = url,
                    userAgent = userAgent,
                    contentDisposition = contentDisposition,
                    mimeType = mimetype,
                    explicitName = explicitName
                )
            }
        }
    }

    private fun confirmDownload(fileName: String, onConfirmed: () -> Unit) {
        mainHandler.post {
            if (isFinishing || isDestroyed) return@post
            AlertDialog.Builder(this)
                .setTitle("Download File")
                .setMessage("Save \"$fileName\" to Downloads?")
                .setPositiveButton("Download") { _, _ -> onConfirmed() }
                .setNegativeButton("Cancel", null)
                .show()
        }
    }

    private fun chooseDownloadFileName(
        url: String,
        contentDisposition: String?,
        mimeType: String?,
        explicitName: String?
    ): String {
        extractDispositionFilename(contentDisposition)?.let { return sanitizeFileName(it) }
        if (!explicitName.isNullOrBlank()) {
            return sanitizeFileName(explicitName)
        }

        val uri = runCatching { Uri.parse(url) }.getOrNull()
        val entryBase = currentEntry.substringBefore('?').substringBefore('#')
            .substringAfterLast('/').lowercase(Locale.ROOT)
        val pathLast = uri?.lastPathSegment?.trim().orEmpty()

        if (uri != null && (pathLast.isEmpty() || pathLast.lowercase(Locale.ROOT) == entryBase)) {
            for (param in listOf("file", "filename", "name", "download")) {
                val value = uri.getQueryParameter(param)?.trim()
                if (!value.isNullOrEmpty()) {
                    return sanitizeFileName(value.substringAfterLast('/').substringAfterLast('\\'))
                }
            }
        }

        var guessed = if (pathLast.isNotEmpty() && pathLast.lowercase(Locale.ROOT) != entryBase) {
            pathLast
        } else {
            URLUtil.guessFileName(url, contentDisposition, mimeType)
        }

        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        if (guessed.lowercase(Locale.ROOT).endsWith(".php") &&
            !ext.isNullOrBlank() && ext.lowercase(Locale.ROOT) != "php"
        ) {
            guessed = guessed.substringBeforeLast('.') + "." + ext
        }
        return sanitizeFileName(guessed.ifBlank { "download" })
    }

    private fun extractDispositionFilename(disposition: String?): String? {
        if (disposition.isNullOrBlank()) return null
        val star = Regex("""filename\*\s*=\s*(?:UTF-8''|utf-8'')?([^;\r\n]+)""")
            .find(disposition)?.groupValues?.getOrNull(1)?.trim()?.trim('"')
        if (!star.isNullOrBlank()) {
            return runCatching { URLDecoder.decode(star, "UTF-8") }.getOrDefault(star)
        }
        val plain = Regex("""filename\s*=\s*"([^"]+)"|filename\s*=\s*([^;\r\n]+)""")
            .find(disposition)
        val raw = plain?.groupValues?.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: plain?.groupValues?.getOrNull(2)?.trim()?.trim('"')
        return raw?.takeIf { it.isNotBlank() }
    }

    private fun sanitizeFileName(raw: String): String {
        val cleaned = raw.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
            .trim()
        return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "download" else cleaned
    }

    private fun downloadHttpToDownloads(
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?,
        explicitName: String?
    ) {
        try {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                if (!userAgent.isNullOrBlank()) {
                    setRequestProperty("User-Agent", userAgent)
                }
                val cookies = CookieManager.getInstance().getCookie(url)
                if (!cookies.isNullOrBlank()) {
                    setRequestProperty("Cookie", cookies)
                }
            }
            conn.connect()
            val headerDisp = conn.getHeaderField("Content-Disposition") ?: contentDisposition
            val headerMime = conn.contentType?.substringBefore(';')?.trim() ?: mimeType
            val fileName = chooseDownloadFileName(url, headerDisp, headerMime, explicitName)
            val bytes = conn.inputStream.use { it.readBytes() }
            conn.disconnect()
            writeBytesToDownloads(fileName, headerMime ?: "application/octet-stream", bytes)
        } catch (e: Exception) {
            showToast("Download failed: ${e.message}")
        }
    }

    private fun saveDataUrl(dataUrl: String, fileName: String) {
        try {
            val comma = dataUrl.indexOf(',')
            if (comma <= 5) return
            val meta = dataUrl.substring(5, comma)
            val payload = dataUrl.substring(comma + 1)
            val mime = meta.substringBefore(';').ifBlank { "application/octet-stream" }
            val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }
            writeBytesToDownloads(fileName, mime, bytes)
        } catch (e: Exception) {
            showToast("Download failed: ${e.message}")
        }
    }

    private fun openDownloadOutput(fileName: String, mimeType: String): ChunkedTransfer? {
        val safeName = sanitizeFileName(fileName)
        val safeMime = mimeType.ifBlank { "application/octet-stream" }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                put(MediaStore.Downloads.MIME_TYPE, safeMime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                put(MediaStore.Downloads.IS_PENDING, 1)
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return null
            val os = contentResolver.openOutputStream(uri) ?: run {
                contentResolver.delete(uri, null, null)
                return null
            }
            ChunkedTransfer(safeName, safeMime, os, uri, null)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val outFile = uniqueFile(dir, safeName)
            ChunkedTransfer(outFile.name, safeMime, FileOutputStream(outFile), null, outFile)
        }
    }

    private fun finalizeDownloadOutput(transfer: ChunkedTransfer) {
        runCatching { transfer.outputStream.flush() }
        runCatching { transfer.outputStream.close() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && transfer.mediaUri != null) {
            val done = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            contentResolver.update(transfer.mediaUri, done, null, null)
        }
    }

    private fun abortDownloadOutput(transfer: ChunkedTransfer) {
        runCatching { transfer.outputStream.close() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && transfer.mediaUri != null) {
            runCatching { contentResolver.delete(transfer.mediaUri, null, null) }
        }
        transfer.legacyFile?.let { runCatching { it.delete() } }
    }

    private fun abortAllChunkedTransfers() {
        for (key in chunkedTransfers.keys.toList()) {
            chunkedTransfers.remove(key)?.let { abortDownloadOutput(it) }
        }
    }

    private fun writeBytesToDownloads(fileName: String, mimeType: String, bytes: ByteArray) {
        val transfer = openDownloadOutput(fileName, mimeType) ?: run {
            showToast("Failed to create file in Downloads")
            return
        }
        try {
            transfer.outputStream.write(bytes)
            finalizeDownloadOutput(transfer)
            showToast("Saved to Downloads: ${transfer.fileName}")
        } catch (e: Exception) {
            abortDownloadOutput(transfer)
            showToast("Download failed: ${e.message}")
        }
    }

    private fun uniqueFile(dir: File, name: String): File {
        var candidate = File(dir, name)
        if (!candidate.exists()) return candidate
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        var idx = 1
        while (candidate.exists()) {
            val next = if (ext.isEmpty()) "$base ($idx)" else "$base ($idx).$ext"
            candidate = File(dir, next)
            idx++
        }
        return candidate
    }

    private fun showToast(text: String) {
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
                val defaultContent = """
                    <?php
                    header('Content-Type: text/html; charset=utf-8');

                    ${'$'}exts = get_loaded_extensions();
                    sort(${'$'}exts, SORT_NATURAL | SORT_FLAG_CASE);

                    ?>
                    <!doctype html>
                    <html lang="en">
                    <head>
                      <meta charset="utf-8">
                      <meta name="viewport" content="width=device-width, initial-scale=1">
                      <title>PHP Check</title>
                    </head>
                    <body>
                      <h1>PHP <?= PHP_VERSION ?> is working</h1>
                      <p>SQLite3: <?= class_exists('SQLite3') ? 'yes' : 'no' ?>, GD: <?= extension_loaded('gd') ? 'yes' : 'no' ?></p>
                      <p id="js">JS did not run</p>
                      <script>
                        document.getElementById('js').textContent = 'JS is working (ES2024+: ' + (typeof Promise.withResolvers === 'function') + ')';
                      </script>
                      <hr>
                      <?= implode("<br>", ${'$'}exts) ?>
                      <hr>
                    </body>
                    </html>
                """.trimIndent() + "\n"
                appPhp.writeText(defaultContent, Charsets.UTF_8)
            }
            true
        }.getOrDefault(false)
    }

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        if (utteranceId == null) return
                        ttsStartTimes[utteranceId] = System.currentTimeMillis()
                        dispatchTtsEvent(utteranceId, "start", null, 0L)
                    }

                    override fun onDone(utteranceId: String?) {
                        if (utteranceId == null) return
                        val elapsed = computeElapsedMs(utteranceId)
                        dispatchTtsEvent(utteranceId, "end", null, elapsed)
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        if (utteranceId == null) return
                        val elapsed = computeElapsedMs(utteranceId)
                        dispatchTtsEvent(utteranceId, "error", "synthesis-failed", elapsed)
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        if (utteranceId == null) return
                        val elapsed = computeElapsedMs(utteranceId)
                        dispatchTtsEvent(utteranceId, "error", "synthesis-failed", elapsed)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (utteranceId == null) return
                        val elapsed = computeElapsedMs(utteranceId)
                        if (interrupted) {
                            dispatchTtsEvent(utteranceId, "error", "interrupted", elapsed)
                        } else {
                            dispatchTtsEvent(utteranceId, "end", null, elapsed)
                        }
                    }
                })
                mainHandler.post {
                    webView?.evaluateJavascript(
                        "window.__androidTtsVoicesChanged && window.__androidTtsVoicesChanged();",
                        null
                    )
                }
            }
        }
    }

    private fun computeElapsedMs(id: String): Long {
        val started = ttsStartTimes.remove(id) ?: return 0L
        return (System.currentTimeMillis() - started).coerceAtLeast(0L)
    }

    private fun dispatchTtsEvent(id: String, type: String, errCode: String?, elapsedMs: Long) {
        val js = "window.__androidTtsEvent && window.__androidTtsEvent(" +
            "${JSONObject.quote(id)}, " +
            "${JSONObject.quote(type)}, " +
            "${if (errCode != null) JSONObject.quote(errCode) else "null"}, " +
            "$elapsedMs);"
        mainHandler.post {
            webView?.evaluateJavascript(js, null)
        }
    }

    inner class ShellJsBridge {

        @JavascriptInterface
        fun downloadInternalUrl(url: String, downloadAttr: String) {
            mainHandler.post {
                handleDownloadRequest(
                    url = url,
                    userAgent = webView?.settings?.userAgentString,
                    contentDisposition = null,
                    mimetype = null,
                    explicitName = downloadAttr.takeIf { it.isNotBlank() }
                )
            }
        }

        @JavascriptInterface
        fun requestBlobDownload(blobUrl: String, suggestedName: String) {
            val clean = sanitizeFileName(suggestedName.ifBlank { "download" })
            confirmDownload(clean) {
                mainHandler.post {
                    webView?.evaluateJavascript(
                        "window.__androidStreamBlob && window.__androidStreamBlob(${JSONObject.quote(blobUrl)}, ${JSONObject.quote(clean)});",
                        null
                    )
                }
            }
        }

        @JavascriptInterface
        fun beginChunkedDownload(fileName: String, mimeType: String): String {
            val transfer = openDownloadOutput(fileName, mimeType) ?: return ""
            val id = UUID.randomUUID().toString()
            chunkedTransfers[id] = transfer
            return id
        }

        @JavascriptInterface
        fun appendChunk(transferId: String, base64Chunk: String): Boolean {
            val transfer = chunkedTransfers[transferId] ?: return false
            return try {
                val decoded = Base64.decode(base64Chunk, Base64.DEFAULT)
                transfer.outputStream.write(decoded)
                true
            } catch (_: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun finishChunkedDownload(transferId: String) {
            val transfer = chunkedTransfers.remove(transferId) ?: return
            try {
                finalizeDownloadOutput(transfer)
                showToast("Saved to Downloads: ${transfer.fileName}")
            } catch (e: Exception) {
                abortDownloadOutput(transfer)
                showToast("Download failed: ${e.message}")
            }
        }

        @JavascriptInterface
        fun abortChunkedDownload(transferId: String) {
            chunkedTransfers.remove(transferId)?.let { abortDownloadOutput(it) }
        }

        @JavascriptInterface
        fun printPage() {
            mainHandler.post {
                val wv = webView ?: return@post
                val pm = getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@post
                val jobName = (wv.title?.takeIf { it.isNotBlank() } ?: currentTitle)
                val adapter = wv.createPrintDocumentAdapter(jobName)
                pm.print(jobName, adapter, PrintAttributes.Builder().build())
            }
        }

        @JavascriptInterface
        fun ttsGetVoices(): String {
            val engine = tts
            if (!ttsReady || engine == null) return "[]"
            val arr = JSONArray()
            val voices = runCatching { engine.voices }.getOrNull().orEmpty()
            for (v in voices) {
                val obj = JSONObject()
                obj.put("voiceURI", v.name)
                obj.put("name", v.name)
                obj.put("lang", v.locale.toLanguageTag())
                obj.put("localService", !v.isNetworkConnectionRequired)
                obj.put("default", v.locale == Locale.getDefault())
                arr.put(obj)
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun ttsSpeak(
            id: String,
            text: String,
            lang: String,
            voiceName: String,
            rate: Double,
            pitch: Double,
            volume: Double
        ) {
            val engine = tts
            if (!ttsReady || engine == null) {
                dispatchTtsEvent(id, "error", "synthesis-unavailable", 0L)
                return
            }
            mainHandler.post {
                if (voiceName.isNotBlank()) {
                    val match = runCatching { engine.voices }.getOrNull()
                        ?.firstOrNull { it.name == voiceName }
                    if (match != null) {
                        runCatching { engine.voice = match }
                    }
                } else if (lang.isNotBlank()) {
                    runCatching { engine.language = Locale.forLanguageTag(lang) }
                }
                engine.setSpeechRate(rate.toFloat().coerceIn(0.1f, 4.0f))
                engine.setPitch(pitch.toFloat().coerceIn(0.1f, 2.0f))
                val params = Bundle().apply {
                    putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, volume.toFloat().coerceIn(0f, 1f))
                }
                engine.speak(text, TextToSpeech.QUEUE_ADD, params, id)
            }
        }

        @JavascriptInterface
        fun ttsCancel() {
            mainHandler.post {
                tts?.stop()
            }
        }
    }

    companion object {
        private val POLYFILL_JS = """
            (function() {
              if (window.__androidShellPolyfillInstalled) return;
              window.__androidShellPolyfillInstalled = true;

              if (window.AndroidShellBridge && typeof window.AndroidShellBridge.printPage === 'function') {
                window.print = function() {
                  window.AndroidShellBridge.printPage();
                };
              }

              window.__androidDownloadBlob = function(blobUrl, suggestedName) {
                if (!window.AndroidShellBridge || !window.AndroidShellBridge.requestBlobDownload) return;
                window.AndroidShellBridge.requestBlobDownload(String(blobUrl || ''), String(suggestedName || 'download'));
              };

              window.__androidStreamBlob = function(blobUrl, fileName) {
                fetch(blobUrl).then(function(resp) {
                  return resp.blob();
                }).then(function(blob) {
                  var mime = blob.type || 'application/octet-stream';
                  var transferId = window.AndroidShellBridge.beginChunkedDownload(fileName || 'download', mime);
                  if (!transferId) return;
                  var chunkSize = 1024 * 1024;
                  var offset = 0;

                  function readNext() {
                    if (offset >= blob.size) {
                      window.AndroidShellBridge.finishChunkedDownload(transferId);
                      return;
                    }
                    var slice = blob.slice(offset, offset + chunkSize);
                    offset += chunkSize;
                    var reader = new FileReader();
                    reader.onload = function() {
                      var dataUrl = String(reader.result || '');
                      var comma = dataUrl.indexOf(',');
                      var b64 = comma >= 0 ? dataUrl.slice(comma + 1) : '';
                      if (window.AndroidShellBridge.appendChunk(transferId, b64)) {
                        readNext();
                      } else {
                        window.AndroidShellBridge.abortChunkedDownload(transferId);
                      }
                    };
                    reader.onerror = function() {
                      window.AndroidShellBridge.abortChunkedDownload(transferId);
                    };
                    reader.readAsDataURL(slice);
                  }

                  readNext();
                }).catch(function() {});
              };

              document.addEventListener('click', function(e) {
                var el = e.target;
                while (el && el.tagName !== 'A') el = el.parentElement;
                if (!el) return;
                var href = el.getAttribute('href') || el.href || '';
                if (!href) return;
                if (href.indexOf('blob:') === 0) {
                  e.preventDefault();
                  var bName = el.getAttribute('download') || 'download';
                  window.__androidDownloadBlob(href, bName);
                  return;
                }
                if (href.indexOf('data:') === 0) {
                  e.preventDefault();
                  var dName = el.getAttribute('download') || '';
                  if (window.AndroidShellBridge && window.AndroidShellBridge.downloadInternalUrl) {
                    window.AndroidShellBridge.downloadInternalUrl(href, dName);
                  }
                  return;
                }
                if (el.hasAttribute('download')) {
                  try {
                    var parsed = new URL(href, window.location.href);
                    if ((parsed.protocol === 'http:' || parsed.protocol === 'https:') &&
                        (parsed.hostname === '127.0.0.1' || parsed.hostname === 'localhost')) {
                      e.preventDefault();
                      window.AndroidShellBridge.downloadInternalUrl(parsed.href, el.getAttribute('download') || '');
                    }
                  } catch (_) {}
                }
              }, true);

              var utterances = Object.create(null);
              var idCounter = 0;

              function makeUtteranceEvent(type, u, errCode, elapsedMs) {
                return {
                  type: type,
                  utterance: u,
                  target: u,
                  currentTarget: u,
                  srcElement: u,
                  charIndex: 0,
                  charLength: (u && typeof u.text === 'string') ? u.text.length : 0,
                  elapsedTime: (typeof elapsedMs === 'number' && elapsedMs > 0) ? (elapsedMs / 1000) : 0,
                  name: '',
                  error: errCode || undefined,
                  bubbles: false,
                  cancelable: false,
                  timeStamp: Date.now()
                };
              }

              function Utterance(text) {
                this.text = (text === undefined || text === null) ? '' : String(text);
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
                this._listeners = Object.create(null);
              }

              Utterance.prototype.addEventListener = function(type, fn) {
                if (typeof fn !== 'function') return;
                var key = String(type || '');
                if (!this._listeners[key]) this._listeners[key] = [];
                if (this._listeners[key].indexOf(fn) === -1) {
                  this._listeners[key].push(fn);
                }
              };

              Utterance.prototype.removeEventListener = function(type, fn) {
                var key = String(type || '');
                var list = this._listeners[key];
                if (!list) return;
                var idx = list.indexOf(fn);
                if (idx >= 0) list.splice(idx, 1);
              };

              Utterance.prototype.dispatchEvent = function(ev) {
                if (!ev || !ev.type) return true;
                var direct = this['on' + ev.type];
                if (typeof direct === 'function') {
                  try { direct.call(this, ev); } catch (_) {}
                }
                var list = this._listeners[ev.type];
                if (list && list.length) {
                  var copy = list.slice();
                  for (var i = 0; i < copy.length; i++) {
                    try { copy[i].call(this, ev); } catch (_) {}
                  }
                }
                return true;
              };

              window.__androidTtsEvent = function(id, type, errCode, elapsedMs) {
                var u = utterances[id];
                if (!u) return;
                if (type === 'end' || type === 'error') {
                  delete utterances[id];
                }
                var ev = makeUtteranceEvent(type, u, errCode, elapsedMs);
                u.dispatchEvent(ev);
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
                    var raw = window.AndroidShellBridge.ttsGetVoices();
                    return JSON.parse(raw || '[]');
                  } catch (_) {
                    return [];
                  }
                },
                speak: function(u) {
                  if (!u) return;
                  var id = 'utt_' + (++idCounter);
                  utterances[id] = u;
                  var text = (u.text === undefined || u.text === null) ? '' : String(u.text);
                  if (text.length === 0) {
                    setTimeout(function() {
                      window.__androidTtsEvent(id, 'start', null, 0);
                      window.__androidTtsEvent(id, 'end', null, 0);
                    }, 0);
                    return;
                  }
                  var vName = (u.voice && (u.voice.name || u.voice.voiceURI)) ? String(u.voice.name || u.voice.voiceURI) : '';
                  window.AndroidShellBridge.ttsSpeak(
                    id,
                    text,
                    String(u.lang || ''),
                    vName,
                    Number(u.rate || 1),
                    Number(u.pitch || 1),
                    Number(u.volume === undefined ? 1 : u.volume)
                  );
                },
                cancel: function() {
                  var pendingIds = Object.keys(utterances);
                  for (var i = 0; i < pendingIds.length; i++) {
                    window.__androidTtsEvent(pendingIds[i], 'error', 'interrupted', 0);
                  }
                  if (window.AndroidShellBridge && window.AndroidShellBridge.ttsCancel) {
                    window.AndroidShellBridge.ttsCancel();
                  }
                },
                pause: function() {
                  this.paused = true;
                },
                resume: function() {
                  this.paused = false;
                }
              };

              window.__androidTtsVoicesChanged = function() {
                if (typeof synth.onvoiceschanged === 'function') {
                  try { synth.onvoiceschanged({ type: 'voiceschanged', target: synth }); } catch (_) {}
                }
              };

              window.SpeechSynthesisUtterance = Utterance;
              try {
                Object.defineProperty(window, 'speechSynthesis', {
                  configurable: true,
                  get: function() { return synth; }
                });
              } catch (_) {
                window.speechSynthesis = synth;
              }
            })();
        """.trimIndent()
    }
}
