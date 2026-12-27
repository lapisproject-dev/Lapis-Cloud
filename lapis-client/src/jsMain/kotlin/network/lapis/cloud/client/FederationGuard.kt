package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.Button
import io.kvision.html.Div
import io.kvision.html.div
import io.kvision.i18n.gettext
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.shared.rpc.FederationRefusalCode
import network.lapis.cloud.shared.rpc.FederationRefusalException
import network.lapis.cloud.shared.rpc.StepUpRequiredException

private const val MESSAGE_FOCUS_DELAY_MS = 50

/**
 * V1.9.403: the place of an error right where the action was (a row, a form). The element is mounted empty, so a screen reader announces
 * its changes, and it takes the focus when an error appears.
 */
internal class FederationMessage(
    private val box: Div,
) {
    fun show(text: String) {
        box.content = text
        window.setTimeout({ box.getElement()?.focus() }, MESSAGE_FOCUS_DELAY_MS)
    }

    fun clear() {
        box.content = ""
    }
}

internal fun Container.federationMessage(): FederationMessage =
    FederationMessage(
        div(className = "text-danger small federation-message") {
            setAttribute("role", "alert")
            setAttribute("tabindex", "-1")
        },
    )

/**
 * Runs a federation RPC. A missing password confirmation and a typed refusal are shown in [target] (no toast); everything else goes the
 * normal way of [guarded]. `null` when the call failed.
 */
internal suspend fun <T> federationGuarded(
    target: FederationMessage,
    block: suspend () -> T,
): T? {
    target.clear()
    return try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (e: StepUpRequiredException) {
        target.show(gettext("Die Passwort-Bestätigung ist abgelaufen oder fehlt. Bitte bestätigen Sie die Aktion erneut."))
        null
    } catch (e: FederationRefusalException) {
        val code = FederationRefusalCode.entries.firstOrNull { it.name == e.code }
        target.show(
            code?.let { federationRefusalText(it) } ?: gettext("Die Aktion wurde abgelehnt. Bitte aktualisieren Sie die Ansicht."),
        )
        null
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        handleGuardedFailure(e)
        ClientVersionWatcher.notifyRpcFailure()
        null
    }
}

/** V1.9.403: whether this account can confirm with a password at all (Q4). */
internal fun stepUpUsable(): Boolean = AppState.session?.stepUpAvailable != false

/**
 * A button for a consequential action: without a possible password confirmation it stays focusable but is marked `aria-disabled` and does
 * nothing; otherwise [onConfirmNeeded] runs.
 */
internal fun Button.onConsequentialClick(onConfirmNeeded: () -> Unit) {
    if (!stepUpUsable()) {
        setAttribute("aria-disabled", "true")
        addCssClass("disabled")
    }
    onClick { if (stepUpUsable()) onConfirmNeeded() }
}
