package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.EventSeriesExtraDateTable
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.failure
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.domain.SeriesSkipReason
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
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

private val BOARD_MEMBER = Uuid.parse("00000000-0000-0000-0000-000000000002")
private val PLAIN_MEMBER = Uuid.parse("00000000-0000-0000-0000-000000000004")

/**
 * V1.9.356 -- series changes by scope (detached occurrences stay, the registration deadline keeps its distance, the series duration follows),
 * extending a series (rule dates and additional dates, preview token) and the manager-only guard of the new RPCs. Dates are fixed in 2027;
 * the extension limit is 24 months from today.
 */
class EventSeriesExtensionsRpcTest :
    FunSpec({
        val seriesIds = mutableSetOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterTest {
            transaction {
                OrganizationTranslationSwitch.set(false)
                // later parts of a split line point at their predecessor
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
                EventTable
                    .selectAll()
                    .where { EventTable.seriesId inList seriesIds.toList() }
                    .map { it[EventTable.id] }
                    .forEach { EventStore.deleteEventHard(it) }
                EventSeriesTable.update({ EventSeriesTable.id inList seriesIds.toList() }) { it[splitFromSeriesId] = null }
                EventSeriesTable.deleteWhere { EventSeriesTable.id inList seriesIds.toList() }
            }
            seriesIds.clear()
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
                translationOperatorReady = true,
            )

        fun input(
            title: String = "Serientest",
            day: Int = 5,
            endHour: Int = 20,
            closesAt: LocalDateTime? = LocalDateTime(2027, 3, day - 1, 18, 0),
            consent: Boolean? = null,
        ) = EventInput(
            title = title,
            description = "Beschreibung",
            locationText = "Testort",
            startsAt = LocalDateTime(2027, 3, day, 18, 0),
            endsAt = LocalDateTime(2027, 3, day, endHour, 0),
            registrationClosesAt = closesAt,
            feeAmount = BigDecimal.ZERO,
            visibility = EventVisibility.PUBLIC,
            translationConsent = consent,
        )

        val weekly =
            RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.FR), count = 3)

        fun rows(seriesId: Uuid): List<ResultRow> =
            transaction {
                EventTable
                    .selectAll()
                    .where { EventTable.seriesId eq seriesId }
                    .toList()
                    .sortedBy { it[EventTable.startsAt] }
            }

        fun seriesOf(eventId: String): Uuid =
            transaction {
                EventTable.selectAll().where { EventTable.id eq Uuid.parse(eventId) }.single()[EventTable.seriesId]!!
            }

        test("an ALL change leaves a changed occurrence alone, keeps the deadline distance and updates the series duration") {
            encounterApp {
                val created =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                val ids = created.createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                client
                    .runAs(member = BOARD_MEMBER) {
                        service(
                            it,
                        ).updateSeriesEvent(
                            eventId = ids[1],
                            input = input(title = "Eigener Titel", day = 12),
                            scope = EventSeriesEditScope.THIS,
                        )
                    }.getOrThrow()

                val result =
                    client
                        .runAs(member = BOARD_MEMBER) {
                            service(
                                it,
                            ).updateSeriesEvent(
                                eventId = ids[0],
                                input = input(title = "Neu", endHour = 21),
                                scope = EventSeriesEditScope.ALL,
                            )
                        }.getOrThrow()

                result.skipped.map { it.reason } shouldContain SeriesSkipReason.DETACHED
                val after = rows(seriesId)
                after.map { it[EventTable.title] } shouldBe listOf("Neu", "Eigener Titel", "Neu")
                after[2][EventTable.registrationClosesAt] shouldBe LocalDateTime(2027, 3, 18, 18, 0)
                after[2][EventTable.endsAt] shouldBe LocalDateTime(2027, 3, 19, 21, 0)
                transaction {
                    EventSeriesTable.selectAll().where { EventSeriesTable.id eq seriesId }.single()[EventSeriesTable.durationMinutes]
                } shouldBe 180
            }
        }

        test("the consent given for ALL applies to every occurrence") {
            transaction { OrganizationTranslationSwitch.set(true) }
            encounterApp {
                val created =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                val seriesId = seriesOf(created.createdEventIds.first()).also { seriesIds += it }
                client
                    .runAs(member = BOARD_MEMBER) {
                        service(
                            it,
                        ).updateSeriesEvent(
                            eventId = created.createdEventIds[0],
                            input = input(consent = true),
                            scope = EventSeriesEditScope.ALL,
                        )
                    }.getOrThrow()
                rows(seriesId).map { it[EventTable.translationConsent] } shouldBe listOf(true, true, true)
            }
        }

        test("extending up to a date creates the missing rule dates once; the same preview token is refused afterwards") {
            encounterApp {
                val created =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                val first = created.createdEventIds.first()
                val seriesId = seriesOf(first).also { seriesIds += it }
                val request = SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = LocalDate(2027, 4, 2))
                val preview =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).previewSeriesExtension(eventId = first, input = request) }
                        .getOrThrow()
                preview.errors shouldBe emptyList()
                preview.newCount shouldBe 2

                client
                    .runAs(member = BOARD_MEMBER) {
                        service(it).extendSeries(eventId = first, input = request, previewToken = preview.previewToken)
                    }.getOrThrow()
                client
                    .runAs(
                        member = BOARD_MEMBER,
                    ) { service(it).extendSeries(eventId = first, input = request, previewToken = preview.previewToken) }
                    .failure<ConflictException>()

                seriesIds += seriesOf(first)
                val all =
                    transaction {
                        EventTable
                            .selectAll()
                            .where { EventTable.title eq "Serientest" }
                            .map { it[EventTable.startsAt] }
                            .sorted()
                    }
                all shouldBe
                    listOf(5 to 3, 12 to 3, 19 to 3, 26 to 3, 2 to 4).map { (day, month) -> LocalDateTime(2027, month, day, 18, 0) }
                rows(seriesId).last()[EventTable.registrationClosesAt] shouldBe LocalDateTime(2027, 4, 1, 18, 0)
            }
        }

        test("an additional date is stored as such and offered as existing afterwards; a split takes it along") {
            encounterApp {
                val created =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                val ids = created.createdEventIds
                val seriesId = seriesOf(ids.first()).also { seriesIds += it }
                val request =
                    SeriesExtensionInput(mode = SeriesExtensionMode.EXTRA_DATES, extraDates = listOf(LocalDate(2027, 4, 7)))
                val preview =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).previewSeriesExtension(eventId = ids[0], input = request) }
                        .getOrThrow()
                preview.newCount shouldBe 1
                client
                    .runAs(member = BOARD_MEMBER) {
                        service(it).extendSeries(eventId = ids[0], input = request, previewToken = preview.previewToken)
                    }.getOrThrow()
                rows(seriesId).size shouldBe 4

                val again =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).previewSeriesExtension(eventId = ids[0], input = request) }
                        .getOrThrow()
                again.newCount shouldBe 0
                again.candidates.map { it.skipReason } shouldBe listOf(SeriesSkipReason.ALREADY_EXISTS)

                client
                    .runAs(member = BOARD_MEMBER) {
                        service(
                            it,
                        ).updateSeriesEvent(
                            eventId = ids[1],
                            input = input(title = "Neu", day = 12),
                            scope = EventSeriesEditScope.FOLLOWING,
                        )
                    }.getOrThrow()
                val later = seriesOf(ids[1]).also { seriesIds += it }
                (later == seriesId) shouldBe false
                rows(later).size shouldBe 3
                transaction {
                    EventSeriesExtraDateTable
                        .selectAll()
                        .where { EventSeriesExtraDateTable.seriesId eq later }
                        .map { it[EventSeriesExtraDateTable.localStart] }
                } shouldBe listOf(LocalDateTime(2027, 4, 7, 18, 0))
            }
        }

        test("a plain member may neither preview, extend nor release a series") {
            encounterApp {
                val created =
                    client
                        .runAs(
                            member = BOARD_MEMBER,
                        ) { service(it).createEventSeries(input = input(), rule = weekly) }
                        .getOrThrow()
                val first = created.createdEventIds.first()
                seriesIds += seriesOf(first)
                val request = SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = LocalDate(2027, 4, 2))
                client
                    .runAs(
                        member = PLAIN_MEMBER,
                    ) { service(it).previewSeriesExtension(eventId = first, input = request) }
                    .failure<ForbiddenException>()
                client
                    .runAs(member = PLAIN_MEMBER) {
                        service(it).extendSeries(eventId = first, input = request, previewToken = "x")
                    }.failure<ForbiddenException>()
                client
                    .runAs(
                        member = PLAIN_MEMBER,
                    ) { service(it).setSeriesCaptureAllowed(eventId = first, scope = EventSeriesEditScope.ALL, allowed = false) }
                    .failure<ForbiddenException>()
            }
        }
    })
