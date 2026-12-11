package network.lapis.cloud.server.encounter

/**
 * Welle V1.9.365 -- the second line of defence for the private encounter rooms (Art. 9 GDPR): a table room (`lc-et-*`) and a proximity audio
 * room (`enc-prox-*`) can NEVER be recorded or streamed. Structurally nothing asks for it (the pulpit recording only names the plenary room);
 * this guard makes sure that a future caller cannot start it either. Called as the first statement of every egress method of
 * [network.lapis.cloud.server.conference.HttpLiveKitEgressClient], in `mintEgressToken` and before the pulpit participant file egress.
 * The message names no room (Art. 9 GDPR).
 */
internal object EncounterEgressGuard {
    fun requireRecordableRoom(room: String) {
        check(!room.startsWith(ENCOUNTER_TABLE_ROOM_PREFIX) && !room.startsWith(EncounterProximityState.ROOM_PREFIX)) {
            "egress refused for a private encounter room"
        }
    }
}
