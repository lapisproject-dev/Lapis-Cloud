package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AgendaItemAttachmentTable
import network.lapis.cloud.server.db.generated.AgendaItemTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.CommitteeMembershipTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MeetingTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.ProtocolVersionTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.attachments.AgendaAttachmentLimits
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.domain.CommitteeMembershipMode
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MeetingFormat
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.ProtocolConfirmationMode
import network.lapis.cloud.shared.domain.ProtocolVersionStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.io.File
import java.nio.file.Files
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid
import network.lapis.cloud.server.attachments.AttachmentTestFiles as F

private const val AGENDA_CANONICAL_ORIGIN = "https://cloud.example.org"

/** A file that the sniffer accepts as a PDF and that is exactly [size] bytes long. */
private fun agendaPdfOfSize(size: Int): ByteArray = ByteArray(size).also { F.PDF.copyInto(it) }

/**
 * V1.9.377 -- security and behaviour coverage of [registerAgendaItemAttachmentRoutes] and of the agenda attachment parts of
 * `GovernanceService` (`getMeetingDetail`, `removeAgendaItem`, `generateProtocolDraft`) on H2 and on a real PostgreSQL (the Sitzung-lock races
 * are the point of the Postgres lane). Members have real sessions (`Authorization: Bearer`), the spec depends on no seed data and never
 * calls `module()`. Helper routes under `/test/...` call the RPC service with the same session. The storage root is a fresh temp directory.
 */
abstract class AgendaItemAttachmentRoutesScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val createdMemberIds = mutableListOf<Uuid>()
        val createdCommitteeIds = mutableListOf<Uuid>()
        val createdMeetingIds = mutableListOf<Uuid>()
        val storageRoot: File = Files.createTempDirectory("agenda-attachments").toFile()

        beforeSpec { db.activate() }
        installLaneGuards(db = db)
        afterSpec {
            try {
                transaction {
                    val items =
                        AgendaItemTable
                            .selectAll()
                            .where {
                                AgendaItemTable.meetingId inList createdMeetingIds
                            }.map { it[AgendaItemTable.id] }
                    AgendaItemAttachmentTable.deleteWhere { agendaItemId inList items }
                    AuditLogEntryTable.update({ AuditLogEntryTable.actorMemberId inList createdMemberIds }) { it[actorMemberId] = null }
                    ProtocolVersionTable.deleteWhere { ProtocolVersionTable.meetingId inList createdMeetingIds }
                    MeetingTable.update({ MeetingTable.id inList createdMeetingIds }) { it[currentAgendaItemId] = null }
                    AgendaItemTable.deleteWhere { AgendaItemTable.meetingId inList createdMeetingIds }
                    MeetingTable.deleteWhere { MeetingTable.id inList createdMeetingIds }
                    CommitteeMembershipTable.deleteWhere { CommitteeMembershipTable.committeeId inList createdCommitteeIds }
                    CommitteeTable.deleteWhere { CommitteeTable.id inList createdCommitteeIds }
                    SessionTable.deleteWhere { SessionTable.memberId inList createdMemberIds }
                    AccountTable.deleteWhere { AccountTable.memberId inList createdMemberIds }
                    MemberTable.deleteWhere { MemberTable.id inList createdMemberIds }
                }
            } finally {
                storageRoot.deleteRecursively()
                db.deactivate()
            }
        }

        class Actor(
            val id: Uuid,
            val token: String,
        )

        class Sitzung(
            val committeeId: Uuid,
            val meetingId: Uuid,
            val itemIds: List<Uuid>,
        )

        fun newActor(
            role: AccountRole = AccountRole.MEMBER,
            status: MemberStatus = MemberStatus.ACTIVE,
        ): Actor {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = "Agenda Attachment Test"
                    it[email] = "agenda-attachment-$id@example.org"
                    it[MemberTable.status] = status
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                }
                AccountTable.insert {
                    it[AccountTable.id] = Uuid.random()
                    it[memberId] = id
                    it.legacyAccountRole(role = role)
                }
            }
            createdMemberIds += id
            return Actor(id, SessionStore.createSession(id).rawToken)
        }

        fun seat(
            actor: Actor,
            committee: Uuid,
            role: CommitteeRole,
        ) = transaction {
            CommitteeMembershipTable.insert {
                it[id] = Uuid.random()
                it[CommitteeMembershipTable.role] = role
                it[since] = LocalDate(2020, 1, 1)
                it[until] = null
                it[committeeId] = committee
                it[memberId] = actor.id
            }
        }

        fun newSitzung(
            items: Int = 2,
            status: MeetingStatus = MeetingStatus.PLANNED,
        ): Sitzung {
            val committee = Uuid.random()
            val meeting = Uuid.random()
            val itemIds = (1..items).map { Uuid.random() }
            transaction {
                CommitteeTable.insert {
                    it[CommitteeTable.id] = committee
                    it[name] = "AGA-${committee.toString().take(8)}"
                    it[type] = CommitteeType.WORKING_GROUP
                    it[description] = "AGA"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                    it[membershipMode] = CommitteeMembershipMode.MANUAL
                    it[ruleJson] = null
                }
                MeetingTable.insert {
                    it[MeetingTable.id] = meeting
                    it[committeeId] = committee
                    it[title] = "AGA Sitzung"
                    it[scheduledAt] = LocalDateTime(2027, 3, 1, 18, 0)
                    it[location] = null
                    it[format] = MeetingFormat.IN_PERSON
                    it[MeetingTable.status] = status
                    it[calledBy] = null
                    it[calledAt] = null
                    it[chairMemberId] = null
                    it[minuteTakerMemberId] = null
                    it[protocolDocumentId] = null
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
                itemIds.forEachIndexed { index, itemId ->
                    AgendaItemTable.insert {
                        it[AgendaItemTable.id] = itemId
                        it[AgendaItemTable.meetingId] = meeting
                        it[position] = index + 1
                        it[title] = "Punkt ${index + 1}"
                        it[description] = null
                        it[presenterMemberId] = null
                    }
                }
            }
            createdCommitteeIds += committee
            createdMeetingIds += meeting
            return Sitzung(committee, meeting, itemIds)
        }

        fun seedProtocol(
            sitzung: Sitzung,
            by: Actor,
        ) = transaction {
            ProtocolVersionTable.insert {
                it[id] = Uuid.random()
                it[meetingId] = sitzung.meetingId
                it[versionNo] = 1
                it[contentJson] = "{}"
                it[contentSha256] = "0".repeat(64)
                it[correctionNote] = null
                it[finalisedBy] = by.id
                it[finalisedAt] = LocalDateTime(2027, 3, 2, 0, 0)
                it[confirmationMode] = ProtocolConfirmationMode.APP_CONFIRMATION
                it[minutesRequired] = false
                it[status] = ProtocolVersionStatus.CONFIRMED
                it[pdfDocumentVersionId] = null
            }
        }

        fun ApplicationTestBuilder.mount(
            uploadLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
            downloadLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
        ) {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    registerAgendaItemAttachmentRoutes(
                        storageRoot = storageRoot,
                        uploadLimiter = uploadLimiter,
                        downloadLimiter = downloadLimiter,
                        canonicalOrigin = AGENDA_CANONICAL_ORIGIN,
                    )
                    // Helper routes: the real RPC service under the same bearer session.
                    get("/test/detail/{meetingId}") {
                        call.respond(
                            GovernanceService(
                                call = call,
                                documentStorageRoot = storageRoot,
                            ).getMeetingDetail(call.parameters["meetingId"]!!),
                        )
                    }
                    get("/test/draft/{meetingId}") {
                        call.respond(
                            GovernanceService(
                                call = call,
                                documentStorageRoot = storageRoot,
                            ).generateProtocolDraft(call.parameters["meetingId"]!!),
                        )
                    }
                    post("/test/status/{meetingId}/{status}") {
                        try {
                            call.respond(
                                GovernanceService(call = call, documentStorageRoot = storageRoot)
                                    .updateMeetingStatus(
                                        meetingId = call.parameters["meetingId"]!!,
                                        status = MeetingStatus.valueOf(call.parameters["status"]!!),
                                    ),
                            )
                        } catch (e: ConflictException) {
                            call.respondText(e.message, status = HttpStatusCode.Conflict)
                        }
                    }
                    delete("/test/item/{itemId}") {
                        try {
                            GovernanceService(call = call, documentStorageRoot = storageRoot).removeAgendaItem(call.parameters["itemId"]!!)
                            call.respondText("ok")
                        } catch (e: ConflictException) {
                            call.respondText(e.message, status = HttpStatusCode.Conflict)
                        } catch (_: ForbiddenException) {
                            call.respondText("forbidden", status = HttpStatusCode.Forbidden)
                        } catch (e: network.lapis.cloud.shared.rpc.NotFoundException) {
                            call.respondText(e.message, status = HttpStatusCode.NotFound)
                        }
                    }
                }
            }
        }

        fun multipart(
            bytes: ByteArray,
            fileName: String,
            declaredType: String,
            extraField: Boolean = false,
        ) = MultiPartFormDataContent(
            formData {
                if (extraField) append("recipientId", "ignored")
                append(
                    "file",
                    bytes,
                    Headers.build {
                        append(HttpHeaders.ContentDisposition, "filename=\"$fileName\"")
                        append(HttpHeaders.ContentType, declaredType)
                    },
                )
            },
        )

        suspend fun HttpClient.upload(
            actor: Actor?,
            item: Any,
            bytes: ByteArray = F.PDF,
            fileName: String = "anhang.pdf",
            declaredType: String = "application/pdf",
            origin: String? = null,
            extraField: Boolean = false,
        ): HttpResponse =
            post("/api/meetings/agenda-items/$item/attachments") {
                if (actor != null) header(HttpHeaders.Authorization, "Bearer ${actor.token}")
                if (origin != null) header(HttpHeaders.Origin, origin)
                setBody(multipart(bytes, fileName, declaredType, extraField))
            }

        suspend fun HttpResponse.attachmentId(): Uuid =
            Uuid.parse(
                Json
                    .parseToJsonElement(bodyAsText())
                    .jsonObject["attachmentId"]!!
                    .jsonPrimitive.content,
            )

        suspend fun HttpResponse.code(): String =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject["code"]!!
                .jsonPrimitive.content

        suspend fun HttpClient.download(
            actor: Actor?,
            id: Any,
        ): HttpResponse =
            get("/api/meetings/agenda-attachments/$id/download") {
                if (actor != null) header(HttpHeaders.Authorization, "Bearer ${actor.token}")
            }

        suspend fun HttpClient.remove(
            actor: Actor?,
            id: Any,
            origin: String? = null,
        ): HttpResponse =
            delete("/api/meetings/agenda-attachments/$id") {
                if (actor != null) header(HttpHeaders.Authorization, "Bearer ${actor.token}")
                if (origin != null) header(HttpHeaders.Origin, origin)
            }

        suspend fun HttpClient.rpcGet(
            actor: Actor,
            path: String,
        ): HttpResponse = get(path) { header(HttpHeaders.Authorization, "Bearer ${actor.token}") }

        suspend fun HttpClient.rpcPost(
            actor: Actor,
            path: String,
        ): HttpResponse = post(path) { header(HttpHeaders.Authorization, "Bearer ${actor.token}") }

        suspend fun HttpClient.rpcDelete(
            actor: Actor,
            path: String,
        ): HttpResponse = delete(path) { header(HttpHeaders.Authorization, "Bearer ${actor.token}") }

        fun rowCount(id: Uuid): Long =
            transaction { AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.id eq id }.count() }

        fun rowsOfItem(item: Uuid): Long =
            transaction { AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.agendaItemId eq item }.count() }

        fun filesOfItem(item: Uuid): Int = storageRoot.resolve("agenda/$item").listFiles()?.size ?: 0

        fun storageKeyOf(id: Uuid): String =
            transaction {
                AgendaItemAttachmentTable
                    .selectAll()
                    .where {
                        AgendaItemAttachmentTable.id eq id
                    }.single()[AgendaItemAttachmentTable.storageKey]
            }

        fun attachmentsInDetail(body: String): List<String> {
            val agenda = Json.parseToJsonElement(body).jsonObject["agenda"]!!
            return (agenda as kotlinx.serialization.json.JsonArray).flatMap { item ->
                (item.jsonObject["attachments"] as kotlinx.serialization.json.JsonArray?)
                    .orEmpty()
                    .map { it.jsonObject["fileName"]!!.jsonPrimitive.content }
            }
        }

        fun auditSnapshots(meeting: Uuid): List<String> =
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where { AuditLogEntryTable.entityId eq meeting }
                    .mapNotNull { it[AuditLogEntryTable.afterSnapshot] }
            }

        suspend fun recorder(sitzung: Sitzung): Actor = newActor().also { seat(it, sitzung.committeeId, CommitteeRole.SECRETARY) }

        test("happy path: the recording office uploads, every member lists and downloads it hardened, audit carries no file name") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val item = sitzung.itemIds[0]
                val secretary = recorder(sitzung)
                val bob = newActor()
                val created = client.upload(secretary, item, fileName = "Beschlussvorlage Käfer.pdf", declaredType = "text/html")
                created.status shouldBe HttpStatusCode.Created
                val id = created.attachmentId()
                storageKeyOf(id) shouldBe "agenda/$item/$id.bin"
                storageRoot.resolve("agenda/$item/$id.bin").exists() shouldBe true
                transaction { AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.id eq id }.single() }
                    .get(AgendaItemAttachmentTable.mimeType) shouldBe "application/pdf"

                val detail = client.rpcGet(bob, "/test/detail/${sitzung.meetingId}").bodyAsText()
                attachmentsInDetail(detail) shouldBe listOf("Beschlussvorlage Käfer.pdf")
                detail shouldContain "\"attachmentsLocked\":false"
                for (viewer in listOf(secretary, bob)) {
                    val download = client.download(viewer, id)
                    download.status shouldBe HttpStatusCode.OK
                    download.bodyAsBytes().toList() shouldBe F.PDF.toList()
                    download.headers[HttpHeaders.ContentType] shouldBe "application/pdf"
                    download.headers[HttpHeaders.ContentDisposition]!! shouldContain "attachment"
                    download.headers["X-Content-Type-Options"] shouldBe "nosniff"
                    download.headers[HttpHeaders.CacheControl] shouldBe "private, no-store"
                    download.headers["Content-Security-Policy"] shouldBe "default-src 'none'; sandbox"
                    download.headers["Cross-Origin-Resource-Policy"] shouldBe "same-origin"
                }
                val audits = auditSnapshots(sitzung.meetingId).filter { it.contains("AGENDA_ATTACHMENT_ADDED") }
                audits.size shouldBe 1
                audits.single() shouldContain id.toString()
                audits.single() shouldNotContain "Käfer"
                audits.single() shouldNotContain "Beschlussvorlage"
            }
        }

        test("removing deletes row and file, audits MANUAL without the name; the detail no longer lists it") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val item = sitzung.itemIds[0]
                val secretary = recorder(sitzung)
                val id = client.upload(secretary, item, fileName = "weg.pdf").attachmentId()
                client.remove(secretary, id).status shouldBe HttpStatusCode.NoContent
                rowCount(id) shouldBe 0L
                filesOfItem(item) shouldBe 0
                client.remove(secretary, id).status shouldBe HttpStatusCode.NotFound
                attachmentsInDetail(client.rpcGet(secretary, "/test/detail/${sitzung.meetingId}").bodyAsText()) shouldBe emptyList()
                val removed = auditSnapshots(sitzung.meetingId).filter { it.contains("AGENDA_ATTACHMENT_REMOVED") }
                removed.size shouldBe 1
                removed.single() shouldContain "MANUAL"
                removed.single() shouldNotContain "weg.pdf"
            }
        }

        test("limits: 5 files per item, 20 MiB per item, 10 MiB per file, duplicate names (case/NFC), other items are independent") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val item = sitzung.itemIds[0]
                val secretary = recorder(sitzung)
                (1..5).forEach { client.upload(secretary, item, fileName = "f$it.pdf").status shouldBe HttpStatusCode.Created }
                val sixth = client.upload(secretary, item, fileName = "f6.pdf")
                sixth.status shouldBe HttpStatusCode.Conflict
                sixth.code() shouldBe "TOO_MANY"
                filesOfItem(item) shouldBe 5
                client.upload(secretary, sitzung.itemIds[1], fileName = "f1.pdf").status shouldBe HttpStatusCode.Created

                val big = newSitzung().itemIds[0]
                val bigSecretary =
                    recorder(
                        Sitzung(
                            committeeId =
                                transaction {
                                    MeetingTable
                                        .selectAll()
                                        .where {
                                            MeetingTable.id eq
                                                createdMeetingIds.last()
                                        }.single()[MeetingTable.committeeId]
                                },
                            meetingId = createdMeetingIds.last(),
                            itemIds = listOf(big),
                        ),
                    )
                val tenMiB = AttachmentRules.MAX_FILE_BYTES.toInt()
                client.upload(bigSecretary, big, bytes = agendaPdfOfSize(tenMiB), fileName = "a.pdf").status shouldBe HttpStatusCode.Created
                client.upload(bigSecretary, big, bytes = agendaPdfOfSize(tenMiB), fileName = "b.pdf").status shouldBe HttpStatusCode.Created
                val third = client.upload(bigSecretary, big, bytes = agendaPdfOfSize(100), fileName = "c.pdf")
                third.status shouldBe HttpStatusCode.Conflict
                third.code() shouldBe "TOTAL_TOO_LARGE"
                val tooBig = client.upload(secretary, sitzung.itemIds[1], bytes = agendaPdfOfSize(tenMiB + 1), fileName = "z.pdf")
                tooBig.status shouldBe HttpStatusCode.PayloadTooLarge
                tooBig.code() shouldBe "FILE_TOO_LARGE"

                val dup = client.upload(secretary, sitzung.itemIds[1], fileName = "F1.PDF")
                dup.status shouldBe HttpStatusCode.Conflict
                dup.code() shouldBe "DUPLICATE_NAME"
            }
        }

        test("the rolling-window budget per uploader answers RATE_LIMITED") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                transaction {
                    // Fill the window with rows of other items (kept below the per-item limits).
                    repeat(AgendaAttachmentLimits.MAX_FILES_PER_WINDOW) { index ->
                        AgendaItemAttachmentTable.insert {
                            it[id] = Uuid.random()
                            it[agendaItemId] = sitzung.itemIds[1]
                            it[uploaderId] = secretary.id
                            it[storageKey] = "agenda/filler/${Uuid.random()}.bin"
                            it[originalFilename] = "x$index.pdf"
                            it[nameKey] = "x$index.pdf"
                            it[mimeType] = "application/pdf"
                            it[textCharset] = null
                            it[sizeBytes] = 10
                            it[sha256] = "h"
                            it[createdAt] =
                                network.lapis.cloud.server.db.DbClock
                                    .nowLocalDateTime()
                        }
                    }
                }
                val refused = client.upload(secretary, sitzung.itemIds[0])
                refused.status shouldBe HttpStatusCode.TooManyRequests
                refused.code() shouldBe "RATE_LIMITED"
                filesOfItem(sitzung.itemIds[0]) shouldBe 0
            }
        }

        test("the request limiter answers RATE_LIMITED 429 for upload and download") {
            testApplication {
                mount(
                    uploadLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 1.minutes),
                    downloadLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 1.minutes),
                )
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val id = client.upload(secretary, sitzung.itemIds[0]).attachmentId()
                client.upload(secretary, sitzung.itemIds[0], fileName = "b.pdf").status shouldBe HttpStatusCode.TooManyRequests
                client.download(secretary, id).status shouldBe HttpStatusCode.OK
                client.download(secretary, id).status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("type and content: svg/html/exe refused, PNG bytes as .pdf refused, macro docx refused, client content type ignored") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val item = sitzung.itemIds[0]
                val secretary = recorder(sitzung)
                for (name in listOf("a.svg", "a.html", "a.exe")) {
                    val response = client.upload(secretary, item, fileName = name)
                    response.status shouldBe HttpStatusCode.UnsupportedMediaType
                    response.code() shouldBe "TYPE_NOT_ALLOWED"
                }
                val spoof = client.upload(secretary, item, bytes = F.PNG, fileName = "fake.pdf")
                spoof.status shouldBe HttpStatusCode.UnsupportedMediaType
                spoof.code() shouldBe "CONTENT_MISMATCH"
                val macro =
                    client.upload(
                        secretary,
                        item,
                        bytes = F.docx(extraEntries = listOf("word/vbaProject.bin" to byteArrayOf(1, 2, 3))),
                        fileName = "m.docx",
                    )
                macro.status shouldBe HttpStatusCode.UnsupportedMediaType
                macro.code() shouldBe "MACRO_OR_EMBEDDED"
                rowsOfItem(item) shouldBe 0L
                filesOfItem(item) shouldBe 0
            }
        }

        test("hostile file names never reach the storage key or leave the storage root") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val item = sitzung.itemIds[0]
                val secretary = recorder(sitzung)
                for (name in listOf("../../etc/passwd.pdf", "a\\..\\b.pdf", "<script>alert(1)</script>.pdf", "x".repeat(300) + ".pdf")) {
                    val response = client.upload(secretary, item, fileName = name)
                    if (response.status == HttpStatusCode.Created) {
                        val id = response.attachmentId()
                        storageKeyOf(id) shouldBe "agenda/$item/$id.bin"
                        val stored =
                            transaction { AgendaItemAttachmentTable.selectAll().where { AgendaItemAttachmentTable.id eq id }.single() }
                        val shown = stored[AgendaItemAttachmentTable.originalFilename]
                        shown shouldNotContain "/"
                        shown shouldNotContain "\\"
                        (shown.length <= AttachmentRules.MAX_NAME_CHARS) shouldBe true
                    } else {
                        response.status shouldBe HttpStatusCode.BadRequest
                        response.code() shouldBe "INVALID_NAME"
                    }
                }
                storageRoot
                    .resolve("agenda")
                    .walkTopDown()
                    .filter { it.isFile }
                    .all { it.name.endsWith(".bin") } shouldBe true
                (storageRoot.parentFile.resolve("passwd.pdf").exists()) shouldBe false
            }
        }

        test("no session: upload, delete and download answer 401") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val id = client.upload(secretary, sitzung.itemIds[0]).attachmentId()
                client.upload(null, sitzung.itemIds[0]).status shouldBe HttpStatusCode.Unauthorized
                client.remove(null, id).status shouldBe HttpStatusCode.Unauthorized
                client.download(null, id).status shouldBe HttpStatusCode.Unauthorized
                rowCount(id) shouldBe 1L
            }
        }

        test("foreign access: no role, wrong committee, outsiders, malformed ids all get the SAME not-found; foreign origin is refused") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val other = newSitzung()
                val secretary = recorder(sitzung)
                val otherSecretary = recorder(other)
                val plain = newActor()
                val friend = newActor(status = MemberStatus.FRIEND)
                val withdrawn = newActor(status = MemberStatus.WITHDRAWN)
                val id = client.upload(secretary, sitzung.itemIds[0]).attachmentId()

                val refusals = mutableListOf<HttpResponse>()
                refusals += client.upload(plain, sitzung.itemIds[0])
                refusals += client.upload(otherSecretary, sitzung.itemIds[0])
                refusals += client.upload(friend, sitzung.itemIds[0])
                refusals += client.upload(secretary, Uuid.random())
                refusals += client.upload(secretary, "not-a-uuid")
                refusals += client.remove(plain, id)
                refusals += client.remove(otherSecretary, id)
                refusals += client.remove(secretary, Uuid.random())
                refusals += client.remove(secretary, "not-a-uuid")
                refusals += client.download(friend, id)
                refusals += client.download(withdrawn, id)
                refusals += client.download(plain, Uuid.random())
                refusals += client.download(plain, "not-a-uuid")
                val bodies = refusals.map { it.status to it.bodyAsText() }
                bodies.map { it.first }.toSet() shouldBe setOf(HttpStatusCode.NotFound)
                bodies.map { it.second }.toSet() shouldBe setOf("""{"code":"NOT_FOUND"}""")
                refusals.forEach { it.headers[HttpHeaders.CacheControl] shouldBe "no-store" }
                rowCount(id) shouldBe 1L
                rowsOfItem(sitzung.itemIds[0]) shouldBe 1L

                client.upload(secretary, sitzung.itemIds[0], fileName = "o.pdf", origin = "https://evil.example").code() shouldBe
                    "INVALID_ORIGIN"
                client.remove(secretary, id, origin = "https://evil.example").code() shouldBe "INVALID_ORIGIN"
                // an unexpected extra form field is ignored, the file is judged on its own
                client.upload(secretary, sitzung.itemIds[0], fileName = "e.pdf", extraField = true).status shouldBe HttpStatusCode.Created
                filesOfItem(sitzung.itemIds[0]) shouldBe 2
            }
        }

        test("only active organization members see attachments: since V1.9.388 a friend gets no detail at all") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val friend = newActor(status = MemberStatus.FRIEND)
                client.upload(secretary, sitzung.itemIds[0], fileName = "intern.pdf").status shouldBe HttpStatusCode.Created
                val asMember = client.rpcGet(secretary, "/test/detail/${sitzung.meetingId}").bodyAsText()
                attachmentsInDetail(asMember) shouldBe listOf("intern.pdf")
                // V1.9.388: the governance read gate refuses the whole detail (the test route has no StatusPages: the refusal is a 500)
                val friendResponse = client.rpcGet(friend, "/test/detail/${sitzung.meetingId}")
                friendResponse.status shouldNotBe HttpStatusCode.OK
                friendResponse.bodyAsText() shouldNotContain "intern.pdf"
            }
        }

        test("freeze: a HELD Sitzung and an established Protokoll refuse upload and delete with LOCKED, reading stays possible") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val id = client.upload(secretary, sitzung.itemIds[0]).attachmentId()
                client.rpcPost(secretary, "/test/status/${sitzung.meetingId}/HELD").status shouldBe HttpStatusCode.OK
                val upload = client.upload(secretary, sitzung.itemIds[0], fileName = "late.pdf")
                upload.status shouldBe HttpStatusCode.Conflict
                upload.code() shouldBe "LOCKED"
                filesOfItem(sitzung.itemIds[0]) shouldBe 1
                val remove = client.remove(secretary, id)
                remove.status shouldBe HttpStatusCode.Conflict
                remove.code() shouldBe "LOCKED"
                rowCount(id) shouldBe 1L
                client.download(secretary, id).status shouldBe HttpStatusCode.OK
                client.rpcGet(secretary, "/test/detail/${sitzung.meetingId}").bodyAsText() shouldContain "\"attachmentsLocked\":true"

                val protocolled = newSitzung()
                val protocolSecretary = recorder(protocolled)
                val protocolId = client.upload(protocolSecretary, protocolled.itemIds[0]).attachmentId()
                seedProtocol(protocolled, protocolSecretary)
                client.upload(protocolSecretary, protocolled.itemIds[0], fileName = "x.pdf").code() shouldBe "LOCKED"
                client.remove(protocolSecretary, protocolId).code() shouldBe "LOCKED"
                client.rpcGet(protocolSecretary, "/test/detail/${protocolled.meetingId}").bodyAsText() shouldContain
                    "\"attachmentsLocked\":true"
            }
        }

        test("removing an agenda item deletes its attachment rows and files and audits each; a refused removal keeps both") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val item = sitzung.itemIds[0]
                val ids = (1..3).map { client.upload(secretary, item, fileName = "k$it.pdf").attachmentId() }
                val keys = ids.map { storageKeyOf(it) }
                client.rpcDelete(secretary, "/test/item/$item").bodyAsText() shouldBe "ok"
                ids.forEach { rowCount(it) shouldBe 0L }
                keys.forEach { storageRoot.resolve(it).exists() shouldBe false }
                val removed = auditSnapshots(sitzung.meetingId).filter { it.contains("AGENDA_ITEM_REMOVED") }
                removed.size shouldBe 3
                removed.forEach { it shouldNotContain "k1.pdf" }

                // Gegenprobe 1: an established Protokoll version (no LOCKED draft) freezes the files -> removal refused, rows and files stay.
                val keep = newSitzung()
                val keepSecretary = recorder(keep)
                val keepId = client.upload(keepSecretary, keep.itemIds[0], fileName = "bleibt.pdf").attachmentId()
                seedProtocol(keep, keepSecretary)
                client.rpcDelete(keepSecretary, "/test/item/${keep.itemIds[0]}").status shouldBe HttpStatusCode.Conflict
                rowCount(keepId) shouldBe 1L
                storageRoot.resolve(storageKeyOf(keepId)).exists() shouldBe true

                // Gegenprobe 2: a HELD Sitzung without any Protokoll draft is frozen too.
                val held = newSitzung()
                val heldSecretary = recorder(held)
                val heldId = client.upload(heldSecretary, held.itemIds[0], fileName = "held.pdf").attachmentId()
                client.rpcPost(heldSecretary, "/test/status/${held.meetingId}/HELD").status shouldBe HttpStatusCode.OK
                client.rpcDelete(heldSecretary, "/test/item/${held.itemIds[0]}").status shouldBe HttpStatusCode.Conflict
                rowCount(heldId) shouldBe 1L
                storageRoot.resolve(storageKeyOf(heldId)).exists() shouldBe true
            }
        }

        test("REST/draft do not leak: the Protokoll draft never carries attachments") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                client.upload(secretary, sitzung.itemIds[0], fileName = "nicht-im-protokoll.pdf").status shouldBe HttpStatusCode.Created
                val draft = client.rpcGet(secretary, "/test/draft/${sitzung.meetingId}").bodyAsText()
                draft shouldNotContain "nicht-im-protokoll.pdf"
            }
        }

        test("parallel uploads never exceed 5 files per item and leave no orphan files") {
            testApplication {
                mount()
                val sitzung = newSitzung()
                val secretary = recorder(sitzung)
                val item = sitzung.itemIds[0]
                val responses =
                    coroutineScope {
                        (1..12)
                            .map { index ->
                                async { client.upload(secretary, item, fileName = "p$index.pdf") }
                            }.awaitAll()
                    }
                responses.count { it.status == HttpStatusCode.Created } shouldBe AttachmentRules.MAX_FILES
                responses.filter { it.status != HttpStatusCode.Created }.map { it.code() }.toSet() shouldContainExactly setOf("TOO_MANY")
                rowsOfItem(item) shouldBe AttachmentRules.MAX_FILES.toLong()
                filesOfItem(item) shouldBe AttachmentRules.MAX_FILES
            }
        }

        test("an upload racing the status change to HELD: never a row created after the freeze, the loser gets LOCKED, no orphan file") {
            testApplication {
                mount()
                repeat(3) {
                    val sitzung = newSitzung()
                    val secretary = recorder(sitzung)
                    val item = sitzung.itemIds[0]
                    val (upload, status) =
                        coroutineScope {
                            val u = async { client.upload(secretary, item, fileName = "race.pdf") }
                            val s = async { client.rpcPost(secretary, "/test/status/${sitzung.meetingId}/HELD") }
                            u.await() to s.await()
                        }
                    status.status shouldBe HttpStatusCode.OK
                    if (upload.status == HttpStatusCode.Created) {
                        rowsOfItem(item) shouldBe 1L
                        filesOfItem(item) shouldBe 1
                    } else {
                        upload.code() shouldBe "LOCKED"
                        rowsOfItem(item) shouldBe 0L
                        filesOfItem(item) shouldBe 0
                    }
                    // from now on frozen
                    client.upload(secretary, item, fileName = "after.pdf").code() shouldBe "LOCKED"
                }
            }
        }

        test("an upload racing removeAgendaItem: no row without its item, no orphan file") {
            testApplication {
                mount()
                repeat(3) {
                    val sitzung = newSitzung()
                    val secretary = recorder(sitzung)
                    val item = sitzung.itemIds[0]
                    client.upload(secretary, item, fileName = "vorher.pdf").status shouldBe HttpStatusCode.Created
                    val (upload, removal) =
                        coroutineScope {
                            val u = async { client.upload(secretary, item, fileName = "race.pdf") }
                            val r = async { client.rpcDelete(secretary, "/test/item/$item") }
                            u.await() to r.await()
                        }
                    removal.status shouldBe HttpStatusCode.OK
                    rowsOfItem(item) shouldBe 0L
                    filesOfItem(item) shouldBe 0
                    (upload.status == HttpStatusCode.Created || upload.status == HttpStatusCode.NotFound) shouldBe true
                }
            }
        }
    })
