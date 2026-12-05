package network.lapis.cloud.server.rpc

import io.kotest.core.annotation.EnabledIf
import io.kotest.core.annotation.Tags
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.testdb.PostgresConfigured
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventSeriesEditScope
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.domain.SeriesExtensionInput
import network.lapis.cloud.shared.domain.SeriesExtensionMode
import network.lapis.cloud.shared.rpc.ConflictException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private val SERIES_BOARD = Uuid.parse("00000000-0000-0000-0000-000000000002")

/**
 * V1.9.356 -- the lock of a series line under real parallel requests: two confirmations of the same preview create the dates once, and a split
 * running against an extension neither deadlocks nor duplicates a date.
 */
abstract class EventSeriesExtensionScenarios(
    private val db: TestDatabase,
) : FunSpec({
        beforeSpec {
            db.activate()
            DevSeedData.seedIfEmpty(force = true)
        }
        installLaneGuards(db = db, checkDeadlocks = true)
        afterSpec { db.deactivate() }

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

        fun input(title: String) =
            EventInput(
                title = title,
                description = "x",
                locationText = "Testort",
                startsAt = LocalDateTime(2027, 5, 7, 18, 0),
                endsAt = LocalDateTime(2027, 5, 7, 20, 0),
                feeAmount = BigDecimal.ZERO,
                visibility = EventVisibility.MEMBERS_ONLY,
            )

        val weekly =
            RecurrenceRuleInput(frequency = RecurrenceFrequency.WEEKLY, byWeekdays = setOf(RecurrenceWeekday.FR), count = 3)
        val until = SeriesExtensionInput(mode = SeriesExtensionMode.UNTIL_DATE, untilDate = LocalDate(2027, 6, 4))

        fun startsOf(title: String): List<LocalDateTime> =
            transaction {
                EventTable.selectAll().where { EventTable.title eq title }.map { it[EventTable.startsAt] }
            }

        test("two confirmations of one preview: one creates the dates, the other gets a conflict") {
            val title = "Parallel ${Uuid.random()}"
            encounterApp {
                val ids =
                    client
                        .runAs(
                            member = SERIES_BOARD,
                        ) { service(it).createEventSeries(input = input(title), rule = weekly) }
                        .getOrThrow()
                val first = ids.createdEventIds.first()
                val token =
                    client
                        .runAs(
                            member = SERIES_BOARD,
                        ) { service(it).previewSeriesExtension(eventId = first, input = until) }
                        .getOrThrow()
                        .previewToken
                val results =
                    coroutineScope {
                        (1..2)
                            .map {
                                async(Dispatchers.Default) {
                                    client.runAs(
                                        member = SERIES_BOARD,
                                    ) { call -> service(call).extendSeries(eventId = first, input = until, previewToken = token) }
                                }
                            }.awaitAll()
                    }
                results.count { it.isSuccess } shouldBe 1
                (results.single { it.isFailure }.exceptionOrNull() is ConflictException) shouldBe true
            }
            val starts = startsOf(title)
            starts.size shouldBe 5
            starts.toSet().size shouldBe 5
        }

        test("a split running against an extension: no deadlock, no date twice") {
            val title = "Split ${Uuid.random()}"
            encounterApp {
                val ids =
                    client
                        .runAs(
                            member = SERIES_BOARD,
                        ) { service(it).createEventSeries(input = input(title), rule = weekly) }
                        .getOrThrow()
                        .createdEventIds
                val token =
                    client
                        .runAs(
                            member = SERIES_BOARD,
                        ) { service(it).previewSeriesExtension(eventId = ids[0], input = until) }
                        .getOrThrow()
                        .previewToken
                val results =
                    coroutineScope {
                        listOf(
                            async(Dispatchers.Default) {
                                client.runAs(
                                    member = SERIES_BOARD,
                                ) { call -> service(call).extendSeries(eventId = ids[0], input = until, previewToken = token) }
                            },
                            async(Dispatchers.Default) {
                                client.runAs(member = SERIES_BOARD) { call ->
                                    service(call).updateSeriesEvent(
                                        eventId = ids[1],
                                        input =
                                            input(title).copy(
                                                startsAt = LocalDateTime(2027, 5, 14, 18, 0),
                                                endsAt = LocalDateTime(2027, 5, 14, 20, 0),
                                            ),
                                        scope = EventSeriesEditScope.FOLLOWING,
                                    )
                                }
                            },
                        ).awaitAll()
                    }
                results.mapNotNull { it.exceptionOrNull() }.filterNot { it is ConflictException } shouldBe emptyList()
            }
            val starts = startsOf(title)
            starts.toSet().size shouldBe starts.size
        }
    })

/** The H2 run (normal `test` task). */
class EventSeriesExtensionConcurrencyTest : EventSeriesExtensionScenarios(TestDatabase.H2)

/** The same scenarios on a fresh PostgreSQL database (`postgresTest` task). */
@Tags("Postgres")
@EnabledIf(PostgresConfigured::class)
class EventSeriesExtensionConcurrencyPostgresTest : EventSeriesExtensionScenarios(TestDatabase.Postgres())
