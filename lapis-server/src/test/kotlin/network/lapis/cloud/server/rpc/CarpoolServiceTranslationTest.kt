package network.lapis.cloud.server.rpc

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.datetime.DatePeriod
import kotlinx.datetime.plus
import network.lapis.cloud.server.carpool.CarpoolDeps
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.CarpoolPostingTable
import network.lapis.cloud.server.db.generated.ContentTranslationTable
import network.lapis.cloud.server.translation.ContentTranslationStore
import network.lapis.cloud.server.translation.OrganizationTranslationSwitch
import network.lapis.cloud.server.translation.ScriptedLlm
import network.lapis.cloud.server.translation.TranslatableContentType
import network.lapis.cloud.server.translation.TranslationService
import network.lapis.cloud.server.translation.config.TranslateConfig
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.AuditEntityType
import network.lapis.cloud.shared.domain.CarpoolPostingInput
import network.lapis.cloud.shared.domain.CarpoolPostingType
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.347 (T6) -- the three RPC methods and the hooks of update/delete, against H2 and a scripted model. */
class CarpoolServiceTranslationTest :
    FunSpec({
        val data = CarpoolTestData()
        val services = mutableListOf<TranslationService>()

        beforeSpec { DatabaseConfig.connect() }
        afterTest {
            services.forEach { it.close() }
            services.clear()
            transaction {
                ContentTranslationStore.deleteForContents(type = TranslatableContentType.CARPOOL, ids = data.postingIds.toList())
                OrganizationTranslationSwitch.set(false)
                OrganizationTranslationSwitch.setCarpool(false)
            }
            data.cleanUp()
        }

        fun switches(
            main: Boolean = true,
            carpool: Boolean = true,
        ) = transaction {
            OrganizationTranslationSwitch.set(main)
            OrganizationTranslationSwitch.setCarpool(carpool)
        }

        fun deps(llm: ScriptedLlm? = ScriptedLlm()): CarpoolDeps {
            val service =
                TranslationService(config = TranslateConfig.operationalForTest(waitTimeoutMs = 20_000), llm = llm).also { services += it }
            return CarpoolDeps(translation = service)
        }

        fun rows(id: Uuid): Long =
            transaction { ContentTranslationTable.selectAll().where { ContentTranslationTable.contentId eq id }.count() }

        fun audits(id: Uuid) =
            transaction {
                AuditLogEntryTable
                    .selectAll()
                    .where {
                        (AuditLogEntryTable.entityType eq AuditEntityType.CARPOOL_TRANSLATION_CONSENT) and
                            (AuditLogEntryTable.entityId eq id)
                    }.map { it[AuditLogEntryTable.afterSnapshot] }
            }

        fun storedConsent(id: Uuid) =
            transaction {
                CarpoolPostingTable.selectAll().where { CarpoolPostingTable.id eq id }.single()[CarpoolPostingTable.translationConsent]
            }

        test("only the author can set the consent; a foreign trip (also for an admin) is the constant not-found answer") {
            switches()
            carpoolTestApplication(deps = deps()) {
                val author = data.member(label = "c-author")
                val other = data.member(label = "c-other")
                val admin = data.member(label = "c-admin", role = AccountRole.ADMIN)
                val id = data.posting(author = author)
                attempt(
                    member = other,
                ) {
                    setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true)
                }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                attempt(
                    member = admin,
                ) {
                    setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true)
                }.exceptionOrNull().shouldBeInstanceOf<NotFoundException>()
                storedConsent(id) shouldBe false
                call(
                    member = author,
                ) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true) }.translationConsent shouldBe
                    true
                storedConsent(id) shouldBe true
            }
        }

        test("a consent needs the translation to be available, a withdrawal always works and deletes the stored translations") {
            carpoolTestApplication(deps = deps()) {
                val author = data.member(label = "c2-author")
                val viewer = data.member(label = "c2-viewer")
                val id = data.posting(author = author, notes = "Abfahrt 18:30")
                // both switches off: a consent is refused, nothing changes
                attempt(
                    member = author,
                ) {
                    setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true)
                }.exceptionOrNull().shouldBeInstanceOf<ConflictException>()
                switches(main = true, carpool = false)
                attempt(
                    member = author,
                ) {
                    setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true)
                }.exceptionOrNull().shouldBeInstanceOf<ConflictException>()
                switches()
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true) }
                call(
                    member = viewer,
                ) { listPostingsInLanguage(type = null, lang = "en") }.single { it.id == id.toString() }.notesTranslated shouldBe
                    "EN: Abfahrt 18:30"
                rows(id) shouldBe 1
                // switch off again: withdrawal is still allowed and removes the rows in the same step
                switches(main = false, carpool = false)
                call(
                    member = author,
                ) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = false) }.translationConsent shouldBe
                    false
                rows(id) shouldBe 0
            }
        }

        test("an unchanged consent writes no audit entry, a change writes one without any text; the audit holds the new state only") {
            switches()
            carpoolTestApplication(deps = deps()) {
                val author = data.member(label = "c3-author")
                val id = data.posting(author = author, notes = "Geheime Notiz 12.12.", fromPlace = "Geheimort")
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = false) }
                audits(id) shouldHaveSize 0
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true) }
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = true) }
                audits(id) shouldBe listOf("{\"translationConsent\":true}")
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = id.toString(), consent = false) }
                audits(id) shouldHaveSize 2
            }
        }

        test("a guest and a friend are refused by all three methods") {
            switches()
            carpoolTestApplication(deps = deps()) {
                val author = data.member(label = "c4-author")
                val guest = data.member(label = "c4-guest", status = MemberStatus.GUEST)
                val friend = data.member(label = "c4-friend", status = MemberStatus.FRIEND)
                val id = data.posting(author = author, notes = "Nur für Mitglieder")
                listOf(guest, friend).forEach { member ->
                    attempt(member = member) { carpoolTranslationAvailable() }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                    attempt(
                        member = member,
                    ) {
                        setCarpoolPostingTranslationConsent(
                            postingId = id.toString(),
                            consent = false,
                        )
                    }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                    attempt(
                        member = member,
                    ) { listPostingsInLanguage(type = null, lang = "en") }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
                    // the plain feed gives them the trip but NEVER the note
                    call(member = member) { listPostings(null) }.single { it.id == id.toString() }.let {
                        it.notes shouldBe null
                        it.notesTranslated shouldBe null
                    }
                }
            }
        }

        test("availability needs the operator's service and both switches") {
            carpoolTestApplication(deps = deps()) {
                val member = data.member(label = "c5-member")
                call(member = member) { carpoolTranslationAvailable() } shouldBe false
                switches(main = true, carpool = false)
                call(member = member) { carpoolTranslationAvailable() } shouldBe false
                switches(main = false, carpool = true)
                call(member = member) { carpoolTranslationAvailable() } shouldBe false
                switches()
                call(member = member) { carpoolTranslationAvailable() } shouldBe true
            }
            carpoolTestApplication(deps = deps(llm = null)) {
                val member = data.member(label = "c5-member-b")
                call(member = member) { carpoolTranslationAvailable() } shouldBe false
            }
            carpoolTestApplication(deps = CarpoolDeps()) {
                val member = data.member(label = "c5-member-c")
                call(member = member) { carpoolTranslationAvailable() } shouldBe false
            }
        }

        test(
            "the list in a language: the original stays in notes, the translation is marked, the author sees none, an unknown language none",
        ) {
            switches()
            val llm = ScriptedLlm()
            carpoolTestApplication(deps = deps(llm)) {
                val author = data.member(label = "c6-author", displayName = "Autor Sechs")
                val viewer = data.member(label = "c6-viewer")
                val consented = data.posting(author = author, notes = "Abfahrt 18:30 Uhr", meetingNote = "Treffpunkt Hbf")
                val notConsented = data.posting(author = author, notes = "Ohne Einwilligung")
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = consented.toString(), consent = true) }

                val seen = call(member = viewer) { listPostingsInLanguage(type = null, lang = "en") }
                val translated = seen.single { it.id == consented.toString() }
                translated.notes shouldBe "Abfahrt 18:30 Uhr"
                translated.notesTranslated shouldBe "EN: Abfahrt 18:30 Uhr"
                translated.notesMachineTranslated shouldBe true
                translated.notesSourceLang shouldBe "de"
                translated.notesTargetLang shouldBe "en"
                translated.translationConsent shouldBe false // only the author sees the flag
                translated.meetingNote shouldBe null // never translated, never even delivered to a non-participant
                seen.single { it.id == notConsented.toString() }.notesTranslated shouldBe null
                seen.single { it.id == notConsented.toString() }.notesMachineTranslated shouldBe false
                llm.callCount shouldBe 1

                val own =
                    call(
                        member = author,
                    ) { listPostingsInLanguage(type = null, lang = "en") }.single { it.id == consented.toString() }
                own.notesTranslated shouldBe null
                own.translationConsent shouldBe true
                llm.requests
                    .single()
                    .userContent
                    .contains("Treffpunkt") shouldBe false

                listOf("xx", "", "en-US", "EN", "de").forEach { lang ->
                    call(member = viewer) { listPostingsInLanguage(type = null, lang = lang) }.all { it.notesTranslated == null } shouldBe
                        true
                }
                llm.callCount shouldBe 1
                call(member = author) { listMyPostings() }.all { it.notesTranslated == null } shouldBe true
            }
        }

        test("an edit of the note drops the translation under the trip lock and keeps the consent; a delete drops it with the trip") {
            switches()
            carpoolTestApplication(deps = deps()) {
                val author = data.member(label = "c7-author")
                val viewer = data.member(label = "c7-viewer")
                val date = data.today().plus(DatePeriod(days = 5))
                val created =
                    call(member = author) {
                        createPosting(
                            CarpoolPostingInput(
                                type = CarpoolPostingType.OFFER,
                                fromPlace = "Braunschweig",
                                toPlace = "Hannover",
                                departureDate = date,
                                departureTime = null,
                                seatsOffered = 2,
                                notes = "Erste Notiz",
                            ),
                        )
                    }
                created.translationConsent shouldBe false // a new trip never starts with a consent
                val id = Uuid.parse(created.id)
                data.postingIds += id
                call(member = author) { setCarpoolPostingTranslationConsent(postingId = created.id, consent = true) }
                call(
                    member = viewer,
                ) { listPostingsInLanguage(type = null, lang = "en") }.single { it.id == created.id }.notesTranslated shouldBe
                    "EN: Erste Notiz"
                rows(id) shouldBe 1

                val edited =
                    call(member = author) {
                        updatePosting(
                            id = created.id,
                            input =
                                CarpoolPostingInput(
                                    type = CarpoolPostingType.OFFER,
                                    fromPlace = "Braunschweig",
                                    toPlace = "Hannover",
                                    departureDate = date,
                                    departureTime = null,
                                    seatsOffered = 2,
                                    notes = "Zweite Notiz",
                                ),
                        )
                    }
                edited.translationConsent shouldBe true
                rows(id) shouldBe 0
                call(
                    member = viewer,
                ) { listPostingsInLanguage(type = null, lang = "en") }.single { it.id == created.id }.notesTranslated shouldBe
                    "EN: Zweite Notiz"
                rows(id) shouldBe 1

                call(member = author) { deletePosting(created.id) }
                rows(id) shouldBe 0
                transaction { CarpoolPostingTable.selectAll().where { CarpoolPostingTable.id inList listOf(id) }.count() } shouldBe 0
            }
        }
    })
