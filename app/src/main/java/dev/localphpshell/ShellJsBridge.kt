package dev.localphpshell

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.print.PrintAttributes
import android.print.PrintManager
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import java.util.UUID

class ShellJsBridge(
    private val activity: BaseWebViewActivity,
    private val allowInternalHttpDownload: Boolean = true
) {

    @JavascriptInterface
    fun downloadInternalUrl(url: String, downloadAttr: String) {
        if (!allowInternalHttpDownload) return
        activity.mainHandler.post {
            activity.handleDownloadRequest(
                url = url,
                userAgent = activity.webView?.settings?.userAgentString,
                contentDisposition = null,
                mimetype = null,
                explicitName = downloadAttr.takeIf { it.isNotBlank() }
            )
        }
    }

    @JavascriptInterface
    fun requestBlobDownload(blobUrl: String, suggestedName: String) {
        val clean = sanitizeFileName(suggestedName.ifBlank { "download" })
        activity.enqueueDownloadItem(
            BaseWebViewActivity.PendingDownloadItem(
                kind = BaseWebViewActivity.DownloadKind.BLOB,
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
        val transfer = activity.openDownloadOutput(fileName, mimeType, cleanBatchId) ?: return ""
        val id = UUID.randomUUID().toString()
        activity.chunkedTransfers[id] = transfer
        return id
    }

    @JavascriptInterface
    fun appendChunk(transferId: String, base64Chunk: String): Boolean {
        val transfer = activity.chunkedTransfers[transferId] ?: return false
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
        val transfer = activity.chunkedTransfers.remove(transferId) ?: return
        val batch = transfer.batchId?.let { activity.activeDownloadBatches[it] }
        try {
            activity.finalizeDownloadOutput(transfer)
            if (batch != null) {
                activity.onBatchItemFinished(batch, success = true, savedName = transfer.fileName, errorMessage = null)
                activity.pumpNextBlobInBatch(batch)
            } else {
                activity.showToast("Saved to Downloads: ${transfer.fileName}")
            }
        } catch (e: Exception) {
            activity.abortDownloadOutput(transfer)
            if (batch != null) {
                activity.onBatchItemFinished(batch, success = false, savedName = null, errorMessage = e.message)
                activity.pumpNextBlobInBatch(batch)
            } else {
                activity.showToast("Download failed: ${e.message}")
            }
        }
    }

    @JavascriptInterface
    fun abortChunkedDownload(transferId: String) {
        val transfer = activity.chunkedTransfers.remove(transferId) ?: return
        activity.abortDownloadOutput(transfer)
        val batch = transfer.batchId?.let { activity.activeDownloadBatches[it] }
        if (batch != null) {
            activity.onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Transfer aborted")
            activity.pumpNextBlobInBatch(batch)
        }
    }

    @JavascriptInterface
    fun onBlobStreamFailed(batchId: String) {
        val batch = batchId.takeIf { it.isNotBlank() }?.let { activity.activeDownloadBatches[it] } ?: return
        activity.onBatchItemFinished(batch, success = false, savedName = null, errorMessage = "Blob read failed")
        activity.pumpNextBlobInBatch(batch)
    }

    @JavascriptInterface
    fun printPage() {
        activity.mainHandler.post {
            val wv = activity.webView ?: return@post
            val pm = activity.getSystemService(Context.PRINT_SERVICE) as? PrintManager ?: return@post
            val jobName = (wv.title?.takeIf { it.isNotBlank() } ?: activity.currentTitle)
            val adapter = wv.createPrintDocumentAdapter(jobName)
            pm.print(jobName, adapter, PrintAttributes.Builder().build())
        }
    }

    @JavascriptInterface
    fun clipboardWriteText(text: String): Boolean {
        return runCatching {
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newPlainText("text", text)
            cm.setPrimaryClip(clip)
            true
        }.getOrDefault(false)
    }

    @JavascriptInterface
    fun clipboardReadTextAsync(reqId: String) {
        activity.mainHandler.post {
            try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                val text = if (clip != null && clip.itemCount > 0) {
                    clip.getItemAt(0).coerceToText(activity)?.toString() ?: ""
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
        if (totalBytes <= 0L || totalBytes > BaseWebViewActivity.MAX_CLIPBOARD_IMAGE_BYTES) return ""
        return runCatching {
            val cleanMime = mimeType.ifBlank { "image/png" }
            val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(cleanMime) ?: "png"
            val clipDir = File(activity.cacheDir, "clipboard_media").apply { mkdirs() }
            clipDir.listFiles()?.forEach { old ->
                if (System.currentTimeMillis() - old.lastModified() > BaseWebViewActivity.STALE_CACHE_AGE_MS) {
                    old.delete()
                }
            }
            val outFile = File(clipDir, "clip_${System.currentTimeMillis()}_${UUID.randomUUID()}.$ext")
            val id = UUID.randomUUID().toString()
            activity.clipboardWriteTransfers[id] = BaseWebViewActivity.ClipboardWriteTransfer(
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
        val transfer = activity.clipboardWriteTransfers[transferId] ?: return false
        return try {
            val decoded = Base64.decode(base64Chunk, Base64.DEFAULT)
            transfer.writtenBytes += decoded.size
            if (transfer.writtenBytes > BaseWebViewActivity.MAX_CLIPBOARD_IMAGE_BYTES) {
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
        val transfer = activity.clipboardWriteTransfers.remove(transferId) ?: return false
        return try {
            transfer.outputStream.flush()
            transfer.outputStream.close()
            val authority = "${activity.packageName}.fileprovider"
            val uri = FileProvider.getUriForFile(activity, authority, transfer.file)
            val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            val clip = ClipData.newUri(activity.contentResolver, "Image", uri)
            cm.setPrimaryClip(clip)
            true
        } catch (_: Exception) {
            runCatching { transfer.file.delete() }
            false
        }
    }

    @JavascriptInterface
    fun abortClipboardImageWrite(transferId: String) {
        activity.clipboardWriteTransfers.remove(transferId)?.let { tr ->
            runCatching { tr.outputStream.close() }
            runCatching { tr.file.delete() }
        }
    }

    @JavascriptInterface
    fun beginClipboardReadAsync(reqId: String) {
        activity.mainHandler.post {
            try {
                val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val clip = cm.primaryClip
                val obj = JSONObject()
                if (clip != null && clip.itemCount > 0) {
                    val item = clip.getItemAt(0)
                    val desc = clip.description
                    val text = item.coerceToText(activity)?.toString()
                    if (!text.isNullOrEmpty()) {
                        obj.put("text", text)
                    }
                    val uri = item.uri
                    if (uri != null) {
                        val mime = activity.contentResolver.getType(uri)
                            ?: (0 until (desc?.mimeTypeCount ?: 0))
                                .mapNotNull { desc?.getMimeType(it) }
                                .firstOrNull { it.startsWith("image/") }
                        if (mime != null && mime.startsWith("image/")) {
                            val stream = activity.contentResolver.openInputStream(uri)
                            if (stream != null) {
                                val readId = UUID.randomUUID().toString()
                                activity.clipboardReadTransfers[readId] = BaseWebViewActivity.ClipboardReadTransfer(stream, mime)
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
        val transfer = activity.clipboardReadTransfers[readId] ?: return ""
        val safeChunkSize = maxBytes.coerceIn(4096, 512 * 1024)
        return try {
            val buf = ByteArray(safeChunkSize)
            val n = transfer.inputStream.read(buf)
            if (n <= 0) return ""
            transfer.readBytes += n
            if (transfer.readBytes > BaseWebViewActivity.MAX_CLIPBOARD_IMAGE_BYTES) {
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
        activity.clipboardReadTransfers.remove(readId)?.let { tr ->
            runCatching { tr.inputStream.close() }
        }
    }

    @JavascriptInterface
    fun ttsGetVoices(): String {
        val engine = activity.tts
        if (!activity.ttsReady || engine == null) return "[]"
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
        if (!activity.ttsReady || activity.tts == null) {
            activity.dispatchTtsEvent(id, "error", "synthesis-unavailable", 0L)
            return
        }
        activity.ttsPaused = false
        val chunks = splitTextForTts(text, 1500)
        val task = BaseWebViewActivity.TtsUtteranceTask(
            id = id,
            chunks = chunks,
            lang = lang,
            voiceId = voiceName,
            rate = rate.toFloat(),
            pitch = pitch.toFloat(),
            volume = volume.toFloat()
        )
        activity.ttsActiveTasks[id] = task
        activity.ttsQueue.offer(task)
        if (activity.ttsCurrentTask == null) {
            activity.processNextTtsTask()
        }
    }

    @JavascriptInterface
    fun ttsPause() {
        activity.mainHandler.post {
            val task = activity.ttsCurrentTask ?: return@post
            if (!activity.ttsReady || activity.ttsPaused) return@post
            activity.ttsPaused = true
            activity.tts?.stop()
            activity.dispatchTtsEvent(task.id, "pause", null, 0L)
        }
    }

    @JavascriptInterface
    fun ttsResume() {
        activity.mainHandler.post {
            if (!activity.ttsReady || !activity.ttsPaused) return@post
            activity.ttsPaused = false
            val task = activity.ttsCurrentTask
            if (task != null) {
                activity.dispatchTtsEvent(task.id, "resume", null, 0L)
                activity.speakCurrentTtsChunk(task)
            } else {
                activity.processNextTtsTask()
            }
        }
    }

    @JavascriptInterface
    fun ttsCancel() {
        activity.mainHandler.post {
            activity.ttsPaused = false
            activity.ttsQueue.clear()
            activity.ttsActiveTasks.clear()
            activity.ttsCurrentTask = null
            activity.tts?.stop()
        }
    }

    private fun resolveClipboardCallback(reqId: String, ok: Boolean, payload: String?) {
        val js = "window.__androidClipboardCallback && window.__androidClipboardCallback(" +
            "${JSONObject.quote(reqId)}, $ok, ${if (payload != null) JSONObject.quote(payload) else "null"});"
        activity.webView?.evaluateJavascript(js, null)
    }
}
