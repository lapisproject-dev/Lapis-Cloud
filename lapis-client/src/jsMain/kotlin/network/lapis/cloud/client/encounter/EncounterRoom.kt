package network.lapis.cloud.client.encounter

import io.kvision.core.Container
import io.kvision.html.Button
import io.kvision.html.ButtonStyle
import io.kvision.html.Div
import io.kvision.html.Span
import io.kvision.html.div
import io.kvision.html.span
import io.kvision.i18n.gettext
import io.kvision.i18n.tr
import io.kvision.panel.vPanel
import kotlinx.browser.document
import kotlinx.browser.window
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import network.lapis.cloud.client.ActionIcon
import network.lapis.cloud.client.AppScope
import network.lapis.cloud.client.AppState
import network.lapis.cloud.client.CONTROL_BAR_FALLBACK_WIDTH_PX
import network.lapis.cloud.client.ControlBarOverflow
import network.lapis.cloud.client.ControlBarSlot
import network.lapis.cloud.client.RoomControlBar
import network.lapis.cloud.client.actionButton
import network.lapis.cloud.client.actionIconClasses
import network.lapis.cloud.client.addCssClasses
import network.lapis.cloud.client.conferenceDeviceEnableErrorMessage
import network.lapis.cloud.client.confirmDialog
import network.lapis.cloud.client.guarded
import network.lapis.cloud.client.livekit.ConferenceDeviceKind
import network.lapis.cloud.client.livekit.DisconnectCause
import network.lapis.cloud.client.livekit.Track
import network.lapis.cloud.client.livekit.TrackPublication
import network.lapis.cloud.client.notifyError
import network.lapis.cloud.client.rpcService
import network.lapis.cloud.client.sanitizeUntrustedI18nText
import network.lapis.cloud.client.setAttrIfChanged
import network.lapis.cloud.client.untrustedContent
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.EncounterEntryDto
import network.lapis.cloud.shared.domain.EncounterFloorDto
import network.lapis.cloud.shared.domain.EncounterMapFacing
import network.lapis.cloud.shared.domain.EncounterPresenceRole
import network.lapis.cloud.shared.domain.EncounterPresentDto
import network.lapis.cloud.shared.domain.EncounterReaction
import network.lapis.cloud.shared.domain.EncounterReactionOption
import network.lapis.cloud.shared.domain.EncounterRoomLayout
import network.lapis.cloud.shared.domain.EncounterSpaceDto
import network.lapis.cloud.shared.domain.encounterProximityInEarshot
import network.lapis.cloud.shared.domain.encounterSeatPosition
import network.lapis.cloud.shared.domain.encounterSeatRow
import network.lapis.cloud.shared.domain.option
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.IEncounterSpaceService
import network.lapis.cloud.shared.rpc.ServiceBusyException
import org.w3c.dom.HTMLElement
import org.w3c.dom.HTMLMediaElement
import org.w3c.dom.Node
import org.w3c.dom.events.Event
import org.w3c.dom.events.KeyboardEvent
import kotlin.js.Date
import kotlin.random.Random

/**
 * V1.9.62 Begegnungsraum (B2) -- the room a person is INSIDE: the stage with the pulpit and the pews, the controls, the side panel
 * (chat, presence, transmission) and every timer and listener that belongs to that visit. [dispose] ends all of them; the owner
 * ([renderEncounterServiceView]) calls it when the person leaves, the room closes or the screen goes away.
 *
 * Build order (the owner follows it): `EncounterRoom(...)` builds the widgets, [callbacks] is handed to the session factory, [bind]
 * gives the room the connected-to-be session, `session.connect()` runs, then [afterConnected].
 *
 * ## What the room holds, and what it never does
 * - The people: the list of `listPresent` (names, roles) -- refreshed at most every 5 s on a roster event and every 20 s by timer, only
 *   while the page is visible. Nothing is kept per person beyond this visit's memory: no time, nothing in storage (the only storage of
 *   the whole encounter client are the two keys of [EncounterSceneToggle]: "scene off" and (V1.9.96) "bell sound on").
 * - The pews (V1.9.79, stage 2a): [EncounterSeating] mirrors the `seat` field of `listPresent`; people from that list only (a LiveKit
 *   participant that is not listed -- an egress bot, a stranger -- never gets a seat). Nobody is seated automatically: a seat exists
 *   because its occupant CHOSE it ([chooseSeat] -> `selectSeat`, the server decides who wins a contested seat), and everybody else is in
 *   the row "Noch ohne Platz". A content-free data-channel nudge only makes the others reload the list sooner. A seat never moves.
 * - Reactions: a hand is a state (renewed every 30 s by its owner, lapses after 90 s without a renewal); amen, applause, heart and the further V1.9.164 symbols are
 *   events shown for 3 s at the seat and announced at most every 10 s as a fixed sentence, never as a count. The sender is always the SDK
 *   identity. Only the reactions the room allows ([EncounterSpaceDto.reactions], V1.9.67) get a button and are admitted when they arrive.
 * - A reaction of any CONGREGATION person in the list is admitted (V1.9.79: sitting is no longer a precondition) and is shown at the
 *   seat, or at the symbol in the row of people without a seat.
 * - Reactions are quiet: sender-side limits (events share one 5 s budget, hand 2 s), receiver-side limits (2 per second and sender).
 * - Stage mode (V1.9.67): the room fills the screen under the header, the bar sits below the stage, the side panel is a column (wide),
 *   an overlay (medium) or a sheet (narrow), and the whole room can go to the full screen ([EncounterFullscreen]).
 */
internal class EncounterRoom(
    parent: Container,
    private val space: EncounterSpaceDto,
    private val entry: EncounterEntryDto,
    private val viewer: EncounterViewerRights,
    private val clock: () -> Double = { Date.now() },
    /** V1.9.79: random wait (0..1000 ms) before a seat nudge makes the room reload the list -- a seam for tests. */
    private val seatNudgeDelayMs: () -> Int = { Random.nextInt(0, SEAT_NUDGE_JITTER_MS + 1) },
    private val onLeave: () -> Unit,
    private val onDoorsClosed: () -> Unit,
    private val onConnectionLost: (DisconnectCause) -> Unit,
    /** V1.9.80: the factory of the table's audio session -- a seam for tests. */
    private val tableSessionOpener: EncounterTableSessionOpener = ::openEncounterTableSession,
    /** V1.9.91: the browser's device list and speaker setter -- a seam for tests (a fake never depends on the machine's real devices). */
    private val deviceEnv: EncounterDeviceEnvironment = browserDeviceEnvironment(),
    /** V1.9.95: the timers of the blessing display -- a seam for tests. */
    private val blessingScheduler: EncounterBlessingScheduler = browserBlessingScheduler,
    /** V1.9.96: the timers of the bell sign and of the bell button's lock -- a seam for tests. */
    private val bellScheduler: EncounterBlessingScheduler = browserBlessingScheduler,
    /** V1.9.96: the bell's sound -- a seam for tests (`null` = the recorded sounds played through WebAudio, built from [audioContextFactory]). */
    bellSoundOverride: EncounterBellSound? = null,
    /** V1.9.96: the audio context factory of the real bell sound -- a seam for tests. */
    private val audioContextFactory: EncounterAudioContextFactory = browserAudioContextFactory,
    /** V1.9.97: the loader of the two recorded sounds -- a seam for tests. */
    private val soundLoader: EncounterSoundLoader = browserEncounterSoundLoader,
    /** V1.9.97: whether the browser reports a user activation (the audio context is only made after one) -- a seam for tests. */
    private val soundHasBeenActive: () -> Boolean = ::browserHasBeenActive,
    /** V1.9.96: whether the page is visible (the bell never sounds in a background tab) -- a seam for tests. */
    private val bellPageVisible: () -> Boolean = { (document.asDynamic().visibilityState as? String) != "hidden" },
    /** V1.9.96: whether the person asked for reduced motion (the sign is then hidden without a fade) -- a seam for tests. */
    private val bellReducedMotion: () -> Boolean = { window.matchMedia("(prefers-reduced-motion: reduce)").matches },
    /** V1.9.138: the monotonic clock of the floor countdown (`performance.now()`) -- a seam for tests; never the wall clock. */
    private val monotonicNow: () -> Double = ::browserMonotonicNow,
    /** V1.9.143: the operator's notice of a room whose pulpit may be recorded (the `REC_ROOM` text of the entry info); `null` = none. Untrusted text. */
    recordingRoomNotice: String? = null,
    /** V1.9.166: the notice to the room that it has a map (`EncounterEntryInfoDto.mapRoomNotice`); `null` = none. Untrusted text. */
    private val mapRoomNotice: String? = null,
    /** V1.9.360: the loader of Pixi, the system preferences and the WebGL probe of the canvas map -- a seam for tests. */
    private val mapRenderingEnv: EncounterMapRenderingEnv = EncounterMapRenderingEnv(),
) {
    private val terms: EncounterTerms = termsFor(space.profile)
    private val allowedReactions: Set<EncounterReactionOption> = EncounterReactionOption.normalize(space.reactions).toSet()
    private val root = parent.vPanel(spacing = 10) { addCssClass("lapis-encounter-room") }
    private val infoRow: Div = root.div(className = "lapis-encounter-info d-flex flex-wrap align-items-center gap-3")
    private val countText: Span = infoRow.span(className = "text-muted")
    private val liveBadge = EncounterLiveBadge(infoRow, terms, entry.join.roomId)
    private val eventLive: Div = root.div(className = "visually-hidden")

    /** V1.9.79: the outcome of the viewer's OWN seat choice (seated, released, taken, busy) -- a fixed sentence, polite. */
    private val seatLive: Div = root.div(className = "visually-hidden")
    private val handLive: Div? = if (viewer.canModerate) root.div(className = "visually-hidden") else null

    /** V1.9.80: the outcome of the viewer's OWN table events (sat down, got up, quieted, back in the plenum) -- fixed sentences, polite. */
    private val tableLive: Div = root.div(className = "visually-hidden")

    /** V1.9.166: the fixed sentences of the grid map (own place, "Weg blockiert", the vicinity on request) -- polite, never a name unless the person asks with "L". */
    private val mapLive: Div = root.div(className = "visually-hidden")
    private var mapController: EncounterMapController? = null

    /**
     * V1.9.362: "Hoeren in der Naehe" -- the second LiveKit room, its controls and the last state it reported. All three live in THIS object only
     * (nothing is stored), are built in [ensureMap] (after the guest guard, so never for a guest) and only when the instance AND the room offer it.
     */
    private var proximitySession: EncounterProximitySession? = null
    private var proximityControls: EncounterProximityControls? = null
    private var proximityUi: EncounterProximityUiState? = null
    private var mapView: EncounterMapView? = null

    /** V1.9.167: the layer that carries the map (a child of the room, like the dock); built together with the controller, never for a guest. */
    private var mapOverlay: EncounterMapOverlay? = null

    /**
     * V1.9.360: the canvas picture of the map (Pixi.js), or `null` while the DOM board draws alone. The choice, the failure and the WebGL probe
     * live in these fields of the room object ONLY: nothing is written to the browser, nothing is sent, and a new room starts fresh.
     */
    private var canvasRenderer: EncounterCanvasRenderer? = null
    private var mapRenderingChoice = EncounterMapRenderingChoice.GRAPHIC
    private var canvasFailed = false
    private var webGlProbed: Boolean? = null
    private var lastMapModel: EncounterMapModel? = null
    private var stopPreferenceWatch: (() -> Unit)? = null

    /** V1.9.167: the dock button that opens the map layer (created in [ensureMap] only, after the guest guard). */
    private var mapButton: Button? = null
    private var mapButtonDot: Span? = null

    /**
     * V1.9.359: the small overview of the map in the bar. Whether it is wanted is a plain field of THIS tab (the switch in the map layer);
     * it is never written to the browser, never sent to the server and is gone with the room.
     */
    private var miniMap: EncounterMiniMap? = null
    private var miniMapWanted = false

    /** Whether the screen is narrow (below 576 px); the overview is never shown in the bar then. Injectable for tests. */
    internal var narrowQuery: () -> Boolean = { window.matchMedia("(max-width: 575.98px)").matches }

    /** V1.9.91: "the speaker/microphone/camera is no longer available" -- a fixed sentence naming the KIND of device, never its name; polite. */
    private val deviceLive: Div = root.div(className = "visually-hidden")

    /** V1.9.95: the one fixed sentence "the blessing is spoken" -- a PERSISTENT polite region (a region created together with its text is not announced). */
    private val blessingLive: Div = root.div(className = "visually-hidden")

    /** V1.9.96: the one fixed sentence "the bell rings" -- its OWN persistent polite region, so the bell and the blessing never clear each other's sentence. */
    private val bellLive: Div = root.div(className = "visually-hidden")

    /** V1.9.138: the fixed sentences of the temporary floor (given, ten seconds left, ended) -- a PERSISTENT polite region, never a name. */
    private val floorLive: Div = root.div(className = "visually-hidden")

    /** V1.9.143: "recording started / ended" -- a PERSISTENT polite region, a fixed sentence, never a name. */
    private val recordingLive: Div = root.div(className = "visually-hidden")
    private val bands: Div = root.div(className = "lapis-encounter-bands")
    private val main: Div = root.div(className = "lapis-encounter-main")
    private val layout =
        EncounterSceneLayout(
            main,
            terms,
            space.roomLayout,
            // V1.9.167: the theatre hall -- decided once (`space.tables.enabled` is constant for the life of the room), so the seat plan is never rebuilt.
            theatre = space.roomLayout == EncounterRoomLayout.HALL && space.tables.enabled,
        )

    // ── the temporary floor (V1.9.138) ──
    private val floorModel: EncounterFloorModel =
        EncounterFloorModel(
            monotonicNow = monotonicNow,
            terms = terms,
            host =
                object : EncounterFloorHost {
                    override fun floorChanged() = onFloorChanged()

                    override fun announceFloor(sentence: String) = announceFloorSentence(sentence)

                    override fun lowerOwnHand() = lowerOwnHandForFloor()

                    override fun endFloorMicrophone() {
                        AppScope.launch { session?.endFloorMicrophone() }
                    }
                },
        )
    private val floorBanner =
        EncounterFloorBanner(
            host = bands,
            terms = terms,
            onMicrophone = { switchFloorMicrophoneOn() },
            onHandBack = { handBackFloor() },
        )

    // ── the pulpit recording (V1.9.143) ──
    private val recordingBanner =
        EncounterRecordingBanner(host = bands, terms = terms, roomNotice = recordingRoomNotice, announce = ::announceRecordingSentence)

    /** PULPIT/STEWARD of a room whose recording option is on: the only viewers who get the control (the server checks everything again). */
    private val recordingOfficer: Boolean = viewer.canGrantFloor && space.pulpitRecordingAllowed
    private val recordingController =
        EncounterRecordingController(
            spaceId = space.id,
            terms = terms,
            officer = recordingOfficer,
            pulpit = viewer.presenceRole == EncounterPresenceRole.PULPIT,
            banner = recordingBanner,
            host =
                object : EncounterRecordingHost {
                    override fun notify(message: String) = notifyError(message)

                    override fun leaveFullscreen() = fullscreen.leaveIfActive()

                    override fun changed() = updateRecordingControls()

                    override fun isDisposed(): Boolean = disposed
                },
        )
    private var recordingButton: Button? = null
    private var recordingTwin: Button? = null

    /** What the server said about the running floor to an office holder (holder name, totals); `null` = nobody, or not loaded yet. */
    private var floorSnapshot: EncounterFloorDto? = null
    private var floorBusy = false
    private var floorLoading = false

    /** Counts the floor packets that arrived; an answer of `floorState` that started under an older count is stale and dropped. */
    private var floorEpoch = 0
    private var lastFloorKey = ""
    private var lastFloorRemaining = 0

    /** Who has a remote audio track right now (client-side source of "Mikrofon an/aus" in the list of the running floor). Identities only. */
    private val remoteAudio = HashSet<String>()

    /** V1.9.96: the label of the bell button; `null` = the viewer gets no bell (not a pulpit, or a room without one). The server decides again. */
    private val bellLabel: String? = terms.bellLabel()?.takeIf { viewer.presenceRole == EncounterPresenceRole.PULPIT }
    private var bellInFlight = false
    private var bellLocked = false
    private var cancelBellLock: (() -> Unit)? = null
    private var bellButton: Button? = null
    private var bellTwin: Button? = null

    /**
     * V1.9.96: the bell's sound; only a room with a bell has one. It is pointed at the chosen speaker through a lambda (the room never
     * sees a device id, [EncounterAudioOutput] does).
     */
    private val bellSound: EncounterBellSound? =
        if (terms.bellLabel() == null) {
            null
        } else {
            bellSoundOverride
                ?: BrowserEncounterBellSound(
                    factory = audioContextFactory,
                    applySink = { ctx -> audioOutput.applyToContext(ctx) },
                    hasBeenActive = soundHasBeenActive,
                    loader = soundLoader,
                    pageVisible = bellPageVisible,
                )
        }

    /** V1.9.96: the sign of the bell (left of the blessing in the common holder), visible to everybody in a room that has a bell. */
    private val bellDisplay: EncounterBellDisplay? =
        bellSound?.let { sound ->
            EncounterBellDisplay(
                host = layout.signs,
                terms = terms,
                live = bellLive,
                timer = EncounterBellTimer(now = clock),
                soundOn = ::encounterBellSoundOnStored,
                sound = sound,
                scheduler = bellScheduler,
                reducedMotion = bellReducedMotion,
                visible = bellPageVisible,
            )
        }

    /** V1.9.96: the bell sound switch of the device panel (church-service rooms only). */
    private val bellSwitchModel: EncounterBellSwitchModel? =
        terms.bellLabel()?.let {
            EncounterBellSwitchModel(
                label = terms.bellSoundSwitchLabel(),
                hint = terms.bellSoundSwitchHint(),
                effect = terms.bellSoundSwitchEffect(),
                buttonLabel = terms.bellDeviceButtonLabel(),
                read = ::encounterBellSoundOnStored,
                write = ::storeEncounterBellSoundOn,
                onTurnedOn = { bellSound?.probe() },
                onTurnedOff = { bellSound?.silence() },
            )
        }

    /** V1.9.95: the quiet cross over the pulpit area, visible to everybody in the room. */
    private val blessingDisplay =
        EncounterBlessingDisplay(
            host = layout.signs,
            terms = terms,
            live = blessingLive,
            timer = EncounterBlessingTimer(now = clock),
            scheduler = blessingScheduler,
            soundOn = ::encounterBellSoundOnStored,
            sound = bellSound,
            pageVisible = bellPageVisible,
        )

    /** V1.9.95: the label of the blessing button; `null` = the viewer gets no blessing (not a pulpit, or a room without one). The server decides again. */
    private val blessingLabel: String? = terms.blessingLabel()?.takeIf { viewer.presenceRole == EncounterPresenceRole.PULPIT }
    private var blessingInFlight = false

    // ── tables (V1.9.80, stage 2b): assembly profile with tables enabled only ──
    private val tablesOn: Boolean = space.tables.enabled // the server reports it only for the assembly profile
    private val tableView: EncounterTablesView? = if (tablesOn) EncounterTablesView(layout.tablesHost) else null

    /**
     * V1.9.91: the room's speaker choice, one sink id for both audio hosts. Declared BEFORE the hosts (they take it); the lambda reads the
     * hosts' elements only when it is called.
     */
    private val audioOutput: EncounterAudioOutput =
        EncounterAudioOutput(
            env = deviceEnv,
            elements = { audioSink.elements + tableAudioSink.elements },
            onFellBack = { devicePicker?.speakerGone() },
        )
    private val tableAudioSink = EncounterMediaHost("lapis-encounter-table-audio-sink", audioOutput)

    /** V1.9.366: optional knocking at occupied tables; memory only, polled every few seconds while it matters. */
    private var knockOn: Boolean = tablesOn && space.knockingEnabled
    private val knock: EncounterKnockController =
        EncounterKnockController(
            spaceId = space.id,
            host =
                object : EncounterKnockHost {
                    override fun knockChanged() = renderTables()

                    override fun announce(sentence: String) = announceTable(sentence)

                    override fun requestTablesRefresh() = requestPresentRefresh()

                    override fun sitDownFree(
                        table: Int,
                        seat: Int?,
                    ) = sitAfterKnock(table, seat)

                    override fun knockingOff(
                        table: Int?,
                        seat: Int?,
                    ) = knockSwitchedOff(table, seat)

                    override fun knockingOn() = knockSwitchedOn()
                },
            now = monotonicNow,
        )
    private val tableThrottle = EncounterSeatChoiceThrottle(clock, minGapMs = TABLE_CHOICE_GAP_MS)
    private var quietedTables: Set<Int> = emptySet()
    private var pulpitLouder = false
    private lateinit var tableMicButton: Button
    private lateinit var tableCamButton: Button
    private var videoLocked = false
    private lateinit var louderButton: Button
    private val tables: EncounterTableController =
        EncounterTableController(
            spaceId = space.id,
            opener = tableSessionOpener,
            host =
                object : EncounterTableHost {
                    override fun tablesChanged() = renderTables()

                    override fun announce(sentence: String) = announceTable(sentence)

                    override fun requestRefresh() = requestPresentRefresh()

                    override fun nudge() {
                        AppScope.launch { session?.sendSeatNudge() }
                    }

                    override fun knockRequired() = knockSwitchedOn()

                    override fun setAtTable(atTable: Boolean) = onAtTableChanged(atTable)

                    override fun addTableAudio(element: HTMLElement) = tableAudioSink.add(element)

                    override fun removeTableAudio(element: HTMLElement) = tableAudioSink.remove(element)

                    override suspend fun tableMicrophoneOn(devices: EncounterTableMicrophoneDevices) {
                        devicePicker?.tableMicrophoneOn(devices)
                    }
                },
        )
    private val tabs =
        buildList {
            add(EncounterSideTab.CHAT)
            add(EncounterSideTab.PRESENT)
            if (viewer.canModerate) add(EncounterSideTab.STREAM)
        }
    private val side = EncounterSidePanel(main, tabs) { tab -> onTabShown(tab) }

    /**
     * V1.9.165 -- the dock: ONE `position: sticky; bottom: 0` wrapper around the bar, the "Mehr" sheet and the device panel. The bar is
     * therefore always visible (window, fullscreen, pseudo fullscreen), and the two sheets are anchored to the dock (`bottom: 100%`), not
     * to the room. Sticky is no scroll surface (R59 ledger unchanged).
     */
    private val dock: Div = root.div(className = "lapis-encounter-dock")
    private val controlBar =
        EncounterControlBar(dock, liturgy = blessingLabel != null || bellLabel != null, recording = recordingOfficer)
    private val controls: Div get() = controlBar.root

    /**
     * V1.9.74 -- the "Mehr" sheet: a sibling of the bar (not inside it), anchored above it. Non-modal (`role="dialog"` without a focus
     * trap): Escape or a click outside closes it and the focus returns to "Mehr". It holds the labelled twins of what did not fit.
     */
    private val moreSheet: Div =
        dock.div(className = "lapis-encounter-more-sheet").also {
            it.setAttribute("id", ENCOUNTER_MORE_SHEET_ID)
            it.setAttribute("role", "dialog")
            it.setAttribute("aria-label", gettext("Weitere Bedienelemente"))
        }

    private val seating = EncounterSeating()
    private val seatThrottle = EncounterSeatChoiceThrottle(clock)
    private val joinAnnouncer = EncounterEventAnnouncer(clock)
    private var pendingSeat: Int? = null
    private var seatRequestRunning = false
    private val hands = EncounterRaisedHands(clock)
    private val sendThrottle = EncounterReactionSendThrottle(clock)
    private val receiveGuard = EncounterReactionReceiveGuard(clock)
    private val eventAnnouncer = EncounterEventAnnouncer(clock)
    private val refreshPlanner = EncounterRefreshPlanner(clock)
    private val audioSink = EncounterMediaHost("lapis-encounter-audio-sink", audioOutput)
    private val tiles = LinkedHashMap<String, EncounterTile>()
    private val videoElements = HashMap<String, HTMLMediaElement>()
    private var present: Map<String, EncounterPresentDto> = emptyMap()
    private var rosterLoaded = false
    private var lastServerRoster: Set<String> = emptySet()
    private var lastPulpitIds: List<String> = emptyList()
    private var lastStewardIds: List<String> = emptyList()
    private var ownHandUp = false
    private var disposed = false
    private var session: EncounterListenerSession? = null
    private var pulpitControls: EncounterPulpitControls? = null
    private var devicePicker: EncounterDevicePicker? = null
    private val cleanups = mutableListOf<() -> Unit>()

    private val chat = EncounterChatPanel(side.hostOf(EncounterSideTab.CHAT), terms) { text -> sendChat(text) }
    private val presentPanel =
        EncounterPresentPanel(
            parent = side.hostOf(EncounterSideTab.PRESENT),
            spaceId = space.id,
            terms = terms,
            viewer = viewer,
            raisedHands = { hands.ordered },
            onRoster = { people -> onRoster(people) },
            beforeDialog = { fullscreen.leaveIfActive() },
            seatList = { seatListState() },
            onChooseSeat = { seat -> chooseSeat(seat) },
            onReleaseSeat = { chooseSeat(null) },
            tableList = { tableListState() },
            onChooseTable = { table -> chooseTableFromList(table) },
            onLeaveTable = { leaveTable() },
            floorList = { floorListState() },
            onGrantFloor = { memberId -> grantFloor(memberId) },
            onExtendFloor = { seconds -> extendFloor(seconds) },
            onTakeFloorBack = { takeFloorBack() },
        )
    private val streamPanel: EncounterStreamPanel? =
        if (viewer.canModerate) {
            EncounterStreamPanel(
                parent = side.hostOf(EncounterSideTab.STREAM),
                terms = terms,
                roomId = entry.join.roomId,
                isAdmin = AppState.hasRole(AccountRole.ADMIN),
                pulpitPeople = { present.values.filter { it.role == EncounterPresenceRole.PULPIT } },
            )
        } else {
            null
        }

    private lateinit var handButton: Button
    private val eventButtons = LinkedHashMap<EncounterReactionOption, Button>()
    private lateinit var chatButton: Button
    private lateinit var moreButton: Button
    private lateinit var sceneButton: Button
    private lateinit var fullscreenButton: Button
    private lateinit var broadcastButton: Button
    private lateinit var leaveButton: Button
    private var fullscreenTwin: Button? = null
    private lateinit var eventWaitNote: Div
    private lateinit var overflow: ControlBarOverflow<EncounterControlSlot>
    private val barSlots = mutableListOf<ControlBarSlot<EncounterControlSlot>>()
    private val twinsInOrder = mutableListOf<Button>()

    /** V1.9.184: the twins of the gear, the camera and the microphone (the last controls to move into the sheet); built in [buildControls]. */
    private var gearTwin: Button? = null
    private var cameraTwin: Button? = null
    private var micTwin: Button? = null
    private var sheetOpen = false
    private var sheetCleanup: (() -> Unit)? = null
    private val fullscreen =
        EncounterFullscreen(
            element = { root.getElement() as? HTMLElement },
            onChange = { active -> refreshFullscreenButton(active) },
        )
    private lateinit var unreadDot: Span
    private lateinit var unreadText: Span
    private lateinit var audioBand: Div
    private lateinit var reconnectBand: Div

    /** What the session reports; hand it to the session factory BEFORE the session exists. */
    val callbacks: EncounterSessionCallbacks =
        EncounterSessionCallbacks(
            onRemoteTrack = { identity, _, track, publication -> onRemoteTrack(identity, track, publication) },
            onRemoteTrackGone = { identity, track, _ -> onRemoteTrackGone(identity, track) },
            onParticipantJoined = { _, _ -> requestPresentRefresh() },
            onSeatNudge = { identity -> onSeatNudge(identity) },
            onMap = { packet -> mapController?.onPacket(packet) },
            onProximity = { state -> proximitySession?.applyState(state) },
            onBlessing = { blessingDisplay.onBlessing() },
            onBell = { bellDisplay?.onBell() },
            onFloor = { signal ->
                floorEpoch++
                floorModel.onSignal(signal)
            },
            onRecording = { signal -> recordingController.onSignal(signal) },
            onMicrophonePermission = { allowed -> floorModel.onMicrophonePermission(allowed) },
            onActiveSpeakers = { identities -> onActiveSpeakers(identities) },
            onParticipantLeft = { identity -> onParticipantLeft(identity) },
            onLocalVideoTrack = { track -> onLocalVideo(track) },
            onLocalTrackMuteChanged = { source, muted -> pulpitControls?.onMuteChanged(source, muted) },
            onMicTrackPublished = {
                pulpitControls?.noiseSuppression?.let { controller -> AppScope.launch { runCatching { controller.onMicTrackPublished() } } }
            },
            onChat = { identity, name, text -> onChat(identity, name, text) },
            onReaction = { identity, reaction -> onReaction(identity, reaction) },
            onAudioPlaybackChanged = { canPlay -> if (canPlay) audioBand.hide() else audioBand.show() },
            onReconnecting = { reconnectBand.show() },
            onReconnected = {
                reconnectBand.hide()
                requestPresentRefresh()
                refreshFloor()
                recordingController.refresh()
            },
            onDisconnected = { cause -> if (!disposed) onConnectionLost(cause) },
        )

    init {
        eventLive.setAttribute("role", "status")
        eventLive.setAttribute("aria-live", "polite")
        seatLive.setAttribute("role", "status")
        seatLive.setAttribute("aria-live", "polite")
        layout.seats.onChoose = { seat -> chooseSeat(seat) }
        mapLive.setAttribute("role", "status")
        mapLive.setAttribute("aria-live", "polite")
        tableLive.setAttribute("role", "status")
        tableLive.setAttribute("aria-live", "polite")
        deviceLive.setAttribute("role", "status")
        deviceLive.setAttribute("aria-live", "polite")
        blessingLive.setAttribute("role", "status")
        blessingLive.setAttribute("aria-live", "polite")
        bellLive.setAttribute("role", "status")
        bellLive.setAttribute("aria-live", "polite")
        floorLive.setAttribute("role", "status")
        floorLive.setAttribute("aria-live", "polite")
        recordingLive.setAttribute("role", "status")
        recordingLive.setAttribute("aria-live", "polite")
        tableView?.let { view ->
            view.onChoose = { table, seat -> chooseTableSeat(table, seat) }
            view.onLeave = { leaveTable() }
            view.onQuiet = { table, quiet -> quietTable(table, quiet) }
            view.onLockVideo = { lockVideoBubbles() }
            view.onKnock = { table, seat -> if (!disposed && knockOn) AppScope.launch { knock.knock(table, seat) } }
            view.onWithdraw = { if (!disposed && knockOn) AppScope.launch { knock.withdraw() } }
            view.onSitGranted = { table, seat -> sitGranted(table, seat) }
            view.onAnswer = { id, accept -> if (!disposed && knockOn) AppScope.launch { knock.answer(id, accept) } }
        }
        layout.releaseSeatButton.onClick { chooseSeat(null) }
        handLive?.setAttribute("role", "status")
        handLive?.setAttribute("aria-live", "polite")
        buildBands()
        buildControls()
        recordingController.seedActive(entry.pulpitRecordingActive)
        chat.setSendingEnabled(entry.canPublishData)
        audioSink.attachTo(root)
        tableAudioSink.attachTo(root)
        // A person with an office has a tile of their own from the first moment (their own camera needs a place before `listPresent` answers).
        if (viewer.presenceRole != EncounterPresenceRole.CONGREGATION) syncTiles()
        val scene = !encounterSceneOffStored() && !encounterSceneForcedOff()
        layout.setSceneOff(!scene)
        refreshSceneButton()
    }

    private fun buildBands() {
        audioBand = bands.div(className = "lapis-encounter-band d-flex align-items-center gap-2")
        audioBand.setAttribute("role", "status")
        audioBand.div(tr("Der Ton ist ausgeschaltet."))
        audioBand.actionButton(ActionIcon.MICROPHONE, tr("Ton einschalten"), style = ButtonStyle.OUTLINEPRIMARY).onClick {
            AppScope.launch { session?.startAudio() }
        }
        audioBand.hide()
        reconnectBand = bands.div(tr("Die Verbindung wird wiederhergestellt …"), className = "lapis-encounter-band")
        reconnectBand.setAttribute("role", "status")
        reconnectBand.hide()
        if (!entry.canPublishData) {
            val silenced = bands.div(terms.silencedNoteContent(), className = "lapis-encounter-band")
            silenced.setAttribute("role", "status")
        }
    }

    /** A labelled twin in the "Mehr" sheet; the overflow handler shows it while its primary sits in the sheet. */
    private fun sheetTwin(
        kind: ActionIcon,
        label: String,
        style: ButtonStyle = ButtonStyle.OUTLINESECONDARY,
        action: () -> Unit,
    ): Button {
        val twin = moreSheet.actionButton(kind, label, style)
        twin.hide()
        twin.onClick {
            closeSheet(returnFocus = false)
            action()
        }
        twinsInOrder += twin
        return twin
    }

    private fun buildControls() {
        moreSheet.hide()
        val reactions = controlBar.group(EncounterControlGroup.REACTIONS)
        handButton =
            reactions.encounterControlButton(
                reactionActionIcon(EncounterReactionOption.HAND),
                reactionLabelContent(EncounterReactionOption.HAND),
            )
        handButton.setAttribute("aria-pressed", "false")
        handButton.disabled = !entry.canPublishData
        handButton.onClick { toggleHand() }
        barSlots += ControlBarSlot(EncounterControlSlot.Hand, handButton, null)
        // The event reactions of the room in canonical order (HAND is the button above, always present). Symbol only; the word lives in title/aria-label and on the sheet twin.
        EncounterReactionOption.entries.filter { it != EncounterReactionOption.ALWAYS_ON && it in allowedReactions }.forEach { option ->
            val button = reactions.encounterControlButton(reactionActionIcon(option), reactionLabelContent(option))
            button.disabled = !entry.canPublishData
            button.onClick { sendEvent(option) }
            eventButtons[option] = button
            val twin = sheetTwin(reactionActionIcon(option), reactionLabelContent(option)) { sendEvent(option) }
            barSlots += ControlBarSlot(EncounterControlSlot.Reaction(option), button, twin)
        }
        // The wait note is a status of the room, not a control: it stands in the bands (one reason less for the bar to break).
        eventWaitNote = bands.div(tr("Bitte einen Moment warten."), className = "lapis-encounter-band text-muted small")
        eventWaitNote.setAttribute("role", "status")
        eventWaitNote.hide()
        if (tablesOn && viewer.presenceRole == EncounterPresenceRole.CONGREGATION) buildTableControls()
        // V1.9.96: the bell -- the first control of the liturgy group, only for the pulpit of a room that has one (the server checks it again).
        bellLabel?.let { label ->
            val icon = ActionIcon.BELL
            val button = controlBar.group(EncounterControlGroup.LITURGY).encounterControlButton(icon, label)
            button.onClick { ringBell() }
            val twin = sheetTwin(icon, label) { ringBell() }
            bellButton = button
            bellTwin = twin
            barSlots += ControlBarSlot(EncounterControlSlot.Bell, button, twin)
        }
        // V1.9.95: the blessing -- the liturgy group exists only for the pulpit of a room that has one (the server checks it again).
        blessingLabel?.let { label ->
            val icon = ActionIcon.BLESSING
            val blessingButton = controlBar.group(EncounterControlGroup.LITURGY).encounterControlButton(icon, label)
            blessingButton.onClick { bless() }
            barSlots += ControlBarSlot(EncounterControlSlot.Blessing, blessingButton, sheetTwin(icon, label) { bless() })
        }
        // V1.9.143: start/stop of the pulpit recording -- its own group, only for PULPIT/STEWARD of a room whose recording option is on.
        if (recordingOfficer) {
            val icon = ActionIcon.PULPIT_RECORD
            val label = terms.recordingStartLabel()
            val button = controlBar.group(EncounterControlGroup.RECORDING).encounterControlButton(icon, label)
            button.setAttribute("aria-pressed", "false")
            button.onClick { recordingController.toggle() }
            val twin = sheetTwin(icon, label) { recordingController.toggle() }
            recordingButton = button
            recordingTwin = twin
            recordingController.seed(startable = space.pulpitRecordingStartable)
            barSlots += ControlBarSlot(EncounterControlSlot.Recording, button, twin, mirrorPressed = true)
            updateRecordingControls()
        }
        val panels = controlBar.group(EncounterControlGroup.PANELS)
        chatButton = panels.encounterControlButton(ActionIcon.CHAT, tr("Chat"))
        chatButton.setAttribute("aria-expanded", "false")
        chatButton.setAttribute("aria-controls", ENCOUNTER_SIDE_PANEL_ID)
        chatButton.onClick { toggleSide(EncounterSideTab.CHAT) }
        barSlots +=
            ControlBarSlot(
                EncounterControlSlot.Chat,
                chatButton,
                sheetTwin(ActionIcon.CHAT, tr("Chat")) { toggleSide(EncounterSideTab.CHAT) },
            )
        // A persistent polite status region (a region that is created together with its text is not announced): the dot shows through the
        // `is-on` class, the words "Neue Nachrichten" are written into it when a line arrives while the chat is not in view.
        unreadDot = panels.span(className = "lapis-encounter-unread")
        unreadDot.setAttribute("role", "status")
        unreadText = unreadDot.span(className = "visually-hidden")
        // V1.9.184: "Mehr" stands in its own group, directly in front of the end zone (it is the last control of the centre).
        moreButton = controlBar.group(EncounterControlGroup.MORE).encounterControlButton(ActionIcon.MORE, tr("Mehr"))
        moreButton.setAttribute("aria-expanded", "false")
        moreButton.setAttribute("aria-controls", ENCOUNTER_MORE_SHEET_ID)
        moreButton.onClick { toggleSheet() }
        moreButton.hide()
        val view = controlBar.group(EncounterControlGroup.VIEW)
        // The label is stable; `aria-pressed="true"` means "the scene is hidden" (the control hides the scene).
        sceneButton = view.encounterControlButton(ActionIcon.SCENE, tr("Szene ausblenden"))
        sceneButton.onClick { toggleScene() }
        barSlots +=
            ControlBarSlot(
                EncounterControlSlot.Scene,
                sceneButton,
                sheetTwin(ActionIcon.SCENE, tr("Szene ausblenden")) { toggleScene() },
                mirrorPressed = true,
            )
        fullscreenButton = view.encounterControlButton(ActionIcon.FULLSCREEN, tr("Vollbild"))
        fullscreenButton.setAttribute("aria-pressed", "false")
        fullscreenButton.onClick { fullscreen.toggle() }
        fullscreenTwin = sheetTwin(ActionIcon.FULLSCREEN, tr("Vollbild")) { fullscreen.toggle() }
        barSlots += ControlBarSlot(EncounterControlSlot.Fullscreen, fullscreenButton, fullscreenTwin, mirrorPressed = true)
        if (viewer.canModerate) {
            val moderation = controlBar.group(EncounterControlGroup.MODERATION)
            broadcastButton = moderation.encounterControlButton(ActionIcon.BROADCAST, tr("Übertragung"))
            broadcastButton.setAttribute("aria-expanded", "false")
            broadcastButton.setAttribute("aria-controls", ENCOUNTER_SIDE_PANEL_ID)
            broadcastButton.onClick { toggleSide(EncounterSideTab.STREAM) }
            barSlots +=
                ControlBarSlot(
                    EncounterControlSlot.Broadcast,
                    broadcastButton,
                    sheetTwin(ActionIcon.BROADCAST, tr("Übertragung")) { toggleSide(EncounterSideTab.STREAM) },
                )
        }
        // V1.9.184 -- the labelled twins of the gear, the camera and the microphone: they are the last controls a narrow bar gives up. The
        // twins are built here (BEFORE "Türen schließen", whose twin ends the sheet); their primaries come into being in [bind]. A click on
        // a twin clicks the primary, so there is one handler per action.
        gearTwin = sheetTwin(ActionIcon.SETTINGS, tr("Einstellungen")) { devicePicker?.button?.getElement()?.click() }
        if (entry.canPublish) {
            cameraTwin = sheetTwin(ActionIcon.CAMERA, tr("Kamera")) { pulpitControls?.cameraButton?.getElement()?.click() }
            micTwin = sheetTwin(ActionIcon.MICROPHONE, tr("Mikrofon")) { pulpitControls?.micButton?.getElement()?.click() }
        }
        val exit = controlBar.group(EncounterControlGroup.EXIT)
        if (viewer.canModerate) {
            val doors = exit.encounterControlButton(ActionIcon.CLOSE_DOORS, tr("Türen schließen"), ButtonStyle.OUTLINEDANGER)
            doors.onClick { askCloseDoors() }
            // The twin stands last in the sheet, set apart by a rule; it leads to the SAME dialog (one path to closeSpace).
            val doorsTwin =
                sheetTwin(ActionIcon.CLOSE_DOORS, tr("Türen schließen"), ButtonStyle.OUTLINEDANGER) { askCloseDoors() }
            doorsTwin.addCssClasses("lapis-encounter-twin-end text-danger")
            barSlots += ControlBarSlot(EncounterControlSlot.CloseDoors, doors, doorsTwin)
        }
        leaveButton = exit.encounterControlButton(ActionIcon.LEAVE, tr("Verlassen"), ButtonStyle.DANGER)
        leaveButton.onClick {
            // A double click must not leave twice: the button is locked at once, the owner ends the visit.
            leaveButton.disabled = true
            leaveButton.setAttribute("aria-busy", "true")
            onLeave()
        }
        barSlots += ControlBarSlot(EncounterControlSlot.Leave, leaveButton, null)
        overflow =
            ControlBarOverflow(
                bar = controlBar.root,
                slots = barSlots,
                dividers = emptyList(),
                groupOf = { encounterControlGroup(it).ordinal },
                order =
                    encounterOverflowOrder(
                        allowedReactions,
                        blessing = blessingLabel != null,
                        bell = bellLabel != null,
                        recording = recordingOfficer,
                        map = space.mapEnabled,
                        miniMap = space.mapEnabled,
                    ),
                exitGroup = EncounterControlGroup.EXIT.ordinal,
                overflowedClass = OVERFLOWED_CLASS,
                onChanged = { onOverflowChanged() },
                moreWidth = CONTROL_BAR_FALLBACK_WIDTH_PX,
                moreGroup = EncounterControlGroup.MORE.ordinal,
                moreButton = moreButton,
                reservedWidth = RoomControlBar.ZONE_SEPARATORS_RESERVED_PX,
            )
    }

    /**
     * V1.9.80: the two controls of a person who sits at a table -- the table microphone and "Kanzel lauter". Icon-only bar controls
     * (R58 named exception c) that never move into the sheet; they are shown only while the viewer sits at a table.
     */
    private fun buildTableControls() {
        val devices = controlBar.group(EncounterControlGroup.DEVICES)
        // The label is stable; the state is `aria-pressed` ("the microphone at the table is on") plus the status line in the table's card.
        tableMicButton = devices.encounterControlButton(ActionIcon.MICROPHONE, tr("Mikrofon am Tisch"))
        tableMicButton.setAttribute("aria-pressed", "false")
        tableMicButton.onClick { AppScope.launch { tables.toggleMicrophone(!tables.micOn) } }
        tableMicButton.hide()
        // V1.9.365: the video bubble. Exists in the bar only while the person sits at a table AND the server's token carries `camera` (a guest or a
        // friend never gets the button, it is not even greyed out). The label names the ACTION; the browser asks for the camera only after the click.
        tableCamButton = devices.encounterControlButton(ActionIcon.CAMERA, tr("Kamera einschalten"))
        tableCamButton.setAttribute("aria-pressed", "false")
        tableCamButton.onClick { AppScope.launch { tables.toggleCamera(!tables.cameraOn) } }
        tableCamButton.hide()
        louderButton = devices.encounterControlButton(ActionIcon.PULPIT_LOUDER, terms.pulpitLouderLabel())
        louderButton.setAttribute("aria-pressed", "false")
        louderButton.onClick {
            pulpitLouder = !pulpitLouder
            louderButton.setAttribute("aria-pressed", pulpitLouder.toString())
            applyPlenumVolume()
        }
        louderButton.hide()
        barSlots += ControlBarSlot(EncounterControlSlot.TableMic, tableMicButton, null)
        barSlots += ControlBarSlot(EncounterControlSlot.TableCamera, tableCamButton, null)
        barSlots += ControlBarSlot(EncounterControlSlot.PulpitLouder, louderButton, null)
    }

    /** A group whose controls all sit in the sheet is hidden (its wrapper would otherwise take a gap and keep its divider). */
    private fun onOverflowChanged() {
        val moved = overflow.moved()
        for (group in EncounterControlGroup.entries) {
            val members = barSlots.filter { encounterControlGroup(it.slot) == group }
            if (members.isEmpty()) continue
            val shown =
                members.any { it.primary.visible && it.slot !in moved } || (group == EncounterControlGroup.MORE && moved.isNotEmpty())
            controlBar.setGroupSpent(group, !shown)
        }
        if (moved.isEmpty()) closeSheet(returnFocus = false)
    }

    private fun registerBarSlot(slot: ControlBarSlot<EncounterControlSlot>) {
        barSlots += slot
        overflow.register(slot)
    }

    private fun toggleSheet() {
        if (sheetOpen) closeSheet(returnFocus = true) else openSheet()
    }

    private fun openSheet() {
        if (sheetOpen || disposed) return
        // the panels never stand open together (V1.9.167: the map layer is one of them)
        devicePicker?.close(returnFocus = false)
        mapOverlay?.close(returnFocus = false)
        // The twins mirror the state of their primaries only when the overflow is recomputed: do it before the sheet is shown.
        overflow.recompute()
        sheetOpen = true
        moreSheet.show()
        moreButton.setAttrIfChanged("aria-expanded", "true")
        val onKey: (Event) -> Unit = { event -> if ((event as? KeyboardEvent)?.key == "Escape") closeSheet(returnFocus = true) }
        val onClick: (Event) -> Unit = { event ->
            val target = event.target as? Node
            val inside =
                target != null &&
                    (
                        (moreSheet.getElement()?.contains(target) == true) ||
                            (moreButton.getElement()?.contains(target) == true)
                    )
            if (!inside) closeSheet(returnFocus = false)
        }
        document.addEventListener("keydown", onKey)
        document.addEventListener("click", onClick)
        val cleanup: () -> Unit = {
            document.removeEventListener("keydown", onKey)
            document.removeEventListener("click", onClick)
        }
        sheetCleanup = cleanup
        cleanups += cleanup
        later(0) { twinsInOrder.firstOrNull { it.visible }?.getElement()?.let { (it as? HTMLElement)?.focus() } }
    }

    private fun closeSheet(returnFocus: Boolean) {
        if (!sheetOpen) return
        sheetOpen = false
        moreSheet.hide()
        moreButton.setAttrIfChanged("aria-expanded", "false")
        sheetCleanup?.let {
            it()
            cleanups.remove(it)
        }
        sheetCleanup = null
        if (returnFocus) (moreButton.getElement() as? HTMLElement)?.focus()
    }

    private fun refreshFullscreenButton(active: Boolean) {
        fullscreenButton.setAttrIfChanged("aria-pressed", active.toString())
        val icon = actionIconClasses(if (active) ActionIcon.FULLSCREEN_EXIT else ActionIcon.FULLSCREEN)
        fullscreenButton.icon = icon
        fullscreenTwin?.icon = icon
    }

    // ── wiring to the session ───────────────────────────────────────────────

    /** Gives the room its session (a speaker session builds the office holder's device controls). */
    fun bind(session: EncounterListenerSession) {
        this.session = session
        if (session is EncounterSpeakerSession && entry.canPublish) {
            val created =
                EncounterPulpitControls(
                    toolbar = controlBar.group(EncounterControlGroup.DEVICES),
                    session = session,
                    onDeviceOn = { kind -> devicePicker?.let { picker -> AppScope.launch { picker.deviceSwitchedOn(kind) } } },
                )
            pulpitControls = created
            // The device controls never move into the sheet, but they take room in the bar: they have to be measured.
            registerBarSlot(ControlBarSlot(EncounterControlSlot.Mic, created.micButton, micTwin, mirrorPressed = true))
            registerBarSlot(ControlBarSlot(EncounterControlSlot.Camera, created.cameraButton, cameraTwin, mirrorPressed = true))
        }
        // V1.9.91: the device picker is the LAST control of the devices group, for every role (the speaker can be chosen by all).
        val speakerSession = (session as? EncounterSpeakerSession)?.takeIf { entry.canPublish }
        val picker =
            EncounterDevicePicker(
                devicesGroup = controlBar.group(EncounterControlGroup.SETTINGS),
                panelParent = dock,
                role = {
                    when {
                        speakerSession != null -> EncounterDeviceRole.OFFICE_HOLDER
                        tables.position != null -> EncounterDeviceRole.CONGREGATION_AT_TABLE
                        else -> EncounterDeviceRole.CONGREGATION
                    }
                },
                speaker = speakerSession,
                tableMic = { tables.microphoneDevices },
                tableQuieted = { tables.quieted },
                output = audioOutput,
                env = deviceEnv,
                announce = { sentence -> deviceLive.content = sentence },
                onBeforeOpen = {
                    closeSheet(returnFocus = false)
                    mapOverlay?.close(returnFocus = false)
                },
                onVisibilityChanged = { if (::overflow.isInitialized) overflow.recompute() },
                bellSwitch = bellSwitchModel,
                noiseSuppression = pulpitControls?.noiseSuppression,
            )
        devicePicker = picker
        registerBarSlot(ControlBarSlot(EncounterControlSlot.AudioDevices, picker.button, gearTwin))
        overflow.recompute()
    }

    /**
     * Runs after `connect()` succeeded, in the same coroutine as the entry click: a pulpit person's camera goes on first (the browser's
     * permission prompt belongs to that click), then focus, first presence load, polls and timers.
     */
    suspend fun afterConnected() {
        if (disposed) return
        overflow.ensureObserving()
        if (viewer.presenceRole == EncounterPresenceRole.PULPIT) pulpitControls?.startCamera()
        if (disposed) return
        devicePicker?.restoreOutput()
        if (disposed) return
        primeBellOnFirstGesture()
        layout.focusPulpit()
        announceMicOffOnEntry()
        presentPanel.load()
        if (disposed) return
        refreshFloor()
        recordingController.refresh()
        refreshTables(startedAt = tables.generation)
        if (disposed) return
        startTimers()
        liveBadge.poll()
    }

    // ── presence, tiles, pews ───────────────────────────────────────────────

    private fun onRoster(people: List<EncounterPresentDto>) {
        if (disposed) return
        // Newcomers are measured against the previous SERVER list, not `present` (which onParticipantLeft shortens locally): a roster that
        // still lists a person who just left (presence row not deleted yet) must not read as "somebody joined".
        val before = lastServerRoster
        val firstLoad = !rosterLoaded
        present = people.associateBy { it.memberId }
        lastServerRoster = present.keys
        rosterLoaded = true
        countText.content = gettext("%1 anwesend", people.size)
        // V1.9.79: the pews are the SERVER's picture; the room only mirrors it.
        seating.applyServer(people)
        hands.ordered.filter { it !in present }.forEach { hands.lower(it) }
        if (pendingSeat != null && !seatRequestRunning) pendingSeat = null
        announceNewcomers(before = before, firstLoad = firstLoad)
        renderSeats()
        renderTables()
        syncTiles()
        presentPanel.rerender()
        ensureMap()
        mapController?.refreshNames()
    }

    /**
     * V1.9.166: builds the grid map the first time the presence list shows that the viewer is a MEMBER (a guest never gets a map, never calls a
     * map method). The server decides again on every call.
     */
    private fun ensureMap() {
        if (disposed || mapController != null || !space.mapEnabled) return
        val me = present[viewer.selfIdentity] ?: return
        if (me.isGuest) return
        val canWalk = viewer.presenceRole == EncounterPresenceRole.CONGREGATION
        val handler =
            object : EncounterMapHandler {
                override fun step(dir: EncounterMapFacing) {
                    mapController?.step(dir)
                }

                override fun walkTo(index: Int) {
                    mapController?.walkTo(index)
                }

                override fun jump(target: EncounterMapJumpTarget) {
                    mapController?.jump(target)
                }

                override fun enterMap() {
                    mapController?.enterMap()
                    mapView?.focusBoard()
                }

                override fun leaveMap() {
                    mapController?.leaveMap()
                }

                override fun describeAloud() {
                    mapController?.describeWithNames()?.let { mapLive.content = it }
                }

                override fun setRendering(choice: EncounterMapRenderingChoice) {
                    mapRenderingChoice = choice
                    applyMapRendering()
                }
            }
        val controller =
            EncounterMapController(
                spaceId = space.id,
                roomLayout = space.roomLayout,
                tablesEnabled = space.tables.enabled,
                selfId = viewer.selfIdentity,
                canWalk = canWalk,
                rpc = rpcService<IEncounterSpaceService>(),
                scope = AppScope,
                onRender = { model ->
                    mapView?.render(model)
                    lastMapModel = model
                    canvasRenderer?.render(model)
                    miniMap?.render(model)
                    updateMapButton(onMap = model.canWalk && model.selfOnMap)
                    proximitySession?.onPositions(positions = model.people, onMap = model.canWalk && model.selfOnMap)
                    renderProximity()
                },
                announce = { sentence -> mapLive.content = sentence },
                nameOf = { identity -> present[identity]?.displayName },
                proximityView = {
                    proximityUi?.takeIf { it.on }?.let { EncounterProximityMapView(active = true, openMics = it.openMics) }
                },
                onEnteredMap = {
                    // entering the map gave up a bench or table seat on the server: reload the list and tell the others
                    requestPresentRefresh()
                    AppScope.launch { session?.sendSeatNudge() }
                },
            )
        val overlay =
            EncounterMapOverlay(
                parent = root,
                notice = mapRoomNotice,
                canWalk = canWalk,
                focusInitial = { if (mapView?.focusEnter() != true) mapView?.focusBoard() },
                onOpened = {
                    mapButton?.setAttrIfChanged("aria-expanded", "true")
                    updateMiniMapVisibility()
                    // Pixi is loaded here, when somebody opens the map, never when the room is entered
                    applyMapRendering()
                },
                onClosed = { returnFocus ->
                    mapButton?.setAttrIfChanged("aria-expanded", "false")
                    // a held pad button must not keep stepping behind a closed layer
                    mapView?.stopHold()
                    updateMiniMapVisibility()
                    if (returnFocus) returnFocusToMapOpener()
                },
                escapeBlocked = { sheetOpen },
                onMiniMapToggle = { wanted ->
                    miniMapWanted = wanted
                    updateMiniMapVisibility()
                },
            )
        mapOverlay = overlay
        mapView =
            EncounterMapView(
                host = overlay.host,
                terms = terms,
                template = controller.template,
                handler = handler,
                canWalk = canWalk,
            )
        mapController = controller
        buildMapButton()
        buildMiniMap()
        buildProximity(overlay = overlay, canWalk = canWalk)
        stopPreferenceWatch = mapRenderingEnv.onPreferenceChange { applyMapRendering() }
        applyMapRendering()
        controller.start()
        proximitySession?.let { loadProximityState(it) }
    }

    private fun proximityOffered(): Boolean = space.proximityAudioOffered && space.proximityAudioEnabled && space.mapEnabled

    /** V1.9.362: builds the proximity session and its controls inside the map layer (only when the instance and the room offer it). */
    private fun buildProximity(
        overlay: EncounterMapOverlay,
        canWalk: Boolean,
    ) {
        if (!proximityOffered()) return
        val rpc = rpcService<IEncounterSpaceService>()
        val created =
            EncounterProximitySession(
                spaceId = space.id,
                selfId = viewer.selfIdentity,
                rpc = rpc,
                scope = AppScope,
                onChange = { ui ->
                    proximityUi = ui
                    renderProximity()
                    mapController?.repaint()
                },
                // opening the proximity microphone closes a floor microphone of the main room; it is never reopened by itself
                onMicOpened = { AppScope.launch { session?.endFloorMicrophone() } },
            )
        proximitySession = created
        proximityControls =
            EncounterProximityControls(
                parent = overlay.host,
                spaceId = space.id,
                rpc = rpc,
                scope = AppScope,
                session = created,
                canModerate = viewer.canModerate,
                canWalk = canWalk,
                announce = { sentence -> mapLive.content = sentence },
                earshot = { earshotEntries() },
            )
        renderProximity()
    }

    private fun loadProximityState(target: EncounterProximitySession) {
        AppScope.launch {
            try {
                target.applyState(rpcService<IEncounterSpaceService>().proximityState(space.id))
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (_: Throwable) {
                // the function is simply off for this tab (the server answers with one bare refusal when it is not offered)
            }
        }
    }

    private fun renderProximity() {
        val ui = proximityUi ?: proximitySession?.state ?: return
        proximityControls?.render(ui = ui, offered = proximityOffered())
    }

    private fun earshotEntries(): List<EncounterEarshotEntry> {
        val model = lastMapModel ?: return emptyList()
        val me = model.people.firstOrNull { it.memberId == viewer.selfIdentity }
        val open = proximityUi?.openMics.orEmpty()
        return encounterProximityInEarshot(self = me, others = model.people).map {
            EncounterEarshotEntry(name = present[it.memberId]?.displayName ?: it.initials, micOpen = it.memberId in open)
        }
    }

    /**
     * V1.9.360: decides between the canvas and the DOM board and keeps the "Kartendarstellung" switch right. Runs when the map layer opens, when
     * the person flips the switch and when a system preference (reduced motion, forced colours) changes. The canvas is only ever STARTED while
     * the layer is open (that is when Pixi is loaded); once it failed, there is no second attempt in this room.
     */
    private fun applyMapRendering() {
        val view = mapView ?: return
        if (disposed) return
        val offered = encounterMapGraphicOffered(profile = space.profile, mapEnabled = space.mapEnabled)
        if (!offered) {
            view.setRenderingToggle(EncounterMapToggleState(visible = false, graphic = false))
            return
        }
        val reduced = mapRenderingEnv.reducedMotion()
        val forced = mapRenderingEnv.forcedColors()
        val inputs =
            EncounterMapRendererInputs(
                profile = space.profile,
                mapEnabled = space.mapEnabled,
                prefersReducedMotion = reduced,
                forcedColors = forced,
                choice = mapRenderingChoice,
                canvasFailedInRoom = canvasFailed,
            )
        val running = canvasRenderer != null
        val rendering =
            if (!running && mapOverlay?.isOpen != true) {
                EncounterMapRendering.DOM
            } else {
                EncounterMapRendererSelector.select(inputs) {
                    running || (webGlProbed ?: mapRenderingEnv.webGl().also { webGlProbed = it })
                }
            }
        when (rendering) {
            EncounterMapRendering.CANVAS -> if (!running) startCanvasRenderer(view)
            EncounterMapRendering.DOM ->
                if (running) {
                    canvasRenderer?.dispose()
                    canvasRenderer = null
                    view.setCanvasActive(false)
                }
        }
        val unavailable =
            when {
                reduced -> EncounterMapUnavailableReason.MOTION
                forced || canvasFailed || webGlProbed == false -> EncounterMapUnavailableReason.DEVICE
                else -> null
            }
        view.setRenderingToggle(
            EncounterMapToggleState(
                visible = true,
                graphic = mapRenderingChoice == EncounterMapRenderingChoice.GRAPHIC,
                unavailable = unavailable,
            ),
        )
    }

    private fun startCanvasRenderer(view: EncounterMapView) {
        val host = view.boardElement ?: return
        val template = mapController?.template ?: return
        var created: EncounterCanvasRenderer? = null
        val renderer =
            EncounterCanvasRenderer(
                host = host,
                template = template,
                loader = mapRenderingEnv.loader,
                platform = mapRenderingEnv.canvas,
                onReady = { if (canvasRenderer === created) view.setCanvasActive(true) },
                onFailed = {
                    if (canvasRenderer === created) {
                        canvasFailed = true
                        canvasRenderer = null
                        view.setCanvasActive(false)
                        applyMapRendering()
                    }
                },
            )
        created = renderer
        canvasRenderer = renderer
        lastMapModel?.let { renderer.render(it) }
        renderer.start()
    }

    /**
     * V1.9.167: the dock button that opens the map layer, plus its twin in the "Mehr" sheet. Built ONLY here (after the guest guard of [ensureMap]), so a guest
     * has neither the button nor the twin. It stands in the panels group directly after the chat; when the bar is narrow it moves into the sheet before the chat.
     */
    private fun buildMapButton() {
        val panels = controlBar.group(EncounterControlGroup.PANELS)
        // The one icon-only factory of the room (R58 exception c) puts the button at the end of the group; it is then moved to its place after the chat.
        val button = panels.encounterControlButton(ActionIcon.MAP_OPEN, gettext("Karte öffnen"))
        panels.remove(button)
        button.setAttribute("aria-haspopup", "dialog")
        button.setAttribute("aria-controls", EncounterMapOverlay.OVERLAY_ID)
        button.setAttribute("aria-expanded", "false")
        button.addCssClass("lapis-encounter-map-open")
        val dot = Span(className = "lapis-encounter-map-open__dot")
        dot.setAttribute("aria-hidden", "true")
        button.add(dot)
        button.onClick { toggleMapOverlay() }
        // The chat button is the first child of the group (the unread dot is placed against it): the map button comes right after it, before the dot and "Mehr".
        panels.add(panels.getChildren().indexOf(chatButton) + 1, button)
        mapButton = button
        mapButtonDot = dot
        val twin = sheetTwin(ActionIcon.MAP_OPEN, tr("Karte öffnen")) { openMapOverlay() }
        registerBarSlot(ControlBarSlot(EncounterControlSlot.Map, button, twin))
        overflow.recompute()
    }

    /**
     * V1.9.359: the small overview in the bar, directly after the map button. Built ONLY here (called once, from [ensureMap], after the guest
     * guard), so a guest has neither it nor its switch. It has no twin in the sheet (the map button has one) and is hidden until the
     * switch in the map layer is on.
     */
    private fun buildMiniMap() {
        val opener = mapButton ?: return
        val overview =
            EncounterMiniMap(
                template = mapController?.template ?: return,
                describeId = MINIMAP_DESCRIBE_ID,
                onOpen = { openMapOverlay() },
            )
        val panels = controlBar.group(EncounterControlGroup.PANELS)
        val after = panels.getChildren().indexOf(opener) + 1
        panels.add(after, overview.button)
        panels.add(after + 1, overview.description)
        overview.button.hide()
        miniMap = overview
        registerBarSlot(ControlBarSlot(EncounterControlSlot.MiniMap, overview.button, null))
        val query = window.matchMedia("(max-width: 575.98px)")
        val onChange: (org.w3c.dom.events.Event) -> Unit = { updateMiniMapVisibility() }
        query.addEventListener("change", onChange)
        cleanups += { query.removeEventListener("change", onChange) }
        overflow.recompute()
    }

    /** Shown exactly while it is wanted, the screen is not narrow and the map layer is closed (it would show the same picture twice). */
    private fun updateMiniMapVisibility() {
        val overview = miniMap ?: return
        val show = miniMapWanted && !narrowQuery() && mapOverlay?.isOpen != true
        if (show == overview.button.visible) return
        if (show) overview.button.show() else overview.button.hide()
        if (::overflow.isInitialized) overflow.recompute()
    }

    private fun toggleMapOverlay() {
        val overlay = mapOverlay ?: return
        if (overlay.isOpen) overlay.close() else openMapOverlay()
    }

    private fun openMapOverlay() {
        val overlay = mapOverlay ?: return
        if (disposed || overlay.isOpen) return
        // the panels never stand open together
        devicePicker?.close(returnFocus = false)
        closeSheet(returnFocus = false)
        // V1.9.363: opening the map is a click -- the one place where the proximity audio context may be created and resumed.
        proximitySession?.primeAudio()
        overlay.open()
    }

    /** Name and state mark of the map button: "Karte öffnen", plus ", Sie sind auf der Karte" and a dot while the viewer stands on the map (never colour alone). */
    private fun updateMapButton(onMap: Boolean) {
        val button = mapButton ?: return
        val label = if (onMap) gettext("Karte öffnen, Sie sind auf der Karte") else gettext("Karte öffnen")
        button.setAttrIfChanged("aria-label", label)
        button.setAttrIfChanged("data-label", label)
        if (button.title != label) button.title = label
        mapButtonDot?.let { if (onMap) it.addCssClass("is-on") else it.removeCssClass("is-on") }
    }

    /** After the layer closed: the focus goes back to the dock button, or to "Mehr" when the button sits in the sheet. */
    private fun returnFocusToMapOpener() {
        val button = mapButton
        val target =
            if (button != null && button.visible && !button.hasCssClass(OVERFLOWED_CLASS)) button else moreButton
        (target.getElement() as? HTMLElement)?.focus()
    }

    /** A person who is new in the list after the first load: one anonymous, throttled sentence (no name, no number). */
    private fun announceNewcomers(
        before: Set<String>,
        firstLoad: Boolean,
    ) {
        if (firstLoad) return
        val newcomers = present.keys.any { it !in before && it != viewer.selfIdentity }
        if (!newcomers || !joinAnnouncer.onEvent()) return
        eventLive.content = gettext("Eine Person ist hinzugekommen.")
        later(LIVE_TEXT_MS) { eventLive.content = "" }
    }

    private fun onParticipantLeft(identity: String) {
        if (disposed) return
        present = present - identity
        hands.lower(identity)
        // Until `listPresent` answers, the person simply has no seat any more (the room never assigns one itself).
        seating.forget(identity)
        renderSeats()
        requestPresentRefresh()
    }

    private fun renderSeats() {
        val self = viewer.selfIdentity
        val canChoose = viewer.presenceRole == EncounterPresenceRole.CONGREGATION
        val slots =
            (0 until seating.gridSize).map { seat ->
                val identity = seating.occupantOf(seat)
                val name = identity?.let { present[it]?.displayName }
                SeatSlot(
                    initials = name?.let { encounterInitials(it) },
                    handUp = identity != null && hands.contains(identity),
                    own = identity != null && identity == self,
                    pending = seat == pendingSeat,
                    offered = seating.isChoosable(seat),
                )
            }
        layout.seats.render(SeatGridModel(slots = slots, choosable = canChoose))
        layout.unseated.render(seating.unseated().map { person -> person.memberId to person.displayName }) { hands.contains(it) }
        val mine = seating.seatOf(self)
        layout.setSeatHintVisible(canChoose && mine == null && !tables.seated)
        layout.setReleaseVisible(canChoose && mine != null)
    }

    /** The list alternative's view of the seats; `null` for an office holder (who cannot sit). */
    private fun seatListState(): EncounterSeatListState? {
        if (viewer.presenceRole != EncounterPresenceRole.CONGREGATION) return null
        return EncounterSeatListState(ownSeat = seating.seatOf(viewer.selfIdentity), freeSeats = seating.freeSeats())
    }

    // ── choosing a seat (V1.9.79) ───────────────────────────────────────────

    /**
     * The viewer chose [seat] (`null` = give the own seat up). One request at a time, at most one change per second. There is NO optimistic
     * picture: the seat shows as "pending" until the server answered, and the server's list is the new truth (a lost race is a fixed
     * sentence, never a jumping seat).
     */
    private fun chooseSeat(seat: Int?) {
        if (disposed || viewer.presenceRole != EncounterPresenceRole.CONGREGATION) return
        if (seatRequestRunning || !seatThrottle.tryChoose()) return
        val previous = seating.seatOf(viewer.selfIdentity)
        if (seat != null && seat == previous) return
        seatRequestRunning = true
        pendingSeat = seat
        renderSeats()
        AppScope.launch {
            val outcome =
                guarded {
                    try {
                        SeatOutcome.Done(rpcService<IEncounterSpaceService>().selectSeat(space.id, seat))
                    } catch (e: ConflictException) {
                        SeatOutcome.Taken
                    } catch (e: ServiceBusyException) {
                        SeatOutcome.Busy
                    }
                }
            seatRequestRunning = false
            pendingSeat = null
            if (disposed) return@launch
            when (outcome) {
                is SeatOutcome.Done -> onSeatChosen(outcome.people, requested = seat, previous = previous)
                SeatOutcome.Taken -> {
                    announceSeat(terms.seatTakenAnnouncement())
                    renderSeats()
                    requestPresentRefresh()
                }
                SeatOutcome.Busy -> {
                    announceSeat(gettext("Bitte warten Sie einen Moment und versuchen Sie es erneut."))
                    renderSeats()
                }
                // another failure: `guarded` already told the person; the picture goes back to what the server says
                null -> {
                    renderSeats()
                    requestPresentRefresh()
                }
            }
        }
    }

    private fun onSeatChosen(
        people: List<EncounterPresentDto>,
        requested: Int?,
        previous: Int?,
    ) {
        presentPanel.replace(people)
        val mine = seating.seatOf(viewer.selfIdentity)
        if (mine != null) {
            announceSeat(terms.seatedAnnouncement(encounterSeatRow(mine), encounterSeatPosition(mine)))
            layout.seats.focusSeat(mine)
        } else {
            announceSeat(terms.seatReleasedAnnouncement())
            if (requested == null) previous?.let { seat -> layout.seats.focusSeat(seat) }
        }
        // Tell the others to reload the list (content-free; the server stays the authority).
        AppScope.launch { session?.sendSeatNudge() }
    }

    /**
     * V1.9.90: the standing "microphone is off" band is gone; the state stays on the button (red outline), and an office holder hears it
     * ONCE on entering (fixed sentence, polite region). Not on later toggles. Delayed so it does not collide with the focus announcement.
     */
    private fun announceMicOffOnEntry() {
        val controls = pulpitControls ?: return
        if (controls.isMicOn) return
        window.setTimeout({
            if (!disposed) announceSeat(tr("Ihr Mikrofon ist aus."))
        }, MIC_OFF_ANNOUNCE_DELAY_MS)
    }

    /** A fixed sentence from the vocabulary (never data of a person) into the polite region of the viewer's own seat choice. */
    private fun announceSeat(sentence: String) {
        seatLive.content = sentence
    }

    private sealed interface SeatOutcome {
        class Done(
            val people: List<EncounterPresentDto>,
        ) : SeatOutcome

        data object Taken : SeatOutcome

        data object Busy : SeatOutcome
    }

    /**
     * A seat nudge arrived. Only a person who is in the list can nudge (anything else is dropped unread); the reload goes through the
     * refresh planner (at most every 5 s) after a random wait of up to a second, so twenty people do not all ask at the same instant.
     */
    private fun onSeatNudge(identity: String) {
        if (disposed || identity !in present) return
        later(seatNudgeDelayMs().coerceIn(0, SEAT_NUDGE_JITTER_MS)) { requestPresentRefresh() }
    }

    /** LiveKit says who speaks right now: only the tiles of office holders show it. Nothing is kept. */
    private fun onActiveSpeakers(identities: List<String>) {
        if (disposed) return
        val speaking = identities.toSet()
        tiles.forEach { (identity, tile) -> tile.setSpeaking(identity in speaking) }
    }

    private fun syncTiles() {
        val officers = LinkedHashMap<String, Pair<String, EncounterPresenceRole>>()
        if (viewer.presenceRole != EncounterPresenceRole.CONGREGATION) {
            officers[viewer.selfIdentity] = entry.join.displayName to viewer.presenceRole
        }
        present.values
            .filter { it.role != EncounterPresenceRole.CONGREGATION }
            .forEach { person -> officers[person.memberId] = person.displayName to person.role }
        tiles.keys.filter { it !in officers }.forEach { tiles.remove(it)?.dispose() }
        officers.forEach { (identity, info) ->
            val (name, role) = info
            val tile =
                tiles.getOrPut(identity) {
                    EncounterTile(identity = identity, displayName = name, large = role == EncounterPresenceRole.PULPIT).also { created ->
                        videoElements[identity]?.let { created.setVideo(it) }
                    }
                }
            tile.setName(name)
        }

        fun idsOf(role: EncounterPresenceRole) = officers.filter { it.value.second == role }.keys.sortedBy { officers.getValue(it).first }
        val pulpitIds = idsOf(EncounterPresenceRole.PULPIT)
        val stewardIds = idsOf(EncounterPresenceRole.STEWARD)
        if (pulpitIds != lastPulpitIds) {
            lastPulpitIds = pulpitIds
            layout.setPulpit(pulpitIds.mapNotNull { tiles[it] })
        }
        if (stewardIds != lastStewardIds) {
            lastStewardIds = stewardIds
            layout.setStewards(stewardIds.mapNotNull { tiles[it] })
        }
        layout.setPulpitNames(pulpitIds.map { officers.getValue(it).first })
    }

    // ── media of the office holders ─────────────────────────────────────────

    private fun onRemoteTrack(
        identity: String,
        track: Track,
        publication: TrackPublication,
    ) {
        // Idempotent like the conference: a resync may deliver the same track again; an element made for it earlier is dropped first.
        track.detach().forEach { element -> audioSink.remove(element) }
        when {
            track.kind == "audio" -> {
                audioSink.add(track.attach().also { it.style.display = "none" })
                applyPlenumVolume()
                remoteAudio += identity
                if (floorModel.view.active) onFloorChanged()
            }
            track.kind == "video" && publication.source == "camera" -> {
                val element = track.attach()
                videoElements[identity] = element
                val tile = tiles[identity]
                if (tile != null) tile.setVideo(element) else requestPresentRefresh()
            }
        }
    }

    private fun onRemoteTrackGone(
        identity: String,
        track: Track,
    ) {
        val detached = track.detach().toList()
        detached.forEach { audioSink.remove(it) }
        if (track.kind == "audio") {
            remoteAudio -= identity
            if (floorModel.view.active) onFloorChanged()
        }
        if (track.kind == "video") {
            videoElements.remove(identity)
            tiles[identity]?.setVideo(null)
        }
    }

    private fun onLocalVideo(track: Track?) {
        val self = viewer.selfIdentity
        if (track == null) {
            videoElements.remove(self)
            tiles[self]?.setVideo(null)
            return
        }
        val element = track.attach()
        videoElements[self] = element
        tiles[self]?.setVideo(element)
    }

    // ── reactions and chat ──────────────────────────────────────────────────

    private fun onReaction(
        identity: String,
        reaction: EncounterReaction,
    ) {
        if (disposed || !receiveGuard.admit(identity)) return
        // Only the reactions the room allows (HAND_LOWERED belongs to the hand and always passes); anything else is dropped silently.
        if (!admitReaction(reaction, allowedReactions)) return
        // Only the congregation from `listPresent` reacts (V1.9.79: sitting is no precondition -- nobody is seated automatically any
        // more): anybody else's packet is dropped unread.
        if (!seating.isCongregation(identity)) return
        when (reaction) {
            EncounterReaction.HAND -> {
                val wasUp = hands.contains(identity)
                hands.raise(identity)
                if (!wasUp) announceHand(identity)
            }
            EncounterReaction.HAND_LOWERED -> hands.lower(identity)
            EncounterReaction.AMEN,
            EncounterReaction.APPLAUSE,
            EncounterReaction.HEART,
            EncounterReaction.FLOWER,
            EncounterReaction.LAUGH,
            EncounterReaction.ASTONISHED,
            EncounterReaction.QUESTION,
            EncounterReaction.CRY,
            -> showEvent(identity, reaction.option())
        }
        renderSeats()
        presentPanel.rerender()
    }

    /** Shows the symbol at the person's seat, or at the symbol in the row of people without a seat. */
    private fun showEvent(
        identity: String,
        option: EncounterReactionOption,
    ) {
        val seat = seating.seatOf(identity)
        if (seat != null) layout.seats.showEvent(seat, option) else layout.unseated.showEvent(identity, option)
        if (eventAnnouncer.onEvent()) {
            // a fixed sentence from the vocabulary (never data of a person)
            val sentence = terms.reactionFromAudience(option)
            eventLive.content = sentence
            later(LIVE_TEXT_MS) { eventLive.content = "" }
        }
    }

    private fun announceHand(identity: String) {
        val live = handLive ?: return
        val name = present[identity]?.displayName ?: return
        live.content = gettext("%1 hebt die Hand", sanitizeUntrustedI18nText(name))
        later(LIVE_TEXT_MS) { live.content = "" }
    }

    private fun toggleHand() {
        if (!sendThrottle.tryHandToggle()) return
        ownHandUp = !ownHandUp
        val self = viewer.selfIdentity
        if (ownHandUp) hands.raise(self) else hands.lower(self)
        handButton.setAttribute("aria-pressed", ownHandUp.toString())
        handButton.style = if (ownHandUp) ButtonStyle.PRIMARY else ButtonStyle.OUTLINESECONDARY
        renderSeats()
        presentPanel.rerender()
        AppScope.launch { session?.sendReaction(if (ownHandUp) EncounterReaction.HAND else EncounterReaction.HAND_LOWERED) }
    }

    private fun sendEvent(option: EncounterReactionOption) {
        if (option !in allowedReactions || !sendThrottle.tryEvent()) return
        if (seating.isCongregation(viewer.selfIdentity)) showEvent(viewer.selfIdentity, option)
        // The three event reactions share one budget: all of them wait together.
        eventButtons.values.forEach { it.disabled = true }
        eventWaitNote.show()
        later(EncounterReactionSendThrottle.EVENT_GAP_MS.toInt()) {
            eventButtons.values.forEach { it.disabled = !entry.canPublishData }
            eventWaitNote.hide()
        }
        AppScope.launch { session?.sendReaction(option.toWire()) }
    }

    private fun onChat(
        identity: String,
        name: String,
        text: String,
    ) {
        if (disposed || identity == viewer.selfIdentity) return
        chat.add(EncounterChatEntry(senderIdentity = identity, senderName = name, text = text))
        if (!(side.isOpen && side.activeTab == EncounterSideTab.CHAT)) markUnread(true)
    }

    private suspend fun sendChat(text: String): Boolean {
        val sent = session?.sendChat(text) == true
        if (sent) chat.add(EncounterChatEntry(senderIdentity = viewer.selfIdentity, senderName = entry.join.displayName, text = text))
        return sent
    }

    // ── tables (V1.9.80) ────────────────────────────────────────────────────

    /** Draws the tables from the server's list (`present`), overlaid with what this device knows about the viewer's own place. */
    private fun renderTables() {
        val view = tableView ?: return
        if (disposed) return
        val config = space.tables
        val self = viewer.selfIdentity
        val own = tables.position
        val canSit = viewer.presenceRole == EncounterPresenceRole.CONGREGATION
        val sitters = present.values.filter { it.role == EncounterPresenceRole.CONGREGATION && it.table != null && it.tableSeat != null }
        val cards =
            (0 until config.count).map { table ->
                val ownHere = own?.first == table
                val seats =
                    (0 until config.seats).map { seat ->
                        val person = sitters.firstOrNull { it.table == table && it.tableSeat == seat && it.memberId != self }
                        when {
                            own == table to seat ->
                                TableSeatSlot(
                                    initials = encounterInitials(entry.join.displayName),
                                    own = true,
                                    speaking = tables.isSpeaking(self),
                                    video = tables.localVideo.takeIf { tables.cameraOn },
                                    selfView = true,
                                )
                            tables.pending == table to seat -> TableSeatSlot(initials = null, pending = true)
                            person != null ->
                                TableSeatSlot(
                                    initials = encounterInitials(person.displayName),
                                    speaking = ownHere && tables.isSpeaking(person.memberId),
                                    // V1.9.365: only the viewer's OWN table has pictures (the client is connected to no other table room).
                                    video = if (ownHere) tables.videoOf(person.memberId) else null,
                                )
                            else -> TableSeatSlot(initials = null)
                        }
                    }
                TableCardModel(
                    table = table,
                    seats = seats,
                    quieted = table in quietedTables || (ownHere && tables.quieted),
                    own = ownHere,
                    micStatus = if (ownHere) tableMicStatus() else null,
                    knock = if (knockOn && canSit) knockModelFor(table, ownHere, seats) else null,
                )
            }
        view.render(
            TablesModel(
                cards = cards,
                choosable = canSit && tables.pending == null,
                canModerate = viewer.canModerate,
                canLockVideo = viewer.canModerate && space.videoBubblesEnabled && !videoLocked,
            ),
        )
        if (canSit && tablesOn) refreshTableControls()
    }

    /** V1.9.366: what the card of [table] shows about knocking (the server decides again on every `joinTable`). */
    private fun knockModelFor(
        table: Int,
        ownHere: Boolean,
        seats: List<TableSeatSlot>,
    ): TableKnockModel {
        val model = knock.model
        val own = model.own
        val mine = own.table == table && own.status != network.lapis.cloud.shared.domain.EncounterKnockStatus.NONE
        val occupied = seats.any { it.initials != null && !it.own }
        return TableKnockModel(
            required = !ownHere && occupied,
            status = if (mine) own.status else network.lapis.cloud.shared.domain.EncounterKnockStatus.NONE,
            secondsLeft = if (mine) model.ownSecondsLeft() else 0,
            retryAfter = if (mine) model.retrySecondsLeft() else 0,
            tableFull = mine && own.tableFull,
            incoming =
                if (ownHere) model.incoming.map { TableKnockRow(it.requestId, it.initials, it.secondsLeft) } else emptyList(),
        )
    }

    /** V1.9.366: the room option was switched on while the room is open (the server said so): knocking is available from now on. */
    private fun knockSwitchedOn() {
        if (disposed || knockOn || !tablesOn) return
        knockOn = true
        knock.reset()
        AppScope.launch { knock.refresh() }
        renderTables()
    }

    /**
     * V1.9.366: the option was switched off while the room is open. The request that found it out ([table]/[seat], if any) is not lost: the
     * person sits down the ordinary way.
     */
    private fun knockSwitchedOff(
        table: Int?,
        seat: Int?,
    ) {
        if (disposed || !knockOn) return
        knockOn = false
        knock.reset()
        renderTables()
        if (table != null && seat != null) chooseTableSeat(table, seat)
    }

    /** V1.9.366: nobody sits at the table (any more) -- the ordinary way. */
    private fun sitAfterKnock(
        table: Int,
        seat: Int?,
    ) {
        val free = (0 until space.tables.seats).filter { it !in sitterSeatsOf(table) }
        val target = seat?.takeIf { it in free } ?: free.firstOrNull() ?: return
        chooseTableSeat(table, target)
    }

    /** V1.9.366: the grant is there. The wished seat, else the first free one; a taken seat is retried once with a fresh list. */
    private fun sitGranted(
        table: Int,
        clickedSeat: Int?,
    ) {
        if (disposed || !knockOn || tables.pending != null) return
        AppScope.launch {
            val wish = clickedSeat ?: knock.wishSeat
            val first = wish ?: (0 until space.tables.seats).firstOrNull { it !in sitterSeatsOf(table) } ?: 0
            tables.join(table, first)
            if (tables.position?.first != table) {
                presentPanel.refresh()
                val retry = (0 until space.tables.seats).firstOrNull { it !in sitterSeatsOf(table) }
                if (retry != null && tables.position?.first != table) tables.join(table, retry)
            }
            if (disposed) return@launch
            if (tables.position?.first == table) knock.reset()
            knock.refresh()
            tables.position?.let { (t, s) -> tableView?.focusSeat(t, s) }
        }
    }

    private fun tableMicStatus(): String {
        val mic =
            when {
                tables.quieted -> gettext("Der Tisch ist beruhigt. Ihr Mikrofon ist gesperrt.")
                tables.micOn -> gettext("Mikrofon an")
                else -> gettext("Mikrofon aus")
            }
        // V1.9.365: the camera in words too (a failure stays visible until the next try).
        val camera =
            when {
                tables.cameraNote != null -> tables.cameraNote
                tables.canPublishCamera && tables.cameraOn -> gettext("Kamera an")
                tables.canPublishCamera -> gettext("Kamera aus")
                else -> null
            }
        return if (camera == null) mic else "$mic · $camera"
    }

    /** The table microphone shows its state through `aria-pressed`; both controls exist only while the viewer sits at a table. */
    private fun refreshTableControls() {
        if (!::tableMicButton.isInitialized) return
        val seated = tables.seated
        val before = tableMicButton.visible
        if (seated) {
            tableMicButton.show()
            louderButton.show()
        } else {
            tableMicButton.hide()
            louderButton.hide()
        }
        tableMicButton.setAttrIfChanged("aria-pressed", tables.micOn.toString())
        tableMicButton.disabled = !tables.canPublish || !tables.connected
        // V1.9.365: the camera button follows the token (`canPublishCamera`), never a guess of the client.
        val camShown = seated && tables.canPublishCamera
        val camBefore = tableCamButton.visible
        if (camShown) tableCamButton.show() else tableCamButton.hide()
        val camLabel = if (tables.cameraOn) gettext("Kamera ausschalten") else gettext("Kamera einschalten")
        tableCamButton.setAttrIfChanged("aria-pressed", tables.cameraOn.toString())
        tableCamButton.setAttrIfChanged("aria-label", camLabel)
        tableCamButton.setAttrIfChanged("title", camLabel)
        tableCamButton.setAttrIfChanged("data-label", camLabel)
        tableCamButton.icon = if (tables.cameraOn) "fas fa-video" else "fas fa-video-slash"
        tableCamButton.disabled = !tables.connected
        if (before != seated || camBefore != camShown) overflow.recompute()
    }

    /** The viewer sat down or is back in the plenum: the pulpit becomes quieter / normal again, the seat hint follows. */
    private fun onAtTableChanged(atTable: Boolean) {
        if (disposed) return
        if (!atTable) {
            pulpitLouder = false
            if (::louderButton.isInitialized) louderButton.setAttribute("aria-pressed", "false")
        }
        applyPlenumVolume()
        renderSeats()
        presentPanel.rerender()
        // the table microphone field comes and goes with the seat
        devicePicker?.let { picker -> AppScope.launch { picker.refresh() } }
    }

    /** At a table the pulpit is turned down to 30 % (the "Kanzel lauter" control lifts it); a device that ignores `volume` (iOS Safari) keeps full sound. */
    private fun applyPlenumVolume() {
        val volume = if (tables.seated && !pulpitLouder) PLENUM_DUCKED_VOLUME else 1.0
        audioSink.elements.forEach { element -> (element as? HTMLMediaElement)?.volume = volume }
    }

    private fun announceTable(sentence: String) {
        tableLive.content = sentence
    }

    private fun chooseTableSeat(
        table: Int,
        seat: Int,
    ) {
        if (disposed || !tablesOn || viewer.presenceRole != EncounterPresenceRole.CONGREGATION) return
        if (tables.pending != null || !tableThrottle.tryChoose()) return
        if (tables.position == table to seat) return
        AppScope.launch {
            tables.join(table, seat)
            if (!disposed) tables.position?.let { (t, s) -> tableView?.focusSeat(t, s) }
        }
    }

    private fun chooseTableFromList(table: Int) {
        val occupied = sitterSeatsOf(table)
        val seat = (0 until space.tables.seats).firstOrNull { it !in occupied } ?: return
        // V1.9.366: the list has no knock button: at an occupied table the choice knocks (the same rule as a click on a seat).
        if (knockOn && occupied.isNotEmpty() && tables.position?.first != table) {
            // a grant for this very table is used (a new knock would only meet the cooldown)
            val own = knock.model.own
            val granted =
                own.table == table && own.status == network.lapis.cloud.shared.domain.EncounterKnockStatus.GRANTED && !own.tableFull
            if (granted) {
                sitGranted(table, seat)
            } else if (!disposed) {
                AppScope.launch { knock.knock(table, seat) }
            }
            return
        }
        chooseTableSeat(table, seat)
    }

    private fun sitterSeatsOf(table: Int): Set<Int> =
        present.values
            .filter { it.table == table && it.memberId != viewer.selfIdentity }
            .mapNotNull { it.tableSeat }
            .toSet()

    private fun leaveTable() {
        if (disposed || !tables.seated) return
        AppScope.launch { tables.leave() }
    }

    /** The list alternative's view of the tables; `null` for an office holder (who cannot sit) or a room without tables. */
    private fun tableListState(): EncounterTableListState? {
        if (!tablesOn || viewer.presenceRole != EncounterPresenceRole.CONGREGATION) return null
        val free =
            (0 until space.tables.count).mapNotNull { table ->
                val taken = sitterSeatsOf(table).size + (if (tables.position?.first == table) 1 else 0)
                val left = space.tables.seats - taken
                if (left > 0 && tables.position?.first != table) table to left else null
            }
        return EncounterTableListState(ownTable = tables.position?.first, tablesWithFreeSeats = free)
    }

    /** V1.9.365: the moderation lock -- the room option goes off for good; every camera of the room ends (the server rotates the tables that hold one). */
    private fun lockVideoBubbles() {
        if (disposed || !viewer.canModerate) return
        AppScope.launch {
            val done = guarded { rpcService<IEncounterSpaceService>().lockVideoBubbles(space.id) }
            if (done == null || disposed) return@launch
            videoLocked = true
            announceTable(gettext("Videoblasen sind in diesem Raum jetzt gesperrt."))
            renderTables()
        }
    }

    /** A moderator quiets or releases a table. The outcome is a fixed sentence with the table number only. */
    private fun quietTable(
        table: Int,
        quiet: Boolean,
    ) {
        if (disposed || !viewer.canModerate) return
        AppScope.launch {
            val done = guarded { rpcService<IEncounterSpaceService>().quietTable(space.id, table, quiet) }
            if (done == null || disposed) return@launch
            announceTable(
                if (quiet) {
                    gettext("Tisch %1 wurde beruhigt.", table + 1)
                } else {
                    gettext(
                        "Die Beruhigung von Tisch %1 wurde aufgehoben.",
                        table + 1,
                    )
                },
            )
            refreshTables(startedAt = tables.generation)
        }
    }

    /**
     * Reloads the table list (quiet flags) and believes the roster about the viewer's own place only when nothing was done meanwhile
     * ([startedAt] is the controller's generation when the refresh began).
     */
    private suspend fun refreshTables(startedAt: Int) {
        if (!tablesOn || disposed) return
        val listed = presentPanel.loadTables() ?: return
        if (disposed) return
        quietedTables = listed.filter { it.quieted }.map { it.table }.toSet()
        // V1.9.366: the server tells per table whether the viewer must knock; that is how a room option switched on meanwhile is noticed.
        if (listed.any { it.knockRequired }) knockSwitchedOn()
        val self = viewer.selfIdentity
        if (startedAt == tables.generation && tables.seated && tables.pending == null && rosterLoaded && present[self]?.table == null) {
            tables.serverSaysPlenum()
        }
        renderTables()
    }

    // ── the temporary floor (V1.9.138) ─────────────────────────────────────

    /** The model changed (or a second passed): the band is updated in place; the list is rebuilt only when its structure changed. */
    private fun onFloorChanged() {
        if (disposed) return
        val view = floorModel.view
        floorBanner.render(view)
        if (!view.active) floorSnapshot = null
        if (viewer.canModerate) {
            // a floor without details (the office holder joined late, or somebody extended it): ask the server for the holder and the totals
            if (view.active && (floorSnapshot == null || view.remainingSeconds > lastFloorRemaining + FLOOR_EXTENSION_JUMP_SECONDS)) {
                refreshFloor()
            }
            val key = "${view.active}|${floorSnapshot?.holderMemberId}|${floorSnapshot?.maxReached}|$floorBusy|${holderHasMicrophone()}"
            if (key != lastFloorKey) {
                lastFloorKey = key
                presentPanel.rerender()
            } else {
                presentPanel.tickFloorClock()
            }
        }
        lastFloorRemaining = view.remainingSeconds
    }

    private fun announceRecordingSentence(sentence: String) {
        if (disposed) return
        recordingLive.content = sentence
        later(LIVE_TEXT_MS) { recordingLive.content = "" }
    }

    /** Draws the recording toggle from the controller: the label is the next step, the state is `aria-pressed`; locked while a call runs or the pulpit has not answered. */
    private fun updateRecordingControls() {
        val controller = recordingController
        val label =
            when {
                controller.active -> terms.recordingStopLabel()
                controller.awaiting -> terms.recordingAwaitingLabel()
                else -> terms.recordingStartLabel()
            }
        val locked = controller.busy || controller.awaiting || (!controller.active && !controller.startable)
        recordingButton?.let { button ->
            button.setAttrIfChanged("aria-pressed", controller.active.toString())
            button.setAttrIfChanged("title", label)
            button.setAttrIfChanged("aria-label", label)
            button.setAttrIfChanged("data-label", label)
            button.disabled = locked
        }
        recordingTwin?.let { twin ->
            twin.text = label
            twin.disabled = locked
        }
        if (::overflow.isInitialized) overflow.recompute()
    }

    private fun holderHasMicrophone(): Boolean = floorSnapshot?.holderMemberId?.let { it in remoteAudio } == true

    private fun announceFloorSentence(sentence: String) {
        if (disposed) return
        floorLive.content = sentence
        later(LIVE_TEXT_MS) { floorLive.content = "" }
    }

    /** Whoever is given the floor stops asking for it: their raised hand goes down (and the others learn it). */
    private fun lowerOwnHandForFloor() {
        if (!ownHandUp) return
        ownHandUp = false
        hands.lower(viewer.selfIdentity)
        handButton.setAttribute("aria-pressed", "false")
        handButton.style = ButtonStyle.OUTLINESECONDARY
        renderSeats()
        presentPanel.rerender()
        AppScope.launch { session?.sendReaction(EncounterReaction.HAND_LOWERED) }
    }

    private fun floorListState(): EncounterFloorListState? {
        if (!viewer.canModerate) return null
        val view = floorModel.view
        val snapshot = floorSnapshot?.takeIf { it.active }
        val holderId = if (view.active) snapshot?.holderMemberId else null
        return EncounterFloorListState(
            holderId = holderId,
            holderName = snapshot?.holderDisplayName,
            remainingSeconds = view.remainingSeconds,
            microphoneOn = holderHasMicrophone(),
            maxReached = snapshot?.maxReached == true,
            busy = floorBusy,
        )
    }

    /** Asks the server for the floor as this viewer may see it; an answer that a newer packet has overtaken is dropped. */
    private fun refreshFloor() {
        if (disposed || floorLoading) return
        floorLoading = true
        val startedAt = floorEpoch
        AppScope.launch {
            try {
                val dto = rpcService<IEncounterSpaceService>().floorState(space.id)
                if (!disposed && startedAt == floorEpoch) {
                    floorSnapshot = dto
                    floorModel.onSnapshot(dto)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // nothing to report: the packets of the server keep the picture current, the next refresh tries again
            } finally {
                floorLoading = false
            }
        }
    }

    private fun grantFloor(memberId: String) {
        if (disposed || floorBusy || !viewer.canGrantFloor) return
        runFloorAction(failureNote = terms.floorGrantFailedNote()) { rpcService<IEncounterSpaceService>().grantFloor(space.id, memberId) }
    }

    private fun extendFloor(seconds: Int) {
        if (disposed || floorBusy || !viewer.canGrantFloor) return
        runFloorAction(failureNote = null) { rpcService<IEncounterSpaceService>().extendFloor(space.id, seconds) }
    }

    private fun takeFloorBack() {
        if (disposed || floorBusy || !viewer.canGrantFloor) return
        runFloorAction(failureNote = null) {
            rpcService<IEncounterSpaceService>().endFloor(space.id)
            EncounterFloorDto(active = false, remainingSeconds = 0)
        }
    }

    /** The person who has the floor hands it back (a bystander never sees the button). */
    private fun handBackFloor() {
        if (disposed || floorBusy || !floorModel.view.self) return
        runFloorAction(failureNote = null) {
            rpcService<IEncounterSpaceService>().endFloor(space.id)
            EncounterFloorDto(active = false, remainingSeconds = 0)
        }
    }

    /**
     * One call of the floor, one at a time (the buttons are disabled meanwhile). The text of a caught exception is never read; the server's
     * reason does not reach the client anyway (Kilua transmits only the exception type), so a refusal is [failureNote] -- or, for the calls
     * that need no text, just a fresh look at the server's picture.
     */
    private fun runFloorAction(
        failureNote: String?,
        call: suspend () -> EncounterFloorDto,
    ) {
        floorBusy = true
        onFloorChanged()
        AppScope.launch {
            try {
                val dto = call()
                if (!disposed) {
                    floorEpoch++
                    floorSnapshot = dto.takeIf { it.active }
                    floorModel.onSnapshot(dto)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                if (failureNote != null && !disposed) notifyError(failureNote)
                refreshFloor()
            } finally {
                floorBusy = false
                onFloorChanged()
            }
        }
    }

    /** The viewer who has the floor switches the microphone on (a click: the browser's permission prompt belongs to it). */
    private fun switchFloorMicrophoneOn() {
        val grant = floorModel.currentGrant ?: return
        AppScope.launch {
            val failure = session?.floorMicrophone(grant, true)
            if (disposed) return@launch
            if (failure == null) {
                floorModel.onMicrophoneSwitched(true)
            } else {
                notifyError(conferenceDeviceEnableErrorMessage(ConferenceDeviceKind.MICROPHONE, failure))
            }
        }
    }

    // ── side panel, scene, doors ────────────────────────────────────────────

    private fun toggleSide(tab: EncounterSideTab) {
        // V1.9.167: the side panel and the map layer never stand open together
        mapOverlay?.close(returnFocus = false)
        side.toggle(tab)
        chatButton.setAttrIfChanged("aria-expanded", (side.isOpen && side.activeTab == EncounterSideTab.CHAT).toString())
        if (viewer.canModerate) {
            broadcastButton.setAttrIfChanged("aria-expanded", (side.isOpen && side.activeTab == EncounterSideTab.STREAM).toString())
        }
    }

    private fun onTabShown(tab: EncounterSideTab) {
        when (tab) {
            EncounterSideTab.CHAT -> {
                markUnread(false)
                chat.focusInput()
            }
            EncounterSideTab.PRESENT -> presentPanel.rerender()
            EncounterSideTab.STREAM -> streamPanel?.load()
        }
    }

    private fun markUnread(unread: Boolean) {
        if (unread) {
            unreadDot.addCssClass("is-on")
            unreadText.content = gettext("Neue Nachrichten")
        } else {
            unreadDot.removeCssClass("is-on")
            unreadText.content = ""
        }
    }

    private fun toggleScene() {
        val off = !layout.isSceneOff
        layout.setSceneOff(off)
        storeEncounterSceneOff(off)
        refreshSceneButton()
    }

    private fun refreshSceneButton() {
        // The label never changes; the state is `aria-pressed` ("the scene is hidden") plus the ring of theme.css.
        sceneButton.setAttrIfChanged("aria-pressed", layout.isSceneOff.toString())
    }

    private fun askCloseDoors() {
        // The dialog lives at body level: in (pseudo-)full screen it would stay behind or outside the room.
        fullscreen.leaveIfActive()
        confirmDialog(
            title = tr("Türen schließen?"),
            message = tr("Alle Anwesenden verlassen den Raum."),
            confirmLabel = tr("Türen schließen"),
            confirmIcon = ActionIcon.CLOSE_DOORS,
            focusCancel = true,
        ) {
            AppScope.launch {
                val closed = guarded { rpcService<IEncounterSpaceService>().closeSpace(space.id) }
                if (closed != null) onDoorsClosed()
            }
        }
    }

    // ── timers ──────────────────────────────────────────────────────────────

    private fun startTimers() {
        if (disposed) return
        every(HAND_EXPIRY_TICK_MS) {
            if (hands.expire().isNotEmpty()) {
                renderSeats()
                presentPanel.rerender()
            }
        }
        every(HAND_RENEW_MS) {
            if (ownHandUp) {
                // LiveKit does not echo our own packets, so refresh our own entry locally or it expires after the TTL.
                hands.raise(viewer.selfIdentity)
                AppScope.launch { session?.sendReaction(EncounterReaction.HAND) }
            }
        }
        every(FLOOR_TICK_MS) { floorModel.onTick() }
        every(PRESENT_POLL_MS) { if (pageVisible()) requestPresentRefresh() }
        if (tablesOn) {
            // V1.9.366: registered whenever the room has tables: the option may be switched on or off while the room is open.
            every(ENCOUNTER_KNOCK_POLL_MS) {
                // while the option is off a seated person still asks: the own table never shows `knockRequired`, so this is how they learn
                // that the option was switched on (and then see the requests of others at their table)
                val ask = if (knockOn) tables.seated || knock.model.waiting else tables.seated
                if (ask && pageVisible()) AppScope.launch { knock.refresh() }
            }
            // the countdowns on the cards move once a second, from the monotonic clock
            every(KNOCK_TICK_MS) { if (knockOn && knock.model.ticking && pageVisible()) renderTables() }
        }
        every(LIVE_POLL_MS) { if (pageVisible()) AppScope.launch { liveBadge.poll() } }
        val onVisible: (org.w3c.dom.events.Event) -> Unit = {
            if (!disposed && pageVisible()) {
                requestPresentRefresh()
                AppScope.launch { liveBadge.poll() }
            }
            // V1.9.97: a voice never goes on sounding in a background tab
            if (!disposed && !bellPageVisible()) bellSound?.silence()
        }
        document.addEventListener("visibilitychange", onVisible)
        cleanups += { document.removeEventListener("visibilitychange", onVisible) }
    }

    private fun requestPresentRefresh() {
        if (disposed) return
        val wait = refreshPlanner.request() ?: return
        later(wait.toInt()) {
            refreshPlanner.started()
            AppScope.launch {
                val startedAt = tables.generation
                presentPanel.refresh()
                refreshTables(startedAt)
            }
        }
    }

    private fun pageVisible(): Boolean = (document.asDynamic().visibilityState as? String) != "hidden"

    private fun every(
        ms: Int,
        block: () -> Unit,
    ) {
        val handle = window.setInterval({ if (!disposed) block() }, ms)
        cleanups += { window.clearInterval(handle) }
    }

    private fun later(
        ms: Int,
        block: () -> Unit,
    ) {
        var handle = 0
        lateinit var cleanup: () -> Unit
        handle =
            window.setTimeout({
                cleanups.remove(cleanup)
                if (!disposed) block()
            }, ms)
        cleanup = { window.clearTimeout(handle) }
        cleanups += cleanup
    }

    /**
     * V1.9.95: the pulpit speaks the blessing. One call per click (a double click while the call is out is ignored); a refusal or an error
     * is neither shown nor logged (the server swallows a second blessing within ten seconds on its own, and a failed delivery is no concern
     * of the pulpit). The text of a caught exception is never read.
     */
    private fun bless() {
        if (disposed || blessingInFlight) return
        blessingInFlight = true
        AppScope.launch {
            try {
                rpcService<IEncounterSpaceService>().blessSpace(space.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // nothing to report
            } finally {
                blessingInFlight = false
            }
        }
    }

    /**
     * V1.9.96: the pulpit rings the bell. One call per press; the button (and its twin in the sheet) is locked for ten seconds at once
     * (`aria-disabled`, still focusable), so a second press does nothing. A refusal or an error is neither shown nor logged (the server
     * swallows a second bell within ten seconds on its own, and a failed delivery is no concern of the pulpit). The text of a caught
     * exception is never read.
     */
    private fun ringBell() {
        if (disposed || bellInFlight || bellLocked) return
        bellInFlight = true
        lockBell()
        AppScope.launch {
            try {
                rpcService<IEncounterSpaceService>().ringBell(space.id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Throwable) {
                // nothing to report
            } finally {
                bellInFlight = false
            }
        }
    }

    private fun lockBell() {
        bellLocked = true
        listOfNotNull(bellButton, bellTwin).forEach {
            it.setAttribute("aria-disabled", "true")
            it.addCssClass(BELL_LOCKED_CLASS)
        }
        cancelBellLock?.invoke()
        cancelBellLock = bellScheduler.schedule(ENCOUNTER_BELL_CLIENT_LOCK_MS) { unlockBell() }
    }

    private fun unlockBell() {
        if (disposed) return
        bellLocked = false
        cancelBellLock = null
        listOfNotNull(bellButton, bellTwin).forEach {
            it.removeAttribute("aria-disabled")
            it.removeCssClass(BELL_LOCKED_CLASS)
        }
    }

    /**
     * V1.9.96: after a reload with the sound remembered as "on", the browser has no user activation yet and would keep the audio context
     * suspended. The first pointer or key press anywhere primes it (silently); a bell that rang before that is not played afterwards.
     */
    private fun primeBellOnFirstGesture() {
        val sound = bellSound ?: return
        if (!encounterBellSoundOnStored()) return
        var armed = true
        lateinit var onGesture: (Event) -> Unit
        val disarm = {
            if (armed) {
                armed = false
                document.removeEventListener("pointerdown", onGesture, true)
                document.removeEventListener("keydown", onGesture, true)
            }
        }
        onGesture = {
            if (armed) {
                disarm()
                sound.prime()
            }
        }
        document.addEventListener("pointerdown", onGesture, true)
        document.addEventListener("keydown", onGesture, true)
        cleanups += disarm
    }

    /** Ends every timer and listener, drops the media elements and leaves the widgets to the owner (which removes the panel). */
    fun dispose() {
        if (disposed) return
        disposed = true
        floorModel.reset()
        cleanups.forEach { it() }
        cleanups.clear()
        sheetCleanup = null
        overflow.dispose()
        blessingDisplay.dispose()
        cancelBellLock?.invoke()
        cancelBellLock = null
        bellDisplay?.dispose()
        bellSound?.dispose()
        audioOutput.detachContext()
        layout.dispose()
        fullscreen.dispose()
        tiles.values.forEach { it.dispose() }
        tiles.clear()
        tables.dispose()
        stopPreferenceWatch?.invoke()
        stopPreferenceWatch = null
        canvasRenderer?.dispose()
        canvasRenderer = null
        proximitySession?.dispose()
        proximitySession = null
        proximityControls = null
        mapController?.dispose()
        mapController = null
        mapView?.dispose()
        mapView = null
        mapOverlay?.dispose()
        mapOverlay = null
        miniMap?.dispose()
        miniMap = null
        devicePicker?.dispose()
        pulpitControls?.noiseSuppression?.dispose()
        tableAudioSink.clear()
        audioSink.clear()
        videoElements.clear()
        untrustedContent(countText, "")
    }

    // ── test access (the DOM tests drive the room through these, never through a private member) ──────

    internal val seatGrid: EncounterSeatGrid get() = layout.seats
    internal val unseatedRow: EncounterUnseatedRow get() = layout.unseated
    internal val sidePanel: EncounterSidePanel get() = side
    internal val raisedHandIds: List<String> get() = hands.ordered
    internal val sceneRoot: Div get() = layout.root
    internal val pulpitRegion: Div get() = layout.pulpit
    internal val liveBadgeView: EncounterLiveBadge get() = liveBadge
    internal val rosterReady: Boolean get() = rosterLoaded
    internal val controlBarView: EncounterControlBar get() = controlBar
    internal val fullscreenControl: EncounterFullscreen get() = fullscreen
    internal val tablesView: EncounterTablesView? get() = tableView
    internal val mapControllerView: EncounterMapController? get() = mapController
    internal val mapBoard: EncounterMapView? get() = mapView
    internal val canvasRendererView: EncounterCanvasRenderer? get() = canvasRenderer
    internal val mapOverlayView: EncounterMapOverlay? get() = mapOverlay
    internal val mapOpenButton: Button? get() = mapButton
    internal val miniMapView: EncounterMiniMap? get() = miniMap

    /** Re-evaluates the overview's visibility (a test changed [narrowQuery]). */
    internal fun refreshMiniMapVisibility() = updateMiniMapVisibility()

    internal val tableController: EncounterTableController get() = tables
    internal val floorBannerView: EncounterFloorBanner get() = floorBanner
    internal val floorView: EncounterFloorView get() = floorModel.view
    internal val recordingBannerView: EncounterRecordingBanner get() = recordingBanner
    internal val recordingControllerView: EncounterRecordingController get() = recordingController
    internal val recordingToggle: Button? get() = recordingButton

    /** One second of the floor countdown, driven by the test (the real room ticks by a timer). */
    internal fun floorTick() = floorModel.onTick()

    private companion object {
        const val MINIMAP_DESCRIBE_ID = "lapis-encounter-minimap-description"
        const val OVERFLOWED_CLASS = "lapis-encounter-control-overflowed"
        const val BELL_LOCKED_CLASS = "lapis-encounter-bell-locked"
        const val ENCOUNTER_MORE_SHEET_ID = "lapis-encounter-more-sheet"
        const val MIC_OFF_ANNOUNCE_DELAY_MS = 750
        const val FLOOR_TICK_MS = 1_000
        const val KNOCK_TICK_MS = 1_000
        const val FLOOR_EXTENSION_JUMP_SECONDS = 5
        const val HAND_EXPIRY_TICK_MS = 5_000
        const val HAND_RENEW_MS = 30_000
        const val PRESENT_POLL_MS = 20_000
        const val LIVE_POLL_MS = 30_000
        const val LIVE_TEXT_MS = 4_000
        const val SEAT_NUDGE_JITTER_MS = 1_000
        const val TABLE_CHOICE_GAP_MS = 2_000.0
        const val PLENUM_DUCKED_VOLUME = 0.3
    }
}
