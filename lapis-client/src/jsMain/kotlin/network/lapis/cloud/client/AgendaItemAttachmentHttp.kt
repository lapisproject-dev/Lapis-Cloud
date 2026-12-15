package network.lapis.cloud.client

import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.w3c.fetch.INCLUDE
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit
import org.w3c.files.File
import org.w3c.xhr.FormData
import kotlin.uuid.Uuid

/** The two calls the agenda attachment list needs -- an interface so a DOM test can see them. */
internal interface AgendaAttachmentHttp {
    suspend fun upload(
        itemId: String,
        file: File,
    ): MailingUploadOutcome

    /** `null` = removed, otherwise the fixed code of the refusal (`""` = no answer). */
    suspend fun delete(attachmentId: String): String?
}

/**
 * V1.9.377 -- the dedicated HTTP routes for attachments on agenda items (`AgendaItemAttachmentRoutes`); file bytes do not travel over
 * Kilua RPC. Only the fixed `code` of an error body is read; a server text is never shown. The download URL carries the id only (never the
 * file name). The item id is parsed as a UUID before it goes into a URL.
 */
internal object AgendaItemAttachmentHttp : AgendaAttachmentHttp {
    fun downloadUrl(attachmentId: String): String = "/api/meetings/agenda-attachments/$attachmentId/download"

    override suspend fun upload(
        itemId: String,
        file: File,
    ): MailingUploadOutcome {
        val safeItemId =
            runCatching { Uuid.parse(itemId).toString() }.getOrNull() ?: return MailingUploadOutcome.Refused(status = 0, code = "")
        val formData = FormData()
        formData.append("file", file, file.name)
        val response =
            runCatching {
                window
                    .fetch(
                        "/api/meetings/agenda-items/$safeItemId/attachments",
                        RequestInit(method = "POST", body = formData, credentials = RequestCredentials.INCLUDE),
                    ).await()
            }.getOrNull() ?: return MailingUploadOutcome.Refused(status = 0, code = "")
        val text = runCatching { response.text().await() }.getOrDefault("")
        if (!response.ok) return MailingUploadOutcome.Refused(status = response.status.toInt(), code = jsonField(text, "code"))
        return MailingUploadOutcome.Created(id = jsonField(text, "attachmentId"))
    }

    override suspend fun delete(attachmentId: String): String? {
        val safeId = runCatching { Uuid.parse(attachmentId).toString() }.getOrNull() ?: return ""
        val response =
            runCatching {
                window
                    .fetch(
                        "/api/meetings/agenda-attachments/$safeId",
                        RequestInit(method = "DELETE", credentials = RequestCredentials.INCLUDE),
                    ).await()
            }.getOrNull() ?: return ""
        if (response.ok) return null
        return jsonField(runCatching { response.text().await() }.getOrDefault(""), "code")
    }

    private fun jsonField(
        body: String,
        name: String,
    ): String =
        runCatching {
            Json
                .parseToJsonElement(body)
                .jsonObject[name]
                ?.jsonPrimitive
                ?.content
        }.getOrNull().orEmpty()
}
