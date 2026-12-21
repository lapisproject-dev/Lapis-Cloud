package network.lapis.cloud.server.push

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** V1.9.379 -- `V195__push_core.sql` on the upgrade path V194 -> V195, on H2 and on PostgreSQL. */
abstract class PushMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:push-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "pushmig"

        beforeSpec {
            db.activate()
            postgres?.db?.rawConnection()?.use { it.createStatement().use { st -> st.execute("CREATE SCHEMA IF NOT EXISTS $schema") } }
        }
        afterSpec { db.deactivate() }

        fun flyway(target: String?): Flyway {
            val configuration =
                if (postgres == null) {
                    Flyway.configure().dataSource(h2Url, "sa", "")
                } else {
                    Flyway.configure().dataSource(postgres.db.jdbcUrl, postgres.db.user, postgres.db.password).schemas(schema)
                }
            configuration.locations("classpath:db/migration")
            if (target != null) configuration.target(target)
            return configuration.load()
        }

        fun <T> connected(block: (Connection) -> T): T {
            val connection =
                if (postgres == null) {
                    DriverManager.getConnection(h2Url, "sa", "")
                } else {
                    DriverManager.getConnection(postgres.db.jdbcUrl, postgres.db.user, postgres.db.password)
                }
            return connection.use {
                if (postgres != null) it.createStatement().use { st -> st.execute("SET search_path TO $schema") }
                block(it)
            }
        }

        fun exec(sql: String) = connected { c -> c.createStatement().use { it.execute(sql) } }

        fun rejected(sql: String): Boolean = runCatching { exec(sql) }.isFailure

        test("V194 -> V195: the switch defaults to off, the constraints bite, a re-run is a no-op") {
            flyway("194").migrate()
            val member = UUID.randomUUID()
            exec(
                "INSERT INTO member (id, display_name, email, status, joined_at) VALUES " +
                    "('$member', 'Push', 'push-mig-$member@example.org', 'ACTIVE', DATE '2026-01-01')",
            )
            flyway(null).migrate()

            connected { c ->
                c.createStatement().use { st ->
                    st.executeQuery("SELECT push_enabled FROM organization_settings").use { rs ->
                        rs.next()
                        rs.getBoolean(1) shouldBe false
                    }
                }
            }

            fun device(
                id: UUID = UUID.randomUUID(),
                channel: String = "WEB",
                label: String = "FIREFOX",
                hash: String = UUID.randomUUID().toString(),
                failures: Int = 0,
                memberId: UUID = member,
            ) = "INSERT INTO push_device (id, member_id, session_id, channel, label, token_sealed, token_hash, created_at, " +
                "failure_count) " +
                "VALUES ('$id', '$memberId', '${UUID.randomUUID()}', '$channel', '$label', 'v1:x:y', '$hash', " +
                "TIMESTAMP '2026-12-20 10:00:00', $failures)"

            val deviceId = UUID.randomUUID()
            rejected(device(id = deviceId, hash = "h1")) shouldBe false
            rejected(device(hash = "h1")) shouldBe true
            rejected(device(channel = "APNS")) shouldBe true
            rejected(device(label = "OPERA")) shouldBe true
            rejected(device(channel = "FCM", label = "FIREFOX")) shouldBe true
            rejected(device(channel = "WEB", label = "APP")) shouldBe true
            rejected(device(channel = "FCM", label = "APP")) shouldBe false
            rejected(device(failures = -1)) shouldBe true
            rejected(device(memberId = UUID.randomUUID())) shouldBe true

            fun outbox(
                target: UUID = deviceId,
                status: String = "QUEUED",
                claimedAt: String = "NULL",
                attempts: Int = 0,
            ) = "INSERT INTO push_outbox (id, device_id, created_at, attempts, next_attempt_at, status, claimed_at) VALUES " +
                "('${UUID.randomUUID()}', '$target', TIMESTAMP '2026-12-20 10:00:00', $attempts, " +
                "TIMESTAMP '2026-12-20 10:00:00', '$status', $claimedAt)"

            rejected(outbox(status = "SENT")) shouldBe true
            rejected(outbox(status = "SENDING")) shouldBe true
            rejected(outbox(claimedAt = "TIMESTAMP '2026-12-20 10:00:00'")) shouldBe true
            rejected(outbox(attempts = 6)) shouldBe true
            rejected(outbox(target = UUID.randomUUID())) shouldBe true
            rejected(outbox()) shouldBe false
            rejected(outbox()) shouldBe true
            // no cascade: a device with an open notification cannot be deleted
            rejected("DELETE FROM push_device WHERE id = '$deviceId'") shouldBe true

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
