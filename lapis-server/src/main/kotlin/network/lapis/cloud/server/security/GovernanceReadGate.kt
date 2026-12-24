package network.lapis.cloud.server.security

import network.lapis.cloud.shared.domain.MemberStatusSets
import network.lapis.cloud.shared.rpc.ForbiddenException

/** The single refusal text of the governance read gate (V1.9.388, SEC-03). It never depends on an id, so it is no existence oracle. */
internal const val GOVERNANCE_MEMBERS_ONLY_MESSAGE = "Dieser Bereich steht nur Mitgliedern der Organisation offen."

/** True when this account may read governance data: [MemberStatusSets.GOVERNANCE_READER]. No role exception (ADMIN/BOARD included). */
val CurrentMember.mayReadGovernance: Boolean get() = status in MemberStatusSets.GOVERNANCE_READER

/**
 * First statement after `resolveCurrentMember(call)` in every governance read/write RPC -- before any id is parsed and before any
 * database access, so known, unknown and malformed ids all get the same answer.
 */
fun CurrentMember.requireGovernanceReader() {
    if (!mayReadGovernance) throw ForbiddenException(GOVERNANCE_MEMBERS_ONLY_MESSAGE)
}

/** Resolves the caller and applies [requireGovernanceReader] in one step (for expression-bodied RPCs). */
fun governanceReader(call: io.ktor.server.application.ApplicationCall): CurrentMember =
    resolveCurrentMember(call).also { it.requireGovernanceReader() }
