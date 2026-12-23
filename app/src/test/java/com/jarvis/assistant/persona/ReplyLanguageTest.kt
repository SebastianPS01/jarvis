package com.jarvis.assistant.persona

import com.jarvis.assistant.service.JarvisService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class ReplyLanguageTest {

    @Test
    fun englishIsAskedForByNameWhateverThePhoneLanguage() {
        assertEquals("en-IN", ReplyLanguage.recognizerTag("en", Locale("hi", "IN")))
        assertEquals("en-GB", ReplyLanguage.recognizerTag("en", Locale.UK))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("de", "DE")))
        assertEquals("en-US", ReplyLanguage.recognizerTag("en", Locale("en")))
    }

    @Test
    fun hindiModeListensInHindi() {
        assertEquals("hi-IN", ReplyLanguage.recognizerTag("hi", Locale.US))
    }

    @Test
    fun chatPromptFollowsTheSelectedSpeechLanguage() {
        val spanish = JarvisService.chatPrompt("es-MX")
        val english = JarvisService.chatPrompt("en")
        val hindi = JarvisService.chatPrompt("hi")

        assertTrue(spanish.contains("Mexican Spanish (es-MX)"))
        assertTrue(spanish.contains("You are Yuki"))
        assertTrue(spanish.contains("only Sebastián"))
        assertFalse(spanish.contains("You are Jarvis"))
        assertEquals("es-MX", ReplyLanguage.recognizerTag("es-MX", Locale.US))
        assertFalse(spanish.contains("Always answer in English"))

        assertTrue(english.contains("Understand and answer in English."))
        assertTrue(hindi.contains("Understand and answer naturally in Hindi."))
    }
}
