package network.lapis.cloud.server.routes

import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.PartData
import io.ktor.http.content.forEachPart
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.formFieldLimit
import io.ktor.server.request.receiveMultipart
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.post
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.bootstrap.MemberImportWriteException
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.member.importing.ImportApplyOutcome
import network.lapis.cloud.server.member.importing.MemberImportFileRejected
import network.lapis.cloud.server.member.importing.MemberImportMappingRejected
import network.lapis.cloud.server.member.importing.MemberImportService
import network.lapis.cloud.server.member.importing.parseSeparator
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.requireRole
import network.lapis.cloud.server.security.resolveCurrentMember
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberImportEncoding
import network.lapis.cloud.shared.domain.MemberImportErrorCode
import network.lapis.cloud.shared.domain.MemberImportErrorDto
import network.lapis.cloud.shared.domain.MemberImportFileError
import network.lapis.cloud.shared.domain.MemberImportLimits
import network.lapis.cloud.shared.domain.MemberImportMappingDto
import network.lapis.cloud.shared.domain.MemberImportPhase
import java.io.ByteArrayOutputStream
import java.net.URI

private val logger = KotlinLogging.logger {}

private const val MAX_TEXT_PART_BYTES = 64 * 1024

/** The file plus the mapping part and multipart framing. */
private val MAX_REQUEST_BYTES: Long = multipartCap(MemberImportLimits.MAX_BYTES) + MAX_TEXT_PART_BYTES

private class ImportUpload(
    val file: ByteArray,
    val fields: Map<String, String>,
)

private sealed interface ImportReceive {
    class Ok(
        val upload: ImportUpload,
    ) : ImportReceive

    data object TooLarge : ImportReceive

    data object Malformed : ImportReceive
}

/** Exactly one file part named `file` (counted while streaming) and text parts from [allowedFields], each at most 64 KiB. */
private suspend fun ApplicationCall.receiveImportUpload(allowedFields: Set<String>): ImportReceive {
    formFieldLimit = multipartCap(MemberImportLimits.MAX_BYTES)
    var file: ByteArray? = null
    var tooLarge = false
    var malformed = false
    var fileCount = 0
    val fields = mutableMapOf<String, String>()
    try {
        receiveMultipart().forEachPart { part ->
            when (part) {
                is PartData.FileItem -> {
                    fileCount++
                    if (part.name != "file" || fileCount > 1) {
                        malformed = true
                    } else {
                        val buffer = ByteArrayOutputStream()
                        val channel: ByteReadChannel = part.provider()
                        val chunk = ByteArray(8192)
                        var total = 0L
                        while (true) {
                            val read = channel.readAvailable(chunk)
                            if (read == -1) break
                            total += read
                            if (total > MemberImportLimits.MAX_BYTES) {
                                tooLarge = true
                                break
                            }
                            buffer.write(chunk, 0, read)
                        }
                        if (!tooLarge) file = buffer.toByteArray()
                    }
                    part.release()
                }
                is PartData.FormItem -> {
                    val name = part.name
                    if (name == null || name !in allowedFields || name in fields || part.value.length > MAX_TEXT_PART_BYTES) {
                        malformed = true
                    } else {
                        fields[name] = part.value
                    }
                    part.release()
                }
                else -> {
                    malformed = true
                    part.release()
                }
            }
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        logger.info { "member import upload stream failed: ${e::class.simpleName}" }
        return ImportReceive.Malformed
    }
    if (tooLarge) return ImportReceive.TooLarge
    val bytes = file
    if (malformed || bytes == null) return ImportReceive.Malformed
    return ImportReceive.Ok(ImportUpload(file = bytes, fields = fields))
}

private suspend fun ApplicationCall.respondImportError(
    status: HttpStatusCode,
    code: MemberImportErrorCode,
    phase: MemberImportPhase,
    fileError: MemberImportFileError? = null,
) {
    response.header(HttpHeaders.CacheControl, "no-store")
    respond(status, MemberImportErrorDto(code = code, phase = phase, fileError = fileError))
}

private fun mappingOf(upload: ImportUpload): MemberImportMappingDto? =
    upload.fields["mapping"]?.let { runCatching { Json.decodeFromString(MemberImportMappingDto.serializer(), it) }.getOrNull() }

/**
 * V1.9.401 -- the web member import: `POST /api/members/import/analyse|check|apply`, multipart, ADMIN only. Nothing of the file is stored.
 *
 * Order in every handler: identity, ADMIN, same-origin check, rate limit of the phase, size cap (announced length first, then counted while
 * streaming), decode and parse. Errors are [MemberImportErrorDto] and never echo input; logs carry counts only.
 */
internal fun Route.registerMemberImportRoutes(
    baseUrl: String,
    analyseRateLimiter: FederationInboxRateLimiter,
    checkRateLimiter: FederationInboxRateLimiter,
    applyRateLimiter: FederationInboxRateLimiter,
) {
    val canonicalOrigin = runCatching { URI(baseUrl) }.getOrNull()

    suspend fun ApplicationCall.handle(
        phase: MemberImportPhase,
        limiter: FederationInboxRateLimiter,
        allowedFields: Set<String>,
        block: suspend (CurrentMember, ImportUpload) -> Unit,
    ) {
        val current = resolveCurrentMember(this)
        current.requireRole(AccountRole.ADMIN)
        if (!isSameOriginRequest(headers = request.headers, canonicalOrigin = canonicalOrigin)) {
            respondImportError(status = HttpStatusCode.Forbidden, code = MemberImportErrorCode.FORBIDDEN, phase = phase)
            return
        }
        val key = "member:${current.memberId}"
        if (!limiter.checkAndRecord(key)) {
            response.header(HttpHeaders.RetryAfter, limiter.retryAfterSeconds(key).toString())
            respondImportError(status = HttpStatusCode.TooManyRequests, code = MemberImportErrorCode.RATE_LIMITED, phase = phase)
            return
        }

        suspend fun tooLarge() =
            respondImportError(
                status = HttpStatusCode.PayloadTooLarge,
                code = MemberImportErrorCode.FILE,
                phase = phase,
                fileError = MemberImportFileError.FILE_TOO_LARGE,
            )
        val announced = request.contentLength()
        if (announced != null && announced > MAX_REQUEST_BYTES) {
            tooLarge()
            return
        }
        val upload =
            when (val received = receiveImportUpload(allowedFields)) {
                is ImportReceive.Ok -> received.upload
                ImportReceive.TooLarge -> {
                    tooLarge()
                    return
                }
                ImportReceive.Malformed -> {
                    respondImportError(status = HttpStatusCode.BadRequest, code = MemberImportErrorCode.BAD_REQUEST, phase = phase)
                    return
                }
            }
        try {
            response.header(HttpHeaders.CacheControl, "no-store")
            block(current, upload)
        } catch (e: MemberImportFileRejected) {
            val status =
                if (e.error == MemberImportFileError.FILE_TOO_LARGE) {
                    HttpStatusCode.PayloadTooLarge
                } else {
                    HttpStatusCode.UnprocessableEntity
                }
            respondImportError(status = status, code = MemberImportErrorCode.FILE, phase = phase, fileError = e.error)
        } catch (e: MemberImportMappingRejected) {
            respondImportError(status = HttpStatusCode.UnprocessableEntity, code = e.code, phase = phase)
        } catch (e: MemberImportWriteException) {
            logger.warn { "member import apply failed at record ${e.recordNumber}; nothing was written" }
            respondImportError(status = HttpStatusCode.Conflict, code = MemberImportErrorCode.WRITE_FAILED, phase = phase)
        }
    }

    post("/api/members/import/analyse") {
        call.handle(MemberImportPhase.ANALYSE, analyseRateLimiter, setOf("separator", "encoding")) { current, upload ->
            val separator = upload.fields["separator"]?.takeIf { it.isNotEmpty() }?.let { parseSeparator(it) }
            val encoding =
                upload.fields["encoding"]
                    ?.takeIf { it.isNotEmpty() }
                    ?.let { raw -> MemberImportEncoding.entries.firstOrNull { it.name == raw } }
            val result = MemberImportService.analyse(bytes = upload.file, separator = separator, encoding = encoding)
            logger.info { "member import analyse by ${current.memberId}: rows=${result.rowCount}" }
            call.respond(HttpStatusCode.OK, result)
        }
    }

    post("/api/members/import/check") {
        call.handle(MemberImportPhase.CHECK, checkRateLimiter, setOf("mapping")) { current, upload ->
            val mapping = mappingOf(upload)
            if (mapping == null) {
                call.respondImportError(
                    status = HttpStatusCode.BadRequest,
                    code = MemberImportErrorCode.BAD_REQUEST,
                    phase = MemberImportPhase.CHECK,
                )
                return@handle
            }
            val result = MemberImportService.check(bytes = upload.file, dto = mapping)
            logger.info { "member import check by ${current.memberId}: create=${result.createCount}, skip=${result.skipCount}" }
            call.respond(HttpStatusCode.OK, result)
        }
    }

    post("/api/members/import/apply") {
        call.handle(MemberImportPhase.APPLY, applyRateLimiter, setOf("mapping", "planToken")) { current, upload ->
            val mapping = mappingOf(upload)
            val planToken = upload.fields["planToken"]
            if (mapping == null || planToken == null) {
                call.respondImportError(
                    status = HttpStatusCode.BadRequest,
                    code = MemberImportErrorCode.BAD_REQUEST,
                    phase = MemberImportPhase.APPLY,
                )
                return@handle
            }
            when (
                val outcome =
                    MemberImportService.apply(bytes = upload.file, dto = mapping, expectedPlanToken = planToken, actor = current)
            ) {
                is ImportApplyOutcome.Done -> {
                    logger.info { "member import apply by ${current.memberId}: created=${outcome.result.createdCount}" }
                    call.respond(HttpStatusCode.OK, outcome.result)
                }
                ImportApplyOutcome.PlanChanged ->
                    call.respondImportError(
                        status = HttpStatusCode.Conflict,
                        code = MemberImportErrorCode.PLAN_CHANGED,
                        phase = MemberImportPhase.APPLY,
                    )
                ImportApplyOutcome.NothingToImport ->
                    call.respondImportError(
                        status = HttpStatusCode.Conflict,
                        code = MemberImportErrorCode.NOTHING_TO_IMPORT,
                        phase = MemberImportPhase.APPLY,
                    )
            }
        }
    }
}
