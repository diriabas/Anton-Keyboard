package com.diriabas.antonkeyboard

import android.content.Context
import android.widget.Toast
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.android.RecognitionListener
import org.vosk.android.SpeechService
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors
import java.util.zip.ZipInputStream

/**
 * Распознавание речи прямо в IME: промежуточный текст сразу попадает в поле ввода.
 */
internal class InKeyboardVoiceController(
    private val context: Context,
    private val onLiveText: (String) -> Unit,
    private val onFinished: (String) -> Unit,
    private val onClosed: () -> Unit
) : RecognitionListener {

    companion object {
        private const val MODEL_NAME = "vosk-model-small-ru-0.22"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        private const val SAMPLE_RATE = 16000.0f
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val finalizedText = StringBuilder()
    private val mainHandler = android.os.Handler(context.mainLooper)
    private val silenceTimeoutMs = 2500L
    @Volatile private var speechDetected = false
    private val silenceFinishTask = Runnable { finish() }
    @Volatile private var pendingLiveText = ""
    @Volatile private var liveUpdateScheduled = false
    private val liveUpdateTask = Runnable {
        liveUpdateScheduled = false
        val latest = pendingLiveText
        if (!closed && latest.isNotBlank()) onLiveText(latest)
    }
    private var speechService: SpeechService? = null
    private var model: Model? = null
    @Volatile private var closed = false
    @Volatile private var downloadConnection: HttpURLConnection? = null

    fun start() {
        if (closed) return
        Toast.makeText(context, "Запускаю голосовой ввод…", Toast.LENGTH_SHORT).show()
        executor.execute {
            try {
                val directory = File(context.filesDir, MODEL_NAME)
                if (!isModelReady(directory)) downloadAndUnpackModel(directory)
                if (closed) return@execute
                val loaded = Model(directory.absolutePath)
                if (closed) {
                    loaded.close()
                    return@execute
                }
                model = loaded
                LibVosk.setLogLevel(LogLevel.INFO)
                val recognizer = Recognizer(loaded, SAMPLE_RATE)
                speechService = SpeechService(recognizer, SAMPLE_RATE)
                finalizedText.setLength(0)
                speechService?.startListening(this, 120000)
            } catch (e: Exception) {
                post {
                    Toast.makeText(context, "Не удалось запустить голосовой ввод: ${e.localizedMessage ?: "ошибка"}", Toast.LENGTH_LONG).show()
                    close()
                }
            }
        }
    }

    fun stop() {
        if (closed) return
        try {
            speechService?.stop()
        } catch (e: Exception) {
            post {
                Toast.makeText(context, "Ошибка завершения распознавания", Toast.LENGTH_SHORT).show()
                close()
            }
        }
    }

    // Cancel without committing the current hypothesis. Used when the user
    // starts editing/deleting the live dictation text.
    fun cancel() {
        if (closed) return
        close()
    }

    override fun onPartialResult(hypothesis: String?) {
        val value = parse(hypothesis, "partial")
        if (value.isNotBlank()) speechDetected = true
        if (speechDetected) resetSilenceFinishTimer()
        val combined = listOf(finalizedText.toString().trim(), value).filter { it.isNotBlank() }.joinToString(" ")
        if (combined.isNotBlank()) publishLiveText(combined)
    }

    override fun onResult(hypothesis: String?) {
        val value = parse(hypothesis, "text")
        if (value.isNotBlank()) speechDetected = true
        if (speechDetected) resetSilenceFinishTimer()
        if (value.isNotBlank()) {
            if (finalizedText.isNotEmpty()) finalizedText.append(' ')
            finalizedText.append(value)
            publishLiveText(finalizedText.toString())
        }
    }

    override fun onFinalResult(hypothesis: String?) {
        val value = parse(hypothesis, "text")
        if (value.isNotBlank()) {
            if (finalizedText.isNotEmpty()) finalizedText.append(' ')
            finalizedText.append(value)
        }
        finish()
    }

    override fun onError(exception: Exception?) {
        post {
            Toast.makeText(context, "Ошибка распознавания: ${exception?.localizedMessage ?: "неизвестная ошибка"}", Toast.LENGTH_LONG).show()
            close()
        }
    }

    override fun onTimeout() = finish()

    private fun finish() {
        if (closed) return
        val text = finalizedText.toString().trim()
        mainHandler.removeCallbacks(liveUpdateTask)
        mainHandler.removeCallbacks(silenceFinishTask)
        liveUpdateScheduled = false
        post {
            if (text.isNotBlank()) onFinished(text)
            close()
        }
    }

    // End dictation after a short pause once the user has started speaking.
    // Empty partial callbacks during silence keep extending the timer until audio resumes.
    private fun resetSilenceFinishTimer() {
        mainHandler.removeCallbacks(silenceFinishTask)
        mainHandler.postDelayed(silenceFinishTask, silenceTimeoutMs)
    }

    // Vosk can emit partial hypotheses many times per second. Coalesce them so
    // the editor is updated at most about 7 times per second instead of flooding
    // the IME main thread and making key presses lag.
    private fun publishLiveText(text: String) {
        pendingLiveText = text
        if (!liveUpdateScheduled) {
            liveUpdateScheduled = true
            mainHandler.postDelayed(liveUpdateTask, 140L)
        }
    }

    private fun parse(json: String?, key: String): String =
        try { JSONObject(json ?: "").optString(key, "").trim() } catch (_: Exception) { "" }

    private fun isModelReady(dir: File) =
        File(dir, "am/final.mdl").isFile &&
        File(dir, "conf/model.conf").isFile &&
        File(dir, "graph/Gr.fst").isFile

    private fun downloadAndUnpackModel(dir: File) {
        val archive = File(context.cacheDir, "vosk-russian-model.zip")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 30000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        downloadConnection = connection
        try {
            connection.connect()
            if (connection.responseCode !in 200..299) error("Сервер модели ответил HTTP ${connection.responseCode}")
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(archive).use { output -> input.copyTo(output) }
            }
        } finally {
            connection.disconnect()
            downloadConnection = null
        }
        val parent = context.filesDir.canonicalFile
        dir.deleteRecursively()
        dir.mkdirs()
        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                if (closed) throw InterruptedException("Загрузка отменена")
                val destination = File(context.filesDir, entry.name).canonicalFile
                require(destination.toPath().startsWith(parent.toPath())) { "Недопустимый путь в архиве модели" }
                if (entry.isDirectory) destination.mkdirs() else {
                    destination.parentFile?.mkdirs()
                    FileOutputStream(destination).use { zip.copyTo(it) }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        archive.delete()
        check(isModelReady(dir)) { "Модель загружена не полностью" }
    }

    fun close() {
        if (closed) return
        closed = true
        mainHandler.removeCallbacks(liveUpdateTask)
        mainHandler.removeCallbacks(silenceFinishTask)
        liveUpdateScheduled = false
        downloadConnection?.disconnect()
        try { speechService?.shutdown() } catch (_: Exception) {}
        speechService = null
        try { model?.close() } catch (_: Exception) {}
        model = null
        executor.shutdownNow()
        android.os.Handler(context.mainLooper).post { onClosed() }
    }

    private fun post(action: () -> Unit) {
        android.os.Handler(context.mainLooper).post {
            if (!closed) action()
        }
    }
}