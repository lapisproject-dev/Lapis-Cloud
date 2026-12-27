package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.HttpClient
import io.ktor.client.request.forms.MultiPartFormDataContent
import io.ktor.client.request.forms.formData
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.datetime.LocalDate
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AccountTable
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.db.generated.RegionalChapterOfficerTable
import network.lapis.cloud.server.db.generated.RegionalChapterTable
import network.lapis.cloud.server.module
import network.lapis.cloud.server.testdb.legacyAccountRole
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.MemberAdminQuery
import network.lapis.cloud.shared.domain.MemberExportColumn
import network.lapis.cloud.shared.domain.MemberExportRequestDto
import network.lapis.cloud.shared.domain.MemberStatus
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.uuid.Uuid

private const val EXPORT = "/api/members/export.csv"
private const val ANALYSE = "/api/members/import/analyse"
private const val CHECK = "/api/members/import/check"
private const val APPLY = "/api/members/import/apply"

/** V1.9.401 -- the member import and export routes through the real `module()`: guard order, masking, formula guard, limits, audit. */
class MemberImportExportRoutesTest :
    FunSpec({
        val run = "mie-${Uuid.random().toString().take(8)}"
        val created = mutableListOf<Uuid>()
        val chapters = mutableListOf<Uuid>()

        fun member(
            name: String,
            role: AccountRole? = null,
            chapter: Uuid? = null,
            street: String? = null,
        ): Uuid {
            val id = Uuid.random()
            transaction {
                MemberTable.insert {
                    it[MemberTable.id] = id
                    it[displayName] = name
                    it[email] = "$run-$id@example.org"
                    it[status] = MemberStatus.ACTIVE
                    it[joinedAt] = LocalDate(2020, 1, 1)
                    it[membershipTierId] = null
                    it[regionalChapterId] = chapter
                    it[MemberTable.street] = street
                    it[externalReference] = "$run-${created.size}"
                }
                if (role != null) {
                    AccountTable.insert {
                        it[AccountTable.id] = Uuid.random()
                        it[memberId] = id
                        it.legacyAccountRole(role = role)
                    }
                }
            }
            created += id
            return id
        }

        fun chapter(name: String): Uuid {
            val id = Uuid.random()
            transaction {
                RegionalChapterTable.insert {
                    it[RegionalChapterTable.id] = id
                    it[RegionalChapterTable.name] = "$run $name"
                    it[nameKey] = "$run $name".lowercase()
                    it[createdAt] = DbClock.nowLocalDateTime()
                }
            }
            chapters += id
            return id
        }

        // The member rows below stay, and DevSeedData only seeds an empty member table: seed first, or a later spec in this fork gets none.
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        // Member rows stay (the audit log references actors); accounts, officer grants and chapters must not leak into other specs.
        afterSpec {
            transaction {
                RegionalChapterOfficerTable.deleteWhere { memberId inList created }
                AccountTable.deleteWhere { memberId inList created }
                MemberTable.update({ MemberTable.id inList created }) { it[regionalChapterId] = null }
                RegionalChapterTable.deleteWhere { id inList chapters }
            }
        }

        suspend fun HttpClient.export(
            actor: Uuid,
            request: MemberExportRequestDto,
            origin: String? = null,
        ): HttpResponse =
            post(EXPORT) {
                header("X-Member-Id", actor.toString())
                origin?.let { header(HttpHeaders.Origin, it) }
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(MemberExportRequestDto.serializer(), request))
            }

        suspend fun HttpClient.importStep(
            path: String,
            actor: Uuid,
            bytes: ByteArray,
            vararg fields: Pair<String, String>,
            origin: String? = null,
        ): HttpResponse =
            post(path) {
                header("X-Member-Id", actor.toString())
                origin?.let { header(HttpHeaders.Origin, it) }
                setBody(
                    MultiPartFormDataContent(
                        formData {
                            fields.forEach { (name, value) -> append(name, value) }
                            append("file", bytes, Headers.build { append(HttpHeaders.ContentDisposition, "filename=\"m.csv\"") })
                        },
                    ),
                )
            }

        fun query(search: String) = MemberAdminQuery(search = search)

        val file = "Name;E-Mail;Status;Eintrittsdatum\nA B;a@example.org;Mitglied;1.1.2020\n".toByteArray()

        test("import is ADMIN only; MEMBER, BOARD and TREASURER get 403, a foreign origin too") {
            val admin = member("$run admin", AccountRole.ADMIN)
            val others = listOf(AccountRole.MEMBER, AccountRole.BOARD, AccountRole.TREASURER).map { member("$run ${it.name}", it) }
            testApplication {
                application { module() }
                others.forEach { actor ->
                    listOf(ANALYSE, CHECK, APPLY).forEach { path ->
                        client.importStep(path, actor, file).status shouldBe HttpStatusCode.Forbidden
                    }
                }
                client.importStep(ANALYSE, admin, file, origin = "https://evil.example").status shouldBe HttpStatusCode.Forbidden
                val ok = client.importStep(ANALYSE, admin, file)
                ok.status shouldBe HttpStatusCode.OK
                ok.bodyAsText() shouldContain "\"rowCount\":1"
            }
        }

        test("oversized uploads get 413, error bodies never echo input, the apply limit is 5 per hour") {
            val admin = member("$run admin2", AccountRole.ADMIN)
            testApplication {
                application { module() }
                val big = ByteArray(5 * 1024 * 1024 + 1) { 'a'.code.toByte() }
                client.importStep(ANALYSE, admin, big).status shouldBe HttpStatusCode.PayloadTooLarge
                val bad = client.importStep(ANALYSE, admin, "Secretheader;Secretheader\n1;2\n".toByteArray())
                bad.status shouldBe HttpStatusCode.UnprocessableEntity
                bad.bodyAsText() shouldContain "DUPLICATE_HEADER"
                bad.bodyAsText() shouldNotContain "Secretheader"
                repeat(5) { client.importStep(APPLY, admin, file).status shouldBe HttpStatusCode.BadRequest }
                val limited = client.importStep(APPLY, admin, file)
                limited.status shouldBe HttpStatusCode.TooManyRequests
                limited.bodyAsText() shouldContain "\"phase\":\"APPLY\""
            }
        }

        test("export: BOM, formula guard on cells and header labels, date-only file name, audit without the search text") {
            val admin = member("$run exporter", AccountRole.ADMIN)
            listOf("=HYPERLINK(1)", "+1", "-1", "@SUM").forEach { member("$it $run-formula") }
            testApplication {
                application { module() }
                val response =
                    client.export(
                        admin,
                        MemberExportRequestDto(
                            query = query("$run-formula"),
                            columns = listOf(MemberExportColumn.DISPLAY_NAME, MemberExportColumn.EMAIL),
                            headerLabels = mapOf(MemberExportColumn.DISPLAY_NAME to "=Name"),
                        ),
                    )
                response.status shouldBe HttpStatusCode.OK
                val bytes = response.readRawBytes()
                bytes.take(3) shouldBe listOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte())
                val text = bytes.decodeToString()
                text shouldContain "\"'=Name\";E-Mail\r\n"
                listOf("=HYPERLINK(1)", "+1", "-1", "@SUM").forEach { text shouldContain "\"'$it $run-formula\"" }
                val disposition = response.headers[HttpHeaders.ContentDisposition].orEmpty()
                Regex("attachment; filename=\"mitglieder-\\d{4}-\\d{2}-\\d{2}\\.csv\"").matches(disposition) shouldBe true
                response.headers[HttpHeaders.CacheControl] shouldBe "no-store"
                response.headers["X-Content-Type-Options"] shouldBe "nosniff"
                val audit =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .where {
                                (AuditLogEntryTable.entityType eq AuditEntityType.MEMBER_EXPORT) and
                                    (AuditLogEntryTable.actorMemberId eq admin)
                            }.single()[AuditLogEntryTable.afterSnapshot]
                            .orEmpty()
                    }
                audit shouldContain "\"rowCount\":4"
                audit shouldContain "\"hasSearch\":true"
                audit shouldNotContain run
            }
        }

        test("export: a plain member gets 403, an officer sees only the own chapter and no privileged column") {
            val own = chapter("own")
            val other = chapter("other")
            val officer = member("$run officer", AccountRole.MEMBER, chapter = own)
            val plain = member("$run plain", AccountRole.MEMBER, chapter = own)
            member("$run-scope inside", chapter = own)
            member("$run-scope outside", chapter = other)
            transaction {
                RegionalChapterOfficerTable.insert {
                    it[id] = Uuid.random()
                    it[memberId] = officer
                    it[regionalChapterId] = own
                    it[grantedAt] = DbClock.nowLocalDateTime()
                    it[grantedByMemberId] = officer
                    it[revokedAt] = null
                    it[activeForMemberId] = officer
                }
            }
            testApplication {
                application { module() }
                client.export(plain, MemberExportRequestDto()).status shouldBe HttpStatusCode.Forbidden
                val ok = client.export(officer, MemberExportRequestDto(query = query("$run-scope")))
                ok.status shouldBe HttpStatusCode.OK
                val text = ok.bodyAsText()
                text shouldContain "$run-scope inside"
                text shouldNotContain "$run-scope outside"
                listOf(MemberExportColumn.ROLE, MemberExportColumn.EXTERNAL_REFERENCE, MemberExportColumn.STREET).forEach { column ->
                    client
                        .export(
                            officer,
                            MemberExportRequestDto(columns = listOf(column), includeAddress = column == MemberExportColumn.STREET),
                        ).status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("export: address is BOARD/ADMIN only, a BOARD caller gets empty cells for ADMIN rows, 3 address exports a day") {
            val board = member("$run board", AccountRole.BOARD)
            val treasurer = member("$run treasurer", AccountRole.TREASURER)
            member("$run-addr admin", AccountRole.ADMIN, street = "Geheimweg 1")
            member("$run-addr normal", street = "Offenweg 2")
            val request =
                MemberExportRequestDto(
                    query = query("$run-addr"),
                    columns = listOf(MemberExportColumn.DISPLAY_NAME, MemberExportColumn.STREET),
                    includeAddress = true,
                )
            testApplication {
                application { module() }
                client.export(treasurer, request).status shouldBe HttpStatusCode.BadRequest
                client.export(board, request.copy(includeAddress = false)).status shouldBe HttpStatusCode.BadRequest
                val text = client.export(board, request).bodyAsText()
                text shouldContain "Offenweg 2"
                text shouldNotContain "Geheimweg 1"
                text shouldContain "$run-addr admin;\r\n"
                repeat(2) { client.export(board, request).status shouldBe HttpStatusCode.OK }
                client.export(board, request).status shouldBe HttpStatusCode.TooManyRequests
            }
        }

        test("export: a foreign origin is refused and the tenth plus one export within an hour is limited") {
            val admin = member("$run limit", AccountRole.ADMIN)
            testApplication {
                application { module() }
                val request = MemberExportRequestDto(query = query("$run-nothing"))
                client.export(admin, request, origin = "https://evil.example").status shouldBe HttpStatusCode.Forbidden
                repeat(10) { client.export(admin, request).status shouldBe HttpStatusCode.OK }
                client.export(admin, request).status shouldBe HttpStatusCode.TooManyRequests
            }
        }
    })
