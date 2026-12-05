package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.db.generated.EventTable
import network.lapis.cloud.server.encounter.encounterApp
import network.lapis.cloud.server.encounter.failure
import network.lapis.cloud.server.encounter.runAs
import network.lapis.cloud.server.events.EventStore
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.mail.MailDispatcher
import network.lapis.cloud.server.mail.NoOpMailTransport
import network.lapis.cloud.server.translation.ContentTranslationRow
import network.lapis.cloud.server.translation.ContentTranslationStore
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.server.translation.TranslatableContentType
import network.lapis.cloud.server.translation.TranslatableField
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.EventInput
import network.lapis.cloud.shared.domain.EventVisibility
import network.lapis.cloud.shared.domain.RecurrenceFrequency
import network.lapis.cloud.shared.domain.RecurrenceRuleInput
import network.lapis.cloud.shared.domain.RecurrenceWeekday
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.math.BigDecimal
import kotlin.time.Duration.Companion.minutes
import kotlin.uuid.Uuid

private val ADMIN = Uuid.parse("00000000-0000-0000-0000-000000000001")
private val BOARD = Uuid.parse("00000000-0000-0000-0000-000000000002")
private val MEMBER = Uuid.parse("00000000-0000-0000-0000-000000000004")

/**
 * V1.9.344 (T3) -- the author's translation consent through the RPC: granting needs the operator service AND the instance switch (only the
 * transition false -> true is checked), revoking is always possible and deletes the stored translations, `null` leaves it unchanged, a series takes
 * it for every occurrence (V1.9.356), an officer cannot change it, and the audit entry never carries event text.
 */
class EventTranslationConsentRpcTest :
    FunSpec({
        val createdEventIds = mutableListOf<Uuid>()

        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        afterTest {
            transaction {
                OrganizationTranslationSwitch.set(false)
                createdEventIds.forEach { EventStore.deleteEventHard(it) }
            }
            createdEventIds.clear()
        }

        fun service(
            call: ApplicationCall,
            operatorReady: Boolean = true,
        ) = EventService(
            call = call,
            checkoutGateways = emptyMap(),
            baseUrl = "https://example.org",
            mailDispatcher = MailDispatcher(transport = NoOpMailTransport(), scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)),
            writeRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            checkInRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            seriesPreviewRateLimiter = FederationInboxRateLimiter(maxRequests = 1000, window = 1.minutes),
            translationOperatorReady = operatorReady,
        )

        fun input(
            consent: Boolean? = null,
            title: String = "Geheimer Titel Sommerfest",
        ) = EventInput(
            title = title,
            description = "Geheime Beschreibung",
            locationText = "Testort",
            startsAt = LocalDateTime(2041, 6, 21, 18, 0),
            endsAt = LocalDateTime(2041, 6, 21, 22, 0),
            feeAmount = BigDecimal.ZERO,
            visibility = EventVisibility.PUBLIC,
            translationConsent = consent,
        )

        fun switchOn() = transaction { OrganizationTranslationSwitch.set(true) }

        fun consentOf(id: String): Boolean =
            transaction {
                EventTable.selectAll().where { EventTable.id eq Uuid.parse(id) }.single()[EventTable.translationConsent]
            }

        fun storeTranslation(id: String) =
            transaction {
                ContentTranslationStore.insertIgnoringDuplicates(
                    listOf(
                        ContentTranslationRow(
                            contentType = TranslatableContentType.EVENT,
                            contentId = Uuid.parse(id),
                            field = TranslatableField.TITLE,
                            sourceSha256 = "a".repeat(64),
                            sourceLang = "de",
                            targetLang = "en",
                            translatedText = "x",
                            modelProfile = "test",
                        ),
                    ),
                )
            }

        fun translationRows(id: String): Long =
            transaction { ContentTranslationTable.selectAll().where { ContentTranslationTable.contentId eq Uuid.parse(id) }.count() }

        test("consent on create and update when the instance can translate; null leaves it unchanged; the DTO mirrors it") {
            switchOn()
            encounterApp {
                val created = client.runAs(member = BOARD) { service(call = it).createEvent(input = input(consent = true)) }.getOrThrow()
                createdEventIds += Uuid.parse(created.id)
                created.translationConsent shouldBe true
                consentOf(created.id) shouldBe true
                val unchanged =
                    client
                        .runAs(
                            member = BOARD,
                        ) { service(call = it).updateEvent(id = created.id, input = input(consent = null)) }
                        .getOrThrow()
                unchanged.translationConsent shouldBe true
                val plain = client.runAs(member = BOARD) { service(call = it).createEvent(input = input()) }.getOrThrow()
                createdEventIds += Uuid.parse(plain.id)
                plain.translationConsent shouldBe false
            }
        }

        test("a consent the instance cannot honour is refused and nothing is written; a switch off or no operator service both count") {
            encounterApp {
                client.runAs(member = BOARD) { service(call = it).createEvent(input = input(consent = true)) }.failure<ConflictException>()
                switchOn()
                client
                    .runAs(member = BOARD) {
                        service(call = it, operatorReady = false).createEvent(input = input(consent = true))
                    }.failure<ConflictException>()
                val titles =
                    transaction { EventTable.selectAll().where { EventTable.title eq "Geheimer Titel Sommerfest" }.count() }
                titles shouldBe 0
            }
        }

        test(
            "revoking is always allowed (even with the switch off) and deletes the stored translations; an unchanged true does not block editing",
        ) {
            switchOn()
            encounterApp {
                val created = client.runAs(member = BOARD) { service(call = it).createEvent(input = input(consent = true)) }.getOrThrow()
                createdEventIds += Uuid.parse(created.id)
                storeTranslation(created.id)
                translationRows(created.id) shouldBe 1
                transaction { OrganizationTranslationSwitch.set(false) }
                // unchanged consent (true) while the switch is off: editing still works
                client
                    .runAs(member = BOARD) {
                        service(call = it).updateEvent(id = created.id, input = input(consent = true, title = "Neuer Titel"))
                    }.getOrThrow()
                consentOf(created.id) shouldBe true
                client
                    .runAs(
                        member = BOARD,
                    ) { service(call = it).updateEvent(id = created.id, input = input(consent = false)) }
                    .getOrThrow()
                consentOf(created.id) shouldBe false
                translationRows(created.id) shouldBe 0
            }
        }

        test("the audit entry holds the event id and the value, never a title or a description") {
            switchOn()
            encounterApp {
                val created = client.runAs(member = BOARD) { service(call = it).createEvent(input = input(consent = true)) }.getOrThrow()
                createdEventIds += Uuid.parse(created.id)
                val entries =
                    transaction {
                        AuditLogEntryTable
                            .selectAll()
                            .where {
                                (AuditLogEntryTable.entityType eq AuditEntityType.EVENT) and
                                    (AuditLogEntryTable.entityId eq Uuid.parse(created.id))
                            }.toList()
                    }
                val consentEntry = entries.single { it[AuditLogEntryTable.afterSnapshot]?.contains("translationConsent") == true }
                consentEntry[AuditLogEntryTable.beforeSnapshot]!! shouldContain "\"translationConsent\":false"
                consentEntry[AuditLogEntryTable.afterSnapshot]!! shouldContain "\"translationConsent\":true"
                consentEntry[AuditLogEntryTable.afterSnapshot]!! shouldNotContain "Geheim"
                consentEntry[AuditLogEntryTable.beforeSnapshot]!! shouldNotContain "Geheim"
            }
        }

        test(
            "a series takes the consent for every occurrence; translationAvailable is true only for a manager on an instance that can translate",
        ) {
            switchOn()
            encounterApp {
                val series =
                    client
                        .runAs(member = BOARD) {
                            service(
                                call = it,
                            ).createEventSeries(
                                input = input(consent = true),
                                rule =
                                    RecurrenceRuleInput(
                                        frequency = RecurrenceFrequency.WEEKLY,
                                        byWeekdays = setOf(RecurrenceWeekday.FR),
                                        count = 2,
                                    ),
                            )
                        }.getOrThrow()
                series.createdEventIds.forEach { createdEventIds += Uuid.parse(it) }
                series.createdEventIds.forEach { consentOf(it) shouldBe true }
                client.runAs(member = BOARD) { service(call = it).translationAvailable() }.getOrThrow() shouldBe true
                client.runAs(member = ADMIN) { service(call = it).translationAvailable() }.getOrThrow() shouldBe true
                client.runAs(member = MEMBER) { service(call = it).translationAvailable() }.getOrThrow() shouldBe false
                client.runAs(member = BOARD) { service(call = it, operatorReady = false).translationAvailable() }.getOrThrow() shouldBe
                    false
                transaction { OrganizationTranslationSwitch.set(false) }
                client.runAs(member = BOARD) { service(call = it).translationAvailable() }.getOrThrow() shouldBe false
            }
        }

        test("an update of one series event with a consent applies it to that event only") {
            switchOn()
            encounterApp {
                val series =
                    client
                        .runAs(member = BOARD) {
                            service(call = it).createEventSeries(
                                input = input(),
                                rule =
                                    RecurrenceRuleInput(
                                        frequency = RecurrenceFrequency.WEEKLY,
                                        byWeekdays = setOf(RecurrenceWeekday.FR),
                                        count = 2,
                                    ),
                            )
                        }.getOrThrow()
                series.createdEventIds.forEach { createdEventIds += Uuid.parse(it) }
                val id = series.createdEventIds.first()
                client.runAs(member = BOARD) { service(call = it).updateEvent(id = id, input = input(consent = true)) }.getOrThrow()
                consentOf(id) shouldBe true
                consentOf(series.createdEventIds.last()) shouldBe false
            }
        }

        test("a plain member may not create an event with a consent") {
            switchOn()
            encounterApp {
                client
                    .runAs(
                        member = MEMBER,
                    ) { service(call = it).createEvent(input = input(consent = true)) }
                    .failure<ForbiddenException>()
            }
        }
    })
