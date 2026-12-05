package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.conference.ConferenceAudioGrantState
import network.lapis.cloud.server.conference.ConferenceNotesState
import network.lapis.cloud.server.conference.ConferenceWhiteboardState
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.db.generated.EventRegistrationTable
import network.lapis.cloud.server.db.generated.EventRoomTable
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.failure
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.events.EVENT_ONLINE_CONFIG
import network.lapis.cloud.server.events.EventFakeLiveKit
import network.lapis.cloud.server.events.EventOnlineFixtures
import network.lapis.cloud.server.events.EventOnlineServices
import network.lapis.cloud.server.events.EventRoomStore
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.translation.ContentTranslationRow
import network.lapis.cloud.server.translation.ContentTranslationStore
import network.lapis.cloud.server.translation.EventTranslationSource
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.server.translation.TranslatableContentType
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventOnlineKind
import network.lapis.cloud.shared.domain.EventRegistrationStatus
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.rpc.BadRequestException
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private val FOLLOW_UP_BOARD = Uuid.parse("00000000-0000-0000-0000-000000000002")
private val FOLLOW_UP_MEMBER = Uuid.parse("00000000-0000-0000-0000-000000000004")

/**
 * V1.9.356 -- the paths of a series change that skip or refuse one date (fee lock, room conflict, excluded date, clock change), the alt text of
 * dates without a picture, the deletion of cover files, the guards of an extension (archived encounter space, conferencing off) and the copy of
 * translations to new dates. Dates are fixed in 2027.
 */
class EventSeriesFollowUpRpcTest :
    FunSpec({
        val fixtures = EventOnlineFixtures()
        val seriesIds = mutableSetOf<Uuid>()
        val singleEventIds = mutableSetOf<Uuid>()
        val roomIds = mutableSetOf<Uuid>()
        val deletedCovers = mutableListOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterTest {
            transaction {
                OrganizationTranslationSwitch.set(false)
                var open = seriesIds.toSet()
                while (open.isNotEmpty()) {
                    val children =
                        EventSeriesTable
                            .selectAll()
                            .where { EventSeriesTable.splitFromSeriesId inList open.toList() }
                            .map { it[EventSeriesTable.id] }
                            .filterNot { it in seriesIds }
                            .toSet()
                    seriesIds += children
                    open = children
                }
                val eventIds =
                    EventTable
                        .selectAll()
                        .where { EventTable.seriesId inList seriesIds.toList() }
                        .map { it[EventTable.id] } + singleEventIds
                if (eventIds.isNotEmpty()) {
                    ContentTranslationTable.deleteWhere { contentId inList eventIds }
                    EventRegistrationTable.deleteWhere { eventId inList eventIds }
                    eventIds.forEach { EventStore.deleteEventHard(it) }
                }
                EventSeriesTable.update({ EventSeriesTable.id inList seriesIds.toList() }) { it[splitFromSeriesId] = null }
                EventSeriesTable.deleteWhere { EventSeriesTable.id inList seriesIds.toList() }
                if (roomIds.isNotEmpty()) EventRoomTable.deleteWhere { id inList roomIds.toList() }
            }
            seriesIds.clear()
            singleEventIds.clear()
            roomIds.clear()
            deletedCovers.clear()
        }
        afterSpec { fixtures.cleanUp() }

        fun conferencing() =
            EventOnlineServices.create(
                config = EVENT_ONLINE_CONFIG,
                liveKitAdminClient = EventFakeLiveKit(),
                whiteboardState = ConferenceWhiteboardState(),
                notesState = ConferenceNotesState(),
                audioGrantState = ConferenceAudioGrantState(),
                memberJoinRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
                adminRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            )

        fun service(
            call: ApplicationCall,
            eventOnline: EventOnlineServices = EventOnlineServices.DISABLED,
        ) = EventService(
            call = call,
            checkoutGateways = emptyMap(),
            baseUrl = "https://example.org",
            mailDispatcher = MailDispatcher(transport = NoOpMailTransport(), scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)),
            writeRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            checkInRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            seriesPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            eventOnline = eventOnline,
            translationOperatorReady = true,
            deleteCoverFile = { deletedCovers += it },
        )

        fun input(
            day: Int = 5,
            month: Int = 3,
            hour: Int = 18,
            minute: Int = 0,
            roomId: Uuid? = null,
            fee: BigDecimal = BigDecimal.ZERO,
            alt: String? = null,
            consent: Boolean? = null,
        ) = EventInput(
            title = "Folgetest",
            description = "Beschreibung",
            locationText = "Testort",
            startsAt = LocalDateTime(2027, month, day, hour, minute),
            endsAt = LocalDateTime(2027, month, day, hour + 2, minute),
            feeAmount = fee,
            visibility = EventVisibility.PUBLIC,
            roomId = roomId?.toString(),
            coverImageAlt = alt,
            translationConsent = consent,
        )

        val weekly =
            RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.FR), count = 3)

        fun seriesOf(eventId: String): Uuid =
            transaction { EventTable.selectAll().where { EventTable.id eq Uuid.parse(eventId) }.single()[EventTable.seriesId]!! }

        fun rows(seriesId: Uuid): List<ResultRow> =
            transaction {
                EventTable
                    .selectAll()
                    .where { EventTable.seriesId eq seriesId }
                    .toList()
                    .sortedBy { it[EventTable.startsAt] }
            }

        fun newRoom(): Uuid {
            val id = Uuid.random()
            transaction {
                EventRoomStore.insertRoom(
                    id = id,
                    name = "Folgeraum $id",
                    capacity = null,
                    equipmentTagsCsv = "",
                    createdAt = DbClock.nowLocalDateTime(),
                    createdBy = FOLLOW_UP_BOARD,
                )
            }
            roomIds += id
            return id
        }

        fun updateRows(
            seriesId: Uuid,
            kind: EventOnlineKind,
            space: Uuid? = null,
        ) = transaction {
            EventTable.update({ EventTable.seriesId eq seriesId }) {
                it[onlineKind] = kind
                it[encounterSpaceId] = space
            }
        }

        val untilApril = SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = LocalDate(2027, 4, 2))

        test("a fee change of ALL leaves a date with an active registration at its fee and says so") {
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                transaction {
                    EventStore.insertRegistration(
                        id = Uuid.random(),
                        eventId = Uuid.parse(ids[1]),
                        memberId = FOLLOW_UP_MEMBER,
                        guestName = null,
                        guestEmail = null,
                        activeParticipantKey = "m:$FOLLOW_UP_MEMBER",
                        status = EventRegistrationStatus.CONFIRMED,
                        feeAmount = BigDecimal.ZERO,
                        holdExpiresAt = null,
                        waitlistPosition = null,
                        cancelTokenSha256 = null,
                        registeredAt = DbClock.nowLocalDateTime(),
                        confirmedAt = DbClock.nowLocalDateTime(),
                    )
                }

                val result =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).updateSeriesEvent(
                                eventId = ids[0],
                                input = input(fee = BigDecimal("10.00")),
                                scope = EventSeriesEditScope.ALL,
                            )
                        }.getOrThrow()

                result.skipped.map { it.eventId to it.reason } shouldBe listOf(ids[1] to SeriesSkipReason.FEE_LOCKED)
                rows(seriesId).map { it[EventTable.feeAmount].toInt() } shouldBe listOf(10, 0, 10)
            }
        }

        test("a room conflict skips that date of a series edit and of an extension") {
            val room = newRoom()
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                // Two other events occupy the room: on the second series date and on a date the extension would create.
                listOf(input(day = 12, roomId = room), input(day = 26, roomId = room)).forEach { blocker ->
                    val created = client.runAs(member = FOLLOW_UP_BOARD) { service(it).createEvent(input = blocker) }.getOrThrow()
                    singleEventIds += Uuid.parse(created.id)
                }

                val edit =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).updateSeriesEvent(eventId = ids[0], input = input(roomId = room), scope = EventSeriesEditScope.ALL)
                        }.getOrThrow()
                edit.skipped.map { it.eventId to it.reason } shouldBe listOf(ids[1] to SeriesSkipReason.ROOM_CONFLICT)
                rows(seriesId).map { it[EventTable.roomId] } shouldBe listOf(room, null, room)

                val preview =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).previewSeriesExtension(eventId = ids[0], input = untilApril) }
                        .getOrThrow()
                preview.candidates.map { it.startsAt.date to it.skipReason } shouldBe
                    listOf(LocalDate(2027, 3, 26) to SeriesSkipReason.ROOM_CONFLICT, LocalDate(2027, 4, 2) to null)
                val extended =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).extendSeries(eventId = ids[0], input = untilApril, previewToken = preview.previewToken)
                        }.getOrThrow()
                extended.affectedEventCount shouldBe 1
                extended.skipped.map { it.reason } shouldBe listOf(SeriesSkipReason.ROOM_CONFLICT)
            }
        }

        test("the alt text follows dates without a picture; a date with its own picture keeps its alt text") {
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                transaction {
                    EventStore.setCoverImageIdForEvents(ids = listOf(Uuid.parse(ids[0])), coverImageId = Uuid.random())
                    EventStore.setCoverImageIdForEvents(ids = listOf(Uuid.parse(ids[2])), coverImageId = Uuid.random())
                }

                val result =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).updateSeriesEvent(eventId = ids[0], input = input(alt = "Saal"), scope = EventSeriesEditScope.ALL)
                        }.getOrThrow()

                result.skipped.map { it.eventId to it.reason } shouldBe listOf(ids[2] to SeriesSkipReason.OWN_COVER_IMAGE)
                rows(seriesId).map { it[EventTable.coverImageAlt] } shouldBe listOf("Saal", "Saal", null)
            }
        }

        test("cover files are deleted after a series hard delete only once no date refers to them") {
            val cover = Uuid.random()
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                seriesIds += seriesOf(ids.first())
                transaction { EventStore.setCoverImageIdForEvents(ids = ids.map { Uuid.parse(it) }, coverImageId = cover) }

                client
                    .runAs(member = FOLLOW_UP_BOARD) {
                        service(it).cancelSeriesEvent(eventId = ids[0], scope = EventSeriesEditScope.THIS, reason = "x")
                    }.getOrThrow()
                deletedCovers.shouldBeEmpty()

                client
                    .runAs(member = FOLLOW_UP_BOARD) {
                        service(it).cancelSeriesEvent(eventId = ids[1], scope = EventSeriesEditScope.ALL, reason = "x")
                    }.getOrThrow()
                deletedCovers shouldBe listOf(cover)
            }
        }

        test("an additional date on a deleted rule date is refused as excluded") {
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                seriesIds += seriesOf(ids.first())
                client
                    .runAs(member = FOLLOW_UP_BOARD) {
                        service(it).cancelSeriesEvent(eventId = ids[1], scope = EventSeriesEditScope.THIS, reason = "x")
                    }.getOrThrow()

                val preview =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).previewSeriesExtension(
                                eventId = ids[0],
                                input =
                                    SeriesExtensionInput(
                                        mode = SeriesExtensionMode.EXTRA_DATES,
                                        extraDates = listOf(LocalDate(2027, 3, 12)),
                                    ),
                            )
                        }.getOrThrow()

                preview.newCount shouldBe 0
                preview.candidates.map { it.skipReason } shouldBe listOf(SeriesSkipReason.DATE_EXCLUDED)
            }
        }

        test("an additional date whose time does not exist (clock change) is reported as an error") {
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).createEventSeries(input = input(hour = 2, minute = 30), rule = weekly)
                        }.getOrThrow()
                        .createdEventIds
                seriesIds += seriesOf(ids.first())

                val preview =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).previewSeriesExtension(
                                eventId = ids[0],
                                input =
                                    SeriesExtensionInput(
                                        mode = SeriesExtensionMode.EXTRA_DATES,
                                        extraDates = listOf(LocalDate(2027, 3, 28)),
                                    ),
                            )
                        }.getOrThrow()

                preview.errors.single() shouldContain "Zeitumstellung"
            }
        }

        test("an extension is refused for an archived encounter space and while conferencing is off") {
            val archived = fixtures.space(archived = true)
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }

                suspend fun refusal(online: EventOnlineServices): String {
                    val preview =
                        client
                            .runAs(member = FOLLOW_UP_BOARD) {
                                service(it, online).previewSeriesExtension(eventId = ids[0], input = untilApril)
                            }.getOrThrow()
                    preview.newCount shouldBe 0
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it, online).extendSeries(eventId = ids[0], input = untilApril, previewToken = preview.previewToken)
                        }.failure<BadRequestException>()
                    return preview.errors.single()
                }

                updateRows(seriesId = seriesId, kind = EventOnlineKind.LAPIS_ENCOUNTER, space = archived)
                refusal(conferencing()) shouldContain "archiviert"
                updateRows(seriesId = seriesId, kind = EventOnlineKind.LAPIS_CONFERENCE)
                refusal(EventOnlineServices.DISABLED) shouldContain "Videokonferenzen"
                rows(seriesId).size shouldBe 3
            }
        }

        test("an extension copies only the translations whose source text still matches") {
            transaction { OrganizationTranslationSwitch.set(true) }
            encounterApp {
                val ids =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).createEventSeries(input = input(consent = true), rule = weekly)
                        }.getOrThrow()
                        .createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                val hashes =
                    EventTranslationSource.hashes(
                        title = "Folgetest",
                        summary = null,
                        description = "Beschreibung",
                        coverImageAlt = null,
                    )
                transaction {
                    ContentTranslationStore.insertIgnoringDuplicates(
                        listOf(
                            TranslatableField.TITLE to hashes.getValue(TranslatableField.TITLE),
                            TranslatableField.DESCRIPTION to "a".repeat(64),
                        ).map { (field, hash) ->
                            ContentTranslationRow(
                                contentType = TranslatableContentType.EVENT,
                                contentId = Uuid.parse(ids.last()),
                                field = field,
                                sourceSha256 = hash,
                                sourceLang = "de",
                                targetLang = "en",
                                translatedText = "x",
                                modelProfile = "test",
                            )
                        },
                    )
                }
                val preview =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) { service(it).previewSeriesExtension(eventId = ids[0], input = untilApril) }
                        .getOrThrow()

                val extended =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).extendSeries(eventId = ids[0], input = untilApril, previewToken = preview.previewToken)
                        }.getOrThrow()

                extended.changedEventIds.size shouldBe 2
                extended.changedEventIds.forEach { id ->
                    transaction {
                        ContentTranslationTable
                            .selectAll()
                            .where { ContentTranslationTable.contentId eq Uuid.parse(id) }
                            .map { it[ContentTranslationTable.field] }
                    } shouldBe listOf(TranslatableField.TITLE.name)
                }
                rows(seriesId).all { it[EventTable.translationConsent] } shouldBe true
            }
        }

        test("an extension beyond the horizon of the original rule appends a new segment") {
            val today =
                network.lapis.cloud.server.time.OrganizationTimeZone
                    .today()
            val startMonth =
                java.time.LocalDate
                    .of(today.year, today.month.ordinal + 1, 5)
                    .minusMonths(12)
            val dtstart = LocalDateTime(startMonth.year, startMonth.monthValue, 5, 18, 0)
            val seriesId = Uuid.random()
            seriesIds += seriesId
            val zone = java.time.ZoneId.of("Europe/Berlin")
            val rrule = "FREQ=MONTHLY;INTERVAL=1;BYMONTHDAY=5;COUNT=3"
            // Written below the service: the original start lies in the past, which a new series may not.
            val ids =
                transaction {
                    val now = DbClock.nowLocalDateTime()
                    EventStore.insertSeries(
                        id = seriesId,
                        rrule = rrule,
                        dtstart = dtstart,
                        timezone = zone.id,
                        durationMinutes = 120,
                        splitFromSeriesId = null,
                        createdBy = FOLLOW_UP_BOARD,
                        createdAt = now,
                    )
                    network.lapis.cloud.server.events.series.EventSeriesMaterializer.materialize(
                        seriesId = seriesId,
                        rrule = rrule,
                        dtstart = dtstart,
                        zone = zone,
                        durationMinutes = 120,
                        template =
                            input().copy(
                                startsAt = dtstart,
                                endsAt = LocalDateTime(dtstart.date, kotlinx.datetime.LocalTime(20, 0)),
                            ),
                        createdBy = FOLLOW_UP_BOARD,
                        now = now,
                    )
                }
            val untilJava = startMonth.plusMonths(26)
            val until = LocalDate(untilJava.year, untilJava.monthValue, untilJava.dayOfMonth)
            val request = SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = until)
            encounterApp {
                val preview =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).previewSeriesExtension(eventId = ids.first().toString(), input = request)
                        }.getOrThrow()
                preview.errors.shouldBeEmpty()

                val extended =
                    client
                        .runAs(member = FOLLOW_UP_BOARD) {
                            service(it).extendSeries(
                                eventId = ids.first().toString(),
                                input = request,
                                previewToken = preview.previewToken,
                            )
                        }.getOrThrow()

                extended.affectedEventCount shouldBe preview.newCount
                val segment =
                    transaction {
                        EventSeriesTable.selectAll().where { EventSeriesTable.splitFromSeriesId eq seriesId }.single()[EventSeriesTable.id]
                    }
                val added = rows(segment)
                added.map { it[EventTable.id].toString() }.toSet() shouldBe extended.changedEventIds.toSet()
                added.last()[EventTable.startsAt].date shouldBe until
                added.map { it[EventTable.startsAt] }.toSet().size shouldBe added.size
                rows(seriesId).size shouldBe 3
            }
        }
    })
