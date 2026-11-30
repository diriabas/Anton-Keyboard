package com.diriabas.antonkeyboard

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.speech.RecognizerIntent
import android.widget.Toast

class VoiceRecognitionActivity : Activity() {

    private var voiceLanguage = "ru-RU"
    private var resultSent = false

    companion object {
        private const val REQUEST_RECORD_AUDIO = 1001
        private const val REQUEST_SPEECH_RECOGNITION = 1002

        private const val ACTION_VOICE_RESULT =
            "com.diriabas.antonkeyboard.VOICE_RESULT"
        private const val EXTRA_VOICE_TEXT = "voice_text"
        private const val EXTRA_VOICE_LANGUAGE = "voice_language"
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        voiceLanguage = intent.getStringExtra(EXTRA_VOICE_LANGUAGE)
            ?.takeIf { it == "ru-RU" || it == "en-US" }
            ?: "ru-RU"

        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(Manifest.permission.RECORD_AUDIO),
                REQUEST_RECORD_AUDIO
            )
        } else {
            launchSystemSpeechRecognition()
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)

        if (requestCode != REQUEST_RECORD_AUDIO) return

        if (grantResults.isNotEmpty() &&
            grantResults[0] == PackageManager.PERMISSION_GRANTED
        ) {
            launchSystemSpeechRecognition()
        } else {
            finishWithMessage("Для голосового ввода нужен доступ к микрофону.")
        }
    }

    @Suppress("DEPRECATION")
    private fun launchSystemSpeechRecognition() {
        if (isFinishing) return

        val recognitionIntent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(
                RecognizerIntent.EXTRA_LANGUAGE_MODEL,
                RecognizerIntent.LANGUAGE_MODEL_FREE_FORM
            )
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, voiceLanguage)
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, false)
            putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, false)
            putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3)
            putExtra(
                RecognizerIntent.EXTRA_PROMPT,
                if (voiceLanguage == "ru-RU") "Говорите..." else "Speak now..."
            )
        }

        try {
            startActivityForResult(
                recognitionIntent,
                REQUEST_SPEECH_RECOGNITION
            )
        } catch (_: ActivityNotFoundException) {
            finishWithMessage(
                "На устройстве нет приложения для голосового ввода. " +
                    "Проверь настройки голосового сервиса Android."
            )
        } catch (e: Exception) {
            finishWithMessage(
                "Не удалось запустить голосовой ввод: " +
                    (e.localizedMessage ?: "неизвестная ошибка")
            )
        }
    }

    @Deprecated("Deprecated in Android API, retained for broad device compatibility")
    override fun onActivityResult(
        requestCode: Int,
        resultCode: Int,
        data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)

        if (requestCode != REQUEST_SPEECH_RECOGNITION) return

        if (resultCode != RESULT_OK) {
            finish()
            return
        }

        val recognizedText = data
            ?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)
            ?.firstOrNull { it.isNotBlank() }
            ?.trim()

        if (recognizedText.isNullOrEmpty()) {
            finishWithMessage("Не удалось распознать речь. Попробуй ещё раз.")
        } else {
            sendResult(recognizedText)
            finish()
        }
    }

    private fun sendResult(recognizedText: String) {
        if (resultSent) return
        resultSent = true

        val resultIntent = Intent(ACTION_VOICE_RESULT).apply {
            setPackage(packageName)
            putExtra(EXTRA_VOICE_TEXT, recognizedText)
        }
        sendBroadcast(resultIntent)
    }

    private fun finishWithMessage(message: String) {
        if (isFinishing) return
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }
}
