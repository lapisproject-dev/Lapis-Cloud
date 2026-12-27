package network.lapis.cloud.shared.rpc

/**
 * V1.9.397 -- the reasons of [FormRefusalException]. Append-only: the name travels over the wire, so renaming or removing an entry breaks
 * clients that are still open. A client that does not know a name falls back to the generic conflict text.
 */
enum class FormRefusalCode {
    PROTOCOL_FINALIZED,
    AGENDA_ITEM_HAS_CONTENT,
    AGENDA_OTHER_LOCKED,
    PREVIOUS_MEETING_NOT_ELIGIBLE,
    NEXT_MEETING_NOT_AFTER,
    VOTE_ALREADY_EXISTS,
    ATTENDANCE_NOT_ELIGIBLE,
    ATTENDANCE_GUEST_NOT_ACTIVE,

    // V1.9.400 cash audit access and collective receipts
    END_BEFORE_START,
    TOO_LONG,
    START_IN_PAST,
    LEGACY_DECISION_MISSING,
    TOO_LARGE,
}

/** V1.9.397 -- the form field a [FormRefusalException] belongs to. Append-only, see [FormRefusalCode]. */
enum class FormRefusalField { PREVIOUS_MEETING, NEXT_MEETING, SUBSTITUTE, VALID_UNTIL }
