package com.jarvis.assistant.persona

import java.util.Locale

/** Language instructions and Android SpeechRecognizer locale for the selected speech language. */
object ReplyLanguage {

    /** One line for the model, given with every request. */
    fun instruction(speechLanguage: String): String = when (speechLanguage) {
        "hi" -> "The user may speak Hindi or Hinglish. Understand and answer naturally in Hindi."
        "en" -> "Understand and answer in English."
        else -> "Understand and answer naturally in Mexican Spanish (es-MX)."
    }

    /** BCP-47 locale requested from Android SpeechRecognizer. */
    fun recognizerTag(speechLanguage: String, phone: Locale = Locale.getDefault()): String = when (speechLanguage) {
        "hi" -> "hi-IN"
        "en" -> englishTag(phone)
        else -> "es-MX"
    }

    /** English for the phone's region where that is a common variant (India, UK...), otherwise US English. */
    fun englishTag(phone: Locale = Locale.getDefault()): String = when {
        phone.language == "en" && phone.country.isNotEmpty() -> "en-${phone.country}"
        phone.country == "IN" -> "en-IN"
        else -> "en-US"
    }
}
