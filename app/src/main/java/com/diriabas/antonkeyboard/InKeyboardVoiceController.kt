package com.diriabas.antonkeyboard

import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.LinearLayout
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

/**
 * Голосовой ввод внутри окна IME. Отдельная Activity не запускается,
 * поэтому соединение клавиатуры с активным текстовым полем не теряется.
 */
internal class InKeyboardVoiceController(
    private val context: Context,
    private val keyboardRoot: LinearLayout,
    private val insertText: (String) -> Boolean
) : RecognitionListener {

    companion object {
        private const val MODEL_NAME = "vosk-model-small-ru-0.22"
        private const val MODEL_URL = "https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip"
        private const val SAMPLE_RATE = 16000.0f
    }

    private val executor = Executors.newSingleThreadExecutor()
    private val accumulatedText = StringBuilder()
    private val savedViews = mutableListOf<Pair<View, Int>>()
    private var panel: LinearLayout? = null
    private var status: TextView? = null
    private var partial: TextView? = null
    private var ready: Button? = null
    private var speechService: SpeechService? = null
    private var model: Model? = null
    @Volatile private var closed = false
    @Volatile private var downloadConnection: HttpURLConnection? = null

    fun start() {
        if (closed || panel != null) return
        showPanel()
        status?.text = "Подготовка русского распознавания речи…"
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
                accumulatedText.setLength(0)
                post {
                    status?.text = "Слушаю тебя…"
                    ready?.isEnabled = true
                    ready?.visibility = View.VISIBLE
                }
                speechService?.startListening(this, 120000)
            } catch (e: Exception) {
                post { fail("Не удалось запустить голосовой ввод: ${e.localizedMessage ?: "ошибка"}") }
            }
        }
    }

    private fun showPanel() {
        savedViews.clear()
        for (i in 0 until keyboardRoot.childCount) {
            val child = keyboardRoot.getChildAt(i)
            savedViews += child to child.visibility
            child.visibility = View.GONE
        }

        val prefs = context.getSharedPreferences("anton_keyboard", Context.MODE_PRIVATE)
        val theme = prefs.getString("keyboard_theme", "klavio_neon") ?: "klavio_neon"
        val (surface, foreground, accent) = when (theme) {
            "gray" -> Triple(Color.rgb(92, 96, 104), Color.WHITE, Color.rgb(157, 165, 178))
            "dark_gray" -> Triple(Color.rgb(35, 38, 42), Color.WHITE, Color.rgb(91, 145, 238))
            "blue" -> Triple(Color.rgb(8, 31, 66), Color.WHITE, Color.rgb(77, 177, 255))
            "light_blue" -> Triple(Color.rgb(218, 237, 250), Color.rgb(24, 48, 68), Color.rgb(48, 119, 174))
            "light_green" -> Triple(Color.rgb(220, 239, 221), Color.rgb(31, 58, 38), Color.rgb(53, 117, 75))
            "glass" -> Triple(Color.rgb(18, 24, 39), Color.WHITE, Color.rgb(130, 155, 255))
            "new_year" -> Triple(Color.rgb(7, 19, 43), Color.WHITE, Color.rgb(125, 218, 255))
            else -> Triple(Color.rgb(9, 13, 29), Color.WHITE, Color.rgb(130, 155, 255))
        }
        fun shape(color: Int, radius: Int) = GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(radius).toFloat()
        }

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(20), dp(15), dp(20), dp(14))
            background = shape(surface, 22)
        }
        card.addView(TextView(context).apply {
            text = "🎙"
            textSize = 29f
            gravity = Gravity.CENTER
            setTextColor(accent)
            background = shape(Color.argb(35, Color.red(accent), Color.green(accent), Color.blue(accent)), 40)
            layoutParams = LinearLayout.LayoutParams(dp(66), dp(66)).apply { bottomMargin = dp(8) }
        })
        card.addView(TextView(context).apply {
            text = "Голосовой ввод"
            textSize = 21f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            setTextColor(foreground)
            gravity = Gravity.CENTER
        })
        status = TextView(context).apply {
            textSize = 16f
            setTextColor(foreground)
            gravity = Gravity.CENTER
            setPadding(0, dp(12), 0, dp(5))
        }
        card.addView(status)
        partial = TextView(context).apply {
            textSize = 18f
            setTextColor(accent)
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(7), dp(4), dp(8))
            visibility = View.GONE
        }
        card.addView(partial)
        val buttons = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(0, dp(9), 0, 0)
        }
        val cancel = Button(context).apply {
            text = "Отмена"
            isAllCaps = false
            setTextColor(foreground)
            background = shape(Color.argb(35, Color.red(foreground), Color.green(foreground), Color.blue(foreground)), 16)
            setOnClickListener { close() }
        }
        ready = Button(context).apply {
            text = "Готово"
            isAllCaps = false
            setTextColor(Color.WHITE)
            background = shape(accent, 16)
            visibility = View.GONE
            setOnClickListener {
                isEnabled = false
                status?.text = "Обрабатываю сказанное…"
                partial?.visibility = View.GONE
                try {
                    speechService?.stop()
                } catch (e: Exception) {
                    fail("Не удалось завершить распознавание: ${e.localizedMessage ?: "ошибка"}")
                }
            }
        }
        buttons.addView(cancel, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginEnd = dp(6) })
        buttons.addView(ready, LinearLayout.LayoutParams(0, dp(48), 1f).apply { marginStart = dp(6) })
        card.addView(buttons)

        panel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(8), dp(10), dp(8))
            addView(card, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        }
        keyboardRoot.addView(panel, 0, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ))
    }

    override fun onPartialResult(hypothesis: String?) {
        val value = try { JSONObject(hypothesis ?: "").optString("partial", "").trim() } catch (_: Exception) { "" }
        if (value.isNotEmpty()) post {
            status?.text = "Слушаю тебя…"
            partial?.text = value
            partial?.visibility = View.VISIBLE
        }
    }

    override fun onResult(hypothesis: String?) = appendResult(hypothesis)

    override fun onFinalResult(hypothesis: String?) {
        appendResult(hypothesis)
        finishRecognition()
    }

    override fun onError(exception: Exception?) {
        post { fail("Ошибка распознавания: ${exception?.localizedMessage ?: "неизвестная ошибка"}") }
    }

    override fun onTimeout() = finishRecognition()

    private fun appendResult(json: String?) {
        val value = try { JSONObject(json ?: "").optString("text", "").trim() } catch (_: Exception) { "" }
        if (value.isNotEmpty()) {
            if (accumulatedText.isNotEmpty()) accumulatedText.append(' ')
            accumulatedText.append(value)
            post {
                partial?.text = accumulatedText.toString()
                partial?.visibility = View.VISIBLE
            }
        }
    }

    private fun finishRecognition() {
        if (closed) return
        val text = accumulatedText.toString().trim()
        post {
            if (text.isEmpty()) {
                fail("Речь не распознана. Попробуй ещё раз.")
            } else {
                val inserted = try { insertText(text) } catch (_: Exception) { false }
                if (!inserted) {
                    fail("Не удалось вставить текст. Поле ввода могло закрыться.")
                } else {
                    close()
                }
            }
        }
    }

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

    private fun fail(message: String) {
        if (closed) return
        Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        close()
    }

    fun close() {
        if (closed) return
        closed = true
        downloadConnection?.disconnect()
        try { speechService?.shutdown() } catch (_: Exception) {}
        speechService = null
        try { model?.close() } catch (_: Exception) {}
        model = null
        panel?.let { keyboardRoot.removeView(it) }
        panel = null
        savedViews.forEach { (view, visibility) -> view.visibility = visibility }
        savedViews.clear()
        status = null
        partial = null
        ready = null
        executor.shutdownNow()
    }

    private fun post(action: () -> Unit) {
        android.os.Handler(context.mainLooper).post {
            if (!closed) action()
        }
    }

    private fun dp(value: Int) = (value * context.resources.displayMetrics.density).toInt()
}