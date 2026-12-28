package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.modal.ModalSize
import kotlinx.coroutines.CancellationException
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.rpc.FiscalYearStateChangedException
import network.lapis.cloud.shared.rpc.JournalEntryAlreadyReversedException

/** V1.9.404: length rule of the free-text reason of a [reasonFormDialog]. */
internal data class ReasonSpec(
    val min: Int = 10,
    val max: Int = 1000,
    val required: Boolean = true,
)

/** V1.9.404: an extra field above the reason. */
internal sealed interface ReasonFormField {
    data class Date(
        val id: String,
        val label: String,
        val min: LocalDate?,
        val max: LocalDate?,
        val value: LocalDate?,
        val hint: String? = null,
    ) : ReasonFormField
}

/** V1.9.404: the person has to type [expected] before the confirm button works (the only disabled state of this dialog). */
internal data class TypedConfirmation(
    val expected: String,
)

/** V1.9.404: what the dialog does after [reasonFormDialog]'s `onSubmit`. */
internal sealed interface ReasonFormOutcome {
    data object Done : ReasonFormOutcome

    /** The dialog stays, every input is kept, [errorText] appears in it. */
    data class StayOpen(
        val errorText: String,
    ) : ReasonFormOutcome

    /** The data behind the dialog is outdated: close it and reload. */
    data object CloseAndReload : ReasonFormOutcome
}

internal class ReasonFormValues(
    val reason: String?,
    val dates: Map<String, LocalDate>,
    val typed: String,
)

internal enum class DialogFocus { CANCEL, FIRST_FIELD }

/**
 * V1.9.404 -- a modal with fields that STAYS OPEN while the server call runs. The confirm button is never disabled because of an invalid
 * field: a click reports the error at the field and focuses it. A refusal of the server appears in the modal (`role="alert"`).
 */
internal fun reasonFormDialog(
    title: String,
    body: String,
    confirmLabel: String,
    confirmStyle: ButtonStyle,
    initialFocus: DialogFocus,
    reason: ReasonSpec?,
    dangerNote: String? = null,
    reasonLabel: String = tr("Begründung"),
    extraFields: List<ReasonFormField> = emptyList(),
    typedConfirmation: TypedConfirmation? = null,
    initialReason: String? = null,
    initialError: String? = null,
    content: (Container) -> Unit = {},
    size: ModalSize? = null,
    onReload: () -> Unit = {},
    onSubmit: suspend (ReasonFormValues) -> ReasonFormOutcome,
) {
    val modal = Modal(caption = title, size = size)
    modal.div(body)
    dangerNote?.let { modal.div(it) { addCssClasses("fw-bold text-danger") } }
    content(modal)

    val form = modal.lapisForm()
    val dateFields =
        extraFields.filterIsInstance<ReasonFormField.Date>().map { spec ->
            spec.id to
                form.localDateField(
                    label = spec.label,
                    value = spec.value,
                    required = true,
                    min = spec.min,
                    max = spec.max,
                    extraHint = spec.hint,
                    rule = { date ->
                        if ((spec.min != null && date < spec.min) || (spec.max != null && date > spec.max)) {
                            FieldCheck.Invalid(
                                gettext(
                                    "Bitte wählen Sie ein Datum von %1 bis %2.",
                                    spec.min?.let { formatDate(it) }.orEmpty(),
                                    spec.max?.let { formatDate(it) }.orEmpty(),
                                ),
                            )
                        } else {
                            FieldCheck.Ok
                        }
                    },
                )
        }
    val reasonField =
        reason?.let { spec ->
            form.textAreaField(
                label = reasonLabel,
                rows = 3,
                value = initialReason,
                required = spec.required,
                hint =
                    if (spec.required) {
                        gettext("%1 bis %2 Zeichen.", spec.min, spec.max)
                    } else {
                        gettext("Höchstens %1 Zeichen.", spec.max)
                    },
                rule = { value ->
                    if (value.isBlank() && !spec.required) {
                        FieldCheck.Ok
                    } else {
                        FormRules.reasonText(value = value, min = spec.min, max = spec.max)
                    }
                },
            )
        }
    // Deliberately no aria-live: a counter announced on every keystroke is noise; it is read with the field (aria-describedby).
    val counter =
        reason?.let { spec ->
            modal.div("${initialReason.orEmpty().trim().length}/${spec.max}") { addCssClasses("text-muted small text-end") }
        }
    counter?.let { slot ->
        val counterId = "lapis-reason-counter-${++reasonDialogCounter}"
        slot.id = counterId
        reasonField?.control?.input?.setAttribute("aria-describedby", counterId)
    }
    val typedField =
        typedConfirmation?.let { spec ->
            modal.div(gettext("Geben Sie zum Bestätigen die Jahreszahl %1 ein.", spec.expected))
            form.textField(label = tr("Jahreszahl"), required = false)
        }
    form.finish()

    val error = modal.div("") { addCssClasses("alert alert-danger small mt-2 mb-0") }
    error.setAttribute("role", "alert")

    fun showError(text: String?) {
        error.content = sanitizeUntrustedI18nText(text.orEmpty())
        if (text == null) error.hide() else error.show()
    }
    showError(initialError)

    val cancelButton = newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } }
    val confirmButton = confirmButtonOf(null, confirmLabel, confirmStyle)

    fun typedMismatch(): Boolean = typedConfirmation != null && typedField?.value?.trim() != typedConfirmation.expected

    confirmButton.disabled = typedMismatch()
    typedField?.control?.let { control ->
        (control as io.kvision.form.text.Text).subscribe { confirmButton.disabled = typedMismatch() }
    }
    reasonField?.control?.let { control ->
        (control as io.kvision.form.text.TextArea).subscribe { value ->
            counter?.content = "${value.orEmpty().trim().length}/${reason.max}"
        }
    }
    confirmButton.onClick {
        if (typedMismatch() || !form.validateAndReport()) return@onClick
        showError(null)
        val dates = dateFields.mapNotNull { (id, field) -> field.localDateOrNull()?.let { id to it } }.toMap()
        val values =
            ReasonFormValues(
                reason = reasonField?.value?.trim()?.takeIf { it.isNotEmpty() },
                dates = dates,
                typed = typedField?.value?.trim().orEmpty(),
            )
        runGuardedAction(button = confirmButton, restoreDisabled = { typedMismatch() }) {
            when (val outcome = onSubmit(values)) {
                ReasonFormOutcome.Done -> modal.hide()
                ReasonFormOutcome.CloseAndReload -> {
                    modal.hide()
                    onReload()
                }
                is ReasonFormOutcome.StayOpen -> showError(outcome.errorText)
            }
        }
    }
    modal.addButton(cancelButton)
    modal.addButton(confirmButton)
    val focusTarget: () -> Unit = {
        if (initialFocus == DialogFocus.CANCEL) {
            cancelButton.getElement()?.focus()
        } else {
            (dateFields.firstOrNull()?.second ?: reasonField ?: typedField)?.focus()
        }
    }
    modal.addAfterInsertHook { vnode ->
        (vnode.elm as? org.w3c.dom.HTMLElement)?.addEventListener("shown.bs.modal", { focusTarget() })
        kotlinx.browser.window.setTimeout({ focusTarget() }, 0)
    }
    modal.show()
}

private var reasonDialogCounter = 0

/**
 * V1.9.404: runs the server call of a [reasonFormDialog]. An outdated state closes and reloads (with the typed text as a toast), an
 * expired session takes the usual way, everything else stays in the dialog. [badRequestText] replaces the generic text of a
 * `BadRequestException`.
 */
internal suspend fun reasonFormCall(
    badRequestText: String? = null,
    block: suspend () -> Unit,
): ReasonFormOutcome =
    try {
        block()
        ReasonFormOutcome.Done
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        ClientVersionWatcher.notifyRpcFailure()
        when {
            e is FiscalYearStateChangedException || e is JournalEntryAlreadyReversedException -> {
                handleGuardedFailure(e)
                ReasonFormOutcome.CloseAndReload
            }
            else -> {
                val text = dialogErrorText(e, badRequestText)
                if (text == null) {
                    handleGuardedFailure(e)
                    ReasonFormOutcome.Done
                } else {
                    ReasonFormOutcome.StayOpen(text)
                }
            }
        }
    }

/** The text of a failure inside a dialog; `null` = the global handling (session expired) takes over. */
internal fun dialogErrorText(
    e: Throwable,
    badRequestText: String? = null,
): String? =
    typedRefusalText(e) ?: when (e) {
        is network.lapis.cloud.shared.rpc.UnauthenticatedException -> null
        is network.lapis.cloud.shared.rpc.ForbiddenException -> tr("Keine Berechtigung für diese Aktion.")
        is network.lapis.cloud.shared.rpc.BadRequestException -> badRequestText ?: tr("Die Angaben wurden nicht angenommen.")
        else -> tr("Die Aktion ist fehlgeschlagen. Bitte versuchen Sie es erneut.")
    }
