package network.lapis.cloud.client

import io.kvision.form.select.Select
import io.kvision.form.text.TextInput
import io.kvision.html.ButtonStyle
import io.kvision.html.Span
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.SimplePanel
import io.kvision.panel.hPanel
import io.kvision.panel.vPanel
import io.kvision.table.HeaderCell
import io.kvision.table.Scope
import io.kvision.table.cell
import io.kvision.table.row
import network.lapis.cloud.shared.domain.AttendanceDto
import network.lapis.cloud.shared.domain.AttendanceInput
import network.lapis.cloud.shared.domain.AttendanceStatus
import network.lapis.cloud.shared.domain.MemberSummaryDto
import network.lapis.cloud.shared.rpc.IGovernanceService
import org.w3c.dom.HTMLElement

/** The server's limit of one attendance batch. */
private const val ATTENDANCE_BATCH_LIMIT = 200

/** The values of one row, as typed. */
private data class AttendanceDraft(
    val status: String,
    val representedBy: String,
    val note: String,
)

private class AttendancePerson(
    val id: String,
    val name: String,
)

private class AttendanceRow(
    val memberId: String,
    val saved: AttendanceDraft,
    val status: Select,
    val representedBy: Select,
    val note: TextInput,
    val tableRow: io.kvision.table.Row,
    val marker: Span,
) {
    fun current() = AttendanceDraft(status.value.orEmpty(), representedBy.value.orEmpty(), note.value.orEmpty().trim())

    fun isChanged() = current() != saved
}

/**
 * V1.9.397 -- the attendance of a committee with a roster as ONE draft table (Name | Status | Vertreten durch | Notiz): "Alle anwesend" only
 * fills the draft, nothing is written before "Anwesenheit speichern", which sends the changed rows in one all-or-nothing request. Rows of
 * persons outside the roster (a guest, an ended seat) stay visible. The General Assembly and rule committees keep the single-person form.
 *
 * @return the snapshot the collapsible form compares on closing.
 */
internal fun renderAttendanceDraftTable(
    panel: SimplePanel,
    meetingId: String,
    members: List<MemberSummaryDto>,
    attendance: List<AttendanceDto>,
    collapse: (saved: Boolean) -> Unit,
    onChanged: () -> Unit,
): FormSnapshot {
    val host = panel.vPanel(spacing = 6) { addCssClasses("border-top pt-2 mt-2") }
    val known = members.map { it.id }.toSet()
    val people =
        members.map { AttendancePerson(it.id, it.displayName) } +
            attendance.filter { it.memberId !in known }.map { AttendancePerson(it.memberId, it.memberDisplayName) }
    if (people.isEmpty()) {
        host.div(tr("Keine berechtigten Mitglieder gefunden."))
        host.add(collapseCancelButton(collapse))
        return FormSnapshot { emptyList() }
    }
    val existing = attendance.associateBy { it.memberId }
    val toolbar = host.hPanel(spacing = 8) { addCssClasses("flex-wrap") }
    val allPresent = toolbar.actionButton(ActionIcon.ADD, tr("Alle anwesend"), style = ButtonStyle.OUTLINESECONDARY)
    val discard = toolbar.actionButton(ActionIcon.UNDO, tr("Änderungen verwerfen"), style = ButtonStyle.OUTLINESECONDARY)
    allPresent.addCssClass("lapis-hit-24")
    discard.addCssClass("lapis-hit-24")
    val live = host.div("") { addCssClasses("small lapis-attendance-live") }
    live.setAttribute("role", "status")
    live.setAttribute("aria-live", "polite")

    val table = host.standardTable(emptyList())
    table.addCssClass("lapis-attendance-table")
    listOf(tr("Name"), tr("Status"), tr("Vertreten durch"), tr("Notiz")).forEach {
        table.addHeaderCell(HeaderCell(content = it, scope = Scope.COL))
    }
    val rows = mutableListOf<AttendanceRow>()
    val saveButton = newActionButton(ActionIcon.SAVE, tr("Anwesenheit speichern"), ButtonStyle.PRIMARY)

    fun paint() {
        rows.forEach { row ->
            val changed = row.isChanged()
            if (changed) {
                row.tableRow.addCssClass("lapis-attendance-row--changed")
            } else {
                row.tableRow.removeCssClass("lapis-attendance-row--changed")
            }
            row.marker.content = if (changed) gettext("geändert") else ""
        }
        val dirty = rows.any { it.isChanged() }
        discard.disabled = !dirty
        saveButton.disabled = !dirty
    }

    people.forEach { person ->
        val memberId = person.id
        val name = person.name
        val entry = existing[memberId]
        val saved =
            AttendanceDraft(
                status = entry?.status?.name.orEmpty(),
                representedBy = entry?.representedByMemberId.orEmpty(),
                note = entry?.note?.trim().orEmpty(),
            )
        val statuses =
            AttendanceStatus.entries
                .filter { it != AttendanceStatus.GUEST || entry?.status == AttendanceStatus.GUEST }
                .map { it.name to attendanceStatusLabel(it) }
        val statusOptions = if (entry == null) listOf("" to gettext("-- nicht erfasst --")) + statuses else statuses
        val representatives =
            listOf("" to gettext("-- keine --")) +
                untrustedOptions(people.filter { it.id != memberId }.map { Pair(it.id, it.name) })
        val status = Select(options = statusOptions, value = saved.status)
        val representedBy = Select(options = representatives, value = saved.representedBy)
        val note = TextInput(value = saved.note)
        note.addCssClass("form-control")
        val shownName = sanitizeUntrustedI18nText(name)
        status.input.setAttribute("aria-label", gettext("Status von %1", shownName))
        representedBy.input.setAttribute("aria-label", gettext("Vertretung von %1", shownName))
        note.setAttribute("aria-label", gettext("Notiz zu %1", shownName))
        val marker = Span("", className = "lapis-attendance-changed small ms-1")
        lateinit var tableRow: io.kvision.table.Row
        table.row {
            tableRow = this
            val nameCell = HeaderCell(scope = Scope.ROW) { addCssClass("fw-normal") }
            add(nameCell)
            nameCell.untrustedDiv(name)
            nameCell.add(marker)
            cell {
                setAttribute("data-label", resolvedAttributeText(gettext("Status")))
                add(status)
            }
            cell {
                setAttribute("data-label", resolvedAttributeText(gettext("Vertreten durch")))
                add(representedBy)
            }
            cell {
                setAttribute("data-label", resolvedAttributeText(gettext("Notiz")))
                add(note)
            }
        }
        rows += AttendanceRow(memberId, saved, status, representedBy, note, tableRow, marker)
    }

    val form = host.lapisForm()
    form.buttons(primary = saveButton, cancel = collapseCancelButton(collapse))
    paint()
    rows.forEach { row ->
        row.status.subscribe { paint() }
        row.representedBy.subscribe { paint() }
        row.note.subscribe { paint() }
    }

    allPresent.onClick {
        rows.forEach { row ->
            if (row.status.value != AttendanceStatus.GUEST.name) {
                row.status.value = AttendanceStatus.PRESENT.name
                row.representedBy.value = ""
            }
        }
        paint()
        live.content = gettext("Alle auf „Anwesend“ gesetzt. Noch nicht gespeichert.")
    }
    discard.onClick {
        rows.forEach { row ->
            row.status.value = row.saved.status
            row.representedBy.value = row.saved.representedBy
            row.note.value = row.saved.note
        }
        paint()
        live.content = gettext("Änderungen verworfen.")
    }

    fun refuseRow(
        row: AttendanceRow,
        message: String,
    ) {
        form.showFormError(message)
        row.status.input.focus()
    }

    saveButton.onClick {
        form.runBusy(saveButton) {
            form.clearFormError()
            val changed = rows.filter { it.isChanged() }
            if (changed.isEmpty()) return@runBusy
            if (changed.size > ATTENDANCE_BATCH_LIMIT) {
                form.showFormError(gettext("Bitte höchstens %1 Zeilen auf einmal speichern.", ATTENDANCE_BATCH_LIMIT))
                return@runBusy
            }
            changed.firstOrNull { it.status.value.isNullOrBlank() }?.let { row ->
                refuseRow(row, gettext("Bitte wählen Sie für jede geänderte Zeile einen Status."))
                return@runBusy
            }
            changed
                .firstOrNull {
                    it.status.value == AttendanceStatus.REPRESENTED.name && it.representedBy.value.isNullOrBlank()
                }?.let { row ->
                    refuseRow(row, gettext("Bitte bei \"Vertreten\" angeben, durch wen."))
                    return@runBusy
                }
            val entries =
                changed.map { row ->
                    val draft = row.current()
                    AttendanceInput(
                        memberId = row.memberId,
                        status = AttendanceStatus.valueOf(draft.status),
                        representedByMemberId =
                            draft.representedBy.takeIf { it.isNotBlank() && draft.status == AttendanceStatus.REPRESENTED.name },
                        note = draft.note.takeIf { it.isNotBlank() },
                    )
                }
            form.submitRefusable(
                button = saveButton,
                fieldFor = { null },
                rowFor = { index -> changed.getOrNull(index)?.tableRow?.getElement() as? HTMLElement },
            ) {
                rpcService<IGovernanceService>().recordAttendanceBatch(meetingId, entries)
                notifySuccess(tr("Anwesenheit gespeichert."))
                collapse(true)
                onChanged()
            }
        }
    }
    return FormSnapshot { rows.map { it.current().toString() } }
}
