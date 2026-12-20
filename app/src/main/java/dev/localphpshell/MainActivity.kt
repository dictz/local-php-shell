package dev.localphpshell

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.Settings
import android.text.TextUtils
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private var activePort: Int = 0
    private var pendingFolderPick: Boolean = false
    private var clearHistoryAfterLoad: Boolean = false

    private val serverReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                ShellService.ACTION_SERVER_READY -> {
                    val port = intent.getIntExtra(ShellService.EXTRA_PORT, 0)
                    val entry = intent.getStringExtra("entry") ?: "app.php"
                    val title = intent.getStringExtra("title")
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

        webView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.databaseEnabled = true
            settings.allowFileAccess = false
            settings.allowContentAccess = true
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    view: WebView?,
                    request: WebResourceRequest?
                ): Boolean {
                    val uri = request?.url ?: return false
                    val host = uri.host ?: ""
                    return host != "127.0.0.1" && host != "localhost"
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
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
        webView.destroy()
        super.onDestroy()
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
}
