// Flyway requires the migration class to be named after the version (V201__...), in the package "db.migration".
@file:Suppress("ktlint:standard:filename", "ktlint:standard:class-naming")

package db.migration

import io.github.oshai.kotlinlogging.KotlinLogging
import org.flywaydb.core.api.migration.BaseJavaMigration
import org.flywaydb.core.api.migration.Context

private val logger = KotlinLogging.logger {}

/**
 * V1.9.399 (audit REL-10): `posting.amount > 0` becomes a database rule. Written in Kotlin because old rows with `amount <= 0` cannot be
 * ruled out and plain SQL cannot add a constraint only when the data allows it.
 *
 * PostgreSQL: the constraint is added `NOT VALID`, so it binds every NEW or changed row at once, and is validated only when no old row
 * violates it. Booked rows are NEVER changed (GoBD). H2: the constraint is added only when no row violates it (tests and dev only).
 * Old violating rows are only counted in the log; the start-up consistency check keeps reporting them.
 */
@Suppress("ClassNaming")
class V201__posting_amount_positive : BaseJavaMigration() {
    override fun migrate(context: Context) {
        val connection = context.connection
        val postgres = connection.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)
        val violating =
            connection.createStatement().use { statement ->
                statement.executeQuery("SELECT COUNT(*) FROM posting WHERE amount <= 0").use { result ->
                    result.next()
                    result.getLong(1)
                }
            }
        connection.createStatement().use { statement ->
            statement.execute("ALTER TABLE posting DROP CONSTRAINT IF EXISTS $CONSTRAINT")
            if (postgres) {
                statement.execute("ALTER TABLE posting ADD CONSTRAINT $CONSTRAINT CHECK (amount > 0) NOT VALID")
                if (violating == 0L) statement.execute("ALTER TABLE posting VALIDATE CONSTRAINT $CONSTRAINT")
            } else if (violating == 0L) {
                statement.execute("ALTER TABLE posting ADD CONSTRAINT $CONSTRAINT CHECK (amount > 0)")
            }
        }
        if (violating > 0L) {
            logger.warn { "V201: $violating posting row(s) with amount <= 0 exist; they are left unchanged and the rule is not validated" }
        }
    }

    private companion object {
        const val CONSTRAINT = "chk_posting_amount_positive"
    }
}
