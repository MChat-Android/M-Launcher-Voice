package com.m.launchervoice

import android.content.Context
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * Text-to-speech controller for Standard mode.
 * Indonesian is preferred; the device language is used when Indonesian
 * is unavailable in the installed speech engine.
 */
class StandardSpeechOutput(
    context: Context,
    private val onStatusChanged: (ready: Boolean, languageLabel: String) -> Unit
) : TextToSpeech.OnInitListener {

    private val engine = TextToSpeech(context.applicationContext, this)
    private var isReady = false
    private var pendingMessage: String? = null

    override fun onInit(status: Int) {
        if (status != TextToSpeech.SUCCESS) {
            onStatusChanged(false, "Mesin suara perangkat gagal dijalankan")
            return
        }

        val indonesian = Locale("id", "ID")
        val deviceLanguage = Locale.getDefault()
        val selectedLocale = listOf(indonesian, deviceLanguage)
            .distinct()
            .firstOrNull { locale ->
                engine.isLanguageAvailable(locale) >= TextToSpeech.LANG_AVAILABLE
            }

        if (selectedLocale == null) {
            onStatusChanged(
                false,
                "Bahasa Indonesia dan bahasa perangkat belum tersedia di mesin TTS"
            )
            return
        }

        val languageResult = engine.setLanguage(selectedLocale)
        isReady = languageResult >= TextToSpeech.LANG_AVAILABLE
        val languageLabel = if (selectedLocale.language == "id") {
            "Indonesia"
        } else {
            selectedLocale.getDisplayLanguage(selectedLocale)
        }

        onStatusChanged(
            isReady,
            if (isReady) languageLabel else "Bahasa suara tidak dapat diaktifkan"
        )

        if (isReady) {
            pendingMessage?.let { message ->
                pendingMessage = null
                speakNow(message)
            }
        }
    }

    fun speak(message: String) {
        if (isReady) {
            speakNow(message)
        } else {
            // Keep the most recent reply until the TTS engine finishes initializing.
            pendingMessage = message
        }
    }

    private fun speakNow(message: String) {
        engine.speak(
            message,
            TextToSpeech.QUEUE_FLUSH,
            null,
            "m_asisten_reply"
        )
    }

    fun shutdown() {
        isReady = false
        pendingMessage = null
        engine.shutdown()
    }
}
