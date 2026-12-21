package network.lapis.cloud.shared.domain

import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.Serializable

/**
 * V1.9.379 -- what a member's browser needs to know about push notifications. [available]: the operator configured Web Push, the instance
 * switch is on and the caller is an organization member. [vapidPublicKey] only while [available]. [hasDevices] always refers to the caller's
 * own registered devices, so that they can still be removed while push is off.
 */
@Serializable
data class PushConfigDto(
    val available: Boolean = false,
    val vapidPublicKey: String? = null,
    val hasDevices: Boolean = false,
)

/**
 * One of the caller's own devices. [label] is one of `CHROMIUM`, `FIREFOX`, `SAFARI`, `EDGE`, `APP`. [endpointHash] (SHA-256 hex of the
 * endpoint, web devices only) lets the browser recognise its own subscription; the endpoint itself is never returned.
 */
@Serializable
data class PushDeviceDto(
    val id: String,
    val label: String,
    val createdAt: LocalDateTime,
    val lastSuccessAt: LocalDateTime? = null,
    val isThisSession: Boolean = false,
    val endpointHash: String? = null,
    /** Switched off by the server after repeated delivery failures: nothing is sent until the device is registered again. */
    val disabled: Boolean = false,
)

/** ADMIN view of the instance switch. */
@Serializable
data class PushAdminStateDto(
    val operatorConfigured: Boolean = false,
    val enabled: Boolean = false,
)
