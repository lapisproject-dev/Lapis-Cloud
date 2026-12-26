package network.lapis.cloud.server.rpc

import kotlin.uuid.Uuid

/** What the caller has to do AFTER the commit: the stream pause of a secret election ends outside every transaction (D7). */
internal data class ClosedBallot(
    val secret: Boolean,
    val meetingId: Uuid,
)
