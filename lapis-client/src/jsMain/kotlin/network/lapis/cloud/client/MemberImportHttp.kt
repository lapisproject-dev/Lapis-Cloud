package network.lapis.cloud.client

import io.kvision.i18n.gettext
import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.serialization.json.Json
import network.lapis.cloud.shared.domain.MemberImportAnalysisDto
import network.lapis.cloud.shared.domain.MemberImportApplyResultDto
import network.lapis.cloud.shared.domain.MemberImportCheckDto
import network.lapis.cloud.shared.domain.MemberImportErrorCode
import network.lapis.cloud.shared.domain.MemberImportErrorDto
import network.lapis.cloud.shared.domain.MemberImportFileError
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import org.w3c.fetch.INCLUDE
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit
import org.w3c.files.File
import org.w3c.xhr.FormData

/**
 * V1.9.401 -- the three multipart routes of the member import (`POST /api/members/import/{analyse,check,apply}`). The file stays in the
 * browser and is sent again with every step. Same-origin cookie session; the server checks the origin.
 */
object MemberImportHttp {
    private const val BASE = "/api/members/import/"

    sealed interface Outcome<out T> {
        data class Ok<T>(
            val value: T,
        ) : Outcome<T>

        data class Error(
            val message: String,
            val code: MemberImportErrorCode? = null,
        ) : Outcome<Nothing>
    }

    suspend fun analyse(file: File): Outcome<MemberImportAnalysisDto> =
        send("analyse", file, emptyMap()) { importJson.decodeFromString(MemberImportAnalysisDto.serializer(), it) }

    suspend fun check(
        file: File,
        mapping: MemberImportMappingDto,
    ): Outcome<MemberImportCheckDto> =
        send("check", file, mapOf("mapping" to encodeMapping(mapping))) {
            importJson.decodeFromString(MemberImportCheckDto.serializer(), it)
        }

    suspend fun apply(
        file: File,
        mapping: MemberImportMappingDto,
        planToken: String,
    ): Outcome<MemberImportApplyResultDto> =
        send("apply", file, mapOf("mapping" to encodeMapping(mapping), "planToken" to planToken)) {
            importJson.decodeFromString(MemberImportApplyResultDto.serializer(), it)
        }

    private fun encodeMapping(mapping: MemberImportMappingDto): String = Json.encodeToString(MemberImportMappingDto.serializer(), mapping)

    private suspend fun <T> send(
        step: String,
        file: File,
        fields: Map<String, String>,
        decode: (String) -> T,
    ): Outcome<T> {
        val formData = FormData()
        fields.forEach { (name, value) -> formData.append(name, value) }
        formData.append("file", file, file.name)
        return try {
            val response =
                window
                    .fetch(BASE + step, RequestInit(method = "POST", body = formData, credentials = RequestCredentials.INCLUDE))
                    .await()
            parseMemberImportOutcome(response.status.toInt(), response.text().await(), decode)
        } catch (e: Throwable) {
            Outcome.Error(gettext("Upload fehlgeschlagen."))
        }
    }
}

private val importJson = Json { ignoreUnknownKeys = true }

/** Pure status + body -> outcome, directly unit-testable. */
internal fun <T> parseMemberImportOutcome(
    status: Int,
    bodyText: String,
    decode: (String) -> T,
): MemberImportHttp.Outcome<T> {
    if (status == 200) {
        return runCatching { decode(bodyText) }.fold(
            onSuccess = { MemberImportHttp.Outcome.Ok(it) },
            onFailure = { MemberImportHttp.Outcome.Error(gettext("Antwort konnte nicht gelesen werden.")) },
        )
    }
    val error = runCatching { importJson.decodeFromString(MemberImportErrorDto.serializer(), bodyText) }.getOrNull()
    val message =
        when {
            error != null -> memberImportErrorText(error.code, error.fileError)
            status == 401 || status == 403 -> gettext("Dafür fehlt die Berechtigung.")
            status == 413 -> memberImportFileErrorText(MemberImportFileError.FILE_TOO_LARGE)
            else -> gettext("Unbekannter Fehler (HTTP %1).", status)
        }
    return MemberImportHttp.Outcome.Error(message, error?.code)
}

internal fun memberImportErrorText(
    code: MemberImportErrorCode,
    fileError: MemberImportFileError?,
): String =
    when (code) {
        MemberImportErrorCode.FILE ->
            fileError?.let { memberImportFileErrorText(it) } ?: gettext("Die Datei konnte nicht gelesen werden.")
        MemberImportErrorCode.MAPPING_INCOMPLETE ->
            gettext("Die Zuordnung ist unvollständig: E-Mail, Eintrittsdatum, ein Name und der Status sind Pflicht.")
        MemberImportErrorCode.MAPPING_INVALID -> gettext("Die Zuordnung ist ungültig. Jede Spalte darf nur einmal verwendet werden.")
        MemberImportErrorCode.TOO_MANY_STATUS_VALUES -> gettext("Die Status-Spalte enthält mehr als 50 verschiedene Werte.")
        MemberImportErrorCode.PLAN_CHANGED ->
            gettext("Die Daten haben sich seit der Prüfung geändert. Es wurde nichts importiert. Bitte prüfen Sie erneut.")
        MemberImportErrorCode.NOTHING_TO_IMPORT -> gettext("Keine Zeile kann importiert werden.")
        MemberImportErrorCode.WRITE_FAILED -> gettext("Der Import ist fehlgeschlagen. Es wurde nichts importiert.")
        MemberImportErrorCode.RATE_LIMITED -> gettext("Zu viele Anfragen. Bitte später erneut versuchen.")
        MemberImportErrorCode.FORBIDDEN -> gettext("Dafür fehlt die Berechtigung.")
        MemberImportErrorCode.BAD_REQUEST -> gettext("Die Anfrage war ungültig. Bitte Seite neu laden und erneut versuchen.")
    }

internal fun memberImportFileErrorText(error: MemberImportFileError): String =
    when (error) {
        MemberImportFileError.EMPTY -> gettext("Die Datei enthält keine Datenzeilen.")
        MemberImportFileError.FILE_TOO_LARGE -> gettext("Die Datei ist zu groß (maximal 5 MiB).")
        MemberImportFileError.XLSX_NOT_SUPPORTED ->
            gettext("Excel- und ZIP-Dateien werden nicht unterstützt. Bitte speichern Sie die Tabelle als CSV.")
        MemberImportFileError.BINARY -> gettext("Die Datei ist keine Textdatei.")
        MemberImportFileError.UNSUPPORTED_ENCODING -> gettext("Die Zeichenkodierung wird nicht unterstützt. Bitte als UTF-8 speichern.")
        MemberImportFileError.TOO_MANY_ROWS -> gettext("Die Datei hat mehr als 10000 Zeilen.")
        MemberImportFileError.TOO_MANY_COLUMNS -> gettext("Die Datei hat mehr als 60 Spalten.")
        MemberImportFileError.FIELD_TOO_LONG -> gettext("Ein Feld der Datei ist zu lang (höchstens 1000 Zeichen).")
        MemberImportFileError.DUPLICATE_HEADER -> gettext("Die Kopfzeile enthält eine Spaltenüberschrift doppelt.")
        MemberImportFileError.UNTERMINATED_QUOTE -> gettext("In der Datei fehlt ein schließendes Anführungszeichen.")
    }
