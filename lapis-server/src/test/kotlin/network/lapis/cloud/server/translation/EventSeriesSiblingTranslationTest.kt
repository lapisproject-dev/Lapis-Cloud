package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.EventSeriesTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.shared.domain.EventVisibility
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Instant
import kotlin.uuid.Uuid

/**
 * V1.9.356 -- another date of a series with the same texts is served by copying the stored translation, without a model call. A date without
 * consent or one that is not public gets nothing.
 */
class EventSeriesSiblingTranslationTest :
    FunSpec({
        val fixtures = TranslationFixtures()
        val clock = Instant.parse("2031-01-01T10:00:00Z")

        beforeSpec { DatabaseConfig.connect() }
        afterTest { fixtures.cleanup() }

        test("a sibling is copied for a consented public date only") {
            val llm = ScriptedLlm()
            val config = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val service =
                TranslationService(
                    config = config,
                    llm = llm,
                    budget = TranslationDailyBudget(dailyChars = config.dailyCharBudget) { clock },
                    scope = scope,
                    now = { clock },
                )
            val first = fixtures.event()
            val second = fixtures.event()
            val withoutConsent = fixtures.event(consent = false)
            val membersOnly = fixtures.event(visibility = EventVisibility.MEMBERS_ONLY)
            val all = listOf(first, second, withoutConsent, membersOnly)
            val seriesId = Uuid.random()
            transaction {
                EventStore.insertSeries(
                    id = seriesId,
                    rrule = "FREQ=WEEKLY;COUNT=4",
                    dtstart = LocalDateTime(2031, 6, 21, 18, 0),
                    timezone = "Europe/Berlin",
                    durationMinutes = 240,
                    splitFromSeriesId = null,
                    createdBy = fixtures.author,
                    createdAt = LocalDateTime(2026, 1, 1, 0, 0),
                )
                all.forEachIndexed { index, id ->
                    EventTable.update({ EventTable.id eq id }) {
                        it[EventTable.seriesId] = seriesId
                        it[seriesOriginalStart] = LocalDateTime(2031, 7, 1 + index, 18, 0)
                    }
                }
            }
            try {
                val translated = service.translateEvent(eventId = first, preferences = listOf("en"))
                translated.state shouldBe TranslationState.TRANSLATED
                llm.callCount shouldBe 1

                val copied = service.translateEvent(eventId = second, preferences = listOf("en"))
                copied.state shouldBe TranslationState.TRANSLATED
                copied.fields shouldBe translated.fields
                fixtures.rowCount(second) shouldBe 3

                service.translateEvent(eventId = withoutConsent, preferences = listOf("en"))
                service.translateEvent(eventId = membersOnly, preferences = listOf("en"))
                fixtures.rowCount(withoutConsent) shouldBe 0
                fixtures.rowCount(membersOnly) shouldBe 0
                llm.callCount shouldBe 1
            } finally {
                service.close()
                scope.cancel()
                transaction {
                    EventTable.update({ EventTable.id inList all }) {
                        it[EventTable.seriesId] = null
                        it[seriesOriginalStart] = null
                    }
                    EventSeriesTable.deleteWhere { EventSeriesTable.id eq seriesId }
                }
            }
        }
    })
