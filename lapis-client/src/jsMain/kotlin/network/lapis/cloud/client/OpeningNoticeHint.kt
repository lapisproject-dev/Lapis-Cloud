package network.lapis.cloud.client

import io.kvision.html.div
import io.kvision.i18n.gettext
import io.kvision.panel.SimplePanel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import network.lapis.cloud.shared.domain.OpeningNoticeStatusDto
import network.lapis.cloud.shared.rpc.IElectionService
import network.lapis.cloud.shared.rpc.IGovernanceService
import network.lapis.cloud.shared.rpc.ISystemicConsensusService

/**
 * V1.9.397 -- the lasting line on an open vote, election or consensus whose "decision opened" notices were held back for some recipients
 * (three openings of the same motion within 24 hours). Only for those who may open it; a failed or refused read shows nothing.
 */
internal fun renderOpeningNoticeHint(
    panel: SimplePanel,
    load: suspend () -> OpeningNoticeStatusDto,
) {
    val host = panel.div(className = "lapis-opening-notice-hint small")
    AppScope.launch {
        val status =
            try {
                load()
            } catch (e: CancellationException) {
                throw e
            } catch (
                @Suppress("TooGenericExceptionCaught") e: Throwable,
            ) {
                return@launch
            }
        if (status.suppressedRecipients > 0) {
            host.content =
                gettext(
                    "Nicht erneut benachrichtigt: %1. Zu diesem Antrag wurden innerhalb von 24 Stunden bereits drei Eröffnungen gemeldet.",
                    status.suppressedRecipients,
                )
        }
    }
}

/** The hint of an open vote (see [renderOpeningNoticeHint]). */
internal fun renderVoteNoticeHint(
    panel: SimplePanel,
    voteId: String,
) = renderOpeningNoticeHint(panel) { rpcService<IGovernanceService>().openingNoticeStatus("VOTE", voteId) }

/** The hint of an open election. */
internal fun renderElectionNoticeHint(
    panel: SimplePanel,
    electionId: String,
) = renderOpeningNoticeHint(panel) { rpcService<IElectionService>().openingNoticeStatus("ELECTION", electionId) }

/** The hint of a consensus in its rating round. */
internal fun renderConsensusNoticeHint(
    panel: SimplePanel,
    consensusId: String,
) = renderOpeningNoticeHint(panel) { rpcService<ISystemicConsensusService>().openingNoticeStatus("CONSENSUS", consensusId) }
