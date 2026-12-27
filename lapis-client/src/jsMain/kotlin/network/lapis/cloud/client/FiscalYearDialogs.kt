package network.lapis.cloud.client

import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.table.row
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.FiscalYearClosePreviewDto
import network.lapis.cloud.shared.domain.FiscalYearRowDto
import network.lapis.cloud.shared.domain.StepUpPurpose
import network.lapis.cloud.shared.rpc.IFiscalYearCloseService
import network.lapis.cloud.shared.rpc.StepUpRequiredException

private fun previewLines(preview: FiscalYearClosePreviewDto): List<String> =
    listOfNotNull(
        gettext("Gebuchte Buchungen: %1", preview.postedCount),
        gettext("Entwürfe: %1", preview.draftCount),
        if (preview.unbalancedPostedCount > 0) {
            gettext("Nicht ausgeglichene Buchungen: %1", preview.unbalancedPostedCount)
        } else {
            null
        },
    )

internal fun openRequestCloseDialog(
    row: FiscalYearRowDto,
    onChanged: () -> Unit,
) {
    AppScope.launch {
        val preview = guarded { rpcService<IFiscalYearCloseService>().getFiscalYearClosePreview(row.year) } ?: return@launch
        reasonFormDialog(
            title = gettext("Abschluss %1 beantragen", row.year),
            body = tr("Eine zweite Person muss den Abschluss bestätigen. Bis dahin kann weiter gebucht werden."),
            confirmLabel = tr("Abschluss beantragen"),
            confirmStyle = ButtonStyle.PRIMARY,
            initialFocus = DialogFocus.FIRST_FIELD,
            reason = ReasonSpec(min = 1, max = 1000, required = false),
            reasonLabel = tr("Notiz"),
            content = { host -> previewLines(preview).forEach { host.add(io.kvision.html.Div(it)) } },
            onReload = onChanged,
        ) { values ->
            reasonFormCall {
                rpcService<IFiscalYearCloseService>().requestFiscalYearClose(row.year, values.reason, row.version)
                notifySuccess(tr("Der Abschluss wurde beantragt."))
                onChanged()
            }
        }
    }
}

internal fun openConfirmCloseDialog(
    row: FiscalYearRowDto,
    onChanged: () -> Unit,
) {
    val version = row.version ?: return
    AppScope.launch {
        val preview = guarded { rpcService<IFiscalYearCloseService>().getFiscalYearClosePreview(row.year) } ?: return@launch
        reasonFormDialog(
            title = gettext("Abschluss %1 bestätigen", row.year),
            body = gettext("Das Geschäftsjahr %1 wird abgeschlossen.", row.year),
            dangerNote = tr("Danach sind keine Buchungen mit einem Datum in diesem Jahr mehr möglich. Entwürfe bleiben ungebucht."),
            confirmLabel = tr("Abschluss bestätigen"),
            confirmStyle = ButtonStyle.DANGER,
            initialFocus = DialogFocus.CANCEL,
            reason = null,
            content = { host ->
                val report =
                    host.reportTable(
                        caption = tr("Stand bei Antrag und jetzt"),
                        headers =
                            listOf(
                                TableHeader(title = tr("Wert")),
                                TableHeader(title = tr("Bei Antrag"), numeric = true),
                                TableHeader(title = tr("Jetzt"), numeric = true),
                            ),
                    )
                report.row {
                    textCell(tr("Gebuchte Buchungen"))
                    textCell(preview.requestedPostedCount?.toString() ?: "—")
                    textCell(preview.postedCount.toString())
                }
                report.row {
                    textCell(tr("Entwürfe"))
                    textCell(preview.requestedDraftCount?.toString() ?: "—")
                    textCell(preview.draftCount.toString())
                }
                if (preview.unbalancedPostedCount > 0) {
                    host.add(io.kvision.html.Div(gettext("Nicht ausgeglichene Buchungen: %1", preview.unbalancedPostedCount)))
                }
                if (preview.changedSinceRequest) {
                    host.add(
                        io.kvision.html.Div(
                            tr("Seit dem Antrag wurde gebucht. Bitte prüfen Sie die Zahlen."),
                            className = "alert alert-warning",
                        ),
                    )
                }
            },
            onReload = onChanged,
        ) {
            reasonFormCall {
                rpcService<IFiscalYearCloseService>().confirmFiscalYearClose(row.year, version)
                notifySuccess(tr("Das Geschäftsjahr wurde abgeschlossen."))
                onChanged()
            }
        }
    }
}

internal fun openRejectCloseDialog(
    row: FiscalYearRowDto,
    onChanged: () -> Unit,
) {
    val version = row.version ?: return
    reasonFormDialog(
        title = gettext("Antrag für %1 ablehnen", row.year),
        body = tr("Das Geschäftsjahr bleibt offen. Die Begründung steht im Verlauf."),
        confirmLabel = tr("Antrag ablehnen"),
        confirmStyle = ButtonStyle.DANGER,
        initialFocus = DialogFocus.FIRST_FIELD,
        reason = ReasonSpec(),
        onReload = onChanged,
    ) { values ->
        reasonFormCall {
            rpcService<IFiscalYearCloseService>().rejectFiscalYearClose(row.year, values.reason.orEmpty(), version)
            notifySuccess(tr("Der Antrag wurde abgelehnt."))
            onChanged()
        }
    }
}

internal fun openWithdrawCloseDialog(
    row: FiscalYearRowDto,
    onChanged: () -> Unit,
) {
    val version = row.version ?: return
    confirmDialog(
        title = gettext("Antrag für %1 zurückziehen?", row.year),
        message = tr("Das Geschäftsjahr bleibt offen."),
        confirmLabel = tr("Antrag zurückziehen"),
        focusCancel = true,
    ) {
        runGuardedAction(button = null) {
            val done = guarded { rpcService<IFiscalYearCloseService>().withdrawFiscalYearClose(row.year, version) }
            if (done != null) notifySuccess(tr("Der Antrag wurde zurückgezogen."))
            onChanged()
        }
    }
}

/** Reason and typed year first, then the password confirmation for exactly this year, only then the call. */
internal fun openReopenDialog(
    row: FiscalYearRowDto,
    onChanged: () -> Unit,
    initialReason: String? = null,
    initialError: String? = null,
) {
    val version = row.version ?: return
    reasonFormDialog(
        title = gettext("Geschäftsjahr %1 wiedereröffnen", row.year),
        body = tr("In diesem Jahr kann danach wieder gebucht werden."),
        dangerNote = tr("Der festgestellte Abschluss verliert seine Gültigkeit und muss erneut in zwei Schritten erfolgen."),
        confirmLabel = tr("Wiedereröffnen"),
        confirmStyle = ButtonStyle.DANGER,
        initialFocus = DialogFocus.FIRST_FIELD,
        reason = ReasonSpec(),
        typedConfirmation = TypedConfirmation(expected = row.year.toString()),
        initialReason = initialReason,
        initialError = initialError,
    ) { values ->
        val typedYear = values.typed.toIntOrNull() ?: return@reasonFormDialog ReasonFormOutcome.StayOpen(wrongYearText())
        confirmReopen(row = row, version = version, reason = values.reason.orEmpty(), typedYear = typedYear, onChanged = onChanged)
        ReasonFormOutcome.Done
    }
}

private fun wrongYearText(): String = tr("Die eingegebene Jahreszahl stimmt nicht.")

private fun confirmReopen(
    row: FiscalYearRowDto,
    version: Int,
    reason: String,
    typedYear: Int,
    onChanged: () -> Unit,
    retried: Boolean = false,
) {
    stepUpDialog(
        StepUpPurpose.FISCAL_YEAR_REOPEN,
        subject = row.year.toString(),
        message = tr("Bitte bestätigen Sie diese Aktion mit Ihrem Passwort."),
    ) {
        AppScope.launch {
            var expired = false
            val outcome =
                reasonFormCall(badRequestText = wrongYearText()) {
                    try {
                        rpcService<IFiscalYearCloseService>().reopenFiscalYear(row.year, reason, typedYear, version)
                        notifySuccess(tr("Das Geschäftsjahr wurde wiedereröffnet."))
                        onChanged()
                    } catch (e: StepUpRequiredException) {
                        expired = true
                    }
                }
            when {
                expired && !retried -> confirmReopen(row, version, reason, typedYear, onChanged, retried = true)
                expired ->
                    openReopenDialog(row, onChanged, reason, tr("Die Passwortbestätigung ist abgelaufen. Bitte versuchen Sie es erneut."))
                outcome is ReasonFormOutcome.StayOpen -> openReopenDialog(row, onChanged, reason, outcome.errorText)
                outcome == ReasonFormOutcome.CloseAndReload -> onChanged()
            }
        }
    }
}
