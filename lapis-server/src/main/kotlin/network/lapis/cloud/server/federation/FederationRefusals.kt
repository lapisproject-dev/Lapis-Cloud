package network.lapis.cloud.server.federation

import network.lapis.cloud.shared.rpc.FederationRefusalCode
import network.lapis.cloud.shared.rpc.FederationRefusalException

/**
 * V1.9.403 -- the ONE constructor of a federation refusal: a fixed English sentence per code, never a host, address or URI. The client shows its
 * own translated sentence for the code.
 */
internal fun federationRefusal(code: FederationRefusalCode): FederationRefusalException =
    FederationRefusalException(message = refusalMessage(code), code = code.name)

private fun refusalMessage(code: FederationRefusalCode): String =
    when (code) {
        FederationRefusalCode.UNSAFE_URL -> "The address is not a permitted federation target"
        FederationRefusalCode.TOO_LONG -> "The address is too long"
        FederationRefusalCode.SELF -> "A server cannot federate with itself"
        FederationRefusalCode.ACTOR_MISMATCH -> "The remote actor document does not carry the requested identifier"
        FederationRefusalCode.INBOX_FOREIGN_HOST -> "The remote inbox is not on the host of the remote actor"
        FederationRefusalCode.UNREACHABLE -> "The remote server could not be read"
        FederationRefusalCode.DUPLICATE -> "This entry already exists"
        FederationRefusalCode.NOT_ALLOWED_STATE -> "The relationship is not in a state that allows this action"
        FederationRefusalCode.RATE_LIMITED -> "Too many requests"
        FederationRefusalCode.TIMEOUT -> "The request took too long"
        FederationRefusalCode.LIMIT_REACHED -> "The maximum number of entries is reached"
        FederationRefusalCode.NOT_FOUND -> "No such entry"
    }
