package com.caller

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.service.voice.VoiceInteractionService
import android.service.voice.VoiceInteractionSession
import android.service.voice.VoiceInteractionSessionService
import android.speech.RecognitionService
import android.speech.SpeechRecognizer
import androidx.core.content.ContextCompat

/**
 * Android keeps this running while the user has this app as the digital assistant, also when the app is closed, and lets it
 * use the microphone and open the assistant from there: that is what "Hey Phone" in other apps needs. From Android 12.
 */
class HeyPhoneService : VoiceInteractionService() {
    private var over = false

    private val screenChanges = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = HeyPhone.restart()
    }

    override fun onCreate() {
        super.onCreate()
        val filter = IntentFilter(Intent.ACTION_SCREEN_OFF).apply {
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        ContextCompat.registerReceiver(this, screenChanges, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun onReady() {
        super.onReady()
        // Android can still say "ready" to a service it has already ended.
        if (over) return
        // The assistant does not need what is on the screen.
        setDisabledShowContext(VoiceInteractionSession.SHOW_WITH_ASSIST or VoiceInteractionSession.SHOW_WITH_SCREENSHOT)
        HeyPhone.onService(this)
    }

    override fun onShutdown() {
        over = true
        HeyPhone.onService(null)
        super.onShutdown()
    }

    override fun onDestroy() {
        if (!over) HeyPhone.onService(null)
        over = true
        unregisterReceiver(screenChanges)
        super.onDestroy()
    }

    companion object {
        fun isActive(context: Context): Boolean = isActiveService(context, ComponentName(context, HeyPhoneService::class.java))
    }
}

/** The assistant was asked for, by "Hey Phone" or with the phone's assistant button or gesture: opens its screen. */
class HeyPhoneSessionService : VoiceInteractionSessionService() {
    override fun onNewSession(args: Bundle?): VoiceInteractionSession = object : VoiceInteractionSession(this) {
        override fun onCreate() {
            super.onCreate()
            setUiEnabled(false)
        }

        override fun onShow(args: Bundle?, showFlags: Int) {
            super.onShow(args, showFlags)
            context.startActivity(Intent(context, AssistantActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            // Not at once: Android is still showing the session.
            Handler(Looper.getMainLooper()).post { finish() }
        }
    }
}

/** Only because Android wants an assistant to name one. Nothing can reach it: the phone's own recognizer stays in use. */
class HeyPhoneRecognitionService : RecognitionService() {
    override fun onStartListening(recognizerIntent: Intent, listener: Callback) = listener.error(SpeechRecognizer.ERROR_CLIENT)

    override fun onCancel(listener: Callback) = Unit

    override fun onStopListening(listener: Callback) = Unit
}
