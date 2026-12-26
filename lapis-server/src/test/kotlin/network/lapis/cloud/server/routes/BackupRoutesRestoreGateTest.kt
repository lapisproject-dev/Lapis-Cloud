package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.backup.TestBackupKeys
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.ops.MaintenanceGate
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.security.SessionTokens
import network.lapis.cloud.server.security.StepUpGrants
import network.lapis.cloud.shared.domain.StepUpPurpose
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.uuid.Uuid

private val ADMIN = Uuid.parse("00000000-0000-0000-0000-000000000001")

/** V1.9.395: export and a second restore are answered with 409 while a restore holds the gate, without using up slots or confirmations. */
class BackupRoutesRestoreGateTest :
    FunSpec({
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }

        test("409 while the gate is closed; export and restore keep the confirmation and both limiter slots are given back") {
            val gate = MaintenanceGate()
            val grants = StepUpGrants()
            val token = SessionStore.createSession(ADMIN).rawToken
            val hash = SessionTokens.hash(token)
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val holder =
                thread {
                    gate.runExclusive(name = "test") {
                        entered.countDown()
                        release.await()
                    }
                }
            entered.await()
            val exportLimiter = FederationInboxRateLimiter(maxRequests = 1)
            val restoreLimiter = FederationInboxRateLimiter(maxRequests = 1)
            try {
                testApplication {
                    val root = Files.createTempDirectory("backup-gate").toFile()
                    application {
                        routing {
                            registerBackupRoutes(
                                database = DatabaseConfig.connect(),
                                documentStorageRoot = root,
                                contentKeys = TestBackupKeys.keys,
                                grants = grants,
                                exportLimiter = exportLimiter,
                                restoreLimiter = restoreLimiter,
                                gate = gate,
                            )
                        }
                    }
                    grants.grant(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_EXPORT)
                    repeat(3) {
                        val export = client.get("/api/backup/export") { header("Cookie", "lapis_session=$token") }
                        export.status shouldBe HttpStatusCode.Conflict
                        export.bodyAsText() shouldBe "RESTORE_BUSY"
                    }
                    grants.consume(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_EXPORT) shouldBe true
                    grants.grant(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_RESTORE)
                    repeat(3) {
                        val restore =
                            client.post("/api/backup/restore") {
                                header("Cookie", "lapis_session=$token")
                                setBody("irrelevant")
                            }
                        restore.status shouldBe HttpStatusCode.Conflict
                        restore.bodyAsText() shouldBe "RESTORE_BUSY"
                    }
                    grants.consume(sessionTokenHash = hash, memberId = ADMIN, purpose = StepUpPurpose.BACKUP_RESTORE) shouldBe true
                }
            } finally {
                release.countDown()
                holder.join()
            }
        }
    })
