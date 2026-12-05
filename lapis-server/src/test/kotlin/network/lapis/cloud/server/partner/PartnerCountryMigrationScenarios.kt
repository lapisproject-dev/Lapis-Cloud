package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import org.flywaydb.core.Flyway
import java.sql.Connection
import java.sql.DriverManager
import java.util.UUID

/** V1.9.357 -- `V184__partner_server_country.sql` on the upgrade path V183 -> V184: nullable columns, ETags reset, no row lost. */
abstract class PartnerCountryMigrationScenarios(
    private val db: TestDatabase,
) : FunSpec({
        installLaneGuards(db = db)
        val postgres = db as? TestDatabase.Postgres
        val h2Url = "jdbc:h2:mem:v184-migration-${UUID.randomUUID()};MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DB_CLOSE_DELAY=-1"
        val schema = "v184mig"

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

        fun <T> scalar(
            sql: String,
            read: (java.sql.ResultSet) -> T,
        ): T =
            connected { c ->
                c.createStatement().use { st ->
                    st.executeQuery(sql).use { rs ->
                        rs.next()
                        read(rs)
                    }
                }
            }

        fun count(sql: String): Int = scalar(sql) { it.getInt(1) }

        test("V183 -> V184: nullable country columns, partner ETags are NULL, no row is lost, a re-run is a no-op") {
            flyway("183").migrate()
            val a = UUID.randomUUID()
            exec(
                "INSERT INTO partner_server (id, host, active, created_at, last_status, event_count, consecutive_failures, " +
                    "next_fetch_at, etag) VALUES ('$a', 'a.beispiel.de', TRUE, TIMESTAMP '2026-11-01 10:00:00', 'OK', 0, 0, " +
                    "TIMESTAMP '2026-11-05 11:00:00', 'v1')",
            )
            exec(
                "INSERT INTO partner_discovered_server (id, host, root_partner_server_id, hops, created_at, next_fetch_at, etag) " +
                    "VALUES ('${UUID.randomUUID()}', 'd.beispiel.de', '$a', 2, TIMESTAMP '2026-11-05 10:00:00', " +
                    "TIMESTAMP '2026-11-05 11:00:00', 'v1')",
            )
            val settingsBefore = count("SELECT COUNT(*) FROM organization_settings")
            flyway(null).migrate()

            count("SELECT COUNT(*) FROM partner_server WHERE etag IS NULL AND remote_country_code IS NULL") shouldBe 1
            count("SELECT COUNT(*) FROM partner_discovered_server WHERE etag IS NULL AND remote_country_code IS NULL") shouldBe 1
            count("SELECT COUNT(*) FROM organization_settings") shouldBe settingsBefore
            count("SELECT COUNT(*) FROM organization_settings WHERE country_code IS NOT NULL") shouldBe 0

            flyway(null).migrate().migrationsExecuted shouldBe 0
            flyway(null).validate()
        }
    })
