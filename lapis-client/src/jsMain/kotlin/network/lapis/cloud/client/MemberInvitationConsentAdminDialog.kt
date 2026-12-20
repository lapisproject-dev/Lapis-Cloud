package network.lapis.cloud.client

import io.kvision.core.Container
import io.kvision.core.onClick
import io.kvision.html.ButtonStyle
import io.kvision.html.InputType
import io.kvision.html.div
import io.kvision.html.h2
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import io.kvision.panel.SimplePanel
import io.kvision.panel.vPanel
import kotlinx.datetime.LocalDate
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.InvitationConsentEntryDto
import network.lapis.cloud.shared.domain.MemberAdminRowDto
import network.lapis.cloud.shared.domain.MemberInvitationConsentAdminDto
import network.lapis.cloud.shared.domain.RecordWrittenInvitationConsentInput
import network.lapis.cloud.shared.rpc.IInvitationConsentService

/** The RPC surface of the board dialog -- an interface so DOM tests can drive it. */
internal interface MemberInvitationConsentAdminApi {
    suspend fun load(memberId: String): MemberInvitationConsentAdminDto

    suspend fun record(input: RecordWrittenInvitationConsentInput): MemberInvitationConsentAdminDto

    suspend fun revoke(memberId: String): MemberInvitationConsentAdminDto
}

internal fun liveMemberInvitationConsentAdminApi(): MemberInvitationConsentAdminApi =
    object : MemberInvitationConsentAdminApi {
        override suspend fun load(memberId: String) = rpcService<IInvitationConsentService>().getMemberInvitationConsent(memberId)

        override suspend fun record(input: RecordWrittenInvitationConsentInput) =
            rpcService<IInvitationConsentService>().recordWrittenInvitationConsent(input)

        override suspend fun revoke(memberId: String) = rpcService<IInvitationConsentService>().revokeMemberInvitationConsent(memberId)
    }

/** The roster action; renders NOTHING unless the caller is BOARD/ADMIN and the member is not anonymized. */
internal fun renderMemberInvitationConsentAdminAction(
    actionsCell: Container,
    row: MemberAdminRowDto,
    api: MemberInvitationConsentAdminApi = liveMemberInvitationConsentAdminApi(),
) {
    if (!AppState.hasRole(AccountRole.BOARD, AccountRole.ADMIN)) return
    if (row.anonymized) return
    val button = actionsCell.tableActionButton(ActionIcon.EMAIL_CONSENT, tr("Einwilligung in E-Mail-Einladungen"))
    button.onClick { openMemberInvitationConsentAdminDialog(row, api) }
}

internal fun openMemberInvitationConsentAdminDialog(
    row: MemberAdminRowDto,
    api: MemberInvitationConsentAdminApi,
    today: () -> LocalDate = ::organizationToday,
    toastSuccess: (String) -> Unit = { notifySuccess(it) },
) {
    val modal = Modal(caption = sanitizeUntrustedI18nText(gettext("Einwilligung in E-Mail-Einladungen von %1", row.displayName)))
    val content = modal.vPanel(spacing = 10)
    modal.addButton(
        newActionButton(ActionIcon.CLOSE, tr("Schließen"), ButtonStyle.SECONDARY).apply {
            onClick { modal.hide() }
        },
    )
    lateinit var section: DataSection
    section =
        content.dataSection<MemberInvitationConsentAdminDto>(
            isEmpty = { false },
            load = { guarded { api.load(row.id) } },
            render = { panel, data -> renderConsentAdmin(panel, row, data, api, today, { section.reload() }, toastSuccess) },
        )
    section.reload()
    modal.show()
}

private fun renderConsentAdmin(
    panel: SimplePanel,
    row: MemberAdminRowDto,
    data: MemberInvitationConsentAdminDto,
    api: MemberInvitationConsentAdminApi,
    today: () -> LocalDate,
    reload: () -> Unit,
    toastSuccess: (String) -> Unit,
) {
    if (data.protectedTarget) {
        panel.div(tr("Die Angaben eines Administrators sind geschützt und werden dem Vorstand nicht angezeigt."))
        return
    }
    panel.div(data.gap?.let { invitationConsentGapText(it) } ?: tr("Es besteht kein Hindernis für den E-Mail-Versand.")) {
        addCssClass("fw-bold")
    }
    panel.h2(tr("Verlauf")) { addCssClass("h6") }
    if (data.history.isEmpty()) {
        panel.div(tr("Noch keine Einwilligung erfasst.")) { addCssClasses("text-muted small") }
    } else {
        panel.plainDataTable(
            columns = consentHistoryColumns(),
            rows = data.history,
            label = gettext("Verlauf der Einwilligungen"),
        )
    }

    if (data.history.any { it.revokedAt == null }) {
        val revoke = panel.actionButton(ActionIcon.REMOVE, tr("Einwilligung widerrufen"), style = ButtonStyle.OUTLINEDANGER)
        revoke.onClick {
            confirmDialog(
                title = tr("Einwilligung widerrufen"),
                message = tr("Das Mitglied erhält dann keine Einladungen mehr per E-Mail, solange eine Einwilligung verlangt wird."),
                confirmLabel = tr("Widerrufen"),
                focusCancel = true,
            ) {
                runGuardedAction(revoke) {
                    if (guarded { api.revoke(data.memberId) } != null) toastSuccess(tr("Die Einwilligung wurde widerrufen."))
                    reload()
                }
            }
        }
    }

    panel.h2(tr("Schriftliche Einwilligung erfassen")) { addCssClass("h6") }
    val form = panel.lapisForm()
    val address =
        form.textField(
            label = tr("E-Mail-Adresse laut Einwilligung"),
            type = InputType.EMAIL,
            value = data.currentAddress,
            required = true,
            rule = { FormRules.email(value = it) },
        )
    val mismatch =
        panel.div(
            tr("Diese Adresse weicht von der heutigen Adresse ab. Die Einwilligung gilt dann erst, wenn das Mitglied diese Adresse führt."),
        ) { addCssClasses("alert alert-secondary mb-0") }
    mismatch.visible = false
    address.subscribe { raw ->
        val typed = raw.trim().lowercase()
        mismatch.visible = typed.isNotEmpty() && typed != data.currentAddress?.trim()?.lowercase()
    }
    val day = today()
    val grantedOn =
        form.localDateField(
            label = tr("Eingegangen am"),
            value = day,
            required = true,
            max = day,
            rule = { date ->
                if (date > day) FieldCheck.Invalid(gettext("Der Tag darf nicht in der Zukunft liegen.")) else FieldCheck.Ok
            },
        )
    val reference = form.textField(label = tr("Aktenzeichen (optional)"))
    val save = newActionButton(ActionIcon.SAVE, tr("Einwilligung erfassen"), ButtonStyle.PRIMARY)
    form.buttons(primary = save)
    save.onClick {
        form.submit(save) {
            val date = grantedOn.localDateOrNull() ?: return@submit
            val saved =
                guarded {
                    api.record(
                        RecordWrittenInvitationConsentInput(
                            memberId = row.id,
                            address = address.value.trim(),
                            grantedOn = date,
                            reference = reference.value.trim().takeIf { it.isNotEmpty() },
                        ),
                    )
                }
            if (saved != null) {
                toastSuccess(tr("Die Einwilligung wurde erfasst."))
                reload()
            }
        }
    }
}

private fun consentHistoryColumns(): List<DataColumn<InvitationConsentEntryDto>> =
    listOf(
        DataColumn(title = tr("Adresse"), primary = true) { cell, entry -> cell.untrustedSpan(entry.address) },
        DataColumn(title = tr("Eingegangen am")) { cell, entry -> cell.div(formatDate(entry.grantedOn)) },
        DataColumn(title = tr("Nachweis")) { cell, entry ->
            cell.div(invitationConsentEvidenceLabel(entry.evidence))
            entry.reference?.let { cell.untrustedDiv(it, className = "text-muted small") }
        },
        DataColumn(title = tr("Erfasst")) { cell, entry ->
            cell.div(formatSystemDateTime(entry.recordedAt))
            entry.recordedByName?.let { cell.untrustedDiv(it, className = "text-muted small") }
        },
        DataColumn(title = tr("Stand")) { cell, entry ->
            val revokedAt = entry.revokedAt
            if (revokedAt == null) {
                cell.div(tr("Aktiv"))
            } else {
                cell.div(gettext("Widerrufen am %1", formatSystemDateTime(revokedAt)))
                entry.revokedByName?.let { cell.untrustedDiv(it, className = "text-muted small") }
            }
        },
    )
