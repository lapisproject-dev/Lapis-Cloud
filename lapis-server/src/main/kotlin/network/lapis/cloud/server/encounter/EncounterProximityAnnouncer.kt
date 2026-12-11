package network.lapis.cloud.server.encounter

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CancellationException
import network.lapis.cloud.server.conference.LiveKitAdminClient
import network.lapis.cloud.server.conference.LiveKitAdminException
import network.lapis.cloud.server.conference.MAX_SEND_DATA_DESTINATIONS
import network.lapis.cloud.shared.domain.ENCOUNTER_PROXIMITY_TOPIC
import network.lapis.cloud.shared.domain.EncounterProximityStateDto
import network.lapis.cloud.shared.domain.encounterProximityPayload
import kotlin.uuid.Uuid

// Privacy rule of this file: the log line names nothing but the fact that a packet was not delivered.
private val logger = KotlinLogging.logger {}

/**
 * V1.9.363 -- tells the registered members of an encounter session (never a guest) whether proximity audio is on, over the data channel of the
 * main LiveKit room. Moved out of the service so that the coordinator can announce an automatic switch-off too. Best effort, no transaction.
 */
class EncounterProximityAnnouncer(
    private val liveKit: LiveKitAdminClient,
    private val mapState: EncounterMapState,
) {
    suspend fun announce(
        sessionRoomId: Uuid,
        mainRoom: String,
        state: EncounterProximityStateDto,
    ) {
        val recipients = mapState.viewerIdentities(sessionRoomId)
        if (recipients.isEmpty()) return
        val bytes = encounterProximityPayload(state).toByteArray(Charsets.UTF_8)
        for (chunk in recipients.chunked(MAX_SEND_DATA_DESTINATIONS)) {
            try {
                liveKit.sendDataTo(
                    room = mainRoom,
                    topic = ENCOUNTER_PROXIMITY_TOPIC,
                    payload = bytes,
                    destinationIdentities = chunk,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: LiveKitAdminException) {
                logger.warn { "proximity audio: the state packet could not be delivered" }
            }
        }
    }
}
