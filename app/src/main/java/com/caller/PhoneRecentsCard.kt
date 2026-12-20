package com.caller

import android.app.ActivityManager
import android.content.Context
import android.util.Log

/** The phone app's two screens. During a call they share one Recents card: the one that was in front last. */
internal enum class PhoneScreen { CALL, MAIN, BUBBLE }

/**
 * Whether a task of ours must be hidden from Recents while [front] holds the card; null = not a phone-screen task
 * (Messages, the widget), left alone. [baseClass] is the task's base class name, for the main screen also its launcher
 * alias.
 */
internal fun hiddenFromRecents(baseClass: String, front: PhoneScreen): Boolean? = when (baseClass) {
    "com.caller.CallActivity" -> front != PhoneScreen.CALL
    "com.caller.MainActivity", "com.caller.PhoneLauncherAlias" -> front != PhoneScreen.MAIN
    else -> null
}

// The OPPO bubble takes the place of the phone card until the overlay is detached.
private var requestedPhoneScreen = PhoneScreen.MAIN
private var bubbleOwnsCard = false

internal fun showPhoneRecentsCard(context: Context, front: PhoneScreen) {
    requestedPhoneScreen = front
    applyPhoneCard(context, if (bubbleOwnsCard) PhoneScreen.BUBBLE else front)
}

internal fun setBubbleCardOwner(context: Context, attached: Boolean) {
    if (bubbleOwnsCard == attached) return
    bubbleOwnsCard = attached
    applyPhoneCard(context, if (attached) PhoneScreen.BUBBLE else requestedPhoneScreen)
}

private fun applyPhoneCard(context: Context, front: PhoneScreen) {
    phoneRecentsFront = front
    runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.appTasks.forEach { task ->
            runCatching {
                val baseClass = task.taskInfo.baseIntent.component?.className.orEmpty()
                hiddenFromRecents(baseClass, front)?.let { task.setExcludeFromRecents(it) }
            }
        }
        Log.w(P2P_FORENSIC_TAG, "phone_recents_card front=$front taskCount=${am.appTasks.size}")
    }
}

/** The screen whose card was shown last (showPhoneRecentsCard); null until this process shows one. */
@Volatile internal var phoneRecentsFront: PhoneScreen? = null
    private set

/**
 * Whether a removed task of ours was the one holding the card, so the user may have swiped it. A task hidden from Recents
 * has no card: Android removes such a task itself when it sits behind the home screen (RecentTasks trims it), e.g. the
 * main screen while a call rings over the home screen. With no card shown yet (null) every task counts, as before.
 */
internal fun removedTaskHeldCard(baseClass: String, front: PhoneScreen?): Boolean =
    front == null || hiddenFromRecents(baseClass, front) != true

/** Closes the phone app's screens that are left after its one Recents card was swiped away. The process lives on. */
internal fun removePhoneTasks(context: Context) {
    runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        am.appTasks.forEach { task ->
            runCatching {
                val baseClass = task.taskInfo.baseIntent.component?.className.orEmpty()
                if (hiddenFromRecents(baseClass, PhoneScreen.CALL) != null) {
                    Log.w(P2P_FORENSIC_TAG, "phone_recents_card action=remove_after_swipe base=$baseClass")
                    task.finishAndRemoveTask()
                }
            }
        }
    }
}
