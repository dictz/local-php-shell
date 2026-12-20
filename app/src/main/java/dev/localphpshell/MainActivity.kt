package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var activePort: Int = 0

    private val serverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ShellService.ACTION_SERVER_READY -> {
                    activePort = intent.getIntExtra(ShellService.EXTRA_PORT, 0)
                    val url = intent.getStringExtra(ShellService.EXTRA_URL) ?: return
                    val title = intent.getStringExtra(ShellService.EXTRA_TITLE)
                    val fullscreen = intent.getBooleanExtra(ShellService.EXTRA_FULLSCREEN, false)
                    if (!title.isNullOrBlank()) {
                        setTitle(title)
                    }
                    applyFullscreen(fullscreen)
                    if (webView.parent == null) {
                        setContentView(webView)
                    }
                    webView.loadUrl(url)
                }
                ShellService.ACTION_SERVER_ERROR -> {
                    val message = intent.getStringExtra(ShellService.EXTRA_ERROR) ?: "Server error"
                    showStatusScreen(message, offerFolderPick = true)
                }
            }
        }
    }

    private val pickFolderLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val resolved = resolveTreeUriToPath(treeUri)
            if (resolved != null && File(resolved).isDirectory) {
                getSharedPreferences(ShellService.PREFS_NAME, MODE_PRIVATE)
                    .edit()
                    .putString(ShellService.KEY_ROOT_DIR, resolved)
                    .apply()
                startShellService(resolved)
                return@registerForActivityResult
            }
        }
        val saved = getSavedRootDir()
        if (saved != null && File(saved).isDirectory) {
            startShellService(saved)
        } else {
            showStatusScreen("Выберите корневую папку с app.ini", offerFolderPick = true)
        }
    }

    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileCallback ?: return@registerForActivityResult
        fileCallback = null
        val uris = WebChromeClient.FileChooserParams.parseResult(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    private val manageStorageLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        ensureFolderAndStart(forcePick = false)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        webView = createWebView()
        requestNotificationPermissionIfNeeded()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (webView.parent != null && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })

        val forcePick = intent.getBooleanExtra(EXTRA_PICK_FOLDER, false)
        ensureStorageAndStart(forcePick)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_PICK_FOLDER, false)) {
            ensureStorageAndStart(forcePick = true)
        }
    }

    override fun onStart() {
        super.onStart()
        val filter = IntentFilter().apply {
            addAction(ShellService.ACTION_SERVER_READY)
            addAction(ShellService.ACTION_SERVER_ERROR)
        }
        ContextCompat.registerReceiver(this, serverReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onStop() {
        super.onStop()
        unregisterReceiver(serverReceiver)
    }

    override fun onDestroy() {
        fileCallback?.onReceiveValue(null)
        fileCallback = null
        webView.destroy()
        super.onDestroy()
    }

    private fun ensureStorageAndStart(forcePick: Boolean) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && !Environment.isExternalStorageManager()) {
            showStoragePermissionScreen()
            return
        }
        ensureFolderAndStart(forcePick)
    }

    private fun ensureFolderAndStart(forcePick: Boolean) {
        val saved = getSavedRootDir()
        if (forcePick || saved == null || !File(saved).isDirectory) {
            showStatusScreen("Выберите корневую папку проекта (рядом с app.ini)", offerFolderPick = true)
            pickFolderLauncher.launch(null)
        } else {
            startShellService(saved)
        }
    }

    private fun startShellService(rootDir: String) {
        showStatusScreen("Запуск локального PHP-сервера…", offerFolderPick = false)
        val serviceIntent = Intent(this, ShellService::class.java).apply {
            action = ShellService.ACTION_START
            putExtra(ShellService.EXTRA_ROOT_DIR, rootDir)
        }
        ContextCompat.startForegroundService(this, serviceIntent)
    }

    private fun getSavedRootDir(): String? =
        getSharedPreferences(ShellService.PREFS_NAME, MODE_PRIVATE)
            .getString(ShellService.KEY_ROOT_DIR, null)

    @SuppressLint("SetJavaScriptEnabled")
    private fun createWebView(): WebView {
        if (BuildConfig.DEBUG) {
            WebView.setWebContentsDebuggingEnabled(true)
        }
        return WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    val isLocal = (uri.host == "127.0.0.1" || uri.host == "localhost") &&
                        (activePort == 0 || uri.port == activePort)
                    return !isLocal
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    view: WebView,
                    callback: ValueCallback<Array<Uri>>,
                    params: FileChooserParams
                ): Boolean {
                    fileCallback?.onReceiveValue(null)
                    fileCallback = callback
                    return try {
                        fileChooserLauncher.launch(params.createIntent())
                        true
                    } catch (_: Exception) {
                        fileCallback = null
                        false
                    }
                }
            }
        }
    }

    private fun applyFullscreen(fullscreen: Boolean) {
        val controller = WindowCompat.getInsetsController(window, window.decorView)
        if (fullscreen) {
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    private fun showStoragePermissionScreen() {
        val layout = buildBaseLayout()
        layout.addView(TextView(this).apply {
            text = "Для прямой работы PHP с файлами выбранной папки требуется доступ ко всем файлам."
            textSize = 16f
            gravity = Gravity.CENTER
        })
        layout.addView(Button(this).apply {
            text = "Выдать доступ"
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:$packageName")
                    )
                    manageStorageLauncher.launch(intent)
                }
            }
        })
        setContentView(layout)
    }

    private fun showStatusScreen(message: String, offerFolderPick: Boolean) {
        val layout = buildBaseLayout()
        layout.addView(TextView(this).apply {
            text = message
            textSize = 15f
            gravity = Gravity.CENTER
        })
        if (offerFolderPick) {
            layout.addView(Button(this).apply {
                text = "Выбрать папку"
                setOnClickListener { pickFolderLauncher.launch(null) }
            })
            val saved = getSavedRootDir()
            if (saved != null && File(saved).isDirectory) {
                layout.addView(Button(this).apply {
                    text = "Повторить"
                    setOnClickListener { startShellService(saved) }
                })
            }
        }
        setContentView(layout)
    }

    private fun buildBaseLayout(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setPadding(48, 48, 48, 48)
        setBackgroundColor(Color.TRANSPARENT)
        visibility = View.VISIBLE
    }

    private fun resolveTreeUriToPath(treeUri: Uri): String? {
        val docId = DocumentsContract.getTreeDocumentId(treeUri)
        val parts = docId.split(":", limit = 2)
        val volume = parts[0]
        val rel = parts.getOrNull(1).orEmpty().trimStart('/')
        val base = if (volume.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory().absolutePath
        } else {
            "/storage/$volume"
        }
        return if (rel.isEmpty()) base else "$base/$rel"
    }

    companion object {
        const val EXTRA_PICK_FOLDER = "dev.localphpshell.PICK_FOLDER"
    }
}
