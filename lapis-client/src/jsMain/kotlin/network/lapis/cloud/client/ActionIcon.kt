package network.lapis.cloud.client

/**
 * The one table "action -> Font Awesome icon" (V1.9.43, guideline R57). One picture means one verb: the same icon is never used for
 * two different actions, and a verb has exactly one icon. Font Awesome 7 (bundled through `kvision-fontawesome`, no CDN) -- every
 * name below is verified against the bundled stylesheet by `ActionButtonDomTest`.
 *
 * The aliases `fa-times`, `fa-edit` and `fa-refresh` are forbidden in sources (tripwire R57): use [CLEAR]/[CANCEL]/[CLOSE],
 * [EDIT] and [REFRESH].
 */
enum class ActionIcon(
    val css: String,
) {
    /** Refresh a view; V1.9.75: also "generate a fresh value" (the temporary password's "Neu erzeugen"). */
    REFRESH("fas fa-arrows-rotate"),

    /** V1.9.291 (R6): keep the current report as a numbered version ("Version festhalten"). Assigned to this purpose only. */
    KEEP_VERSION("fas fa-bookmark"),

    /** V1.9.291 (R6): record the Finanzvorstand's assurance on a version ("Versichern"). Assigned to this purpose only. */
    DECLARE("fas fa-user-shield"),

    /** V1.9.291 (R6): mark a version internally final ("Final setzen"); irreversible. Assigned to this purpose only. */
    FINALIZE("fas fa-lock"),

    /** V1.9.226: link one record to one member ("Mit diesem Mitglied verknüpfen" in the LupaBB sync). Assigned to this purpose only. */
    LINK("fas fa-link"),
    EDIT("fas fa-pen"),

    /** V1.9.290: combine rows of several units to one person ("Zusammenführen" in the consolidation of the party report). Assigned to this purpose only. */
    COMBINE("fas fa-code-merge"),
    DELETE("fas fa-trash"),

    /** Detach an assignment (remove a member from a list); NOT the bin -- the object itself survives. */
    REMOVE("fas fa-circle-minus"),
    SAVE("fas fa-floppy-disk"),
    CANCEL("fas fa-xmark"),
    CLOSE("fas fa-xmark"),
    CLEAR("fas fa-xmark"),
    ADD("fas fa-plus"),

    /** V1.9.378: the member's consent in e-mail invitations (roster action of the board). Assigned to this purpose only. */
    EMAIL_CONSENT("fas fa-envelope-circle-check"),

    /** V1.9.356: add further dates to an event series ("Serie verlängern"). Assigned to this purpose only. */
    EXTEND_SERIES("fas fa-calendar-plus"),

    /** V1.9.187: the "Hilfe und Feedback" menu of the sidebar. NOT [QUESTION] (the reaction "Frage" of the rooms). Assigned to this purpose only. */
    HELP("fas fa-life-ring"),
    SEARCH("fas fa-magnifying-glass"),
    FILTER("fas fa-filter"),
    DOWNLOAD("fas fa-download"),
    UPLOAD("fas fa-upload"),

    /** V1.9.233: attach a file to a message ("Datei anhängen" in the direct-message composer); NOT [UPLOAD] (a file goes to the server as such). */
    ATTACH("fas fa-paperclip"),
    COPY("fas fa-copy"),
    PRINT("fas fa-print"),
    VIEW("fas fa-eye"),
    OPEN_EXTERNAL("fas fa-arrow-up-right-from-square"),

    /** V1.9.322 c3: marks a card that comes from a PARTNER server (a hint of another organisation's auction). Assigned to this purpose only. */
    FEDERATED("fas fa-share-nodes"),

    /** V1.9.322 c3: an administrator hides one hint of a partner server ("Hinweis ausblenden"). Assigned to this purpose only. */
    HIDE_HINT("fas fa-eye-slash"),
    BACK("fas fa-arrow-left"),
    NEXT("fas fa-arrow-right"),
    APPROVE("fas fa-circle-check"),

    /** V1.9.202: award the contract of a tender to a bid ("Zuschlag erteilen"). One verb, one picture; NOT [APPROVE] (that is acceptance). */
    AWARD("fas fa-trophy"),
    REJECT("fas fa-circle-xmark"),
    SEND("fas fa-paper-plane"),

    /** V1.9.237: "Neue Nachricht" (write a new message to a person or a group). Assigned to this purpose only. */
    COMPOSE("fas fa-pen-to-square"),
    REVOKE("fas fa-ban"),
    LOCK("fas fa-lock"),

    /** Change who may see an object (visibility / access level). NOT [LOCK] (reserved). */
    ACCESS("fas fa-user-lock"),

    /**
     * V1.9.75: change one's own password / set a member's password. NOT [LOCK] (reserved), NOT [ACCESS]. V1.9.235: also the status
     * marker "signed in with a password" in the member roster -- the same thing, the password.
     */
    PASSWORD("fas fa-key"),

    /** V1.9.235: status marker "signed in through the central sign-in" (roster, last sign-in column); never an action. */
    SIGN_IN_CENTRAL("fas fa-building-lock"),

    /** V1.9.235: status marker "signed in through a partner server" (roster, last sign-in column); never an action. */
    SIGN_IN_PARTNER("fas fa-circle-nodes"),
    EXPORT("fas fa-file-export"),

    /** V1.9.94: the encounter room's device picker (microphone, camera, speaker); in the room used for that purpose only. */
    SETTINGS("fas fa-gear"),
    UNDO("fas fa-rotate-left"),

    /** V1.9.301: rate a politician positively (thumb toggle with a count). Assigned to this purpose only; retracting uses [UNDO]. */
    RATE_POSITIVE("fas fa-thumbs-up"),

    /** V1.9.301: rate a politician negatively (thumb toggle with a count). Assigned to this purpose only; retracting uses [UNDO]. */
    RATE_NEGATIVE("fas fa-thumbs-down"),

    /**
     * Welle V1.9.57: "protected" -- a value or an action the peer protection withholds (an administrator's address data, an action against
     * another administrator that needs the second administrator). It marks the REASON text next to a disabled control and the masked
     * value; it is never an action of its own and NOT [LOCK] (reserved) or [ACCESS] (who may see an object).
     */
    PROTECTED("fas fa-shield-halved"),

    /**
     * Welle V1.9.62 "Begegnungsraum": the verbs of the encounter room, one picture each and none of them reused: [ENTER] a room
     * (also the "open this room" link), [OPEN_DOORS]/[CLOSE_DOORS] the room itself, [ARCHIVE] a room away, [HAND] raise or lower the
     * hand, [AMEN] the one reaction, [CHAT] show the chat, [SCENE] show or hide the decorative scene, [SILENCE] withdraw a person's
     * right to send, [BROADCAST] start/stop the transmission of the pulpit, [OFFICES] who holds which office of a room, [PEOPLE] the list of the people present, [MICROPHONE]/[CAMERA] the office holder's own devices.
     * V1.9.83: [ENTER] is also "sign in" (login button, navbar link) -- the counterpart of [LEAVE] (sign out).
     */
    ENTER("fas fa-right-to-bracket"),

    /** Leave a room (V1.9.62) or leave the whole app = sign out (V1.9.75); one verb, one picture. */
    LEAVE("fas fa-right-from-bracket"),
    OPEN_DOORS("fas fa-door-open"),
    CLOSE_DOORS("fas fa-door-closed"),
    ARCHIVE("fas fa-box-archive"),
    HAND("fas fa-hand"),
    AMEN("fas fa-hands-praying"),
    CHAT("fas fa-comments"),
    SCENE("fas fa-image"),
    SILENCE("fas fa-volume-xmark"),

    /** Transmission of the pulpit; V1.9.66: also the conference live stream (same verb: transmitting live). */
    BROADCAST("fas fa-tower-broadcast"),
    OFFICES("fas fa-user-tie"),
    PEOPLE("fas fa-users"),
    MICROPHONE("fas fa-microphone"),
    CAMERA("fas fa-video"),

    /** V1.9.66: start/stop the recording of a conference (record symbol). Shown in the conference bar only. */
    RECORD("fas fa-circle-dot"),

    /** V1.9.66: end the meeting for everyone (power off). Deliberately NOT [LEAVE] (own exit) and NOT [CLOSE_DOORS] (encounter room). */
    END_FOR_ALL("fas fa-power-off"),

    /** V1.9.67: the configurable reactions of an encounter room besides [HAND] and [AMEN]: applause and a heart. */
    APPLAUSE("fas fa-hands-clapping"),
    HEART("fas fa-heart"),

    /**
     * V1.9.164: the further reactions of an encounter room (all opt-in, [CRY] never a profile default). [LAUGH] is deliberately NOT
     * `fa-face-smile`: that is [REACT], the reaction MENU button of the video conference. LAUGH exists only in the encounter room and
     * REACT only in the conference; the two never appear in the same bar. [FLOWER] is a lotus blossom here (Font Awesome has no tulip);
     * the video conference shows a tulip emoji for the same meaning.
     */
    FLOWER("fas fa-spa"),
    LAUGH("fas fa-face-laugh-beam"),
    ASTONISHED("fas fa-face-surprise"),
    QUESTION("fas fa-circle-question"),
    CRY("fas fa-face-sad-tear"),

    /** V1.9.67: stage mode of the encounter room, enter and leave the full screen. */
    FULLSCREEN("fas fa-expand"),
    FULLSCREEN_EXIT("fas fa-compress"),

    /** V1.9.70: share the screen / stop sharing it (conference dock bar). */
    SCREEN_SHARE("fas fa-display"),

    /**
     * V1.9.115: the views of the video conference -- [VIEW_GALLERY] the tile grid (also the face of the bar's "Ansicht" button while the gallery
     * is shown), [VIEW_SPEAKER] the speaker large, [PIN] pin one person (a toggle on a tile and the "Person anheften" view). The screen-share
     * view reuses [SCREEN_SHARE] (same verb: the shared screen).
     */
    VIEW_GALLERY("fas fa-table-cells-large"),
    VIEW_SPEAKER("fas fa-chalkboard-user"),
    PIN("fas fa-thumbtack"),

    /** V1.9.70: leave a running call from the dock bar (hang up). Same picture as the call's own "Verlassen" button. */
    HANG_UP("fas fa-phone-slash"),

    /**
     * V1.9.71: the verbs of the floating conference window -- [FLOAT_CORNER] jump to the next corner, [FLOAT_SIZE] cycle the size,
     * [COLLAPSE] fold the window into the bar, [FLOAT_WINDOW] show the conference as a floating window again (bar button).
     */
    FLOAT_CORNER("fas fa-arrows-up-down-left-right"),
    FLOAT_SIZE("fas fa-up-right-and-down-left-from-center"),
    COLLAPSE("fas fa-window-minimize"),
    FLOAT_WINDOW("fas fa-window-restore"),

    /**
     * V1.9.74: show the "Mehr" sheet -- the controls of an encounter-room bar that did not fit. (The conference bar's own "Mehr" keeps its raw string.)
     * V1.9.101: also "Weitere anzeigen", the next page of the person search ([RemoteMemberPicker]) -- the same verb, "show more".
     */
    MORE("fas fa-ellipsis"),

    /** V1.9.79: give up one's own seat in the encounter room ("Platz freigeben"). Used once, in the room's seat area. */
    RELEASE_SEAT("fas fa-chair"),

    /** V1.9.80: get up from a table of the encounter room ("Tisch verlassen"): back to the plenum. */
    LEAVE_TABLE("fas fa-users-slash"),

    /** V1.9.366: knock at an occupied table of the encounter room ("Anklopfen"). Used once, on the table card. */
    KNOCK("fas fa-hand-fist"),

    /** V1.9.366: let a knocking person in ("Hereinbitten"). */
    KNOCK_ACCEPT("fas fa-check"),

    /** V1.9.366: decline a knock ("Lieber nicht"). */
    KNOCK_DECLINE("fas fa-xmark"),

    /** V1.9.166: step onto the grid map of the encounter room ("Auf die Karte"). Used once, in the map area. */
    MAP_ENTER("fas fa-person-walking"),

    /** V1.9.166: take oneself off the grid map of the encounter room ("Karte verlassen"); the person stays in the room. NOT [LEAVE] (the room itself). */
    MAP_LEAVE("fas fa-map"),

    /** V1.9.182: the visitor (guest/friend) badge glyph -- solid hiker with backpack and stick. Compile-time constant, never request-derived. */
    VISITOR("fas fa-person-hiking"),

    /** V1.9.183: disclosure arrow of a collapsible group header; rotated 90° by CSS while `aria-expanded="true"`. */
    CHEVRON("fas fa-chevron-right"),

    /** V1.9.190: the "info" glyph of a collapsed page intro ("Hinweis anzeigen"). */
    INFO("fas fa-circle-info"),

    /** V1.9.269: a hint that asks for a look ("Bitte prüfen" in the plausibility hints of the party report); never an action. */
    WARN("fas fa-triangle-exclamation"),

    /** V1.9.190: points down -- the collapsed page intro that opens on click. */
    CHEVRON_DOWN("fas fa-chevron-down"),

    /** V1.9.190: points up -- the open page intro that folds on click ("Einklappen"). */
    CHEVRON_UP("fas fa-chevron-up"),

    /** V1.9.167: opens the map overlay of the encounter room (the dock button "Karte öffnen" and its twin in the "Mehr" sheet). NOT [MAP_ENTER] (stepping onto the map). */
    MAP_OPEN("fas fa-map-location-dot"),

    /** V1.9.80: a moderator lifts the quiet of a table ("Beruhigung aufheben"); the opposite of [SILENCE] at table level. */
    LIFT_QUIET("fas fa-volume-high"),

    /** V1.9.80: a person at a table turns the pulpit's sound up again ("Kanzel lauter"); the pulpit is quieter while one sits at a table. */
    PULPIT_LOUDER("fas fa-bullhorn"),

    /** V1.9.80: a moderator sends a person from a table back to the plenum ("Ins Plenum setzen"); NOT [REMOVE] (the person stays in the room). */
    SEND_TO_PLENUM("fas fa-people-roof"),

    /**
     * V1.9.85: the active-speaker mark of the video conference (tile, floating window, roster). A state display, NEVER the face of a
     * button (R58) -- it is not an action. Not [LIFT_QUIET] (a button there) although the glyph is the same.
     */
    SPEAKING("fas fa-volume-high"),

    /** V1.9.95: the blessing of the pulpit in the encounter room (church profile, PULPIT office only); symbol only, liturgy group. Assigned to this purpose only. */
    BLESSING("fas fa-cross"),

    /**
     * V1.9.96: the bell of the pulpit in the encounter room (church profile, PULPIT office only); symbol only, liturgy group. Assigned to
     * this purpose only in the encounter room's bar (the same symbol also stands for the entry notice and for the dunning levels elsewhere,
     * see `docs/architecture/action-icons.adoc`).
     */
    BELL("fas fa-bell"),

    /**
     * V1.9.143: start/stop of the pulpit recording in the encounter room (PULPIT/STEWARD present, room option on), and the recording mark of the banner
     * that tells everybody. Assigned to this purpose only (NOT [RECORD], which the conference bar keeps); the bar button is the icon-only factory of
     * the encounter bar (R58 named exception c).
     */
    PULPIT_RECORD("fas fa-clapperboard"),

    /**
     * V1.9.108: the three microphone states a moderator sees in the conference roster, STATE displays next to their text (never the face
     * of a button): [MIC_OFF] the person is muted, [MIC_MODERATION] the moderators muted them (a CSS badge sets it apart from [MIC_OFF]),
     * [MIC_LOCKED] the moderators locked the room's microphones. [MIC_LOCKED] uses the glyph that [LOCK] reserves; [LOCK] itself stays
     * unused.
     */
    MIC_OFF("fas fa-microphone-slash"),
    MIC_MODERATION("fas fa-microphone-lines-slash"),
    MIC_LOCKED("fas fa-lock"),

    /**
     * V1.9.125 "Mitfahrten": the verbs of the carpool centre -- [REQUEST_RIDE] ask to ride along on an offer ("Mitfahrt anfragen"; NOT [SEND], which
     * "Kontakt aufnehmen" keeps on the same card), [PASSENGERS] open the passenger management of an own offer, [ADD_PERSON] add or invite a passenger.
     * Confirming and declining use [APPROVE]/[REJECT], withdrawing [UNDO], removing a passenger [REMOVE].
     */
    REQUEST_RIDE("fas fa-car-side"),
    PASSENGERS("fas fa-user-group"),
    ADD_PERSON("fas fa-user-plus"),

    /**
     * V1.9.127: the "Reaktion" button of the video conference bar (opens the menu of the five reactions). The raised hand reuses [HAND] (the same
     * verb as in the encounter room). A button only; the reactions themselves are shown as emoji on the tiles.
     */
    REACT("fas fa-face-smile"),

    /** V1.9.236 -- the "Sitzung" toggle of the conference bar (the Sitzung panel). */
    MEETING_SESSION("fas fa-clipboard-list"),

    /** V1.9.238 -- open a vote on a motion of the Sitzung ("Abstimmung eröffnen", "Jetzt abstimmen"). Assigned to this purpose only. */
    OPEN_MOTION_VOTE("fas fa-check-to-slot"),

    /** V1.9.238 -- attach a motion to the current agenda item of the Sitzung ("Antrag zuordnen"). Assigned to this purpose only. */
    ATTACH_MOTION("fas fa-file-circle-plus"),

    /**
     * V1.9.239 -- the Protokoll draft of the Sitzung panel: the "Protokoll" tab ([PROTOCOL]), insert a resolution ([INSERT_RESOLUTION]), note a task
     * ([ADD_TASK]), insert a building block ([TEXT_SNIPPET]) and insert the time ([TIME_MARK]). Each is assigned to this purpose only.
     */
    PROTOCOL("fas fa-file-lines"),
    INSERT_RESOLUTION("fas fa-gavel"),
    ADD_TASK("fas fa-list-check"),
    TEXT_SNIPPET("fas fa-paragraph"),
    TIME_MARK("fas fa-clock"),

    /**
     * V1.9.129 "Video-Overlays": move an element of the overlay library one place up or down (admin card of the video conference). Only used
     * for that ordering, never for scrolling or navigation (those use [BACK]/[NEXT]).
     */
    MOVE_UP("fas fa-arrow-up"),
    MOVE_DOWN("fas fa-arrow-down"),

    /**
     * V1.9.139 "Mitfahr-Nachrichten": open the short message history of a CONFIRMED ride ([MESSAGES]; NOT [CHAT], which is the chat of a room, and NOT
     * [SEND], which sends the message). Closing the history of both sides for good is a text button without a picture of its own ([REVOKE]'s
     * glyph would suggest a ban). V1.9.204: also "show the message a registrant left for the organisers" (one row of the registration table).
     */
    MESSAGES("fas fa-comment"),

    /**
     * V1.9.208 "Veranstaltungen": [REGISTER] sign YOURSELF up for an event ("Anmelden", "Auf die Warteliste", "Anmelden und bezahlen"), [UNREGISTER]
     * withdraw that registration ("Abmelden"). NOT [ADD_PERSON] (adds or invites ANOTHER person) and NOT [UNDO] (undoes an action).
     */
    REGISTER("fas fa-calendar-check"),
    UNREGISTER("fas fa-calendar-xmark"),

    /**
     * V1.9.222 "Bildergalerie": [PHOTO_TAKE] take a picture with the device camera ("Foto aufnehmen"; NOT [CAMERA], which is the camera
     * of
     * the video
     * conference), [IMAGES_PICK] choose pictures from the device ("Bilder auswählen"; NOT [SCENE], which is the scene picture of a
     * room).
     */
    PHOTO_TAKE("fas fa-camera"),
    IMAGES_PICK("fas fa-images"),

    /** V1.9.222: "Als Titelbild" -- make a gallery picture the cover picture. Used for that purpose only. */
    SET_COVER("fas fa-star"),

    /** V1.9.304 -- the "Umfrage" toggle of the conference bar (the room-poll panel). Used for that purpose only. */
    ROOM_POLL("fas fa-square-poll-horizontal"),

    /** V1.9.304 -- "Umfrage beenden" in the room-poll panel. Used for that purpose only. */
    ROOM_POLL_END("fas fa-flag-checkered"),

    /** V1.9.373 "Sitzungsreihen": "Pausieren" of a meeting series (it plans no new Sitzung until resumed). Used for that purpose only. */
    PAUSE("fas fa-circle-pause"),

    /** V1.9.373: "Fortsetzen" of a paused meeting series. Used for that purpose only. */
    RESUME("fas fa-circle-play"),

    /** V1.9.373: "Reihe beenden" -- the final end of a meeting series. Used for that purpose only (NOT [END_FOR_ALL], which ends a conference room). */
    END_SERIES("fas fa-stop"),
}
