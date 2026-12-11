package network.lapis.cloud.server.mail

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.timeout
import io.ktor.client.request.header
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.URLBuilder
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.content.OutgoingContent
import io.ktor.http.encodedPath
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.mail.newsletter.MailingDeliveryWorker
import java.io.File
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.Base64
import javax.net.ssl.SSLException

/**
 * V1.9.361 -- second [MailTransport]: SendGrid's v3 Mail Send API (`POST /v3/mail/send`). Selected by `LAPIS_MAIL_PROVIDER=sendgrid`.
 *
 * - **Hosts**: only [SendGridRegion.host] over HTTPS (asserted before every call); no redirect is followed; no configurable URL.
 * - **No secret leaks**: the API key is only ever put into the `Authorization` header. The response body is NEVER read or parsed
 *   (SendGrid error texts can echo addresses), no `Logging` plugin is installed, and a [MailSendOutcome.Failed] carries only the
 *   exception's simple class name or the HTTP status -- never `e.message` (Ktor messages contain the URL).
 * - **Tracking off**: click/open/subscription tracking and Google Analytics are disabled per request; consent, tracking and
 *   unsubscribe stay in the Lapis mailing. SendGrid must not rewrite links or append a footer.
 * - **Heap**: the JSON body is streamed ([SendGridMailBody]); attachments are Base64-encoded straight from disk in 48 KiB blocks.
 * - **Failure classes** (`smtpReplyCode` stays `null`, the HTTP status is only in [MailSendOutcome.Failed.errorClass]): 2xx sent; 429
 *   transient + [MailSendOutcome.Failed.providerThrottled]; 5xx transient; other 3xx/4xx permanent (a 400/401 must NOT pause the bulk
 *   lane); connect problems transient; a timeout after the request may have gone out is transient + `deliveryUncertain`.
 * - `Retry-After` is not evaluated (fixed 5/15/60 minute back-off). SendGrid has no idempotency key on this endpoint: after an
 *   uncertain timeout a system mail may arrive twice, exactly as with SMTP. [CancellationException] is always re-thrown.
 */
class SendGridMailTransport(
    private val config: SendGridConfig,
    private val httpClient: HttpClient = sendGridHttpClient(config),
    private val ownsClient: Boolean = true,
) : MailTransport,
    AutoCloseable {
    override suspend fun send(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
    ): MailSendOutcome = deliver(to = to, subject = subject, plainTextBody = plainTextBody, htmlBody = htmlBody, attachments = emptyList())

    override suspend fun sendWithAttachments(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        attachments: List<MailAttachment>,
    ): MailSendOutcome = deliver(to = to, subject = subject, plainTextBody = plainTextBody, htmlBody = htmlBody, attachments = attachments)

    override fun close() {
        if (ownsClient) httpClient.close()
    }

    private suspend fun deliver(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        attachments: List<MailAttachment>,
    ): MailSendOutcome {
        precheck(
            to = to,
            subject = subject,
            plainTextBody = plainTextBody,
            htmlBody = htmlBody,
            attachments = attachments,
        )?.let { return it }
        val endpoint = endpoint(config.region)
        check(endpoint.protocol == URLProtocol.HTTPS && endpoint.host in SendGridRegion.entries.map { it.host }) {
            "SendGrid endpoint outside the allowlist"
        }
        val body =
            SendGridMailBody.build(
                config = config,
                to = to,
                subject = subject,
                plainTextBody = plainTextBody,
                htmlBody = htmlBody,
                attachments = attachments,
            )
        if (body.totalBytes > MAX_REQUEST_BYTES) return permanent(errorClass = "ATTACHMENTS_TOO_LARGE", message = "request too large")
        val attachmentBytes = attachments.sumOf { it.sizeBytes }
        return try {
            httpClient
                .preparePost(endpoint) {
                    header(HttpHeaders.Authorization, "Bearer ${config.apiKey}")
                    timeout {
                        requestTimeoutMillis =
                            config.baseRequestTimeoutMs + MailingDeliveryWorker.attachmentSendAllowance(attachmentBytes).inWholeMilliseconds
                    }
                    setBody(body)
                }.execute { response -> classifyStatus(response.status.value) }
        } catch (c: CancellationException) {
            // A cancellation of OUR coroutine (the caller's withTimeout, shutdown) must propagate. Only a cancellation raised while we
            // are still active (a Ktor-internal timeout wrapper) is an ordinary failure.
            if (currentCoroutineContext().isActive) classifyException(c) else throw c
        } catch (t: Throwable) {
            classifyException(t)
        }
    }

    /** Everything that can be refused without a connection. Returns `null` when the mail may be sent. */
    private suspend fun precheck(
        to: String,
        subject: String,
        plainTextBody: String,
        htmlBody: String,
        attachments: List<MailAttachment>,
    ): MailSendOutcome.Failed? {
        if (containsLineBreak(to) ||
            containsLineBreak(subject)
        ) {
            return permanent(errorClass = "INVALID_RECIPIENT", message = "recipient/subject contains a line break")
        }
        if (!isValidMailboxAddress(to)) return permanent(errorClass = "INVALID_RECIPIENT", message = "recipient is not a valid address")
        if (plainTextBody.isEmpty() && htmlBody.isEmpty()) return permanent(errorClass = "EMPTY_BODY", message = "mail has no content")
        if (attachments.size > MAX_ATTACHMENTS) return permanent(errorClass = "ATTACHMENTS_TOO_MANY", message = "too many attachments")
        if (attachments.any { containsLineBreak(it.fileName) || containsLineBreak(it.contentType) }) {
            return permanent(errorClass = "ATTACHMENT_NAME", message = "attachment name/type contains a line break")
        }
        val total = attachments.sumOf { it.sizeBytes }
        if (total > MAX_REQUEST_BYTES) return permanent(errorClass = "ATTACHMENTS_TOO_LARGE", message = "attachments too large")
        if (attachments.isNotEmpty()) {
            val intact =
                withContext(Dispatchers.IO) {
                    attachments.all { it.file.isFile && it.file.length() == it.sizeBytes }
                }
            if (!intact) return permanent(errorClass = "ATTACHMENT_IO", message = "attachment file missing or changed")
        }
        return null
    }

    companion object {
        internal const val PATH = "/v3/mail/send"

        /** SendGrid allows far more; Lapis allows 5 (`AttachmentRules.MAX_FILES`). */
        internal const val MAX_ATTACHMENTS = 10

        /** SendGrid: a mail including attachments must stay below 30 MB. Conservative. */
        internal const val MAX_REQUEST_BYTES = 29_000_000L

        internal fun endpoint(region: SendGridRegion): Url =
            URLBuilder()
                .apply {
                    protocol = URLProtocol.HTTPS
                    host = region.host
                    encodedPath = PATH
                }.build()

        internal fun classifyStatus(status: Int): MailSendOutcome =
            when (status) {
                in 200..299 -> MailSendOutcome.Sent
                429 ->
                    MailSendOutcome.Failed(
                        sanitizedErrorMessage = "SendGrid rejected (HTTP 429)",
                        kind = MailFailureKind.TRANSIENT,
                        errorClass = "HTTP_429",
                        providerThrottled = true,
                    )
                in 500..599 ->
                    MailSendOutcome.Failed(
                        sanitizedErrorMessage = "SendGrid rejected (HTTP $status)",
                        kind = MailFailureKind.TRANSIENT,
                        errorClass = "HTTP_5XX",
                    )
                in 300..399 -> permanent(errorClass = "HTTP_3XX", message = "SendGrid rejected (HTTP $status)")
                in 400..499 -> permanent(errorClass = "HTTP_4XX", message = "SendGrid rejected (HTTP $status)")
                else -> permanent(errorClass = "UNKNOWN", message = "SendGrid answered with an unexpected status")
            }

        internal fun classifyException(t: Throwable): MailSendOutcome.Failed {
            val chain = generateSequence(t) { it.cause }.take(6).toList()
            val simple = "SendGrid send failed (${t::class.simpleName})"
            return when {
                chain.any {
                    it is ConnectTimeoutException ||
                        it is ConnectException ||
                        it is UnknownHostException ||
                        it is NoRouteToHostException
                } ->
                    MailSendOutcome.Failed(sanitizedErrorMessage = simple, kind = MailFailureKind.TRANSIENT, errorClass = "CONNECT")
                chain.any {
                    it is HttpRequestTimeoutException ||
                        it is SocketTimeoutException ||
                        it is io.ktor.client.network.sockets.SocketTimeoutException
                } ->
                    MailSendOutcome.Failed(
                        sanitizedErrorMessage = simple,
                        kind = MailFailureKind.TRANSIENT,
                        deliveryUncertain = true,
                        errorClass = "TIMEOUT",
                    )
                chain.any {
                    it is SSLException
                } -> MailSendOutcome.Failed(sanitizedErrorMessage = simple, kind = MailFailureKind.PERMANENT, errorClass = "TLS")
                else -> MailSendOutcome.Failed(sanitizedErrorMessage = simple, kind = MailFailureKind.PERMANENT, errorClass = "UNKNOWN")
            }
        }

        private fun permanent(
            errorClass: String,
            message: String,
        ) = MailSendOutcome.Failed(sanitizedErrorMessage = message, kind = MailFailureKind.PERMANENT, errorClass = errorClass)

        private fun containsLineBreak(value: String): Boolean = value.contains('\r') || value.contains('\n')
    }
}

/** One shared client per process: no redirects, no response-status exceptions, no logging plugin, no default auth header. */
internal fun sendGridHttpClient(config: SendGridConfig): HttpClient =
    HttpClient(CIO) {
        install(HttpTimeout) {
            connectTimeoutMillis = config.connectTimeoutMs
            socketTimeoutMillis = config.socketTimeoutMs
            requestTimeoutMillis = config.baseRequestTimeoutMs
        }
        expectSuccess = false
        followRedirects = false
    }

/**
 * The request body as a stream: fixed JSON pieces plus, per attachment, the file Base64-encoded on the fly. The exact length is
 * known up front (so no chunked encoding) and no more than one 48 KiB block is ever held in memory.
 */
internal class SendGridMailBody private constructor(
    private val parts: List<Part>,
    val totalBytes: Long,
) : OutgoingContent.WriteChannelContent() {
    override val contentType: ContentType = ContentType.Application.Json
    override val contentLength: Long? = totalBytes

    internal sealed interface Part {
        class Text(
            val bytes: ByteArray,
        ) : Part

        class FileBase64(
            val file: File,
            val size: Long,
        ) : Part
    }

    override suspend fun writeTo(channel: ByteWriteChannel) {
        for (part in parts) {
            when (part) {
                is Part.Text -> channel.writeFully(part.bytes)
                is Part.FileBase64 -> writeFileBase64(channel = channel, part = part)
            }
        }
        channel.flush()
    }

    private suspend fun writeFileBase64(
        channel: ByteWriteChannel,
        part: Part.FileBase64,
    ) {
        val encoder = Base64.getEncoder()
        withContext(Dispatchers.IO) { part.file.inputStream() }.use { input ->
            val buffer = ByteArray(BLOCK_BYTES)
            var remaining = part.size
            while (remaining > 0) {
                val want = minOf(buffer.size.toLong(), remaining).toInt()
                val read = withContext(Dispatchers.IO) { input.readNBytes(buffer, 0, want) }
                if (read != want) throw java.io.IOException("attachment changed while reading")
                channel.writeFully(encoder.encode(buffer.copyOf(read)))
                remaining -= read
            }
        }
    }

    companion object {
        /** A multiple of 3, so only the last block can carry Base64 padding. */
        internal const val BLOCK_BYTES = 48 * 1024

        private fun str(s: String): String = Json.encodeToString(String.serializer(), s)

        private fun base64Length(size: Long): Long = (size + 2) / 3 * 4

        fun build(
            config: SendGridConfig,
            to: String,
            subject: String,
            plainTextBody: String,
            htmlBody: String,
            attachments: List<MailAttachment>,
        ): SendGridMailBody {
            val sender = config.sender
            val content =
                buildList {
                    // text/plain FIRST, text/html last (SendGrid requires this order); an empty part is omitted (SendGrid answers 400).
                    if (plainTextBody.isNotEmpty()) add("""{"type":"text/plain","value":${str(plainTextBody)}}""")
                    if (htmlBody.isNotEmpty()) add("""{"type":"text/html","value":${str(htmlBody)}}""")
                }
            val head =
                buildString {
                    append("""{"personalizations":[{"to":[{"email":${str(to)}}]}],""")
                    append(""""from":{"email":${str(sender.fromAddress)},"name":${str(sender.fromDisplayName)}},""")
                    sender.replyTo?.let { append(""""reply_to":{"email":${str(it)}},""") }
                    append(""""subject":${str(subject)},""")
                    append(""""content":[${content.joinToString(",")}],""")
                    append(
                        """"tracking_settings":{"click_tracking":{"enable":false,"enable_text":false},""" +
                            """"open_tracking":{"enable":false},"subscription_tracking":{"enable":false},"ganalytics":{"enable":false}}""",
                    )
                }
            val parts = mutableListOf<Part>()
            if (attachments.isEmpty()) {
                parts += Part.Text("$head}".toByteArray(Charsets.UTF_8))
            } else {
                parts += Part.Text("$head,\"attachments\":[".toByteArray(Charsets.UTF_8))
                attachments.forEachIndexed { index, a ->
                    val open = (if (index > 0) "," else "") + """{"content":""""
                    parts += Part.Text(open.toByteArray(Charsets.UTF_8))
                    parts += Part.FileBase64(file = a.file, size = a.sizeBytes)
                    val close = """","filename":${str(a.fileName)},"type":${str(a.contentType)},"disposition":"attachment"}"""
                    parts += Part.Text(close.toByteArray(Charsets.UTF_8))
                }
                parts += Part.Text("]}".toByteArray(Charsets.UTF_8))
            }
            val length =
                parts.sumOf {
                    when (it) {
                        is Part.Text -> it.bytes.size.toLong()
                        is Part.FileBase64 -> base64Length(it.size)
                    }
                }
            return SendGridMailBody(parts = parts, totalBytes = length)
        }
    }
}
