@file:OptIn(KitInternal::class)

package com.macedonga.visor.phone

import android.content.Context
import com.macedonga.visor.R
import com.macedonga.visor.core.assistant.HandsetDone
import com.macedonga.visor.core.connection.GlassesConnection
import com.macedonga.visor.core.connection.isDisplayBuild
import com.macedonga.visor.dat.ToolkitSession
import com.macedonga.visor.kit.protocol.KitInternal
import com.macedonga.visor.kit.protocol.Layout
import com.macedonga.visor.kit.protocol.LayoutAlign
import com.macedonga.visor.kit.protocol.LayoutStyle
import com.macedonga.visor.log.EventLog
import com.macedonga.visor.settings.ConfirmOnDisplay
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Provider
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** What the wearer answered on the card that asks before calling a contact who is not on the whitelist. */
sealed interface CallAnswer {
    /** The call may go. */
    data object Go : CallAnswer

    /** The call may go, and this contact is not to be asked about again. */
    data object Always : CallAnswer

    /** The call does not go, and [done] says why, for the model. */
    data class Refused(val done: HandsetDone) : CallAnswer
}

/**
 * Asks on the Display before the assistant calls or texts someone, when the wearer chose that (#106), and always before
 * a call to a contact they have not allowed.
 */
@Singleton
class DisplayConfirm @Inject constructor(
    @ApplicationContext private val context: Context,
    private val choice: ConfirmOnDisplay,
    private val toolkit: Provider<ToolkitSession>,
    private val glasses: Provider<GlassesConnection>,
    private val cards: DisplayCards,
    private val log: EventLog,
) {
    /** Whether these glasses show cards at all: the wearer's choice says nothing about that. */
    val hasDisplay: Boolean get() = isDisplayBuild(glasses.get().state.value.info?.build)

    /** One card at a time: two asks up together would each take the same tap. */
    private val lock = Mutex()

    /** Counts the cards, so that each has button ids of its own. */
    private val sequence = AtomicInteger(0)

    /**
     * Null when the call or text may go: the wearer tapped [go], or confirming is off or the glasses have no display.
     * Otherwise what the model is told instead.
     */
    suspend fun ask(title: String, detail: String, go: String, subject: String): HandsetDone? {
        if (!choice.on.value || !hasDisplay) return null
        val shown = show(title, detail, go, always = null)
        log.add("Phone: ${shown.word()} \"${who(subject)}\" on the Display")
        return when (shown) {
            is Shown.Tapped -> when (shown.button) {
                Button.GO -> null
                else -> HandsetDone("The wearer cancelled it on the Display. Say only that, in a few words.", subject = subject, asked = true)
            }
            Shown.NoAnswer ->
                HandsetDone("The wearer did not confirm it on the Display in time, so nothing went. Say so briefly.", subject = subject, asked = true)
            is Shown.Failed -> HandsetDone(
                "The confirm card could not show on the Display (${shown.why}), so nothing went. The wearer can turn off " +
                    "Confirm calls and texts on the Display in Visor's Meta AI settings.",
                failed = true, subject = subject,
            )
        }
    }

    /**
     * Asks on the Display before a call to a contact who is not on the whitelist, whatever the wearer chose for
     * Confirm calls and texts on the Display. [always] puts the third button up: a name of several lines cannot be
     * written to the whitelist, so there it would do nothing.
     */
    suspend fun askCall(title: String, detail: String, always: Boolean, subject: String): CallAnswer {
        val go = context.getString(R.string.confirm_call)
        val shown = show(title, detail, go, always = if (always) context.getString(R.string.confirm_always) else null)
        log.add("Phone: ${shown.word()} \"${who(subject)}\" on the Display")
        return when (shown) {
            is Shown.Tapped -> when (shown.button) {
                Button.GO -> CallAnswer.Go
                Button.ALWAYS -> CallAnswer.Always
                Button.CANCEL -> CallAnswer.Refused(
                    HandsetDone("The wearer cancelled it on the Display. Say only that, in a few words.", subject = subject, asked = true),
                )
            }
            Shown.NoAnswer -> CallAnswer.Refused(
                HandsetDone(
                    "The wearer did not confirm the call on the Display in time, so nothing went. Say so briefly.",
                    subject = subject, asked = true,
                ),
            )
            is Shown.Failed -> CallAnswer.Refused(
                HandsetDone("The call card could not show on the Display (${shown.why}), so nothing went.", failed = true, subject = subject),
            )
        }
    }

    /** [subject], or a plain word for a contact the phone has no name for: the title may hold a number, which the log never does. */
    private fun who(subject: String): String = subject.ifEmpty { "a contact" }

    /** The button of a card the wearer tapped. */
    private enum class Button { GO, ALWAYS, CANCEL }

    /** What came of a card: a button tapped, no answer in time, or the card failing to show. */
    private sealed interface Shown {
        data class Tapped(val button: Button) : Shown
        data object NoAnswer : Shown

        /** [why] is the failure's kind, never its words, which may hold what the card was about. */
        data class Failed(val why: String) : Shown
    }

    /** The event log's word for what came of the card, in the form the log has kept since #106. */
    private fun Shown.word(): String = when (this) {
        is Shown.Tapped -> when (button) {
            Button.GO -> "confirmed"
            Button.ALWAYS -> "always allowed"
            Button.CANCEL -> "cancelled"
        }
        else -> "no answer to"
    }

    /**
     * Shows the card and waits for a tap of one of its own buttons. Each card's ids are new, so a tap left over from the
     * card before it cannot pass for this one's.
     */
    private suspend fun show(title: String, detail: String, go: String, always: String?): Shown = lock.withLock {
        val card = sequence.incrementAndGet()
        val goId = "go-$card"
        val alwaysId = "always-$card"
        val cancelId = "cancel-$card"
        val screen = Layout {
            padding = 48
            gap = 16
            text(title) { style = LayoutStyle.HEADING; maxLines = 2 }
            text(detail) { style = LayoutStyle.BODY; maxLines = 6 }
            buttons {
                align = LayoutAlign.CENTER
                button(cancelId, context.getString(R.string.confirm_cancel)) { style = LayoutStyle.SECONDARY }
                if (always != null) button(alwaysId, always) { style = LayoutStyle.SECONDARY }
                button(goId, go) { primary = true }
            }
        }
        // A calendar or weather card would hold the screen, and its end would take this one down.
        cards.dismiss()
        val session = toolkit.get()
        val tapped = try {
            withTimeoutOrNull(WAIT_MS) {
                coroutineScope {
                    // Listening before the card shows, so a quick tap is not missed.
                    val tap = async(start = CoroutineStart.UNDISPATCHED) {
                        session.clicks(APP).first { it.id == goId || it.id == alwaysId || it.id == cancelId }
                    }
                    session.show(APP, screen)
                    tap.await().id
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log.add("Phone: the confirm card did not show on the Display (${e.javaClass.simpleName})")
            return@withLock Shown.Failed(e.javaClass.simpleName)
        } finally {
            withContext(NonCancellable) { runCatching { session.close(APP) } }
        }
        when (tapped) {
            null -> Shown.NoAnswer
            goId -> Shown.Tapped(Button.GO)
            alwaysId -> Shown.Tapped(Button.ALWAYS)
            else -> Shown.Tapped(Button.CANCEL)
        }
    }

    private companion object {
        const val APP = "com.macedonga.visor"
        // Inside the glasses' wait for an answer, with time left for the model to speak after.
        const val WAIT_MS = 20_000L
    }
}
