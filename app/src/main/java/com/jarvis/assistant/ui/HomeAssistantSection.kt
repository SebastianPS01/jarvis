package com.jarvis.assistant.ui

import android.content.Context
import android.view.LayoutInflater
import android.view.ViewGroup
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.google.android.material.textfield.TextInputEditText
import com.jarvis.assistant.R
import com.jarvis.assistant.Settings
import com.jarvis.assistant.agent.HaException
import com.jarvis.assistant.agent.HomeAssistantClient

/** The visible "Home Assistant" card in Settings: server address, long-lived token, save and test. */
object HomeAssistantSection {
    fun attach(context: Context, settings: Settings, parent: ViewGroup) {
        val view = LayoutInflater.from(context).inflate(R.layout.view_home_assistant_section, parent, false)
        parent.addView(view)
        val url = view.findViewById<TextInputEditText>(R.id.haUrl)
        val token = view.findViewById<TextInputEditText>(R.id.haToken)
        val status = view.findViewById<TextView>(R.id.haStatus)
        val save = view.findViewById<MaterialButton>(R.id.haSaveButton)
        val test = view.findViewById<MaterialButton>(R.id.haTestButton)
        url.setText(settings.haBaseUrl)
        token.setText(settings.haToken)
        status.text = if (settings.homeAssistantConfigured) {
            context.getString(R.string.ha_configured)
        } else {
            context.getString(R.string.ha_not_configured)
        }

        fun persist(): Boolean {
            val typedUrl = url.text?.toString().orEmpty().trim()
            val typedToken = token.text?.toString().orEmpty().trim()
            if (typedUrl.isEmpty() && typedToken.isEmpty()) {
                settings.haBaseUrl = ""
                settings.haToken = ""
                status.text = context.getString(R.string.ha_not_configured)
                return true
            }
            return try {
                settings.haBaseUrl = HomeAssistantClient.normalizeBase(typedUrl)
                settings.haToken = typedToken
                url.setText(settings.haBaseUrl)
                true
            } catch (e: HaException) {
                status.text = e.message
                false
            }
        }

        save.setOnClickListener {
            if (persist()) {
                status.text = if (settings.homeAssistantConfigured) {
                    context.getString(R.string.ha_saved)
                } else {
                    context.getString(R.string.ha_not_configured)
                }
            }
        }
        test.setOnClickListener {
            if (!persist()) return@setOnClickListener
            if (!settings.homeAssistantConfigured) {
                status.text = context.getString(R.string.ha_not_configured)
                return@setOnClickListener
            }
            test.isEnabled = false
            status.text = context.getString(R.string.ha_testing)
            val client = try {
                HomeAssistantClient(settings.haBaseUrl, settings.haToken)
            } catch (e: HaException) {
                status.text = e.message
                test.isEnabled = true
                return@setOnClickListener
            }
            Thread {
                val result = runCatching { client.test() }
                view.post {
                    test.isEnabled = true
                    status.text = result.getOrElse {
                        (it as? HaException)?.message ?: context.getString(R.string.ha_test_failed, it.message ?: "")
                    }
                }
            }.start()
        }
    }
}
