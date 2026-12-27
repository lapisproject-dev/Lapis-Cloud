package network.lapis.cloud.client

import io.kvision.html.Button
import io.kvision.i18n.gettext
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.shared.rpc.FormRefusalCode
import network.lapis.cloud.shared.rpc.FormRefusalException
import network.lapis.cloud.shared.rpc.FormRefusalField
import org.w3c.dom.HTMLElement

/*
 * V1.9.397 -- the client side of the typed form refusals (`FormRefusalException`): one translated sentence per code, and the one place that
 * puts such a sentence at the field, the row or the form's alert. See docs/architecture/typed-conflict-errors.adoc.
 */

/** The sentence of a refusal code. Exhaustive: a new code does not compile without a text. */
internal fun refusalText(code: FormRefusalCode): String =
    when (code) {
        FormRefusalCode.PROTOCOL_FINALIZED ->
            gettext("Das Protokoll ist fertiggestellt. Der Tagesordnungspunkt kann nicht mehr entfernt werden.")
        FormRefusalCode.AGENDA_ITEM_HAS_CONTENT ->
            gettext("Zu diesem Punkt gibt es schon Inhalte oder die Sitzung wurde eröffnet. Er kann nicht entfernt werden.")
        FormRefusalCode.AGENDA_OTHER_LOCKED ->
            gettext("Der Punkt „Sonstiges“ kann nach der Einladung nicht mehr geändert werden.")
        FormRefusalCode.PREVIOUS_MEETING_NOT_ELIGIBLE ->
            gettext("Diese Sitzung kann nicht die vorige Sitzung sein. Bitte wählen Sie neu.")
        FormRefusalCode.NEXT_MEETING_NOT_AFTER -> gettext("Die nächste Sitzung muss nach dieser Sitzung liegen.")
        FormRefusalCode.VOTE_ALREADY_EXISTS ->
            gettext("Zu diesem Antrag gibt es bereits eine offene oder abgeschlossene Abstimmung.")
        FormRefusalCode.ATTENDANCE_NOT_ELIGIBLE -> gettext("Dieses Mitglied ist für diese Sitzung nicht teilnahmeberechtigt.")
        FormRefusalCode.ATTENDANCE_GUEST_NOT_ACTIVE -> gettext("Als Gast können nur aktive Mitglieder erfasst werden.")
        FormRefusalCode.END_BEFORE_START -> gettext("Das Ende des Zugangs darf nicht vor dem Beginn liegen.")
        FormRefusalCode.TOO_LONG -> gettext("Ein Zugang gilt höchstens zwölf Monate.")
        FormRefusalCode.START_IN_PAST -> gettext("Das Ende des Zugangs muss in der Zukunft liegen.")
        FormRefusalCode.LEGACY_DECISION_MISSING -> gettext("Bitte entscheiden Sie bei jedem markierten Spender.")
        FormRefusalCode.TOO_LARGE -> gettext("Die Auswahl ist zu groß.")
    }

/** Code and field of [e]; `null` when this client does not know the code (an older tab after a server update). */
internal fun parseRefusal(e: FormRefusalException): Pair<FormRefusalCode, FormRefusalField?>? {
    val code = FormRefusalCode.entries.firstOrNull { it.name == e.code } ?: return null
    return code to FormRefusalField.entries.firstOrNull { it.name == e.field }
}

/** The toast of a refusal outside a form (a button action); `false` when [e] is not a refusal this client knows. */
internal fun notifyRefusal(e: FormRefusalException): Boolean {
    val (code, _) = parseRefusal(e) ?: return false
    notifyError(refusalText(code))
    return true
}

/** [guarded] for a button action whose refusal has its own sentence (no form to put it in). */
suspend fun <T> guardedRefusable(block: suspend () -> T): T? =
    guarded {
        try {
            block()
        } catch (e: FormRefusalException) {
            if (!notifyRefusal(e)) throw e
            null
        }
    }

/**
 * Runs the server call of a form. A refusal this client knows is shown where it belongs: with a row, [rowFor] marks and focuses that row;
 * with a field, the sentence goes into the field's error slot (`aria-invalid`, focus) and the form alert stays empty; otherwise into the
 * form alert. No toast in any of these cases. Everything else (an unknown code included) goes the normal way of [guarded].
 */
suspend fun LapisForm.submitRefusable(
    button: Button,
    fieldFor: (FormRefusalField) -> LapisField?,
    rowFor: ((Int) -> HTMLElement?)? = null,
    block: suspend () -> Unit,
) {
    clearFormError()
    try {
        block()
    } catch (e: CancellationException) {
        throw e
    } catch (
        @Suppress("TooGenericExceptionCaught") e: Throwable,
    ) {
        val parsed = (e as? FormRefusalException)?.let { parseRefusal(it) }
        if (parsed == null) {
            handleGuardedFailure(e)
            ClientVersionWatcher.notifyRpcFailure()
            return
        }
        val (code, fieldName) = parsed
        val text = refusalText(code)
        val row = (e as FormRefusalException).row?.let { index -> rowFor?.invoke(index) }
        val field = fieldName?.let(fieldFor)
        when {
            row != null -> {
                showFormError(text)
                row.setAttribute("aria-invalid", "true")
                row.setAttribute("tabindex", "-1")
                row.focus()
            }
            field != null -> {
                // The button is disabled while the request runs; focusing the field moves on from it.
                field.showError(text)
                field.focus()
            }
            else -> showFormError(text)
        }
    }
}
