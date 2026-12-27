package network.lapis.cloud.server.member.importing

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.testdb.PostgresConfigured

/** PostgreSQL twin of [MemberImportApplyDbTest]; adds the concurrency case, which needs real row locks. */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class MemberImportApplyPostgresTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }
        test("writes members, history and one value-free audit entry") {
            MemberImportScenarios.happyPathWritesMembersHistoryAndOneValueFreeAudit(postgres = true)
        }
        test("a second apply is refused") { MemberImportScenarios.secondApplyIsRefusedAndAFreshCheckCreatesNothing(postgres = true) }
        test("concurrent applies are serialised: exactly one wins") {
            MemberImportScenarios.concurrentAppliesAreSerialised(postgres = true)
        }
        test("a failing write rolls everything back") { MemberImportScenarios.aFailingWriteRollsEverythingBack(postgres = true) }
    })
