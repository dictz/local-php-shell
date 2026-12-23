package dev.localphpshell

import android.app.ActivityManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

class HtmlViewerActivity : BaseWebViewActivity() {

    companion object {
        private const val ISOLATED_HTML_HOST = "lps-isolated.local"
        private const val ISOLATED_HTML_URL = "https://lps-isolated.local"
    }

    @Volatile
    private var preopenedHtmlStream: InputStream? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val savedRoot = ShellService.getSavedRootPath(this)
        if (savedRoot.isNullOrBlank() || !File(savedRoot).isDirectory) {
            finish()
            return
        }

        val uri = intent?.data
        if (intent?.action != Intent.ACTION_VIEW || uri == null) {
            finish()
            return
        }

        val stream = openUriStreamSafely(uri)
        if (stream == null) {
            finish()
            return
        }
        preopenedHtmlStream = stream

        val displayName = resolveUriDisplayName(uri).ifBlank { "HTML Viewer" }
        currentTitle = displayName
        setTaskDescription(ActivityManager.TaskDescription(displayName))

        setupRootContainer()
        ensureBaseWebView()
        initTts()

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else {
                    finish()
                }
            }
        })

        webView?.loadUrl(ISOLATED_HTML_URL)
    }

    override fun allowContentAccessInWebView(): Boolean = false

    override fun allowHttpDownloadInBridge(): Boolean = false

    override fun createClientForWebView(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val reqUri = request?.url ?: return super.shouldInterceptRequest(view, request)
                val host = reqUri.host?.lowercase(Locale.ROOT) ?: ""

                if (host == ISOLATED_HTML_HOST) {
                    val path = reqUri.path ?: ""
                    if (request.isForMainFrame && (path == "/document.html" || path == "/" || path.isEmpty())) {
                        val stream = preopenedHtmlStream
                        if (stream != null) {
                            preopenedHtmlStream = null
                            return WebResourceResponse(
                                "text/html",
                                "UTF-8",
                                200,
                                "OK",
                                mapOf("Cache-Control" to "no-store"),
                                stream
                            )
                        }
                    }
                    return forbiddenResponse()
                }

                // Запрещаем доступ к локальному PHP-серверу и внешним ресурсам со страницы
                return forbiddenResponse()
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val reqUri = request?.url ?: return false
                val scheme = reqUri.scheme?.lowercase(Locale.ROOT) ?: return false
                val host = reqUri.host?.lowercase(Locale.ROOT) ?: ""
                val path = reqUri.path ?: ""

                if (host == ISOLATED_HTML_HOST && (path == "/document.html" || path == "/" || path.isEmpty())) {
                    return false
                }
                if (scheme == "about" || scheme == "data" || scheme == "blob") {
                    return false
                }
                if ((scheme == "http" || scheme == "https") && host != "127.0.0.1" && host != "localhost") {
                    if (!isFinishing && !isDestroyed) {
                        AlertDialog.Builder(this@HtmlViewerActivity)
                            .setTitle("Open External Link")
                            .setMessage("Open in default browser?\n\n$reqUri")
                            .setPositiveButton("Open") { _, _ ->
                                runCatching {
                                    startActivity(
                                        Intent(Intent.ACTION_VIEW, reqUri).apply {
                                            addCategory(Intent.CATEGORY_BROWSABLE)
                                        }
                                    )
                                }
                            }
                            .setNegativeButton("Cancel", null)
                            .show()
                    }
                    return true
                }
                return true
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (polyfillJs.isNotEmpty()) {
                    view?.evaluateJavascript(polyfillJs, null)
                }
            }
        }
    }

    private fun openUriStreamSafely(uri: Uri): InputStream? {
        if (uri.scheme.equals("file", ignoreCase = true)) {
            val path = uri.path ?: return null
            return runCatching { FileInputStream(File(path)) }.getOrNull()
        }
        val pfd = runCatching { contentResolver.openFileDescriptor(uri, "r") }.getOrNull()
        if (pfd != null) {
            return ParcelFileDescriptor.AutoCloseInputStream(pfd)
        }
        return runCatching { contentResolver.openInputStream(uri) }.getOrNull()
    }

    private fun forbiddenResponse(): WebResourceResponse {
        return WebResourceResponse(
            "text/plain",
            "UTF-8",
            403,
            "Forbidden",
            mapOf("Cache-Control" to "no-store"),
            ByteArrayInputStream(ByteArray(0))
        )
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

    override fun onDestroy() {
        runCatching { preopenedHtmlStream?.close() }
        preopenedHtmlStream = null
        super.onDestroy()
    }
}
