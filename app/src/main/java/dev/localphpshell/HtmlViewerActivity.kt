package dev.localphpshell

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.Intent
import android.content.res.Configuration
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebSettingsCompat
import androidx.webkit.WebViewFeature
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Locale

class HtmlViewerActivity : AppCompatActivity() {

    companion object {
        private const val ISOLATED_HTML_HOST = "lps-isolated.local"
        private const val ISOLATED_HTML_URL = "https://lps-isolated.local"
    }

    private lateinit var rootContainer: FrameLayout
    private var webView: WebView? = null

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
        setTaskDescription(ActivityManager.TaskDescription(displayName))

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

        createIsolatedWebView().loadUrl(ISOLATED_HTML_URL)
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
        runCatching { preopenedHtmlStream?.close() }
        preopenedHtmlStream = null
        val wv = webView
        webView = null
        if (wv != null) {
            rootContainer.removeView(wv)
            runCatching {
                wv.stopLoading()
                wv.destroy()
            }
        }
        super.onDestroy()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createIsolatedWebView(): WebView {
        val wv = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(if (isDarkMode()) Color.parseColor("#121212") else Color.parseColor("#FFFFFF"))
        }

        val settings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = false
        settings.databaseEnabled = false
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW

        if (WebViewFeature.isFeatureSupported(WebViewFeature.ALGORITHMIC_DARKENING)) {
            WebSettingsCompat.setAlgorithmicDarkeningAllowed(settings, false)
        }

        wv.webViewClient = object : WebViewClient() {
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
        }

        rootContainer.removeAllViews()
        rootContainer.addView(wv)
        webView = wv
        return wv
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
}
