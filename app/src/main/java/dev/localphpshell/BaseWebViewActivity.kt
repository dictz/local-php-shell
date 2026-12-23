package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.media.AudioManager
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.PermissionRequest
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.Toast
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
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

abstract class BaseWebViewActivity : AppCompatActivity() {

    companion object {
        internal const val MAX_CLIPBOARD_IMAGE_BYTES = 16L * 1024L * 1024L
        internal const val DOWNLOAD_BATCH_WINDOW_MS = 200L
        internal const val STALE_CACHE_AGE_MS = 3600_000L
    }

    internal lateinit var rootContainer: FrameLayout
    internal var webView: WebView? = null
    internal val mainHandler = Handler(Looper.getMainLooper())
    internal val ioExecutor = Executors.newCachedThreadPool()

    internal var currentEntry: String = "app.php"
    internal var currentTitle: String = "MyApp"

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

    private val mediaPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { grants ->
        val request = pendingMediaRequest
        pendingMediaRequest = null
        if (request == null) return@registerForActivityResult
        showMediaCaptureConfirmDialog(request, grants)
    }

    protected fun setupRootContainer() {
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
    }

    protected abstract fun createClientForWebView(): WebViewClient

    protected open fun allowContentAccessInWebView(): Boolean = true

    protected open fun allowHttpDownloadInBridge(): Boolean = true

    @SuppressLint("SetJavaScriptEnabled")
    internal fun ensureBaseWebView(): WebView {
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
        settings.allowContentAccess = allowContentAccessInWebView()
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

        wv.addJavascriptInterface(
            ShellJsBridge(this, allowInternalHttpDownload = allowHttpDownloadInBridge()),
            "AndroidShellBridge"
        )

        val jsPolyfill = polyfillJs
        if (jsPolyfill.isNotEmpty() && WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(wv, jsPolyfill, setOf("*"))
        }

        wv.setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
            if (!allowHttpDownloadInBridge() && !url.startsWith("blob:") && !url.startsWith("data:")) {
                return@setDownloadListener
            }
            handleDownloadRequest(url, userAgent, contentDisposition, mimetype, explicitName = null)
        }

        wv.webViewClient = createClientForWebView()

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
                AlertDialog.Builder(this@BaseWebViewActivity)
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
                AlertDialog.Builder(this@BaseWebViewActivity)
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
                val input = EditText(this@BaseWebViewActivity).apply {
                    setText(defaultValue ?: "")
                    setSelection(text.length)
                }
                AlertDialog.Builder(this@BaseWebViewActivity)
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

    protected open fun destroyBaseWebView() {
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

    internal fun showToast(text: String) {
        mainHandler.post {
            Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
        }
    }

    protected fun isDarkMode(): Boolean {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return mode == Configuration.UI_MODE_NIGHT_YES
    }

    @Suppress("DEPRECATION")
    protected fun applySystemBarAppearance() {
        val lightBars = !isDarkMode()
        val barColor = if (lightBars) Color.parseColor("#FFFFFF") else Color.parseColor("#121212")
        window.statusBarColor = barColor
        window.navigationBarColor = barColor
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.isAppearanceLightStatusBars = lightBars
        controller.isAppearanceLightNavigationBars = lightBars
        controller.show(WindowInsetsCompat.Type.systemBars())
    }

    protected fun applySystemBarBackground() {
        val bgColor = if (isDarkMode()) Color.parseColor("#121212") else Color.parseColor("#FFFFFF")
        window.decorView.setBackgroundColor(bgColor)
        rootContainer.setBackgroundColor(bgColor)
    }

    override fun onResume() {
        super.onResume()
        applySystemBarAppearance()
        applySystemBarBackground()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        applySystemBarBackground()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(flushDownloadBatchRunnable)
        pendingDownloadBuffer.clear()
        activeDownloadBatches.clear()
        abortAllChunkedTransfers()
        shutdownTts()
        destroyBaseWebView()
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
