package com.macedonga.visor.phone

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.telecom.TelecomManager
import androidx.activity.ComponentActivity
import androidx.annotation.StringRes
import androidx.lifecycle.lifecycleScope
import com.macedonga.visor.R
import com.macedonga.visor.connection.PhoneCallControl
import com.macedonga.visor.log.EventLog
import com.macedonga.visor.settings.CallWhitelist
import com.macedonga.visor.ui.allows
import dagger.hilt.android.AndroidEntryPoint
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val ACTION_CALL = "com.macedonga.visor.action.CALL_PROMPT_CALL"
private const val ACTION_ALWAYS = "com.macedonga.visor.action.CALL_PROMPT_ALWAYS"
private const val ACTION_CANCEL = "com.macedonga.visor.action.CALL_PROMPT_CANCEL"
private const val EXTRA_NAME = "name"
private const val EXTRA_NUMBER = "number"
private const val EXTRA_WHATSAPP = "whatsapp"
private const val EXTRA_ROW = "whatsapp_row"

// One prompt at a time: a tag of its own, so it never meets the connection's notification, and one id under it.
private const val TAG = "call_prompt"
private const val PROMPT = 1

/**
 * The phone's side of a call to a contact the wearer has not allowed: the notification that asks them, for glasses
 * that show no card, and the call itself once it may go.
 *
 * One prompt is up at a time, under [TAG]: a new one replaces the old, actions and all. The buttons carry the number,
 * the name and the WhatsApp call to make, so a tap calls [PhoneCallControl] without looking the contact up again. The
 * tool returns as soon as the notification is up.
 */
@Singleton
class CallPrompt @Inject constructor(
    @ApplicationContext private val context: Context,
    private val whitelist: CallWhitelist,
    private val calls: PhoneCallControl,
    private val log: EventLog,
) {
    /**
     * Posts the ask, good for about two minutes, over any prompt still up. [row] is the WhatsApp call to make, for a
     * call asked on WhatsApp. Null when it is up; else why the phone will not show it, for the model.
     */
    fun show(number: ContactNumber, whatsApp: Boolean, row: Long?, always: Boolean, title: String, detail: String): String? {
        val manager = context.getSystemService(NotificationManager::class.java)
        // Also the answer for POST_NOTIFICATIONS: Android 13 turns the permission into this.
        if (!manager.areNotificationsEnabled()) {
            return "Visor may not post notifications, so the call could not be confirmed (allow Notifications in Visor, Settings > Phone access)"
        }
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL, context.getString(R.string.call_channel), NotificationManager.IMPORTANCE_HIGH),
        )
        if (manager.getNotificationChannel(CHANNEL)?.importance == NotificationManager.IMPORTANCE_NONE) {
            return "Visor's call notifications are off (turn them on in Visor's notification settings)"
        }
        val buttons = buildList {
            add(ACTION_CALL to R.string.confirm_call)
            if (always) add(ACTION_ALWAYS to R.string.confirm_always)
            add(ACTION_CANCEL to R.string.confirm_cancel)
        }
        val builder = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat_visor)
            .setContentTitle(title)
            .setContentText(detail)
            .setAutoCancel(true)
            .setTimeoutAfter(TIMEOUT_MS)
        buttons.forEach { (action, label) -> builder.addAction(button(action, label, number, whatsApp, row)) }
        manager.notify(TAG, PROMPT, builder.build())
        return null
    }

    /** Runs what the wearer tapped: Cancel drops it, Always allow writes [name] down first, and the others call. */
    fun answer(action: String, name: String, number: String, whatsApp: Boolean, row: Long?) {
        when (action) {
            ACTION_CANCEL -> log.add("Phone: the wearer cancelled the call to ${who(name)}")
            ACTION_CALL, ACTION_ALWAYS -> {
                // A tap can come long after the tool ran, and the wearer may have taken the permission away since.
                if (!whatsApp && !context.allows(Manifest.permission.CALL_PHONE)) {
                    log.add("Phone: could not call ${who(name)}: Visor may not place calls")
                } else {
                    place(name, number, whatsApp, row, always = action == ACTION_ALWAYS)
                }
            }
        }
    }

    /** The WhatsApp call to make for [number], looked up on IO for the card or the prompt to carry: null when there is none. */
    suspend fun whatsAppRow(number: String): Long? = calls.whatsAppRow(number)

    /** Calls [number] now, for the contact [name]. Null when it started, else why not. */
    fun place(name: String, number: String, whatsApp: Boolean, row: Long?, always: Boolean = false): String? {
        if (always) {
            whitelist.add(name)
            log.add("Phone: ${who(name)} will be called without asking from then on")
        }
        val why = when {
            // A call may have started between the prompt going up and the tap.
            inCall() -> "a call is already under way on the phone"
            !whatsApp -> calls.call(number)
            row != null -> calls.whatsAppRowCall(row)
            else -> calls.whatsAppCall(number)
        }
        log.add("Phone: ${if (why == null) "calling" else "could not call"} ${who(name)}${if (whatsApp) " on WhatsApp" else ""}${why?.let { ": $it" }.orEmpty()}")
        return why
    }

    private fun button(action: String, @StringRes label: Int, number: ContactNumber, whatsApp: Boolean, row: Long?): Notification.Action {
        val intent = Intent(context, CallPromptActivity::class.java)
            .setAction(action)
            // Started from outside any activity: it brings its own task, which it finishes at once.
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            .putExtra(EXTRA_NAME, number.name)
            .putExtra(EXTRA_NUMBER, number.number)
            .putExtra(EXTRA_WHATSAPP, whatsApp)
            .putExtra(EXTRA_ROW, row ?: -1L)
        // A request code of its own for each button: the one prompt is replaced with its actions, so they need no more.
        val pending = PendingIntent.getActivity(
            context, requestCode(action), intent, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Action.Builder(null, context.getString(label), pending).build()
    }

    @SuppressLint("MissingPermission") // checked with allows()
    private fun inCall(): Boolean = context.allows(Manifest.permission.READ_PHONE_STATE) &&
        runCatching { context.getSystemService(TelecomManager::class.java)?.isInCall == true }.getOrDefault(false)

    /** [name], or the plainest word for a contact whose name the phone does not have: never the number. */
    private fun who(name: String): String = name.ifEmpty { "a contact" }

    private companion object {
        const val CHANNEL = "calls"
        const val TIMEOUT_MS = 2 * 60_000L

        fun requestCode(action: String): Int = when (action) {
            ACTION_CALL -> 0
            ACTION_ALWAYS -> 1
            else -> 2
        }
    }
}

/**
 * Runs the button the wearer tapped on a [CallPrompt]'s notification, with no screen of its own, and finishes at once.
 * An activity rather than a receiver because Android 12 forbids a notification's action from starting an activity
 * through a receiver: the WhatsApp call is an activity of its own, and a trampoline is refused.
 */
@AndroidEntryPoint
class CallPromptActivity : ComponentActivity() {
    @Inject lateinit var prompt: CallPrompt

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val asked = intent
        getSystemService(NotificationManager::class.java)?.cancel(TAG, PROMPT)
        lifecycleScope.launch {
            // The phone's SIM fallback reads the call log, so the call is placed off the main thread.
            withContext(Dispatchers.IO) {
                prompt.answer(
                    asked.action.orEmpty(),
                    asked.getStringExtra(EXTRA_NAME).orEmpty(),
                    asked.getStringExtra(EXTRA_NUMBER).orEmpty(),
                    asked.getBooleanExtra(EXTRA_WHATSAPP, false),
                    asked.getLongExtra(EXTRA_ROW, -1L).takeIf { it >= 0 },
                )
            }
            finish()
        }
    }
}
