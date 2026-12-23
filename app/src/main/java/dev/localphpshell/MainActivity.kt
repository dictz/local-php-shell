package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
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
import android.print.PrintAttributes
import android.print.PrintManager
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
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
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

class MainActivity : AppCompatActivity() {

    companion object {
        private const val MAX_CLIPBOARD_IMAGE_BYTES = 16L * 1024L * 1024L
        private const val DOWNLOAD_BATCH_WINDOW_MS = 200L
        private const val STALE_CACHE_AGE_MS = 3600_000L
    }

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

    private data class TtsUtteranceTask(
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

    private var tts: TextToSpeech? = null
    @Volatile
    private var ttsReady: Boolean = false
    @Volatile
    private var ttsPaused: Boolean = false
    private val ttsQueue = ConcurrentLinkedQueue<TtsUtteranceTask>()
    private val ttsActiveTasks = ConcurrentHashMap<String, TtsUtteranceTask>()
    @Volatile
    private var ttsCurrentTask: TtsUtteranceTask? = null

    private val polyfillJs: String by lazy {
        runCatching {
            assets.open("polyfill.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        }.getOrDefault("")
    }

    private data class ChunkedTransfer(
        val fileName: String,
        val mimeType: String,
        val outputStream: OutputStream,
        val mediaUri: Uri?,
        val legacyFile: File?,
        val batchId: String? = null
    )

    private data class ClipboardWriteTransfer(
        val file: File,
        val outputStream: FileOutputStream,
        val mimeType: String,
        val expectedBytes: Long,
        var writtenBytes: Long = 0L
    )

    private data class ClipboardReadTransfer(
        val inputStream: InputStream,
        val mimeType: String,
        var readBytes: Long = 0L
    )

    private data class ChooserEntry(
        val label: String,
        val intent: Intent
    )

    private enum class DownloadKind {
        BLOB,
        DATA,
        HTTP
    }

    private data class PendingDownloadItem(
        val kind: DownloadKind,
        val url: String,
        val displayName: String,
        val userAgent: String? = null,
        val contentDisposition: String? = null,
        val mimeType: String? = null,
        val explicitName: String? = null
    )

    private class ActiveDownloadBatch(
        val id: String,
        val totalCount: Int,
        val blobQueue: ArrayDeque<PendingDownloadItem> = ArrayDeque(),
        val completedCount: AtomicInteger = AtomicInteger(0),
        val failedCount: AtomicInteger = AtomicInteger(0),
        @Volatile var lastSavedName: String = ""
    )

    private val pendingDownloadBuffer = mutableListOf<PendingDownloadItem>()
    private val activeDownloadBatches = ConcurrentHashMap<String, ActiveDownloadBatch>()
    private val flushDownloadBatchRunnable = Runnable { showBatchedDownloadDialog() }

    private val chunkedTransfers = ConcurrentHashMap<String, ChunkedTransfer>()
    private val clipboardWriteTransfers = ConcurrentHashMap<String, ClipboardWriteTransfer>()
    private val clipboardReadTransfers = ConcurrentHashMap<String, ClipboardReadTransfer>()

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

        cleanupStaleCacheFilesAsync()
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
        mainHandler.removeCallbacks(flushDownloadBatchRunnable)
        pendingDownloadBuffer.clear()
        activeDownloadBatches.clear()
        abortAllChunkedTransfers()
        ttsPaused = false
        ttsQueue.clear()
        ttsActiveTasks.clear()
        ttsCurrentTask = null
        tts?.stop()
        tts?.shutdown()
        tts = null
        destroyWebView()
        ioExecutor.shutdownNow()
        super.onDestroy()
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
                activeDownloadBatches.clear()
                abortAllChunkedTransfers()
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
                if (polyfillJs.isNotEmpty()) {
                    view?.evaluateJavascript(polyfillJs, null)
                }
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
                    activeDownloadBatches.clear()
                    abortAllChunkedTransfers()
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
            enqueueDownloadItem(
                PendingDownloadItem(
                    kind = DownloadKind.DATA,
                    url = url,
                    displayName = fileName
                )
            )
            return
        }

        val initialName = chooseDownloadFileName(
            url = url,
            contentDisposition = contentDisposition,
            mimeType = mimetype,
            explicitName = explicitName
        )
        enqueueDownloadItem(
            PendingDownloadItem(
                kind = DownloadKind.HTTP,
                url = url,
                displayName = initialName,
                userAgent = userAgent,
                contentDisposition = contentDisposition,
                mimeType = mimetype,
                explicitName = explicitName
            )
        )
    }

    private fun enqueueDownloadItem(item: PendingDownloadItem) {
        mainHandler.post {
            pendingDownloadBuffer.add(item)
            mainHandler.removeCallbacks(flushDownloadBatchRunnable)
            mainHandler.postDelayed(flushDownloadBatchRunnable, DOWNLOAD_BATCH_WINDOW_MS)
        }
    }

    private fun cancelPendingDownloadItems(items: List<PendingDownloadItem>) {
        val blobUrls = items.filter { it.kind == DownloadKind.BLOB }.map { it.url }
        if (blobUrls.isEmpty()) return
        val jsonArray = JSONArray(blobUrls).toString()
        mainHandler.post {
            webView?.evaluateJavascript(
                "window.__androidCancelBlobs && window.__androidCancelBlobs($jsonArray);",
                null
            )
        }
    }

    private fun showBatchedDownloadDialog() {
        if (pendingDownloadBuffer.isEmpty()) return
        val items = pendingDownloadBuffer.toList()
        pendingDownloadBuffer.clear()

        if (isFinishing || isDestroyed) {
            cancelPendingDownloadItems(items)
            return
        }

        val isSingle = items.size == 1
        val title = if (isSingle) "Download File" else "Download ${items.size} Files"
        val message = if (isSingle) {
            "Save \"${items.first().displayName}\" to Downloads?"
        } else {
            val previewLimit = 5
            val previewLines = items.take(previewLimit).joinToString("\n") { "• ${it.displayName}" }
            val extra = items.size - previewLimit
            if (extra > 0) {
                "Save ${items.size} files to Downloads?\n\n$previewLines\n...and $extra more"
            } else {
                "Save ${items.size} files to Downloads?\n\n$previewLines"
            }
        }
        val positiveLabel = if (isSingle) "Download" else "Download All"

        AlertDialog.Builder(this)
            .setTitle(title)
            .setMessage(message)
            .setPositiveButton(positiveLabel) { _, _ ->
                startDownloadBatch(items)
            }
            .setNegativeButton("Cancel") { _, _ ->
                cancelPendingDownloadItems(items)
            }
            .setOnCancelListener {
                cancelPendingDownloadItems(items)
            }
            .show()
    }

    private fun startDownloadBatch(items: List<PendingDownloadItem>) {
        val batchId = UUID.randomUUID().toString()
        val batch = ActiveDownloadBatch(id = batchId, totalCount = items.size)
        for (item in items) {
            if (item.kind == DownloadKind.BLOB) {
                batch.blobQueue.addLast(item)
            }
        }
        activeDownloadBatches[batchId] = batch

        for (item in items) {
            when (item.kind) {
                DownloadKind.DATA -> {
                    ioExecutor.execute {
                        saveDataUrl(item.url, item.displayName, batch)
                    }
                }
                DownloadKind.HTTP -> {
                    ioExecutor.execute {
                        downloadHttpToDownloads(
                            url = item.url,
                            userAgent = item.userAgent,
                            contentDisposition = item.contentDisposition,
                            mimeType = item.mimeType,
                            explicitName = item.explicitName,
                            batch = batch
                        )
                    }
                }
                DownloadKind.BLOB -> Unit
            }
        }

        pumpNextBlobInBatch(batch)
    }

    private fun pumpNextBlobInBatch(batch: ActiveDownloadBatch) {
        val nextBlob = synchronized(batch.blobQueue) {
            if (batch.blobQueue.isEmpty()) null else batch.blobQueue.removeFirst()
        } ?: return

        mainHandler.post {
            val wv = webView
            if (wv == null || isFinishing || isDestroyed) {
                onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "WebView unavailable")
                return@post
            }
            wv.evaluateJavascript(
                "window.__androidStreamBlob && window.__androidStreamBlob(${JSONObject.quote(nextBlob.url)}, ${JSONObject.quote(nextBlob.displayName)}, ${JSONObject.quote(batch.id)});",
                null
            )
        }
    }

    private fun onBatchItemFinished(
        batch: ActiveDownloadBatch,
        success: Boolean,
        savedName: String?,
        errorMessage: String?
    ) {
        if (success) {
            batch.completedCount.incrementAndGet()
            if (!savedName.isNullOrBlank()) {
                batch.lastSavedName = savedName
            }
        } else {
            batch.failedCount.incrementAndGet()
        }

        val done = batch.completedCount.get() + batch.failedCount.get()
        if (done >= batch.totalCount) {
            activeDownloadBatches.remove(batch.id)
            val ok = batch.completedCount.get()
            val fail = batch.failedCount.get()
            if (batch.totalCount == 1) {
                if (ok == 1) {
                    showToast("Saved to Downloads: ${batch.lastSavedName}")
                } else {
                    showToast("Download failed${if (!errorMessage.isNullOrBlank()) ": $errorMessage" else ""}")
                }
            } else {
                if (fail == 0) {
                    showToast("Saved $ok files to Downloads")
                } else {
                    showToast("Saved $ok of ${batch.totalCount} files ($fail failed)")
                }
            }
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
        explicitName: String?,
        batch: ActiveDownloadBatch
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
            writeBytesToDownloads(fileName, headerMime ?: "application/octet-stream", bytes, batch)
        } catch (e: Exception) {
            onBatchItemFinished(batch, success = false, savedName = null, errorMessage = e.message)
        }
    }

    private fun saveDataUrl(dataUrl: String, fileName: String, batch: ActiveDownloadBatch) {
        try {
            val comma = dataUrl.indexOf(',')
            if (comma <= 5) {
                onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Invalid data URL")
                return
            }
            val meta = dataUrl.substring(5, comma)
            val payload = dataUrl.substring(comma + 1)
            val mime = meta.substringBefore(';').ifBlank { "application/octet-stream" }
            val bytes = if (meta.contains(";base64", ignoreCase = true)) {
                Base64.decode(payload, Base64.DEFAULT)
            } else {
                URLDecoder.decode(payload, "UTF-8").toByteArray(Charsets.UTF_8)
            }
            writeBytesToDownloads(fileName, mime, bytes, batch)
        } catch (e: Exception) {
            onBatchItemFinished(batch, success = false, savedName = null, errorMessage = e.message)
        }
    }

    private fun openDownloadOutput(
        fileName: String,
        mimeType: String,
        batchId: String? = null
    ): ChunkedTransfer? {
        val safeMime = mimeType.ifBlank { "application/octet-stream" }
        var baseName = sanitizeFileName(fileName)
        if (!baseName.contains('.')) {
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(safeMime)
            if (!ext.isNullOrBlank()) {
                baseName = "$baseName.$ext"
            }
        }
        val safeName = baseName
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
            ChunkedTransfer(safeName, safeMime, os, uri, null, batchId)
        } else {
            @Suppress("DEPRECATION")
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            dir.mkdirs()
            val outFile = uniqueFile(dir, safeName)
            ChunkedTransfer(outFile.name, safeMime, FileOutputStream(outFile), null, outFile, batchId)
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
        for (key in clipboardWriteTransfers.keys.toList()) {
            clipboardWriteTransfers.remove(key)?.let { tr ->
                runCatching { tr.outputStream.close() }
                runCatching { tr.file.delete() }
            }
        }
        for (key in clipboardReadTransfers.keys.toList()) {
            clipboardReadTransfers.remove(key)?.let { tr ->
                runCatching { tr.inputStream.close() }
            }
        }
    }

    private fun writeBytesToDownloads(
        fileName: String,
        mimeType: String,
        bytes: ByteArray,
        batch: ActiveDownloadBatch
    ) {
        val transfer = openDownloadOutput(fileName, mimeType, batch.id) ?: run {
            onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Failed to create file")
            return
        }
        try {
            transfer.outputStream.write(bytes)
            finalizeDownloadOutput(transfer)
            onBatchItemFinished(batch, success = true, savedName = transfer.fileName, errorMessage = null)
        } catch (e: Exception) {
            abortDownloadOutput(transfer)
            onBatchItemFinished(batch, success = false, savedName = null, errorMessage = e.message)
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

    private fun initTts() {
        tts = TextToSpeech(this) { status ->
            ttsReady = (status == TextToSpeech.SUCCESS)
            if (ttsReady) {
                tts?.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(utteranceId: String?) {
                        val baseId = utteranceId?.substringBefore(':') ?: return
                        val task = ttsActiveTasks[baseId] ?: return
                        if (!task.started) {
                            task.started = true
                            task.startTimeMs = System.currentTimeMillis()
                            dispatchTtsEvent(baseId, "start", null, 0L)
                        }
                    }

                    override fun onDone(utteranceId: String?) {
                        val baseId = utteranceId?.substringBefore(':') ?: return
                        val task = ttsActiveTasks[baseId] ?: return
                        if (ttsPaused) return

                        if (task.chunks.isNotEmpty()) {
                            task.chunks.removeAt(0)
                        }
                        if (task.chunks.isNotEmpty()) {
                            speakCurrentTtsChunk(task)
                        } else {
                            ttsActiveTasks.remove(baseId)
                            if (ttsCurrentTask?.id == baseId) ttsCurrentTask = null
                            val elapsed = if (task.startTimeMs > 0L) {
                                (System.currentTimeMillis() - task.startTimeMs).coerceAtLeast(0L)
                            } else 0L
                            dispatchTtsEvent(baseId, "end", null, elapsed)
                            processNextTtsTask()
                        }
                    }

                    @Deprecated("Deprecated in Java")
                    override fun onError(utteranceId: String?) {
                        handleTtsChunkError(utteranceId, "synthesis-failed")
                    }

                    override fun onError(utteranceId: String?, errorCode: Int) {
                        val code = when (errorCode) {
                            TextToSpeech.ERROR_NETWORK, TextToSpeech.ERROR_NETWORK_TIMEOUT -> "network"
                            TextToSpeech.ERROR_NOT_INSTALLED_YET -> "language-unavailable"
                            TextToSpeech.ERROR_INVALID_REQUEST -> "invalid-argument"
                            else -> "synthesis-failed"
                        }
                        handleTtsChunkError(utteranceId, code)
                    }

                    override fun onStop(utteranceId: String?, interrupted: Boolean) {
                        if (ttsPaused) return
                        val baseId = utteranceId?.substringBefore(':') ?: return
                        val task = ttsActiveTasks.remove(baseId) ?: return
                        if (ttsCurrentTask?.id == baseId) ttsCurrentTask = null
                        val elapsed = if (task.startTimeMs > 0L) {
                            (System.currentTimeMillis() - task.startTimeMs).coerceAtLeast(0L)
                        } else 0L
                        if (interrupted) {
                            dispatchTtsEvent(baseId, "error", "interrupted", elapsed)
                        } else {
                            dispatchTtsEvent(baseId, "end", null, elapsed)
                        }
                        processNextTtsTask()
                    }
                })
                mainHandler.post {
                    webView?.evaluateJavascript(
                        "window.__androidTtsVoicesChanged && window.__androidTtsVoicesChanged();",
                        null
                    )
                    processNextTtsTask()
                }
            }
        }
    }

    private fun handleTtsChunkError(utteranceId: String?, errCode: String) {
        if (ttsPaused) return
        val baseId = utteranceId?.substringBefore(':') ?: return
        val task = ttsActiveTasks.remove(baseId) ?: return
        if (ttsCurrentTask?.id == baseId) ttsCurrentTask = null
        val elapsed = if (task.startTimeMs > 0L) {
            (System.currentTimeMillis() - task.startTimeMs).coerceAtLeast(0L)
        } else 0L
        dispatchTtsEvent(baseId, "error", errCode, elapsed)
        processNextTtsTask()
    }

    private fun splitTextForTts(text: String, maxLen: Int = 1500): MutableList<String> {
        val result = mutableListOf<String>()
        var remaining = text.trim()
        while (remaining.length > maxLen) {
            var cut = remaining.lastIndexOf('.', maxLen)
            if (cut < maxLen / 2) cut = remaining.lastIndexOf('!', maxLen)
            if (cut < maxLen / 2) cut = remaining.lastIndexOf('?', maxLen)
            if (cut < maxLen / 2) cut = remaining.lastIndexOf('\n', maxLen)
            if (cut < maxLen / 2) cut = remaining.lastIndexOf(' ', maxLen)
            if (cut <= 0) cut = maxLen
            result.add(remaining.substring(0, cut + 1).trim())
            remaining = remaining.substring(cut + 1).trim()
        }
        if (remaining.isNotEmpty()) result.add(remaining)
        return result
    }

    private fun formatEnglishVoiceName(voice: Voice): String {
        val baseLabel = voice.locale.getDisplayName(Locale.ENGLISH)
            .replaceFirstChar { if (it.isLowerCase()) it.titlecase(Locale.ENGLISH) else it.toString() }
        val tag = voice.name
            .substringAfter("-x-", "")
            .ifBlank { voice.name.substringAfterLast('-') }
        return if (tag.isNotBlank() && !baseLabel.contains(tag, ignoreCase = true)) {
            "$baseLabel ($tag)"
        } else {
            baseLabel
        }
    }

    private fun processNextTtsTask() {
        mainHandler.post {
            if (!ttsReady || ttsPaused || ttsCurrentTask != null) return@post
            val next = ttsQueue.poll() ?: return@post
            if (!ttsActiveTasks.containsKey(next.id)) {
                processNextTtsTask()
                return@post
            }
            ttsCurrentTask = next
            speakCurrentTtsChunk(next)
        }
    }

    private fun speakCurrentTtsChunk(task: TtsUtteranceTask) {
        mainHandler.post {
            val engine = tts ?: return@post
            val chunk = task.chunks.firstOrNull() ?: return@post

            var voiceApplied = false
            if (task.voiceId.isNotBlank()) {
                val match = runCatching { engine.voices }.getOrNull()?.firstOrNull { v ->
                    v.name.equals(task.voiceId, ignoreCase = true) ||
                        formatEnglishVoiceName(v).equals(task.voiceId, ignoreCase = true)
                }
                if (match != null) {
                    voiceApplied = runCatching { engine.voice = match; true }.getOrDefault(false)
                }
            }
            if (!voiceApplied && task.lang.isNotBlank()) {
                runCatching { engine.language = Locale.forLanguageTag(task.lang) }
            }

            engine.setSpeechRate(task.rate.coerceIn(0.1f, 4.0f))
            engine.setPitch(task.pitch.coerceIn(0.1f, 2.0f))
            val params = Bundle().apply {
                putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, task.volume.coerceIn(0f, 1f))
            }
            val chunkId = "${task.id}:${task.chunks.size}"
            engine.speak(chunk, TextToSpeech.QUEUE_FLUSH, params, chunkId)
        }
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

    private fun resolveClipboardCallback(reqId: String, ok: Boolean, payload: String?) {
        val js = "window.__androidClipboardCallback && window.__androidClipboardCallback(" +
            "${JSONObject.quote(reqId)}, $ok, ${if (payload != null) JSONObject.quote(payload) else "null"});"
        webView?.evaluateJavascript(js, null)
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
            enqueueDownloadItem(
                PendingDownloadItem(
                    kind = DownloadKind.BLOB,
                    url = blobUrl,
                    displayName = clean
                )
            )
        }

        @JavascriptInterface
        fun beginChunkedDownload(fileName: String, mimeType: String): String {
            return beginChunkedDownloadBatch(fileName, mimeType, "")
        }

        @JavascriptInterface
        fun beginChunkedDownloadBatch(fileName: String, mimeType: String, batchId: String): String {
            val cleanBatchId = batchId.takeIf { it.isNotBlank() }
            val transfer = openDownloadOutput(fileName, mimeType, cleanBatchId) ?: return ""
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
            val batch = transfer.batchId?.let { activeDownloadBatches[it] }
            try {
                finalizeDownloadOutput(transfer)
                if (batch != null) {
                    onBatchItemFinished(batch, success = true, savedName = transfer.fileName, errorMessage = null)
                    pumpNextBlobInBatch(batch)
                } else {
                    showToast("Saved to Downloads: ${transfer.fileName}")
                }
            } catch (e: Exception) {
                abortDownloadOutput(transfer)
                if (batch != null) {
                    onBatchItemFinished(batch, success = false, savedName = null, errorMessage = e.message)
                    pumpNextBlobInBatch(batch)
                } else {
                    showToast("Download failed: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun abortChunkedDownload(transferId: String) {
            val transfer = chunkedTransfers.remove(transferId) ?: return
            abortDownloadOutput(transfer)
            val batch = transfer.batchId?.let { activeDownloadBatches[it] }
            if (batch != null) {
                onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Transfer aborted")
                pumpNextBlobInBatch(batch)
            }
        }

        @JavascriptInterface
        fun onBlobStreamFailed(batchId: String) {
            val batch = batchId.takeIf { it.isNotBlank() }?.let { activeDownloadBatches[it] } ?: return
            onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Blob read failed")
            pumpNextBlobInBatch(batch)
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
        fun clipboardWriteText(text: String): Boolean {
            return runCatching {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newPlainText("text", text)
                cm.setPrimaryClip(clip)
                true
            }.getOrDefault(false)
        }

        @JavascriptInterface
        fun clipboardReadTextAsync(reqId: String) {
            mainHandler.post {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    val text = if (clip != null && clip.itemCount > 0) {
                        clip.getItemAt(0).coerceToText(this@MainActivity)?.toString() ?: ""
                    } else {
                        ""
                    }
                    resolveClipboardCallback(reqId, ok = true, payload = text)
                } catch (e: Exception) {
                    resolveClipboardCallback(reqId, ok = false, payload = e.message ?: "Clipboard read denied")
                }
            }
        }

        @JavascriptInterface
        fun beginClipboardImageWrite(mimeType: String, totalBytes: Long): String {
            if (totalBytes <= 0L || totalBytes > MAX_CLIPBOARD_IMAGE_BYTES) return ""
            return runCatching {
                val cleanMime = mimeType.ifBlank { "image/png" }
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime) ?: "png"
                val clipDir = File(cacheDir, "clipboard_media").apply { mkdirs() }
                clipDir.listFiles()?.forEach { old ->
                    if (System.currentTimeMillis() - old.lastModified() > STALE_CACHE_AGE_MS) {
                        old.delete()
                    }
                }
                val outFile = File(clipDir, "clip_${System.currentTimeMillis()}_${UUID.randomUUID()}.$ext")
                val id = UUID.randomUUID().toString()
                clipboardWriteTransfers[id] = ClipboardWriteTransfer(
                    file = outFile,
                    outputStream = FileOutputStream(outFile),
                    mimeType = cleanMime,
                    expectedBytes = totalBytes
                )
                id
            }.getOrDefault("")
        }

        @JavascriptInterface
        fun appendClipboardImageChunk(transferId: String, base64Chunk: String): Boolean {
            val transfer = clipboardWriteTransfers[transferId] ?: return false
            return try {
                val decoded = Base64.decode(base64Chunk, Base64.DEFAULT)
                transfer.writtenBytes += decoded.size
                if (transfer.writtenBytes > MAX_CLIPBOARD_IMAGE_BYTES) {
                    abortClipboardImageWrite(transferId)
                    return false
                }
                transfer.outputStream.write(decoded)
                true
            } catch (_: Exception) {
                abortClipboardImageWrite(transferId)
                false
            }
        }

        @JavascriptInterface
        fun finishClipboardImageWrite(transferId: String): Boolean {
            val transfer = clipboardWriteTransfers.remove(transferId) ?: return false
            return try {
                transfer.outputStream.flush()
                transfer.outputStream.close()
                val authority = "$packageName.fileprovider"
                val uri = FileProvider.getUriForFile(this@MainActivity, authority, transfer.file)
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = ClipData.newUri(contentResolver, "Image", uri)
                cm.setPrimaryClip(clip)
                true
            } catch (_: Exception) {
                runCatching { transfer.file.delete() }
                false
            }
        }

        @JavascriptInterface
        fun abortClipboardImageWrite(transferId: String) {
            clipboardWriteTransfers.remove(transferId)?.let { tr ->
                runCatching { tr.outputStream.close() }
                runCatching { tr.file.delete() }
            }
        }

        @JavascriptInterface
        fun beginClipboardReadAsync(reqId: String) {
            mainHandler.post {
                try {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    val clip = cm.primaryClip
                    val obj = JSONObject()
                    if (clip != null && clip.itemCount > 0) {
                        val item = clip.getItemAt(0)
                        val desc = clip.description
                        val text = item.coerceToText(this@MainActivity)?.toString()
                        if (!text.isNullOrEmpty()) {
                            obj.put("text", text)
                        }
                        val uri = item.uri
                        if (uri != null) {
                            val mime = contentResolver.getType(uri)
                                ?: (0 until (desc?.mimeTypeCount ?: 0))
                                    .mapNotNull { desc?.getMimeType(it) }
                                    .firstOrNull { it.startsWith("image/") }
                            if (mime != null && mime.startsWith("image/")) {
                                val stream = contentResolver.openInputStream(uri)
                                if (stream != null) {
                                    val readId = UUID.randomUUID().toString()
                                    clipboardReadTransfers[readId] = ClipboardReadTransfer(stream, mime)
                                    obj.put("imageReadId", readId)
                                    obj.put("imageType", mime)
                                }
                            }
                        }
                    }
                    resolveClipboardCallback(reqId, ok = true, payload = obj.toString())
                } catch (e: Exception) {
                    resolveClipboardCallback(reqId, ok = false, payload = e.message ?: "Clipboard read error")
                }
            }
        }

        @JavascriptInterface
        fun readClipboardImageChunk(readId: String, maxBytes: Int): String {
            val transfer = clipboardReadTransfers[readId] ?: return ""
            val safeChunkSize = maxBytes.coerceIn(4096, 512 * 1024)
            return try {
                val buf = ByteArray(safeChunkSize)
                val n = transfer.inputStream.read(buf)
                if (n <= 0) return ""
                transfer.readBytes += n
                if (transfer.readBytes > MAX_CLIPBOARD_IMAGE_BYTES) {
                    finishClipboardRead(readId)
                    return ""
                }
                Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
            } catch (_: Exception) {
                finishClipboardRead(readId)
                ""
            }
        }

        @JavascriptInterface
        fun finishClipboardRead(readId: String) {
            clipboardReadTransfers.remove(readId)?.let { tr ->
                runCatching { tr.inputStream.close() }
            }
        }

        @JavascriptInterface
        fun ttsGetVoices(): String {
            val engine = tts
            if (!ttsReady || engine == null) return "[]"
            val arr = JSONArray()
            val voices = runCatching { engine.voices }.getOrNull().orEmpty()
            val defaultName = runCatching { engine.defaultVoice?.name }.getOrNull()
            for (v in voices) {
                val obj = JSONObject()
                obj.put("voiceURI", v.name)
                obj.put("name", formatEnglishVoiceName(v))
                obj.put("lang", v.locale.toLanguageTag())
                obj.put("localService", !v.isNetworkConnectionRequired)
                obj.put("default", if (defaultName != null) v.name == defaultName else v.locale == Locale.getDefault())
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
            if (!ttsReady || tts == null) {
                dispatchTtsEvent(id, "error", "synthesis-unavailable", 0L)
                return
            }
            ttsPaused = false
            val chunks = splitTextForTts(text, 1500)
            val task = TtsUtteranceTask(
                id = id,
                chunks = chunks,
                lang = lang,
                voiceId = voiceName,
                rate = rate.toFloat(),
                pitch = pitch.toFloat(),
                volume = volume.toFloat()
            )
            ttsActiveTasks[id] = task
            ttsQueue.offer(task)
            if (ttsCurrentTask == null) {
                processNextTtsTask()
            }
        }

        @JavascriptInterface
        fun ttsPause() {
            mainHandler.post {
                val task = ttsCurrentTask ?: return@post
                if (!ttsReady || ttsPaused) return@post
                ttsPaused = true
                tts?.stop()
                dispatchTtsEvent(task.id, "pause", null, 0L)
            }
        }

        @JavascriptInterface
        fun ttsResume() {
            mainHandler.post {
                if (!ttsReady || !ttsPaused) return@post
                ttsPaused = false
                val task = ttsCurrentTask
                if (task != null) {
                    dispatchTtsEvent(task.id, "resume", null, 0L)
                    speakCurrentTtsChunk(task)
                } else {
                    processNextTtsTask()
                }
            }
        }

        @JavascriptInterface
        fun ttsCancel() {
            mainHandler.post {
                ttsPaused = false
                ttsQueue.clear()
                ttsActiveTasks.clear()
                ttsCurrentTask = null
                tts?.stop()
            }
        }
    }
}
