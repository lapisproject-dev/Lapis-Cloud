package network.lapis.cloud.server.member.importing

import io.kotest.core.spec.style.FunSpec
import network.lapis.cloud.server.db.DatabaseConfig

/** H2 lane of [MemberImportScenarios]. */
class MemberImportApplyDbTest :
    FunSpec({
        beforeSpec { DatabaseConfig.connect() }
        test("writes members, history and one value-free audit entry") {
            MemberImportScenarios.happyPathWritesMembersHistoryAndOneValueFreeAudit(postgres = false)
        }
        test("a second apply is refused") { MemberImportScenarios.secondApplyIsRefusedAndAFreshCheckCreatesNothing(postgres = false) }
        test("a failing write rolls everything back") { MemberImportScenarios.aFailingWriteRollsEverythingBack(postgres = false) }
    })
