package com.shadow.agent.invocation

import android.content.Intent
import android.os.Bundle
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import com.shadow.agent.safety.InternalLaunchTokens

/**
 * System default-assistant registration (v1.5.3). OS-triggered
 * only: no always-on mic, no background work. When the user picks
 * Nova as default assistant and invokes it (power hold / home
 * long-press / corner swipe), the session opens the translucent
 * Mini Orb sheet over the current app.
 */
class NovaVoiceInteractionService : VoiceInteractionService()

class NovaVoiceInteractionSessionService :
    VoiceInteractionSessionService() {

    override fun onNewSession(args: Bundle?): VoiceInteractionSession =
        NovaVoiceInteractionSession(this)
}

class NovaVoiceInteractionSession(
    private val service: NovaVoiceInteractionSessionService
) : VoiceInteractionSession(service) {

    override fun onShow(args: Bundle?, showFlags: Int) {
        super.onShow(args, showFlags)
        runCatching {
            val intent = Intent(
                service, NovaAssistActivity::class.java
            ).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            ).putExtra(
                // One-time internal token (v1.5.22): our own
                // session launching the exported assist sheet.
                InternalLaunchTokens.EXTRA_TOKEN,
                InternalLaunchTokens.mint()
            )
            service.startActivity(intent)
        }
        hide()
    }
}

/**
 * Minimal recognition-service stub some OEMs require before they
 * list Nova under Default digital assistant app. Nova's real
 * speech path is Gemini Live; this stub never fakes results and
 * reports an honest client error if something binds it directly.
 */
class NovaRecognitionService : RecognitionService() {

    override fun onStartListening(
        recognizerIntent: Intent?,
        listener: Callback?
    ) {
        runCatching {
            listener?.error(SpeechRecognizer.ERROR_CLIENT)
        }
    }

    override fun onCancel(listener: Callback?) = Unit

    override fun onStopListening(listener: Callback?) = Unit
}
