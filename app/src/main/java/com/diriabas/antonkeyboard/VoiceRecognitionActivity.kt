package com.diriabas.antonkeyboard

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.Window
import android.widget.TextView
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

class VoiceRecognitionActivity : Activity(), RecognitionListener {

    companion object {
        private const val REQUEST_RECORD_AUDIO = 1001
        private const val ACTION_VOICE_RESULT = "com.diriabas.antonkeyboard.VOICE_RESULT"
        private const val EXTRA_VOICE_TEXT = "voice_text"
        private const val EXTRA_VOICE_LANGUAGE = "voice_language"

        private const val MODEL_NAME = "vosk-model-small-ru-0.22"
        private const val MODEL_URL =
            "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        private const val SAMPLE_RATE = 16000.0f
    }

    private val executor = Executors.newSingleThreadExecutor()
    private var model: Model? = null
    private var speechService: SpeechService? = null
    private var statusDialog: AlertDialog? = null
    private var statusText: TextView? = null
    private var accumulatedText = StringBuilder()
    private var resultSent = false
    private var closing = false
    @Volatile private var downloadConnection: HttpURLConnection? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.requestFeature(Window.FEATURE_NO_TITLE)

        val language = intent.getStringExtra(EXTRA_VOICE_LANGUAGE)
        if (language == "en-US") {
            showMessage("В этой версии автономный голосовой ввод пока работает на русском языке.")
            return
        }

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO
            )
        } else {
            prepareModel()
        }
    }

    private fun showProgress(message: String) {
        if (isFinishing || closing) return
        if (statusDialog == null) {
            statusText = TextView(this).apply {
                textSize = 16f
                setPadding(48, 28, 48, 24)
            }
            statusDialog = AlertDialog.Builder(this)
                .setTitle("Голосовой ввод Klavio")
                .setView(statusText)
                .setNegativeButton("Отмена") { _, _ ->
                    if (speechService != null) {
                        stopListeningAndCollectResult()
                    } else {
                        closing = true
                        downloadConnection?.disconnect()
                        finish()
                    }
                }
                .setCancelable(false)
                .create()
            statusDialog?.setOnCancelListener { finish() }
            statusDialog?.show()
        }
        statusText?.text = message
    }

    private fun prepareModel() {
        showProgress("Подготовка русского распознавания речи…")
        executor.execute {
            try {
                val modelDirectory = File(filesDir, MODEL_NAME)
                if (!isModelReady(modelDirectory)) {
                    runOnUiThread { showProgress("Загружаю русскую модель речи (около 45 МБ). Это нужно только один раз…") }
                    downloadAndUnpackModel(modelDirectory)
                }

                val loadedModel = Model(modelDirectory.absolutePath)
                runOnUiThread {
                    if (isFinishing || closing) {
                        loadedModel.close()
                        return@runOnUiThread
                    }
                    model = loadedModel
                    startListening()
                }
            } catch (error: Exception) {
                runOnUiThread {
                    showMessage(
                        "Не удалось подготовить голосовой ввод. " +
                            (error.localizedMessage ?: "Проверь интернет и свободное место.")
                    )
                }
            }
        }
    }

    private fun isModelReady(directory: File): Boolean {
        return File(directory, "am/final.mdl").isFile &&
            File(directory, "conf/model.conf").isFile &&
            File(directory, "graph/Gr.fst").isFile
    }

    private fun downloadAndUnpackModel(modelDirectory: File) {
        val archive = File(cacheDir, "vosk-russian-model.zip")
        val connection = (URL(MODEL_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 15000
            readTimeout = 15000
            instanceFollowRedirects = true
            requestMethod = "GET"
        }
        downloadConnection = connection

        try {
            connection.connect()
            if (connection.responseCode !in 200..299) {
                throw IllegalStateException("Сервер модели ответил HTTP ${connection.responseCode}")
            }

            val expectedBytes = connection.contentLengthLong
            var downloadedBytes = 0L
            val startedAt = System.currentTimeMillis()
            BufferedInputStream(connection.inputStream).use { input ->
                FileOutputStream(archive).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    while (true) {
                        if (closing || isFinishing) throw InterruptedException("Загрузка отменена")
                        if (System.currentTimeMillis() - startedAt > 180000) {
                            throw java.net.SocketTimeoutException("Загрузка не завершилась за 3 минуты")
                        }
                        val count = input.read(buffer)
                        if (count < 0) break
                        output.write(buffer, 0, count)
                        downloadedBytes += count
                        if (downloadedBytes % (512 * 1024) < count) {
                            val downloadedMb = downloadedBytes / (1024.0 * 1024.0)
                            val progress = if (expectedBytes > 0) {
                                " • ${(downloadedBytes * 100 / expectedBytes).toInt()}%"
                            } else ""
                            runOnUiThread {
                                if (!closing) statusText?.text =
                                    "Загружаю русскую модель речи…\n\n" +
                                    String.format(java.util.Locale.US, "%.1f МБ", downloadedMb) +
                                    progress + "\n\nНе закрывай это окно."
                            }
                        }
                    }
                }
            }
            if (downloadedBytes == 0L) {
                throw IllegalStateException("Сервер вернул пустой файл модели")
            }
        } finally {
            connection.disconnect()
            downloadConnection = null
        }

        val parent = filesDir.canonicalFile
        val target = modelDirectory.canonicalFile
        if (!target.toPath().startsWith(parent.toPath())) {
            throw SecurityException("Недопустимый путь модели")
        }

        modelDirectory.deleteRecursively()
        modelDirectory.mkdirs()

        ZipInputStream(archive.inputStream().buffered()).use { zip ->
            var entry = zip.nextEntry
            while (entry != null) {
                val destination = File(filesDir, entry.name).canonicalFile
                if (!destination.toPath().startsWith(parent.toPath())) {
                    throw SecurityException("Недопустимый путь в архиве модели")
                }
                if (entry.isDirectory) {
                    destination.mkdirs()
                } else {
                    destination.parentFile?.mkdirs()
                    FileOutputStream(destination).use { output ->
                        zip.copyTo(output)
                    }
                }
                zip.closeEntry()
                entry = zip.nextEntry
            }
        }
        archive.delete()

        if (!isModelReady(modelDirectory)) {
            modelDirectory.deleteRecursively()
            throw IllegalStateException("Архив модели загружен не полностью или имеет неверную структуру.")
        }
    }

    private fun startListening() {
        val loadedModel = model ?: run {
            showMessage("Модель распознавания не загружена.")
            return
        }

        try {
            LibVosk.setLogLevel(LogLevel.INFO)
            val recognizer = Recognizer(loadedModel, SAMPLE_RATE)
            speechService = SpeechService(recognizer, SAMPLE_RATE)
            accumulatedText = StringBuilder()
            resultSent = false
            showProgress("Говорите…\n\nНажмите «Готово», когда закончите.")
            statusDialog?.getButton(AlertDialog.BUTTON_NEGATIVE)?.text = "Готово"
            speechService?.startListening(this, 120000)
        } catch (error: Exception) {
            showMessage("Не удалось включить микрофон: ${error.localizedMessage ?: "ошибка"}")
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_RECORD_AUDIO) {
            if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
                prepareModel()
            } else {
                showMessage("Для голосового ввода нужен доступ к микрофону.")
            }
        }
    }

    override fun onResult(hypothesis: String?) {
        appendRecognizedText(hypothesis)
    }

    override fun onFinalResult(hypothesis: String?) {
        appendRecognizedText(hypothesis)
        finishRecognition()
    }

    override fun onPartialResult(hypothesis: String?) {
        val partial = extractPartialText(hypothesis)
        if (partial.isNotBlank()) {
            runOnUiThread {
                statusText?.text = "Распознаю…\n\n$partial\n\nНажми «Готово», чтобы вставить текст."
            }
        }
    }

    override fun onError(exception: Exception?) {
        runOnUiThread {
            showMessage("Ошибка распознавания: ${exception?.localizedMessage ?: "неизвестная ошибка"}")
        }
    }

    override fun onTimeout() {
        finishRecognition()
    }

    private fun appendRecognizedText(json: String?) {
        val text = extractText(json)
        if (text.isNotBlank()) {
            if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
            accumulatedText.append(text)
        }
    }

    private fun extractText(json: String?): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString("text", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun extractPartialText(json: String?): String {
        if (json.isNullOrBlank()) return ""
        return try {
            JSONObject(json).optString("partial", "").trim()
        } catch (_: Exception) {
            ""
        }
    }

    private fun stopListeningAndCollectResult() {
        val service = speechService ?: return
        statusText?.text = "Обрабатываю сказанное…"
        try {
            service.stop()
        } catch (error: Exception) {
            showMessage("Не удалось завершить распознавание: " + (error.localizedMessage ?: "ошибка"))
        }
    }

    private fun finishRecognition() {
        if (closing) return
        speechService?.shutdown()
        speechService = null
        val text = accumulatedText.toString().trim()
        if (text.isNotEmpty()) {
            sendResult(text)
            runOnUiThread { finish() }
        } else {
            runOnUiThread { showMessage("Речь не распознана. Попробуй ещё раз.") }
        }
    }

    private fun sendResult(text: String) {
        if (resultSent) return
        resultSent = true
        val resultIntent = Intent(ACTION_VOICE_RESULT).apply {
            setPackage(packageName)
            putExtra(EXTRA_VOICE_TEXT, text)
        }
        sendBroadcast(resultIntent)
    }

    private fun showMessage(message: String) {
        if (isFinishing) return
        closing = true
        speechService?.shutdown()
        speechService = null
        statusDialog?.dismiss()
        statusDialog = null
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    override fun onDestroy() {
        closing = true
        speechService?.shutdown()
        speechService = null
        model?.close()
        model = null
        statusDialog?.dismiss()
        executor.shutdown()
        super.onDestroy()
    }
}