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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.CommitteeTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.MotionAttachmentTable
import network.lapis.cloud.server.db.generated.MotionTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.governance.attachments.MotionAttachmentPendingPoller
import network.lapis.cloud.server.governance.attachments.MotionAttachmentStore
import network.lapis.cloud.server.rpc.GovernanceService
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AttachmentRules
import network.lapis.cloud.shared.domain.CommitteeType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.domain.MotionInput
import network.lapis.cloud.shared.domain.MotionReviewDecision
import network.lapis.cloud.shared.domain.MotionStatus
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

private const val MOTION_CANONICAL_ORIGIN = "https://cloud.example.org"

/** A file that the sniffer accepts as a PDF and that is exactly [size] bytes long. */
private fun motionPdfOfSize(size: Int): ByteArray = ByteArray(size).also { F.PDF.copyInto(it) }

/**
 * V1.9.369 -- security and behaviour coverage of [registerMotionAttachmentRoutes] and of
 * `GovernanceService.submitMotionWithAttachments` on H2 and on a real PostgreSQL (the row-lock races are the point of the Postgres lane).
 * Members have real sessions (`Authorization: Bearer`), the spec depends on no seed data and never calls `module()`. Helper routes under
 * `/test/...` call the RPC service with the same session. The storage root is a fresh temp directory. Motions go to a GENERAL_ASSEMBLY
 * committee created per spec (every active member may submit there).
 */
abstract class MotionAttachmentRoutesScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val createdMemberIds = mutableListOf<Uuid>()
        val createdCommitteeIds = mutableListOf<Uuid>()
        val storageRoot: File = Files.createTempDirectory("motion-attachments").toFile()

        beforeSpec { db.activate() }
        installLaneGuards(db = db)
        afterSpec {
            try {
                transaction {
                    MotionAttachmentTable.deleteWhere { uploaderId inList createdMemberIds }
                    MotionTable.deleteWhere { MotionTable.submitterMemberId inList createdMemberIds }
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

        fun newActor(
            role: AccountRole = AccountRole.MEMBER,
            status: MemberStatus = MemberStatus.ACTIVE,
        ): Actor {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = "Motion Attachment Test"
                    it[email] = "motion-attachment-$id@example.org"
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

        val committeeId: Uuid by lazy {
            val id = Uuid.random()
            transaction {
                CommitteeTable.insert {
                    it[CommitteeTable.id] = id
                    it[name] = "Motion attachment test assembly $id"
                    it[type] = CommitteeType.GENERAL_ASSEMBLY
                    it[description] = "Testcommittee"
                    it[active] = true
                    it[quorumPercent] = 50
                    it[createdAt] = LocalDateTime(2026, 1, 1, 0, 0)
                }
            }
            createdCommitteeIds += id
            id
        }

        fun ApplicationTestBuilder.mount(
            uploadLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
            downloadLimiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10_000, window = 1.minutes),
        ) {
            application {
                install(ContentNegotiation) { json() }
                routing {
                    registerMotionAttachmentRoutes(
                        storageRoot = storageRoot,
                        uploadLimiter = uploadLimiter,
                        downloadLimiter = downloadLimiter,
                        canonicalOrigin = MOTION_CANONICAL_ORIGIN,
                    )
                    // Helper routes: the real RPC service under the same bearer session. `plain=true` uses submitMotion.
                    post("/test/submit") {
                        val ids =
                            call.request.queryParameters
                                .getAll("id")
                                .orEmpty()
                        val amends = call.request.queryParameters["amends"]
                        val input =
                            MotionInput(
                                targetCommitteeId = committeeId.toString(),
                                title = "Antrag",
                                rationale = "Begruendung",
                                text = "Text",
                                amendsMotionId = amends,
                            )
                        try {
                            val service = GovernanceService(call = call)
                            call.respond(
                                if (call.request.queryParameters["plain"] == "true") {
                                    service.submitMotion(input = input)
                                } else {
                                    service.submitMotionWithAttachments(input = input, attachmentIds = ids)
                                },
                            )
                        } catch (e: ConflictException) {
                            call.respondText(e.message, status = HttpStatusCode.Conflict)
                        } catch (_: ForbiddenException) {
                            call.respondText("forbidden", status = HttpStatusCode.Forbidden)
                        }
                    }
                    get("/test/motion/{id}") { call.respond(GovernanceService(call = call).getMotion(call.parameters["id"]!!)) }
                    get("/test/motions") {
                        call.respond(
                            GovernanceService(
                                call = call,
                            ).listMotions(targetCommitteeId = committeeId.toString(), status = null, amendsMotionId = null),
                        )
                    }
                    post("/test/withdraw/{id}") { call.respond(GovernanceService(call = call).withdrawMotion(call.parameters["id"]!!)) }
                    post("/test/reject/{id}") {
                        call.respond(
                            GovernanceService(
                                call = call,
                            ).reviewMotion(id = call.parameters["id"]!!, decision = MotionReviewDecision.REJECT, note = "nein"),
                        )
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
            bytes: ByteArray = F.PDF,
            fileName: String = "anhang.pdf",
            declaredType: String = "application/pdf",
            origin: String? = null,
            extraField: Boolean = false,
        ): HttpResponse =
            post("/api/motions/attachments") {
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

        suspend fun HttpResponse.motionId(): Uuid =
            Uuid.parse(
                Json
                    .parseToJsonElement(bodyAsText())
                    .jsonObject["id"]!!
                    .jsonPrimitive.content,
            )

        suspend fun HttpResponse.attachmentNames(): List<String> =
            Json
                .parseToJsonElement(bodyAsText())
                .jsonObject["attachments"]!!
                .jsonArray
                .map { it.jsonObject["fileName"]!!.jsonPrimitive.content }

        suspend fun HttpClient.download(
            actor: Actor?,
            id: Any,
        ): HttpResponse =
            get("/api/motions/attachments/$id/download") {
                if (actor != null) header(HttpHeaders.Authorization, "Bearer ${actor.token}")
            }

        suspend fun HttpClient.remove(
            actor: Actor,
            id: Any,
            origin: String? = null,
        ): HttpResponse =
            delete("/api/motions/attachments/$id") {
                header(HttpHeaders.Authorization, "Bearer ${actor.token}")
                if (origin != null) header(HttpHeaders.Origin, origin)
            }

        suspend fun HttpClient.submit(
            actor: Actor,
            ids: List<Any>,
            amends: Uuid? = null,
            plain: Boolean = false,
        ): HttpResponse =
            post("/test/submit") {
                header(HttpHeaders.Authorization, "Bearer ${actor.token}")
                url {
                    ids.forEach { parameters.append("id", it.toString()) }
                    if (amends != null) parameters.append("amends", amends.toString())
                    if (plain) parameters.append("plain", "true")
                }
            }

        suspend fun HttpClient.rpcGet(
            actor: Actor,
            path: String,
        ): HttpResponse = get(path) { header(HttpHeaders.Authorization, "Bearer ${actor.token}") }

        suspend fun HttpClient.rpcPost(
            actor: Actor,
            path: String,
        ): HttpResponse = post(path) { header(HttpHeaders.Authorization, "Bearer ${actor.token}") }

        fun rowOf(id: Uuid) = transaction { MotionAttachmentTable.selectAll().where { MotionAttachmentTable.id eq id }.single() }

        fun rowCount(id: Uuid): Long = transaction { MotionAttachmentTable.selectAll().where { MotionAttachmentTable.id eq id }.count() }

        fun rowsOf(uploader: Actor): Long =
            transaction { MotionAttachmentTable.selectAll().where { MotionAttachmentTable.uploaderId eq uploader.id }.count() }

        fun motionCount(submitter: Actor): Long =
            transaction { MotionTable.selectAll().where { MotionTable.submitterMemberId eq submitter.id }.count() }

        fun filesOf(uploader: Actor): Int = storageRoot.resolve("motion/${uploader.id}").listFiles()?.size ?: 0

        test(
            "happy path: upload pending, submit with the id, getMotion/listMotions/withdraw carry it, every member downloads it hardened",
        ) {
            testApplication {
                mount()
                val alice = newActor()
                val bob = newActor()
                val created = client.upload(alice, fileName = "Entwurf Käfer.pdf", declaredType = "text/html")
                created.status shouldBe HttpStatusCode.Created
                val id = created.attachmentId()
                val row = rowOf(id)
                row[MotionAttachmentTable.mimeType] shouldBe "application/pdf"
                row[MotionAttachmentTable.motionId] shouldBe null
                row[MotionAttachmentTable.storageKey] shouldBe "motion/${alice.id}/$id.bin"
                storageRoot.resolve(row[MotionAttachmentTable.storageKey]).exists() shouldBe true

                // pending: only the uploader
                client.download(alice, id).status shouldBe HttpStatusCode.OK
                client.download(bob, id).status shouldBe HttpStatusCode.NotFound

                val submitted = client.submit(alice, listOf(id))
                submitted.status shouldBe HttpStatusCode.OK
                submitted.attachmentNames() shouldBe listOf("Entwurf Käfer.pdf")
                val motionId = submitted.motionId()
                rowOf(id)[MotionAttachmentTable.motionId] shouldBe motionId

                client.rpcGet(bob, "/test/motion/$motionId").attachmentNames() shouldBe listOf("Entwurf Käfer.pdf")
                val listed = client.rpcGet(bob, "/test/motions").bodyAsText()
                listed shouldContain "\"fileName\":\"Entwurf Käfer.pdf\""
                for (viewer in listOf(alice, bob)) {
                    val download = client.download(viewer, id)
                    download.status shouldBe HttpStatusCode.OK
                    download.bodyAsBytes().toList() shouldBe F.PDF.toList()
                    download.headers[HttpHeaders.ContentType] shouldBe "application/pdf"
                    download.headers[HttpHeaders.ContentDisposition]!! shouldContain "attachment"
                    download.headers["X-Content-Type-Options"] shouldBe "nosniff"
                    download.headers[HttpHeaders.CacheControl] shouldBe "private, no-store"
                    download.headers["Content-Security-Policy"] shouldBe "default-src 'none'; sandbox"
                }
                // the answers of the other service methods carry the attachments too
                val withdrawn = client.rpcPost(alice, "/test/withdraw/$motionId")
                withdrawn.attachmentNames() shouldBe listOf("Entwurf Käfer.pdf")
            }
        }

        test("getMotion/listMotions give the attachment links only to active members; since V1.9.388 an outsider gets no motion at all") {
            testApplication {
                mount()
                val alice = newActor()
                val friend = newActor(status = MemberStatus.FRIEND)
                val donor = newActor(status = MemberStatus.DONOR)
                val id = client.upload(alice, fileName = "Nur fuer Mitglieder.pdf").attachmentId()
                val motionId = client.submit(alice, listOf(id)).motionId()
                client.rpcGet(alice, "/test/motion/$motionId").attachmentNames() shouldBe listOf("Nur fuer Mitglieder.pdf")
                for (outsider in listOf(friend, donor)) {
                    // V1.9.388: the governance read gate refuses both reads (the test route has no StatusPages: the refusal is a 500)
                    val one = client.rpcGet(outsider, "/test/motion/$motionId")
                    one.status shouldNotBe HttpStatusCode.OK
                    val listedResponse = client.rpcGet(outsider, "/test/motions")
                    listedResponse.status shouldNotBe HttpStatusCode.OK
                    listedResponse.bodyAsText() shouldNotContain "Nur fuer Mitglieder.pdf"
                    client.download(outsider, id).status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("submitMotion without attachments behaves as before: no attachments, no member lock needed") {
            testApplication {
                mount()
                val alice = newActor()
                val plain = client.submit(alice, emptyList(), plain = true)
                plain.status shouldBe HttpStatusCode.OK
                plain.attachmentNames() shouldBe emptyList()
                val viaNew = client.submit(alice, emptyList())
                viaNew.status shouldBe HttpStatusCode.OK
                viaNew.attachmentNames() shouldBe emptyList()
            }
        }

        test("a pending file can be deleted (row and file); DELETE after submit is 404 and the file stays") {
            testApplication {
                mount()
                val alice = newActor()
                val id = client.upload(alice).attachmentId()
                filesOf(alice) shouldBe 1
                client.remove(alice, id).status shouldBe HttpStatusCode.NoContent
                rowsOf(alice) shouldBe 0L
                filesOf(alice) shouldBe 0
                val kept = client.upload(alice, fileName = "bleibt.pdf").attachmentId()
                client.submit(alice, listOf(kept)).status shouldBe HttpStatusCode.OK
                client.remove(alice, kept).status shouldBe HttpStatusCode.NotFound
                rowCount(kept) shouldBe 1L
                storageRoot.resolve("motion/${alice.id}/$kept.bin").exists() shouldBe true
            }
        }

        test("limits: the 6th pending file is TOO_MANY, 10 MiB + 1 is FILE_TOO_LARGE and leaves no file") {
            testApplication {
                mount()
                val alice = newActor()
                repeat(AttachmentRules.MAX_FILES) { index ->
                    client.upload(alice, fileName = "a$index.pdf").status shouldBe HttpStatusCode.Created
                }
                val sixth = client.upload(alice, fileName = "sechs.pdf")
                sixth.status shouldBe HttpStatusCode.Conflict
                sixth.code() shouldBe "TOO_MANY"
                filesOf(alice) shouldBe AttachmentRules.MAX_FILES
                val bob = newActor()
                val tooLarge = client.upload(bob, motionPdfOfSize((AttachmentRules.MAX_FILE_BYTES + 1).toInt()))
                tooLarge.status shouldBe HttpStatusCode.PayloadTooLarge
                tooLarge.code() shouldBe "FILE_TOO_LARGE"
                filesOf(bob) shouldBe 0
                client.upload(bob, motionPdfOfSize(AttachmentRules.MAX_FILE_BYTES.toInt())).status shouldBe HttpStatusCode.Created
            }
        }

        test("limits: more than 20 MiB pending is TOTAL_TOO_LARGE, a duplicate name is DUPLICATE_NAME") {
            testApplication {
                mount()
                val alice = newActor()
                val ten = motionPdfOfSize(AttachmentRules.MAX_FILE_BYTES.toInt())
                client.upload(alice, ten, "eins.pdf").status shouldBe HttpStatusCode.Created
                client.upload(alice, ten, "zwei.pdf").status shouldBe HttpStatusCode.Created
                val third = client.upload(alice, F.PDF, "drei.pdf")
                third.status shouldBe HttpStatusCode.Conflict
                third.code() shouldBe "TOTAL_TOO_LARGE"
                val dup = client.upload(alice, F.PDF, "EINS.PDF")
                dup.status shouldBe HttpStatusCode.Conflict
                dup.code() shouldBe "TOTAL_TOO_LARGE" // the size check comes first; a fresh member shows the name check:
                val bob = newActor()
                client.upload(bob, fileName = "Café.pdf").status shouldBe HttpStatusCode.Created
                client.upload(bob, fileName = "CAFÉ.PDF").code() shouldBe "DUPLICATE_NAME"
            }
        }

        test("limits: SUBMITTED attachments count against the rolling 24 h budget, the upload-submit loop is capped (PENDING_LIMIT)") {
            testApplication {
                mount()
                val alice = newActor()
                val ten = motionPdfOfSize(AttachmentRules.MAX_FILE_BYTES.toInt())
                repeat(5) { round ->
                    val a = client.upload(alice, ten, "a$round.pdf")
                    a.status shouldBe HttpStatusCode.Created
                    val b = client.upload(alice, ten, "b$round.pdf")
                    b.status shouldBe HttpStatusCode.Created
                    client.submit(alice, listOf(a.attachmentId(), b.attachmentId())).status shouldBe HttpStatusCode.OK
                }
                val filesBefore = filesOf(alice)
                val over = client.upload(alice, ten, "ueber.pdf")
                over.status shouldBe HttpStatusCode.Conflict
                over.code() shouldBe "PENDING_LIMIT"
                filesOf(alice) shouldBe filesBefore
            }
        }

        test("TYPE refusals: exe, html, svg, zip, no extension; wrong content; macro in OOXML; no file stays") {
            testApplication {
                mount()
                val alice = newActor()
                listOf("virus.exe", "seite.html", "bild.svg", "archiv.zip", "ohne-endung").forEach { name ->
                    val response = client.upload(alice, F.PDF, name)
                    response.status shouldBe HttpStatusCode.UnsupportedMediaType
                    response.code() shouldBe "TYPE_NOT_ALLOWED"
                }
                val mismatch = client.upload(alice, F.PNG, "falsch.pdf")
                mismatch.status shouldBe HttpStatusCode.UnsupportedMediaType
                mismatch.code() shouldBe "CONTENT_MISMATCH"
                val macro = client.upload(alice, F.docx(listOf("word/vbaProject.bin" to byteArrayOf(1))), "makro.docx")
                macro.status shouldBe HttpStatusCode.UnsupportedMediaType
                macro.code() shouldBe "MACRO_OR_EMBEDDED"
                rowsOf(alice) shouldBe 0L
                filesOf(alice) shouldBe 0
                // an unexpected extra form field does not matter (ignored), the file is judged on its own
                client.upload(alice, extraField = true).status shouldBe HttpStatusCode.Created
            }
        }

        test("error bodies carry only the fixed code, never the file name") {
            testApplication {
                mount()
                val alice = newActor()
                val body = client.upload(alice, F.PDF, "geheim-<script>.exe").bodyAsText()
                body shouldBe "{\"code\":\"TYPE_NOT_ALLOWED\"}"
                body shouldNotContain "geheim"
            }
        }

        test("manipulation: foreign, used, duplicated, malformed, unknown ids and six ids fail uniformly; NO motion is created") {
            testApplication {
                mount()
                val alice = newActor()
                val mallory = newActor()
                val mine = client.upload(alice, fileName = "mine.pdf").attachmentId()
                val foreign = client.upload(mallory, fileName = "foreign.pdf").attachmentId()
                val before = motionCount(alice)

                val reference = client.submit(alice, listOf(mine, foreign))
                reference.status shouldBe HttpStatusCode.Conflict
                val message = reference.bodyAsText()
                for (
                ids in
                listOf<List<Any>>(
                    listOf(mine, Uuid.random()),
                    listOf(mine, mine),
                    listOf(mine, "no-uuid"),
                    List(6) { Uuid.random() },
                )
                ) {
                    val response = client.submit(alice, ids)
                    response.status shouldBe HttpStatusCode.Conflict
                    response.bodyAsText() shouldBe message
                }
                motionCount(alice) shouldBe before
                rowOf(mine)[MotionAttachmentTable.motionId] shouldBe null
                rowOf(foreign)[MotionAttachmentTable.motionId] shouldBe null

                // an id that already hangs on another motion
                val first = client.submit(alice, listOf(mine))
                first.status shouldBe HttpStatusCode.OK
                val reuse = client.submit(alice, listOf(mine))
                reuse.status shouldBe HttpStatusCode.Conflict
                reuse.bodyAsText() shouldBe message
                motionCount(alice) shouldBe before + 1
                rowOf(mine)[MotionAttachmentTable.motionId] shouldBe first.motionId()
            }
        }

        test(
            "authz: unknown, malformed and foreign pending ids give the SAME 404; anonymous is 401; FRIEND/WITHDRAWN cannot upload or download",
        ) {
            testApplication {
                mount()
                val alice = newActor()
                val bob = newActor()
                val pendingId = client.upload(alice).attachmentId()
                val unknown = client.download(bob, Uuid.random())
                unknown.status shouldBe HttpStatusCode.NotFound
                val unknownBody = unknown.bodyAsText()
                val foreignPending = client.download(bob, pendingId)
                foreignPending.status shouldBe HttpStatusCode.NotFound
                foreignPending.bodyAsText() shouldBe unknownBody
                foreignPending.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                client.download(bob, "not-a-uuid").bodyAsText() shouldBe unknownBody
                client.remove(bob, pendingId).status shouldBe HttpStatusCode.NotFound
                rowCount(pendingId) shouldBe 1L

                client.download(null, pendingId).status shouldBe HttpStatusCode.Unauthorized

                val submittedId = client.upload(alice, fileName = "ok.pdf").attachmentId()
                client.submit(alice, listOf(submittedId)).status shouldBe HttpStatusCode.OK
                for (status in listOf(MemberStatus.FRIEND, MemberStatus.APPLICATION, MemberStatus.WITHDRAWN)) {
                    val limited = newActor(status = status)
                    val upload = client.upload(limited)
                    upload.status shouldBe HttpStatusCode.Forbidden
                    upload.code() shouldBe "FORBIDDEN"
                    val download = client.download(limited, submittedId)
                    download.status shouldBe HttpStatusCode.NotFound
                    download.bodyAsText() shouldBe unknownBody
                }
                // no role bypass for a foreign PENDING file; a submitted one is for every active member
                for (role in listOf(AccountRole.BOARD, AccountRole.ADMIN, AccountRole.TREASURER)) {
                    val privileged = newActor(role)
                    client.download(privileged, pendingId).status shouldBe HttpStatusCode.NotFound
                    client.download(privileged, submittedId).status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("CSRF: a foreign Origin is 403 INVALID_ORIGIN on upload and delete; the canonical origin passes") {
            testApplication {
                mount()
                val alice = newActor()
                val foreign = client.upload(alice, origin = "https://evil.example")
                foreign.status shouldBe HttpStatusCode.Forbidden
                foreign.code() shouldBe "INVALID_ORIGIN"
                val ok = client.upload(alice, origin = MOTION_CANONICAL_ORIGIN)
                ok.status shouldBe HttpStatusCode.Created
                val deleteForeign = client.remove(alice, ok.attachmentId(), origin = "https://evil.example")
                deleteForeign.status shouldBe HttpStatusCode.Forbidden
                deleteForeign.code() shouldBe "INVALID_ORIGIN"
                rowsOf(alice) shouldBe 1L
            }
        }

        test("limiters: the download limiter answers 429 whatever the id, the upload limiter 429 RATE_LIMITED") {
            testApplication {
                mount(
                    uploadLimiter = FederationInboxRateLimiter(maxRequests = 1, window = 1.minutes),
                    downloadLimiter = FederationInboxRateLimiter(maxRequests = 2, window = 1.minutes),
                )
                val alice = newActor()
                val id = client.upload(alice, fileName = "a.pdf").attachmentId()
                val limited = client.upload(alice, fileName = "b.pdf")
                limited.status shouldBe HttpStatusCode.TooManyRequests
                limited.code() shouldBe "RATE_LIMITED"
                rowsOf(alice) shouldBe 1L
                client.download(alice, id).status shouldBe HttpStatusCode.OK
                client.download(alice, Uuid.random()).status shouldBe HttpStatusCode.NotFound
                client.download(alice, id).status shouldBe HttpStatusCode.TooManyRequests
                client.download(alice, Uuid.random()).status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("pending list: the caller's own unsubmitted uploads in upload order, nobody else's, no-store") {
            testApplication {
                mount()
                val alice = newActor()
                val bob = newActor()
                val first = client.upload(alice, fileName = "Vertrag.pdf").attachmentId()
                client.upload(alice, fileName = "Anlage.pdf").status shouldBe HttpStatusCode.Created
                client.upload(bob, fileName = "FromBob.pdf").status shouldBe HttpStatusCode.Created

                suspend fun HttpResponse.names() =
                    Json
                        .parseToJsonElement(bodyAsText())
                        .jsonArray
                        .map { it.jsonObject["fileName"]!!.jsonPrimitive.content }
                val listed = client.rpcGet(alice, "/api/motions/attachments/pending")
                listed.status shouldBe HttpStatusCode.OK
                listed.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                listed.names() shouldBe listOf("Vertrag.pdf", "Anlage.pdf")
                client.rpcGet(bob, "/api/motions/attachments/pending").names() shouldBe listOf("FromBob.pdf")
                client.remove(alice, first).status shouldBe HttpStatusCode.NoContent
                client.rpcGet(alice, "/api/motions/attachments/pending").names() shouldBe listOf("Anlage.pdf")
                client.get("/api/motions/attachments/pending").status shouldBe HttpStatusCode.Unauthorized
            }
        }

        test("withdrawal by the submitter and a preliminary rejection keep rows and files, the download still works") {
            testApplication {
                mount()
                val alice = newActor()
                val board = newActor(AccountRole.ADMIN)
                val a = client.upload(alice, fileName = "a.pdf").attachmentId()
                val b = client.upload(alice, fileName = "b.pdf").attachmentId()
                val withdrawn = client.submit(alice, listOf(a))
                client.rpcPost(alice, "/test/withdraw/${withdrawn.motionId()}").status shouldBe HttpStatusCode.OK
                val rejected = client.submit(alice, listOf(b))
                client.rpcPost(board, "/test/reject/${rejected.motionId()}").status shouldBe HttpStatusCode.OK
                for (id in listOf(a, b)) {
                    rowCount(id) shouldBe 1L
                    storageRoot.resolve("motion/${alice.id}/$id.bin").exists() shouldBe true
                    client.download(board, id).status shouldBe HttpStatusCode.OK
                }
            }
        }

        test("an amendment has its own attachments and inherits none of the main motion's") {
            testApplication {
                mount()
                val alice = newActor()
                val bob = newActor()
                val mainFile = client.upload(alice, fileName = "haupt.pdf").attachmentId()
                val main = client.submit(alice, listOf(mainFile))
                main.status shouldBe HttpStatusCode.OK
                val amendFile = client.upload(bob, fileName = "aenderung.pdf").attachmentId()
                val amendment = client.submit(bob, listOf(amendFile), amends = main.motionId())
                amendment.status shouldBe HttpStatusCode.OK
                amendment.attachmentNames() shouldBe listOf("aenderung.pdf")
                client.rpcGet(bob, "/test/motion/${main.motionId()}").attachmentNames() shouldBe listOf("haupt.pdf")
                val bare = client.submit(bob, emptyList(), amends = main.motionId())
                bare.status shouldBe HttpStatusCode.OK
                bare.attachmentNames() shouldBe emptyList()
            }
        }

        test("no way to attach later: the store refuses used ids, DELETE after submit is 404, status of a new motion is SUBMITTED") {
            testApplication {
                mount()
                val alice = newActor()
                val id = client.upload(alice).attachmentId()
                val submitted = client.submit(alice, listOf(id))
                Json
                    .parseToJsonElement(submitted.bodyAsText())
                    .jsonObject["status"]!!
                    .jsonPrimitive.content shouldBe MotionStatus.SUBMITTED.name
                val other = client.submit(alice, emptyList()).motionId()
                transaction { MotionAttachmentStore.attachPendingInTx(ids = listOf(id), uploader = alice.id, motionId = other) } shouldBe
                    null
                client.remove(alice, id).status shouldBe HttpStatusCode.NotFound
            }
        }

        test("listForMotions is chunked: far more ids than one IN list holds still resolve") {
            testApplication {
                mount()
                val alice = newActor()
                val id = client.upload(alice, fileName = "Eins.pdf").attachmentId()
                val motion = client.submit(alice, listOf(id)).motionId()
                val ids = List(5_000) { Uuid.random() } + motion
                val found = transaction { MotionAttachmentStore.listForMotions(ids) }
                found.keys shouldBe setOf(motion)
                found.getValue(motion).map { it.fileName } shouldBe listOf("Eins.pdf")
            }
        }

        test("the pending poller deletes pending uploads older than 24 h (row and file) and never a submitted or a young one") {
            testApplication {
                mount()
                val alice = newActor()
                val old = client.upload(alice, fileName = "alt.pdf").attachmentId()
                val young = client.upload(alice, fileName = "jung.pdf").attachmentId()
                val submitted = client.upload(alice, fileName = "eingereicht.pdf").attachmentId()
                client.submit(alice, listOf(submitted)).status shouldBe HttpStatusCode.OK
                transaction {
                    MotionAttachmentTable.update({ MotionAttachmentTable.id inList listOf(old, submitted) }) {
                        it[createdAt] = LocalDateTime(2020, 1, 1, 0, 0, 0)
                    }
                }
                MotionAttachmentPendingPoller(storageRoot = storageRoot).tick() shouldBe 1
                rowCount(old) shouldBe 0L
                storageRoot.resolve("motion/${alice.id}/$old.bin").exists() shouldBe false
                rowCount(young) shouldBe 1L
                storageRoot.resolve("motion/${alice.id}/$young.bin").exists() shouldBe true
                rowCount(submitted) shouldBe 1L
                storageRoot.resolve("motion/${alice.id}/$submitted.bin").exists() shouldBe true
            }
        }

        test("a missing file behind a row answers the same 404 (no file-system detail)") {
            testApplication {
                mount()
                val alice = newActor()
                val id = client.upload(alice).attachmentId()
                val unknown = client.download(alice, Uuid.random()).bodyAsText()
                storageRoot.resolve("motion/${alice.id}/$id.bin").delete()
                val response = client.download(alice, id)
                response.status shouldBe HttpStatusCode.NotFound
                response.bodyAsText() shouldBe unknown
            }
        }

        test("parallel uploads never exceed 5 pending rows and leave no orphan files") {
            testApplication {
                mount()
                val alice = newActor()
                val responses =
                    coroutineScope { (1..12).map { index -> async { client.upload(alice, fileName = "p$index.pdf") } }.awaitAll() }
                responses.count { it.status == HttpStatusCode.Created } shouldBe AttachmentRules.MAX_FILES
                responses.filter { it.status != HttpStatusCode.Created }.map { it.code() }.toSet() shouldContainExactly setOf("TOO_MANY")
                rowsOf(alice) shouldBe AttachmentRules.MAX_FILES.toLong()
                filesOf(alice) shouldBe AttachmentRules.MAX_FILES
            }
        }

        test("parallel submits with the same ids create exactly one motion") {
            testApplication {
                mount()
                val alice = newActor()
                val ids = (1..3).map { client.upload(alice, fileName = "s$it.pdf").attachmentId() }
                val responses = coroutineScope { (1..6).map { async { client.submit(alice, ids) } }.awaitAll() }
                responses.count { it.status == HttpStatusCode.OK } shouldBe 1
                responses.count { it.status == HttpStatusCode.Conflict } shouldBe 5
                motionCount(alice) shouldBe 1L
            }
        }

        test(
            "the cleaner racing a submit on the same rows: either everything is attached or the motion is refused; never a row without file",
        ) {
            testApplication {
                mount()
                repeat(5) {
                    val alice = newActor()
                    val ids = (1..3).map { client.upload(alice, fileName = "r$it.pdf").attachmentId() }
                    transaction {
                        MotionAttachmentTable.update({ MotionAttachmentTable.id inList ids }) {
                            it[createdAt] = LocalDateTime(2020, 1, 1, 0, 0, 0)
                        }
                    }
                    val (response, _) =
                        coroutineScope {
                            val submit = async { client.submit(alice, ids) }
                            val clean = async { MotionAttachmentPendingPoller(storageRoot = storageRoot).tick() }
                            submit.await() to clean.await()
                        }
                    if (response.status == HttpStatusCode.OK) {
                        val motion = response.motionId()
                        ids.forEach { id ->
                            rowOf(id)[MotionAttachmentTable.motionId] shouldBe motion
                            storageRoot.resolve("motion/${alice.id}/$id.bin").exists() shouldBe true
                        }
                    } else {
                        response.status shouldBe HttpStatusCode.Conflict
                        motionCount(alice) shouldBe 0L
                        // whatever was left must be a consistent pair; nothing may exist as a row without its file
                        ids.forEach { id ->
                            (rowCount(id) == 0L) shouldBe !storageRoot.resolve("motion/${alice.id}/$id.bin").exists()
                        }
                    }
                }
            }
        }
    })
