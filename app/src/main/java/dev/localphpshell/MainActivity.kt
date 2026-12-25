package dev.localphpshell

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ComponentName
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
import android.provider.OpenableColumns
import android.provider.Settings
import android.system.Os
import android.util.Base64
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import org.json.JSONObject
import java.io.File
import java.util.Locale

class MainActivity : BaseWebViewActivity() {

    private var currentPort: Int = 0
    private var currentUrl: String? = null
    private var allowExternalLinks: Boolean = true
    private var clearHistoryOnNextFinish: Boolean = false
    private var waitingForStoragePermission: Boolean = false

    private var pendingProcessText: String? = null
    private var pendingOpenLpsFile: LpsFilePayload? = null
    private var isLocalPageLoaded: Boolean = false

    private data class LpsFilePayload(
        val path: String,
        val name: String,
        val size: Long
    )

    private val folderPickerLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { treeUri ->
        if (treeUri != null) {
            val resolved = resolveTreeUriToPath(treeUri)
            if (!resolved.isNullOrBlank() && File(resolved).isDirectory) {
                if (ensureMyAppScaffold(resolved)) {
                    ShellService.saveRootPath(this, resolved)
                    setComponentEnabled("dev.localphpshell.HtmlViewerActivity", true)
                    setComponentEnabled("dev.localphpshell.OpenLpsAlias", true)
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

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        ensureStorageAndFolder()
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
                    updateExternalEntryPoints(hasRoot = true, lpsMenu = lpsMenu)

                    if (port > 0) {
                        val url = "http://127.0.0.1:$port/$entry"
                        val alreadyLoadedSameUrl = isLocalPageLoaded &&
                            currentPort == port &&
                            currentEntry == entry &&
                            webView?.url?.startsWith(url) == true

                        currentPort = port
                        currentEntry = entry
                        currentTitle = title
                        setTaskDescription(ActivityManager.TaskDescription(title))

                        if (!alreadyLoadedSameUrl) {
                            currentUrl = url
                            clearHistoryOnNextFinish = true
                            isLocalPageLoaded = false
                            ensureBaseWebView().loadUrl(url)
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

        setupRootContainer()
        cleanupStaleCacheFilesAsync()
        ensureBaseWebView()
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
        if (waitingForStoragePermission && hasStorageAccess()) {
            waitingForStoragePermission = false
            ensureStorageAndFolder(forcePick = shouldPickFolder(intent))
            return
        }
        if (currentPort > 0 && hasStorageAccess()) {
            val saved = ShellService.getSavedRootPath(this)
            if (!saved.isNullOrBlank() && File(saved).isDirectory) {
                startShellService(saved, restart = false)
            }
        }
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(shellReceiver) }
        isLocalPageLoaded = false
        super.onDestroy()
    }

    override fun destroyBaseWebView() {
        isLocalPageLoaded = false
        super.destroyBaseWebView()
    }

    override fun createClientForWebView(): WebViewClient {
        return object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                isLocalPageLoaded = false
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
                        dispatchOpenLpsEvent(view, lpsToDeliver)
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
                    destroyBaseWebView()
                    val recreated = ensureBaseWebView()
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
            pendingOpenLpsFile = null
            return
        }

        val displayName = resolveUriDisplayName(uri)
        val filePath = resolveContentOrFileUriToPath(uri)

        if (filePath.isNullOrBlank()) {
            showToast("Unable to resolve local file path")
            return
        }

        val fileObj = File(filePath)
        val finalName = displayName.ifBlank { fileObj.name }
        val fileSize = if (fileObj.isFile) fileObj.length() else queryUriSize(uri)
        val payload = LpsFilePayload(path = filePath, name = finalName, size = fileSize)

        val wv = webView
        if (isLocalPageLoaded && wv != null && wv.url?.startsWith("http://127.0.0.1:") == true) {
            dispatchOpenLpsEvent(wv, payload)
        } else {
            pendingOpenLpsFile = payload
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

    private fun dispatchOpenLpsEvent(view: WebView, payload: LpsFilePayload) {
        val quotedPath = JSONObject.quote(payload.path)
        val quotedName = JSONObject.quote(payload.name)
        val js = """
            (function() {
                var ev = new Event('lpsOpenFile');
                ev.path = $quotedPath;
                ev.name = $quotedName;
                ev.size = ${payload.size};
                window.dispatchEvent(ev);
            })();
        """.trimIndent()
        view.evaluateJavascript(js, null)
    }

    private fun updateExternalEntryPoints(hasRoot: Boolean, lpsMenu: Boolean) {
        setComponentEnabled("dev.localphpshell.HtmlViewerActivity", hasRoot)
        setComponentEnabled("dev.localphpshell.OpenLpsAlias", hasRoot)
        setComponentEnabled("dev.localphpshell.ProcessTextActivity", hasRoot && lpsMenu)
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
            updateExternalEntryPoints(hasRoot = false, lpsMenu = false)
            intent?.removeExtra(ShellService.EXTRA_PICK_FOLDER)
            folderPickerLauncher.launch(null)
        } else {
            setComponentEnabled("dev.localphpshell.HtmlViewerActivity", true)
            setComponentEnabled("dev.localphpshell.OpenLpsAlias", true)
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
        val probeUrl = String(Base64.decode("aHR0cHM6Ly9leGFtcGxlLmNvbQ==", Base64.DEFAULT), Charsets.UTF_8)
        val probe = Intent(Intent.ACTION_VIEW, Uri.parse(probeUrl)).apply {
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
        ensureBaseWebView().loadDataWithBaseURL(null, html, "text/html", "utf-8", null)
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

    private fun queryUriSize(uri: Uri): Long {
        if (uri.scheme.equals("content", ignoreCase = true)) {
            val queried = runCatching {
                contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { c ->
                    if (c.moveToFirst() && !c.isNull(0)) c.getLong(0) else -1L
                } ?: -1L
            }.getOrDefault(-1L)
            if (queried >= 0L) return queried
        }
        return 0L
    }

    private fun resolveContentOrFileUriToPath(uri: Uri): String? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path
        }

        if (DocumentsContract.isDocumentUri(this, uri)) {
            val authority = uri.authority.orEmpty()
            val docId = runCatching { DocumentsContract.getDocumentId(uri) }.getOrNull().orEmpty()
            if (authority == "com.android.externalstorage.documents") {
                val parts = docId.split(":", limit = 2)
                val volume = parts.getOrNull(0)
                val rel = parts.getOrNull(1)?.trimStart('/') ?: ""
                if (!volume.isNullOrBlank()) {
                    return if (volume.equals("primary", ignoreCase = true)) {
                        val base = Environment.getExternalStorageDirectory().absolutePath
                        if (rel.isEmpty()) base else "$base/$rel"
                    } else {
                        File("/storage/$volume", rel).absolutePath
                    }
                }
            } else if (authority == "com.android.providers.downloads.documents") {
                if (docId.startsWith("raw:")) {
                    return docId.removePrefix("raw:")
                }
            } else if (authority == "com.android.providers.media.documents") {
                val parts = docId.split(":", limit = 2)
                val id = parts.getOrNull(1)
                if (!id.isNullOrBlank()) {
                    val mediaUri = MediaStore.Files.getContentUri("external")
                    val fromMedia = queryDataColumn(mediaUri, "_id=?", arrayOf(id))
                    if (!fromMedia.isNullOrBlank()) return fromMedia
                }
            }
        }

        val directData = queryDataColumn(uri, null, null)
        if (!directData.isNullOrBlank() && File(directData).exists()) {
            return directData
        }

        val fdPath = runCatching {
            contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val link = Os.readlink("/proc/self/fd/${pfd.fd}")
                if (link.startsWith("/") && File(link).exists()) link else null
            }
        }.getOrNull()
        if (!fdPath.isNullOrBlank()) {
            return fdPath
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

    private fun queryDataColumn(uri: Uri, selection: String?, selectionArgs: Array<String>?): String? {
        return runCatching {
            contentResolver.query(uri, arrayOf("_data"), selection, selectionArgs, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex("_data")
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()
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
