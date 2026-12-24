package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.backup.TestBackupKeys
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.shared.domain.StepUpPurpose
import java.nio.file.Files
import kotlin.uuid.Uuid

private val ADMIN = Uuid.parse("00000000-0000-0000-0000-000000000001")

/** V1.9.388: the password confirmation, the key checks and the rate limits of the backup routes. */
class BackupRoutesStepUpTest :
    FunSpec({
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }

        test(
            "without a content key the export is refused with BACKUP_CONTENT_KEY_MISSING and the confirmation stays unconsumed; omit works",
        ) {
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            grants.grant(
                sessionTokenHash = SessionTokens.hash(token),
                memberId = ADMIN,
                purpose = StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE,
            )
            testApplication {
                val root = Files.createTempDirectory("backup-stepup-keyless").toFile()
                application {
                    routing {
                        registerBackupRoutes(
                            database = DatabaseConfig.connect(),
                            documentStorageRoot = root,
                            contentKeys = null,
                            grants = grants,
                        )
                    }
                }
                val refused = client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }
                refused.status shouldBe HttpStatusCode.Conflict
                refused.bodyAsText() shouldBe "BACKUP_CONTENT_KEY_MISSING"
                client.get("/api/backup/export?privateContent=omit") { header("Cookie", "lapis_session=$token") }.status shouldBe
                    HttpStatusCode.OK
                // the confirmation was single use
                client.get("/api/backup/export?privateContent=omit") { header("Cookie", "lapis_session=$token") }.status shouldBe
                    HttpStatusCode.Forbidden
            }
        }

        test("with a content key, omit is refused (400) and does not consume the confirmation") {
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            grants.grant(
                sessionTokenHash = SessionTokens.hash(token),
                memberId = ADMIN,
                purpose = StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE,
            )
            testApplication {
                val root = Files.createTempDirectory("backup-stepup-key").toFile()
                application {
                    routing {
                        registerBackupRoutes(
                            database = DatabaseConfig.connect(),
                            documentStorageRoot = root,
                            contentKeys = TestBackupKeys.keys,
                            grants = grants,
                        )
                    }
                }
                client.get("/api/backup/export?privateContent=omit") { header("Cookie", "lapis_session=$token") }.status shouldBe
                    HttpStatusCode.BadRequest
                grants.consume(
                    sessionTokenHash = SessionTokens.hash(token),
                    memberId = ADMIN,
                    purpose = StepUpPurpose.BACKUP_EXPORT_WITHOUT_PRIVATE,
                ) shouldBe
                    true
            }
        }

        test("the export is rate limited (429) and the restore needs a fresh confirmation and the same origin") {
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            testApplication {
                val root = Files.createTempDirectory("backup-stepup-limit").toFile()
                application {
                    routing {
                        registerBackupRoutes(
                            database = DatabaseConfig.connect(),
                            documentStorageRoot = root,
                            contentKeys = TestBackupKeys.keys,
                            canonicalOrigin = "http://localhost",
                            grants = grants,
                            exportLimiter = FederationInboxRateLimiter(maxRequests = 1),
                        )
                    }
                }
                // refusals before the export started give the slot back: they never use up the limit
                client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }.status shouldBe HttpStatusCode.Forbidden
                client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }.status shouldBe HttpStatusCode.Forbidden
                grants.grant(sessionTokenHash = SessionTokens.hash(token), memberId = ADMIN, purpose = StepUpPurpose.BACKUP_EXPORT)
                client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }.status shouldBe HttpStatusCode.OK
                // a real export used the single slot
                client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }.status shouldBe HttpStatusCode.TooManyRequests
                // restore: another origin is refused; without confirmation refused before the body is read
                client
                    .post("/api/backup/restore") {
                        header("Cookie", "lapis_session=$token")
                        header("Origin", "https://evil.example")
                        setBody("x")
                    }.status shouldBe HttpStatusCode.Forbidden
                val noConfirmation =
                    client.post("/api/backup/restore") {
                        header("Cookie", "lapis_session=$token")
                        header("Origin", "http://localhost")
                        setBody("x")
                    }
                noConfirmation.status shouldBe HttpStatusCode.Forbidden
                noConfirmation.bodyAsText() shouldBe "STEP_UP_REQUIRED"
            }
        }

        test("a refused restore (wrong file, non-empty target, no confirmation) gives its slot back; only a started restore counts") {
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            val hash = SessionTokens.hash(token)

            fun confirm() = grants.grant(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_RESTORE)
            testApplication {
                val root = Files.createTempDirectory("backup-stepup-restore").toFile()
                application {
                    routing {
                        registerBackupRoutes(
                            database = DatabaseConfig.connect(),
                            documentStorageRoot = root,
                            contentKeys = TestBackupKeys.keys,
                            canonicalOrigin = "http://localhost",
                            grants = grants,
                            restoreLimiter = FederationInboxRateLimiter(maxRequests = 2),
                        )
                    }
                }

                // a valid ZIP without manifest.json: refused as an incompatible bundle (400)
                val notABundle =
                    java.io
                        .ByteArrayOutputStream()
                        .also { bytes ->
                            java.util.zip.ZipOutputStream(bytes).use { zip ->
                                zip.putNextEntry(java.util.zip.ZipEntry("readme.txt"))
                                zip.write("not a bundle".toByteArray())
                                zip.closeEntry()
                            }
                        }.toByteArray()

                suspend fun restore(
                    query: String,
                    body: ByteArray,
                ) = client.post("/api/backup/restore$query") {
                    header("Cookie", "lapis_session=$token")
                    header("Origin", "http://localhost")
                    setBody(body)
                }

                // no confirmation: refused and the slot is given back
                repeat(3) { restore("", "x".toByteArray()).status shouldBe HttpStatusCode.Forbidden }
                // the wrong file (not a bundle): 400 each time, the slot is given back every time
                repeat(3) {
                    confirm()
                    restore("", notABundle).status shouldBe HttpStatusCode.BadRequest
                }
                // a real bundle into a target that already holds data: 409 without allowNonEmptyTarget, then it really runs
                grants.grant(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_EXPORT)
                val bundle = client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }
                bundle.status shouldBe HttpStatusCode.OK
                val bytes = bundle.readRawBytes()
                confirm()
                restore("", bytes).status shouldBe HttpStatusCode.Conflict
                confirm()
                val started = restore("?allowNonEmptyTarget=true", bytes)
                (started.status == HttpStatusCode.TooManyRequests) shouldBe false
                // the two attempts that started or were refused late never ran into the limit of two
                confirm()
                restore("", notABundle).status shouldBe HttpStatusCode.BadRequest
            }
        }

        test("on a keyless instance the BACKUP_EXPORT confirmation of the first click also covers the export without private content") {
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            grants.grant(sessionTokenHash = SessionTokens.hash(token), memberId = ADMIN, purpose = StepUpPurpose.BACKUP_EXPORT)
            testApplication {
                val root = Files.createTempDirectory("backup-stepup-keyless-once").toFile()
                application {
                    routing {
                        registerBackupRoutes(
                            database = DatabaseConfig.connect(),
                            documentStorageRoot = root,
                            contentKeys = null,
                            grants = grants,
                        )
                    }
                }
                client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }.status shouldBe HttpStatusCode.Conflict
                client.get("/api/backup/export?privateContent=omit") { header("Cookie", "lapis_session=$token") }.status shouldBe
                    HttpStatusCode.OK
                // single use
                client.get("/api/backup/export?privateContent=omit") { header("Cookie", "lapis_session=$token") }.status shouldBe
                    HttpStatusCode.Forbidden
            }
        }
    })
