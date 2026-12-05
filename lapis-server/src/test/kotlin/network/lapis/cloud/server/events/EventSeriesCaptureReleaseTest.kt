package network.lapis.cloud.server.events

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.ConferenceAudioGrantState
import network.lapis.cloud.server.conference.ConferenceNotesState
import network.lapis.cloud.server.conference.ConferenceWhiteboardState
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.ConferenceRecordingTable
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.rpc.ConferenceRoomCloser
import network.lapis.cloud.server.rpc.EventService
import network.lapis.cloud.server.time.TimeTestSupport
import network.lapis.cloud.shared.domain.ConferenceRecordingStatus
import network.lapis.cloud.shared.domain.DocumentAccessLevel
import network.lapis.cloud.shared.domain.EventOnlineKind
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.SeriesSkipReason
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant
import kotlin.uuid.Uuid

/** V1.9.356 -- the release of recording / live streaming for a whole series: what changes, and which dates are skipped for which reason. */
class EventSeriesCaptureReleaseTest :
    FunSpec({
        val fx = EventOnlineFixtures()
        val live = EventFakeLiveKit()
        val board = Uuid.parse("00000000-0000-0000-0000-000000000002")
        val seriesIds = mutableListOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
            TimeTestSupport.setOrganizationZone("America/New_York")
        }
        afterSpec {
            transaction {
                val roomIds = fx.eventIds.flatMap { fx.roomIdsOf(it) }
                if (roomIds.isNotEmpty()) ConferenceRecordingTable.deleteWhere { roomId inList roomIds }
                EventTable.update({ EventTable.id inList fx.eventIds }) {
                    it[seriesId] = null
                    it[seriesOriginalStart] = null
                }
                EventSeriesTable.deleteWhere { id inList seriesIds }
            }
            fx.cleanUp()
            EventCaptureTestState.reset()
            TimeTestSupport.resetOrganizationZone()
        }

        fun service(call: ApplicationCall) =
            EventService(
                call = call,
                checkoutGateways = emptyMap(),
                baseUrl = "https://example.org",
                mailDispatcher = MailDispatcher(transport = NoOpMailTransport(), scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)),
                writeRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
                checkInRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
                seriesPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            )

        fun released(event: Uuid): Boolean =
            transaction { EventTable.selectAll().where { EventTable.id eq event }.single()[EventTable.captureAllowed] }

        test("ALL releases the conference dates, skips past and other kinds; switching off skips a running recording") {
            EventCaptureTestState.enabledWithText()
            val organizer = fx.member(name = "Serienveranstalterin")

            fun date(
                day: Int,
                year: Int = 2030,
                kind: EventOnlineKind = EventOnlineKind.LAPIS_CONFERENCE,
            ) = fx.event(
                createdBy = organizer,
                kind = kind,
                startsAt = LocalDateTime(year, 6, day, 18, 0),
                endsAt = LocalDateTime(year, 6, day, 20, 0),
            )
            val past = date(day = 1, year = 2020)
            val running = date(day = 15)
            val plain = date(day = 22)
            val other = date(day = 29, kind = EventOnlineKind.NONE)
            val all = listOf(past, running, plain, other)
            val seriesId = Uuid.random()
            seriesIds += seriesId
            transaction {
                EventStore.insertSeries(
                    id = seriesId,
                    rrule = "FREQ=WEEKLY;COUNT=4",
                    dtstart = LocalDateTime(2030, 6, 1, 18, 0),
                    timezone = "Europe/Berlin",
                    durationMinutes = 120,
                    splitFromSeriesId = null,
                    createdBy = organizer,
                    createdAt = DbClock.nowLocalDateTime(),
                )
                all.forEach { id ->
                    val start = EventStore.getEventOrThrow(id)[EventTable.startsAt]
                    EventTable.update({ EventTable.id eq id }) {
                        it[EventTable.seriesId] = seriesId
                        it[seriesOriginalStart] = start
                    }
                }
            }

            suspend fun set(allowed: Boolean) =
                run {
                    var outcome: network.lapis.cloud.shared.domain.EventSeriesEditResultDto? = null
                    encounterApp {
                        outcome =
                            client
                                .runAs(member = board) {
                                    service(it).setSeriesCaptureAllowed(
                                        eventId = running.toString(),
                                        scope = EventSeriesEditScope.ALL,
                                        allowed = allowed,
                                    )
                                }.getOrThrow()
                    }
                    outcome!!
                }

            val on = set(true)
            on.changedEventIds shouldContainExactlyInAnyOrder listOf(running.toString(), plain.toString())
            on.skipped.map { it.eventId to it.reason } shouldContainExactlyInAnyOrder
                listOf(
                    past.toString() to SeriesSkipReason.PAST,
                    other.toString() to SeriesSkipReason.CAPTURE_NOT_APPLICABLE,
                )
            all.map { released(it) } shouldBe listOf(false, true, true, false)

            // a recording runs in the room of one date
            val inside = "2030-06-15T22:30:00Z"
            val roomId =
                TimeTestSupport.withServerClock(instant = inside) {
                    val provisioner =
                        EventConferenceProvisioner(
                            config = EVENT_ONLINE_CONFIG,
                            liveKit = live,
                            closer =
                                ConferenceRoomCloser(
                                    liveKitAdminClient = live,
                                    whiteboardState = ConferenceWhiteboardState(),
                                    notesState = ConferenceNotesState(),
                                    audioGrantState = ConferenceAudioGrantState(),
                                ),
                            retryDelay = 20.milliseconds,
                            maxWaits = 20,
                        )
                    (
                        runBlocking { provisioner.ensureRoom(eventId = running, now = Instant.parse(inside)) }
                            as EventConferenceProvisioner.Ready.Room
                    ).roomId
                }
            transaction {
                ConferenceRecordingTable.insert {
                    it[id] = Uuid.random()
                    it[ConferenceRecordingTable.roomId] = roomId
                    it[startedByMemberId] = board
                    it[startedAt] = DbClock.nowLocalDateTime()
                    it[stoppedAt] = null
                    it[readyAt] = null
                    it[status] = ConferenceRecordingStatus.RECORDING
                    it[accessLevel] = DocumentAccessLevel.BOARD_ONLY
                    it[documentId] = null
                    it[rawDir] = "x"
                    it[durationSeconds] = null
                    it[fileSizeBytes] = null
                    it[failureReason] = null
                    it[composeAttempts] = 0
                }
            }

            val off = set(false)
            off.changedEventIds shouldBe listOf(plain.toString())
            off.skipped.map { it.eventId to it.reason } shouldContainExactlyInAnyOrder
                listOf(past.toString() to SeriesSkipReason.PAST, running.toString() to SeriesSkipReason.CAPTURE_RUNNING)
            released(running) shouldBe true
            released(plain) shouldBe false
        }
    })
