package network.lapis.cloud.client

import kotlinx.browser.window
import kotlinx.coroutines.await
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.shared.domain.MotionAttachmentDto
import org.w3c.fetch.INCLUDE
import org.w3c.fetch.RequestCredentials
import org.w3c.fetch.RequestInit
import org.w3c.files.File
import org.w3c.xhr.FormData

/**
 * V1.9.369 -- the dedicated HTTP routes for attachments on motions (`MotionAttachmentRoutes`); file bytes do not travel over Kilua RPC.
 * Only the fixed `code` of an error body is read; a server text is never shown. The download URL carries the id only (never the file
 * name), so a name cannot end up in a proxy log. One upload list per member (not per form): the server keeps the pending files of
 * the member across all open motion forms.
 */
internal object MotionAttachmentHttp : PendingAttachmentHttp {
    fun downloadUrl(attachmentId: String): String = "/api/motions/attachments/$attachmentId/download"

    override suspend fun upload(file: File): MailingUploadOutcome {
        val formData = FormData()
        formData.append("file", file, file.name)
        val response =
            runCatching {
                window
                    .fetch(
                        "/api/motions/attachments",
                        RequestInit(method = "POST", body = formData, credentials = RequestCredentials.INCLUDE),
                    ).await()
            }.getOrNull() ?: return MailingUploadOutcome.Refused(status = 0, code = "")
        val text = runCatching { response.text().await() }.getOrDefault("")
        if (!response.ok) return MailingUploadOutcome.Refused(status = response.status.toInt(), code = jsonField(text, "code"))
        return MailingUploadOutcome.Created(id = jsonField(text, "attachmentId"))
    }

    override suspend fun listPending(): List<PendingAttachmentInfo>? {
        val response =
            runCatching {
                window
                    .fetch("/api/motions/attachments/pending", RequestInit(method = "GET", credentials = RequestCredentials.INCLUDE))
                    .await()
            }.getOrNull() ?: return null
        if (!response.ok) return null
        val text = runCatching { response.text().await() }.getOrNull() ?: return null
        return runCatching { Json.decodeFromString(ListSerializer(MotionAttachmentDto.serializer()), text) }
            .getOrNull()
            ?.map { PendingAttachmentInfo(id = it.id, fileName = it.fileName, sizeBytes = it.sizeBytes) }
    }

    override suspend fun delete(attachmentId: String): String? {
        val response =
            runCatching {
                window
                    .fetch(
                        "/api/motions/attachments/$attachmentId",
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
