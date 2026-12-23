package dev.localphpshell

import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import org.json.JSONObject
import java.util.Locale

internal fun BaseWebViewActivity.initTts() {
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

internal fun BaseWebViewActivity.shutdownTts() {
    ttsPaused = false
    ttsQueue.clear()
    ttsActiveTasks.clear()
    ttsCurrentTask = null
    tts?.stop()
    tts?.shutdown()
    tts = null
}

internal fun BaseWebViewActivity.handleTtsChunkError(utteranceId: String?, errCode: String) {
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

internal fun splitTextForTts(text: String, maxLen: Int = 1500): MutableList<String> {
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

internal fun formatEnglishVoiceName(voice: Voice): String {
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

internal fun BaseWebViewActivity.processNextTtsTask() {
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

internal fun BaseWebViewActivity.speakCurrentTtsChunk(task: BaseWebViewActivity.TtsUtteranceTask) {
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

internal fun BaseWebViewActivity.dispatchTtsEvent(id: String, type: String, errCode: String?, elapsedMs: Long) {
    val js = "window.__androidTtsEvent && window.__androidTtsEvent(" +
        "${JSONObject.quote(id)}, " +
        "${JSONObject.quote(type)}, " +
        "${if (errCode != null) JSONObject.quote(errCode) else "null"}, " +
        "$elapsedMs);"
    mainHandler.post {
        webView?.evaluateJavascript(js, null)
    }
}
