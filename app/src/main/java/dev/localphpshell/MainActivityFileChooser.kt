package dev.localphpshell

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale

internal fun BaseWebViewActivity.openFileChooser(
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

internal fun BaseWebViewActivity.queryResolvedEntries(
    template: Intent,
    seenComponents: MutableSet<String>
): List<BaseWebViewActivity.ChooserEntry> {
    val matches = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        packageManager.queryIntentActivities(
            template,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong())
        )
    } else {
        @Suppress("DEPRECATION")
        packageManager.queryIntentActivities(template, PackageManager.MATCH_ALL)
    }
    val collected = mutableListOf<BaseWebViewActivity.ChooserEntry>()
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
        collected.add(BaseWebViewActivity.ChooserEntry(appLabel, explicit))
    }
    return collected
}

internal fun BaseWebViewActivity.cancelPendingFileChooser() {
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

internal fun BaseWebViewActivity.launchFileChooserWithCameraState(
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
    val entries = mutableListOf<BaseWebViewActivity.ChooserEntry>()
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
                entries.add(BaseWebViewActivity.ChooserEntry("Camera (Photo)", photoIntent))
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
                entries.add(BaseWebViewActivity.ChooserEntry("Camera (Video)", videoIntent))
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
    entries.add(BaseWebViewActivity.ChooserEntry("Files", openDocumentIntent))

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
    val resolvedApps = mutableListOf<BaseWebViewActivity.ChooserEntry>()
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

internal fun BaseWebViewActivity.normalizeAcceptTypes(rawTypes: Array<String>?): List<String> {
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
