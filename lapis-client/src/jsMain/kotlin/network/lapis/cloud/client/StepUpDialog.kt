package network.lapis.cloud.client

import io.kvision.form.text.Password
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.StepUpPurpose

/**
 * V1.9.388 -- asks the administrator for the own password before an action that gives access to ALL data of the organization (backup export,
 * restore) or (V1.9.403) before a consequential federation action. [onConfirmed] runs right after the server accepted the password: the confirmation is valid for 120 seconds and for ONE action, so
 * the caller must start that action immediately. The password is cleared from the field as soon as it was sent and never kept.
 */
fun stepUpDialog(
    purpose: StepUpPurpose,
    // V1.9.403: what the confirmation is about (a key id, a URI, a relationship id); only for the purposes that need it.
    subject: String? = null,
    // V1.9.403: the sentence above the password field; the default is the backup one.
    message: String = tr("Diese Aktion gibt Zugriff auf sämtliche Daten der Organisation. Bitte bestätigen Sie sie mit Ihrem Passwort."),
    onConfirmed: () -> Unit,
) {
    val modal = Modal(caption = tr("Passwort bestätigen"))
    modal.div(message)
    val password = Password(label = tr("Passwort"))
    password.setAttribute("autocomplete", "current-password")
    modal.add(password)
    val error = modal.div("") { addCssClasses("text-danger small mt-1") }
    error.setAttribute("role", "alert")

    val confirm = Button(tr("Bestätigen"), style = ButtonStyle.PRIMARY)
    confirm.onClick {
        val typed = password.value.orEmpty()
        if (typed.isEmpty()) {
            error.content = tr("Bitte geben Sie Ihr Passwort ein.")
            return@onClick
        }
        confirm.disabled = true
        error.content = ""
        AppScope.launch {
            val result = StepUpHttp.confirm(password = typed, purpose = purpose, subject = subject)
            password.value = ""
            when (result) {
                StepUpResult.Confirmed -> {
                    modal.hide()
                    onConfirmed()
                }
                else -> {
                    error.content = stepUpErrorText(result)
                    confirm.disabled = false
                }
            }
        }
    }
    modal.addButton(newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } })
    modal.addButton(confirm)
    modal.show()
}

/** V1.9.403: neutral -- the confirmation protects the backup AND the federation administration. */
internal fun stepUpUnavailableText(): String =
    tr("Für Ihr Konto ist keine Passwort-Bestätigung möglich. Folgenreiche Verwaltungsfunktionen stehen deshalb nicht zur Verfügung.")

internal fun stepUpErrorText(result: StepUpResult): String =
    when (result) {
        StepUpResult.WrongPassword -> tr("Das Passwort ist nicht korrekt.")
        StepUpResult.Locked -> tr("Zu viele Fehlversuche. Bitte versuchen Sie es in 15 Minuten erneut.")
        StepUpResult.Unavailable ->
            stepUpUnavailableText()
        else -> tr("Die Bestätigung ist fehlgeschlagen. Bitte versuchen Sie es erneut.")
    }
