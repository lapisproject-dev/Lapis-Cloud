package network.lapis.cloud.client

import io.kvision.form.check.CheckBox
import io.kvision.html.ButtonStyle
import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.modal.Modal
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.MemberAdminQuery
import network.lapis.cloud.shared.domain.MemberExportColumn
import network.lapis.cloud.shared.domain.MemberExportColumns
import network.lapis.cloud.shared.domain.MemberExportRequestDto
import org.w3c.dom.HTMLAnchorElement
import org.w3c.dom.url.URL
import org.w3c.fetch.INCLUDE
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit
import org.w3c.files.Blob
import kotlin.js.json

private const val EXPORT_URL = "/api/members/export.csv"

internal fun memberExportColumnLabel(column: MemberExportColumn): String =
    when (column) {
        MemberExportColumn.DISPLAY_NAME -> gettext("Name")
        MemberExportColumn.EMAIL -> gettext("E-Mail")
        MemberExportColumn.STATUS -> gettext("Status")
        MemberExportColumn.JOINED_AT -> gettext("Eintrittsdatum")
        MemberExportColumn.REGIONAL_CHAPTER -> gettext("Landesverband")
        MemberExportColumn.TITLE -> gettext("Titel")
        MemberExportColumn.MEMBERSHIP_TIER -> gettext("Mitgliedschaftsstufe")
        MemberExportColumn.EXTERNAL_REFERENCE -> gettext("Personennummer")
        MemberExportColumn.COUNTRY -> gettext("Land")
        MemberExportColumn.FOUNDING_MEMBER -> gettext("Gründungsmitglied")
        MemberExportColumn.DATE_OF_DEATH -> gettext("Sterbedatum")
        MemberExportColumn.ROLE -> gettext("Rolle")
        MemberExportColumn.STREET -> gettext("Straße")
        MemberExportColumn.POSTAL_CODE -> gettext("Postleitzahl")
        MemberExportColumn.CITY -> gettext("Ort")
    }

/**
 * V1.9.401 -- choose the columns of the member CSV export. The list filter is passed through unchanged; the server is the authority on
 * which columns and rows the caller gets, this dialog only mirrors its rule ([MemberExportColumns.allowed]).
 */
internal fun openMemberExportDialog(
    query: MemberAdminQuery,
    totalCount: Int?,
    privileged: Boolean,
    chapterScoped: Boolean,
) {
    val modal = Modal(caption = gettext("Mitgliederliste als CSV exportieren"))
    modal.div(tr("Exportiert wird die aktuell gefilterte Liste. Die Datei enthält personenbezogene Daten."))
    val allowed = MemberExportColumns.allowed(privileged = privileged, chapterScoped = chapterScoped)
    // Choice fields of the form grammar (labelled, wired for aria); the dialog has its own buttons, so the form is only closed.
    val form = modal.lapisForm()
    val boxes: Map<MemberExportColumn, CheckBox> =
        allowed
            .filter { it !in MemberExportColumns.ADDRESS }
            .associateWith { column ->
                form
                    .checkField(label = memberExportColumnLabel(column), value = column in MemberExportColumns.DEFAULT)
                    .control as CheckBox
            }
    val addressBox =
        if (privileged && !chapterScoped) {
            form.checkField(label = gettext("Anschrift mit exportieren (Straße, Postleitzahl, Ort)")).control as CheckBox
        } else {
            null
        }
    form.finish()
    val tooMany = totalCount != null && totalCount > MemberExportColumns.MAX_ROWS
    val reasonId = "lapis-member-export-limit"
    if (tooMany) {
        modal.div(tr("Ein Export umfasst höchstens 10000 Einträge. Bitte grenzen Sie die Liste mit den Filtern ein.")) {
            id = reasonId
            addCssClasses("text-danger")
        }
    }
    modal.addButton(
        newActionButton(ActionIcon.CANCEL, tr("Abbrechen"), ButtonStyle.SECONDARY).apply { onClick { modal.hide() } },
    )
    val label =
        if (totalCount == null) {
            gettext("Exportieren")
        } else {
            ngettext("%1 Eintrag exportieren", "%1 Einträge exportieren", totalCount, totalCount)
        }
    val exportButton = newActionButton(ActionIcon.DOWNLOAD, label, ButtonStyle.PRIMARY)
    if (tooMany) {
        exportButton.disabled = true
        exportButton.setAttribute("aria-describedby", reasonId)
    }
    exportButton.onClick {
        val address = addressBox?.value == true
        val columns =
            boxes.filterValues { it.value }.keys.toList() + if (address) MemberExportColumns.ADDRESS else emptyList()
        if (columns.isEmpty()) {
            notifyWarning(gettext("Bitte mindestens eine Spalte auswählen."))
            return@onClick
        }
        exportButton.disabled = true
        AppScope.launch {
            val request =
                MemberExportRequestDto(
                    query = query,
                    columns = columns,
                    includeAddress = address,
                    headerLabels = columns.associateWith { memberExportColumnLabel(it).take(MemberExportColumns.MAX_HEADER_LABEL_CHARS) },
                )
            if (downloadMemberExport(request)) {
                modal.hide()
                notifySuccess(
                    if (totalCount == null) {
                        gettext("Export erstellt.")
                    } else {
                        ngettext("Export erstellt (%1 Eintrag).", "Export erstellt (%1 Einträge).", totalCount, totalCount)
                    },
                )
            } else {
                exportButton.disabled = false
            }
        }
    }
    modal.addButton(exportButton)
    modal.show()
}

internal fun memberExportErrorText(status: Int): String =
    when (status) {
        401, 403 -> gettext("Dafür fehlt die Berechtigung.")
        409 -> gettext("Ein Export umfasst höchstens 10000 Einträge. Bitte grenzen Sie die Liste mit den Filtern ein.")
        429 -> gettext("Zu viele Anfragen. Bitte später erneut versuchen.")
        else -> gettext("Unbekannter Fehler (HTTP %1).", status)
    }

/** POSTs the request, saves the answer as a file and releases the object URL at once. Reports a failure itself. */
private suspend fun downloadMemberExport(request: MemberExportRequestDto): Boolean =
    try {
        val response =
            window
                .fetch(
                    EXPORT_URL,
                    RequestInit(
                        method = "POST",
                        body = Json.encodeToString(MemberExportRequestDto.serializer(), request),
                        headers = json("Content-Type" to "application/json"),
                        credentials = RequestCredentials.INCLUDE,
                    ),
                ).await()
        if (response.status.toInt() == 200) {
            val blob: Blob = response.blob().await()
            val name =
                Regex("filename=\"([^\"]+)\"").find(response.headers.get("Content-Disposition").orEmpty())?.groupValues?.get(1)
                    ?: "mitglieder.csv"
            val url = URL.createObjectURL(blob)
            val anchor = document.createElement("a") as HTMLAnchorElement
            anchor.href = url
            anchor.download = name
            anchor.style.display = "none"
            document.body?.appendChild(anchor)
            anchor.click()
            document.body?.removeChild(anchor)
            URL.revokeObjectURL(url)
            true
        } else {
            notifyError(memberExportErrorText(response.status.toInt()))
            false
        }
    } catch (e: Throwable) {
        notifyError(gettext("Der Export ist fehlgeschlagen."))
        false
    }
