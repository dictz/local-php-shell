package dev.localphpshell

import android.content.ContentValues
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import androidx.appcompat.app.AlertDialog
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.UUID

internal fun BaseWebViewActivity.handleDownloadRequest(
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
            BaseWebViewActivity.PendingDownloadItem(
                kind = BaseWebViewActivity.DownloadKind.DATA,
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
        BaseWebViewActivity.PendingDownloadItem(
            kind = BaseWebViewActivity.DownloadKind.HTTP,
            url = url,
            displayName = initialName,
            userAgent = userAgent,
            contentDisposition = contentDisposition,
            mimeType = mimetype,
            explicitName = explicitName
        )
    )
}

internal fun BaseWebViewActivity.enqueueDownloadItem(item: BaseWebViewActivity.PendingDownloadItem) {
    mainHandler.post {
        pendingDownloadBuffer.add(item)
        mainHandler.removeCallbacks(flushDownloadBatchRunnable)
        mainHandler.postDelayed(flushDownloadBatchRunnable, BaseWebViewActivity.DOWNLOAD_BATCH_WINDOW_MS)
    }
}

internal fun BaseWebViewActivity.cancelPendingDownloadItems(items: List<BaseWebViewActivity.PendingDownloadItem>) {
    val blobUrls = items.filter { it.kind == BaseWebViewActivity.DownloadKind.BLOB }.map { it.url }
    if (blobUrls.isEmpty()) return
    val jsonArray = JSONArray(blobUrls).toString()
    mainHandler.post {
        webView?.evaluateJavascript(
            "window.__androidCancelBlobs && window.__androidCancelBlobs($jsonArray);",
            null
        )
    }
}

internal fun BaseWebViewActivity.showBatchedDownloadDialog() {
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

internal fun BaseWebViewActivity.startDownloadBatch(items: List<BaseWebViewActivity.PendingDownloadItem>) {
    val batchId = UUID.randomUUID().toString()
    val batch = BaseWebViewActivity.ActiveDownloadBatch(id = batchId, totalCount = items.size)
    for (item in items) {
        if (item.kind == BaseWebViewActivity.DownloadKind.BLOB) {
            batch.blobQueue.addLast(item)
        }
    }
    activeDownloadBatches[batchId] = batch

    for (item in items) {
        when (item.kind) {
            BaseWebViewActivity.DownloadKind.DATA -> {
                ioExecutor.execute {
                    saveDataUrl(item.url, item.displayName, batch)
                }
            }
            BaseWebViewActivity.DownloadKind.HTTP -> {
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
            BaseWebViewActivity.DownloadKind.BLOB -> Unit
        }
    }

    pumpNextBlobInBatch(batch)
}

internal fun BaseWebViewActivity.pumpNextBlobInBatch(batch: BaseWebViewActivity.ActiveDownloadBatch) {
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

internal fun BaseWebViewActivity.onBatchItemFinished(
    batch: BaseWebViewActivity.ActiveDownloadBatch,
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

internal fun BaseWebViewActivity.chooseDownloadFileName(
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

internal fun extractDispositionFilename(disposition: String?): String? {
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

internal fun sanitizeFileName(raw: String): String {
    val cleaned = raw.substringAfterLast('/').substringAfterLast('\\')
        .replace(Regex("""[\\/:*?"<>|\u0000-\u001F]"""), "_")
        .trim()
    return if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") "download" else cleaned
}

internal fun BaseWebViewActivity.downloadHttpToDownloads(
    url: String,
    userAgent: String?,
    contentDisposition: String?,
    mimeType: String?,
    explicitName: String?,
    batch: BaseWebViewActivity.ActiveDownloadBatch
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

internal fun BaseWebViewActivity.saveDataUrl(
    dataUrl: String,
    fileName: String,
    batch: BaseWebViewActivity.ActiveDownloadBatch
) {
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

internal fun BaseWebViewActivity.openDownloadOutput(
    fileName: String,
    mimeType: String,
    batchId: String? = null
): BaseWebViewActivity.ChunkedTransfer? {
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
        BaseWebViewActivity.ChunkedTransfer(safeName, safeMime, os, uri, null, batchId)
    } else {
        @Suppress("DEPRECATION")
        val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
        dir.mkdirs()
        val outFile = uniqueFile(dir, safeName)
        BaseWebViewActivity.ChunkedTransfer(outFile.name, safeMime, FileOutputStream(outFile), null, outFile, batchId)
    }
}

internal fun BaseWebViewActivity.finalizeDownloadOutput(transfer: BaseWebViewActivity.ChunkedTransfer) {
    runCatching { transfer.outputStream.flush() }
    runCatching { transfer.outputStream.close() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && transfer.mediaUri != null) {
        val done = ContentValues().apply {
            put(MediaStore.Downloads.IS_PENDING, 0)
        }
        contentResolver.update(transfer.mediaUri, done, null, null)
    }
}

internal fun BaseWebViewActivity.abortDownloadOutput(transfer: BaseWebViewActivity.ChunkedTransfer) {
    runCatching { transfer.outputStream.close() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && transfer.mediaUri != null) {
        runCatching { contentResolver.delete(transfer.mediaUri, null, null) }
    }
    transfer.legacyFile?.let { runCatching { it.delete() } }
}

internal fun BaseWebViewActivity.abortAllChunkedTransfers() {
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

internal fun BaseWebViewActivity.writeBytesToDownloads(
    fileName: String,
    mimeType: String,
    bytes: ByteArray,
    batch: BaseWebViewActivity.ActiveDownloadBatch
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
