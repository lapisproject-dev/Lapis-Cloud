package network.lapis.cloud.server.governance.session

import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.classic.spi.ThrowableProxy
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import network.lapis.cloud.server.db.generated.MeetingPreparationNoteTable
import network.lapis.cloud.server.security.canRecordForMeeting
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.server.testdb.installLaneGuards
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.CommitteeRole
import network.lapis.cloud.shared.domain.MeetingStatus
import network.lapis.cloud.shared.domain.PREPARATION_NOTE_MAX_LENGTH
import network.lapis.cloud.shared.rpc.BadRequestException
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.NotFoundException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.uuid.Uuid

/**
 * V1.9.387 -- the preparation notes of the chair and the minute taker, on H2 and on PostgreSQL: who may use them (ONLY those two, strictly), the
 * identical not-found for everybody else, role changes that take effect at once, the optimistic-concurrency answers, a race with exactly one
 * winner, the limits, the read-only state of a held Sitzung, and the absence of any audit entry or log line carrying the text.
 */
abstract class MeetingPreparationNoteScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = SessionFixture()
        beforeSpec { db.activate() }
        installLaneGuards(db = db, checkDeadlocks = true)
        afterSpec {
            fx.cleanup()
            db.deactivate()
        }

        fun expectNotFound(block: () -> Unit) {
            val failure = shouldThrow<NotFoundException> { block() }
            failure.message shouldBe MeetingSessionAccess.NOT_FOUND_MESSAGE
        }

        test("V198 runs a second time on the migrated schema without an error and without changing a row") {
            val s = fx.scene()
            val n = fx.noteOps()
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "bleibt")
            val text =
                MeetingPreparationNoteScenarios::class.java
                    .getResourceAsStream("/db/migration/V198__meeting_preparation_note.sql")!!
                    .bufferedReader()
                    .readText()
            val statements =
                text
                    .lines()
                    .filterNot { it.trim().startsWith("--") }
                    .joinToString("\n")
                    .split(";")
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            transaction { statements.forEach { exec(it) } }
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "bleibt"
        }

        test("the chair writes and reads; the minute taker reads the same text and writes too; a person who is both works as well") {
            val s = fx.scene()
            val n = fx.noteOps()
            val first = n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "Meine Vorbereitung")
            first.saved shouldBe true
            first.version shouldBe 1
            val seenByMinutes = n.list(current = s.minutes, meetingId = s.meetingId.toString())
            seenByMinutes.writable shouldBe true
            seenByMinutes.notes.single().body shouldBe "Meine Vorbereitung"
            seenByMinutes.notes.single().agendaItemId shouldBe s.agenda[0].toString()
            val second = n.write(s = s, who = s.minutes, itemIndex = 0, expectedVersion = 1, body = "Ergänzt vom Protokollführer")
            second.saved shouldBe true
            second.version shouldBe 2
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "Ergänzt vom Protokollführer"
            // one person in both roles
            val solo = fx.newMember(name = "MSX Solo")
            fx.seat(member = solo, committee = s.committee)
            val (soloMeeting, items) = fx.newMeeting(committee = s.committee, chair = solo, minuteTaker = solo, agenda = listOf("A"))
            n
                .save(
                    current = solo,
                    meetingId = soloMeeting.toString(),
                    agendaItemId = items[0].toString(),
                    expectedVersion = 0,
                    body = "allein",
                ).saved shouldBe
                true
            n
                .list(current = solo, meetingId = soloMeeting.toString())
                .notes
                .single()
                .body shouldBe "allein"
        }

        test(
            "everybody else gets the SAME not-found as for a random id -- list and save; an existing note changes nothing about the answer",
        ) {
            val s = fx.scene()
            val n = fx.noteOps()
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "GEHEIMNOTIZ")
            val other = fx.scene(peers = 1)
            val admin = fx.newMember(name = "MSX Admin", role = AccountRole.ADMIN)
            val board = fx.newMember(name = "MSX Vorstand", role = AccountRole.BOARD)
            val deputy = fx.newMember(name = "MSX Vertretung")
            val secretary = fx.newMember(name = "MSX Schriftfuehrung")
            val nobody = fx.newMember(name = "MSX Fremd")
            fx.seat(member = deputy, committee = s.committee, role = CommitteeRole.DEPUTY_CHAIR)
            fx.seat(member = secretary, committee = s.committee, role = CommitteeRole.SECRETARY)
            // the committee's own CHAIR office (lead of the SCENE is chair of the Sitzung; this is a second office holder who is not)
            val officeChair = fx.newMember(name = "MSX Amtsvorsitz")
            fx.seat(member = officeChair, committee = s.committee, role = CommitteeRole.CHAIR)
            val denied =
                listOf(s.participant, s.peers[0], other.lead, other.minutes, admin, board, deputy, secretary, officeChair, nobody)
            // precondition: the people who ARE office holders would pass the general recording predicate (so the test is meaningful)
            transaction { listOf(admin, board, deputy, secretary, officeChair).all { it.canRecordForMeeting(s.committee) } shouldBe true }
            denied.forEach { who ->
                expectNotFound { n.list(current = who, meetingId = s.meetingId.toString()) }
                expectNotFound { n.write(s = s, who = who, itemIndex = 0, expectedVersion = 1, body = "Einbruch") }
                expectNotFound { n.write(s = s, who = who, itemIndex = 0, expectedVersion = 0, body = "Einbruch") }
            }
            // identical for a meeting that has no note at all, and for a random meeting id
            val (emptyMeeting, emptyItems) =
                fx.newMeeting(
                    committee = s.committee,
                    chair = s.lead,
                    minuteTaker = s.minutes,
                    agenda = listOf("X"),
                )
            denied.forEach { who ->
                expectNotFound { n.list(current = who, meetingId = emptyMeeting.toString()) }
                expectNotFound {
                    n.save(
                        current = who,
                        meetingId = emptyMeeting.toString(),
                        agendaItemId = emptyItems[0].toString(),
                        expectedVersion = 0,
                        body = "x",
                    )
                }
            }
            expectNotFound { n.list(current = s.lead, meetingId = Uuid.random().toString()) }
            expectNotFound { n.list(current = s.lead, meetingId = "kein-uuid") }
            expectNotFound {
                n.save(
                    current = s.lead,
                    meetingId = "kein-uuid",
                    agendaItemId = s.agenda[0].toString(),
                    expectedVersion = 0,
                    body = "x",
                )
            }
            expectNotFound {
                n.save(
                    current = s.lead,
                    meetingId = s.meetingId.toString(),
                    agendaItemId = "kein-uuid",
                    expectedVersion = 0,
                    body = "x",
                )
            }
            // an unknown agenda item and an item of ANOTHER Sitzung (cross reference) are as unknown as a random id
            expectNotFound {
                n.save(
                    current = s.lead,
                    meetingId = s.meetingId.toString(),
                    agendaItemId = Uuid.random().toString(),
                    expectedVersion = 0,
                    body = "x",
                )
            }
            expectNotFound {
                n.save(
                    current = s.lead,
                    meetingId = s.meetingId.toString(),
                    agendaItemId = emptyItems[0].toString(),
                    expectedVersion = 0,
                    body = "x",
                )
            }
            expectNotFound {
                n.save(
                    current = s.lead,
                    meetingId = s.meetingId.toString(),
                    agendaItemId = other.agenda[0].toString(),
                    expectedVersion = 0,
                    body = "x",
                )
            }
            // the note is untouched by every refused attempt
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "GEHEIMNOTIZ"
        }

        test("a Sitzung without chair and minute taker is usable by nobody -- not even an administrator") {
            val s = fx.scene()
            val n = fx.noteOps()
            val admin = fx.newMember(name = "MSX Admin2", role = AccountRole.ADMIN)
            val (meetingId, items) = fx.newMeeting(committee = s.committee, chair = null, minuteTaker = null, agenda = listOf("A"))
            listOf(admin, s.lead, s.minutes, s.participant).forEach { who ->
                expectNotFound { n.list(current = who, meetingId = meetingId.toString()) }
                expectNotFound {
                    n.save(
                        current = who,
                        meetingId = meetingId.toString(),
                        agendaItemId = items[0].toString(),
                        expectedVersion = 0,
                        body = "x",
                    )
                }
            }
        }

        test("the conference state tells exactly the chair and the minute taker, whether a note exists or not") {
            val s = fx.scene()
            val n = fx.noteOps()
            val admin = fx.newMember(name = "MSX Admin3", role = AccountRole.ADMIN)

            fun flag(who: network.lapis.cloud.server.security.CurrentMember) =
                runBlocking { s.ops.getState(current = who, roomId = s.roomId) }!!.canUsePreparationNotes
            val expectations = listOf(s.lead to true, s.minutes to true, s.participant to false, s.peers[0] to false, admin to false)
            expectations.forEach { (who, expected) ->
                flag(who) shouldBe expected
            }
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "da")
            listOf(s.lead to true, s.minutes to true, s.participant to false, admin to false).forEach { (who, expected) ->
                flag(who) shouldBe expected
            }
        }

        test("a change of the chair or the minute taker takes effect at once; a deleted person leaves nobody with access") {
            val s = fx.scene()
            val n = fx.noteOps()
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "vom alten Vorsitz")
            val successor = fx.newMember(name = "MSX Nachfolge")
            fx.seat(member = successor, committee = s.committee)
            setChair(meetingId = s.meetingId, chair = successor.memberId)
            expectNotFound { n.list(current = s.lead, meetingId = s.meetingId.toString()) }
            expectNotFound { n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "weiter") }
            n
                .list(current = successor, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "vom alten Vorsitz"
            n.list(current = s.minutes, meetingId = s.meetingId.toString()).notes.size shouldBe 1
            // the minute taker changes
            val newTaker = fx.newMember(name = "MSX Neuer Protokollfuehrer")
            fx.seat(member = newTaker, committee = s.committee)
            setMinuteTaker(meetingId = s.meetingId, taker = newTaker.memberId)
            expectNotFound { n.list(current = s.minutes, meetingId = s.meetingId.toString()) }
            n.list(current = newTaker, meetingId = s.meetingId.toString()).notes.size shouldBe 1
            // both cleared (what the erasure of a member does)
            setChair(meetingId = s.meetingId, chair = null)
            setMinuteTaker(meetingId = s.meetingId, taker = null)
            listOf(successor, newTaker, s.lead, s.minutes).forEach { who ->
                expectNotFound { n.list(current = who, meetingId = s.meetingId.toString()) }
            }
        }

        test(
            "optimistic concurrency: stale versions are answers carrying the newer text; empty text deletes; unchanged text keeps the version",
        ) {
            val s = fx.scene()
            val n = fx.noteOps()
            // no note: only version 0 is current
            val stale = n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 3, body = "x")
            stale.saved shouldBe false
            stale.version shouldBe 0
            stale.currentBody shouldBe ""
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "").saved shouldBe true
            noteRowCount(s.meetingId) shouldBe 0
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "eins").version shouldBe 1
            val lost = n.write(s = s, who = s.minutes, itemIndex = 0, expectedVersion = 0, body = "zwei")
            lost.saved shouldBe false
            lost.version shouldBe 1
            lost.currentBody shouldBe "eins"
            (lost.currentUpdatedAt != null) shouldBe true
            // the own text is saved again on purpose against the newer version
            n.write(s = s, who = s.minutes, itemIndex = 0, expectedVersion = lost.version, body = "zwei").version shouldBe 2
            // unchanged text: no new version
            n.write(s = s, who = s.minutes, itemIndex = 0, expectedVersion = 2, body = "zwei").version shouldBe 2
            // wrong version for an existing note
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "drei").saved shouldBe false
            // an empty text with the right version deletes the row; a stale delete is refused
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "").saved shouldBe false
            noteRowCount(s.meetingId) shouldBe 1
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 2, body = "").let { it.saved to it.version } shouldBe (true to 0L)
            noteRowCount(s.meetingId) shouldBe 0
            // control characters are filtered like in the Protokoll text
            n.write(s = s, who = s.lead, itemIndex = 1, expectedVersion = 0, body = "a\u0000b\r\nc").saved shouldBe true
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .body shouldBe "ab\nc"
        }

        test("two simultaneous first saves of the same item have exactly one winner; two saves of one version too") {
            val s = fx.scene()
            val n = fx.noteOps()

            fun race(
                version: Long,
                texts: List<String>,
            ): List<network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto> {
                val barrier = CyclicBarrier(texts.size)
                val pool = Executors.newFixedThreadPool(texts.size)
                try {
                    val who = listOf(s.lead, s.minutes)
                    return texts
                        .mapIndexed { index, text ->
                            pool.submit<network.lapis.cloud.shared.domain.PreparationNoteSaveResultDto> {
                                barrier.await(30, TimeUnit.SECONDS)
                                n.write(s = s, who = who[index % 2], itemIndex = 0, expectedVersion = version, body = text)
                            }
                        }.map { it.get(60, TimeUnit.SECONDS) }
                } finally {
                    pool.shutdownNow()
                }
            }

            val first = race(version = 0, texts = listOf("Lead", "Minutes"))
            first.count { it.saved } shouldBe 1
            val loser = first.single { !it.saved }
            loser.version shouldBe 1
            loser.currentBody shouldBe
                n
                    .list(current = s.lead, meetingId = s.meetingId.toString())
                    .notes
                    .single()
                    .body
            noteRowCount(s.meetingId) shouldBe 1
            val second = race(version = 1, texts = listOf("Lead2", "Minutes2"))
            second.count { it.saved } shouldBe 1
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .version shouldBe 2
        }

        test(
            "limits: 8000 characters pass (multi-byte and emoji included), 8001 are refused, a huge raw string before any work, negative version",
        ) {
            val s = fx.scene()
            val n = fx.noteOps()
            val max = PREPARATION_NOTE_MAX_LENGTH
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "ä".repeat(max)).saved shouldBe true
            n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "\uD83D\uDE00".repeat(max / 2)).saved shouldBe true
            shouldThrow<BadRequestException> {
                n.write(
                    s = s,
                    who = s.lead,
                    itemIndex = 0,
                    expectedVersion = 2,
                    body = "ä".repeat(max + 1),
                )
            }
            shouldThrow<BadRequestException> {
                n.write(
                    s = s,
                    who = s.lead,
                    itemIndex = 0,
                    expectedVersion = 2,
                    body = "x".repeat(max * 4 + 1),
                )
            }
            shouldThrow<BadRequestException> { n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = -1, body = "x") }
            n
                .list(current = s.lead, meetingId = s.meetingId.toString())
                .notes
                .single()
                .version shouldBe 2
        }

        test("a held or cancelled Sitzung is read-only: reading works, writing is a conflict, nothing changes") {
            listOf(MeetingStatus.HELD, MeetingStatus.CANCELLED).forEach { status ->
                val s = fx.scene()
                val n = fx.noteOps()
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "vorher").saved shouldBe true
                fx.setStatus(meetingId = s.meetingId, status = status)
                val view = n.list(current = s.minutes, meetingId = s.meetingId.toString())
                view.writable shouldBe false
                view.notes.single().body shouldBe "vorher"
                shouldThrow<ConflictException> { n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "nachher") }
                shouldThrow<ConflictException> { n.write(s = s, who = s.lead, itemIndex = 1, expectedVersion = 0, body = "neu") }
                shouldThrow<ConflictException> { n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "") }
                n
                    .list(current = s.lead, meetingId = s.meetingId.toString())
                    .notes
                    .single()
                    .body shouldBe "vorher"
            }
        }

        test("the rate limit is per actor and refuses the call over the limit") {
            val s = fx.scene()
            val limited = MeetingPreparationNoteOperations(readLimiter = smallLimiter(2), writeLimiter = smallLimiter(2))
            limited.list(current = s.lead, meetingId = s.meetingId.toString())
            limited.list(current = s.lead, meetingId = s.meetingId.toString())
            shouldThrow<ConflictException> { limited.list(current = s.lead, meetingId = s.meetingId.toString()) }
            // another actor has a bucket of his own, a random meeting id does not give a fresh bucket
            limited.list(current = s.minutes, meetingId = s.meetingId.toString())
            repeat(2) { shouldThrow<NotFoundException> { limited.list(current = s.participant, meetingId = Uuid.random().toString()) } }
            shouldThrow<ConflictException> { limited.list(current = s.participant, meetingId = Uuid.random().toString()) }
            limited.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "a")
            limited.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "b")
            shouldThrow<ConflictException> { limited.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 2, body = "c") }
        }

        test("no audit entry, and no log line, exception message or DTO text carries the note text or its length") {
            val s = fx.scene()
            val n = fx.noteOps()
            val marker = "CANARYnote" + Uuid.random().toString().take(8)
            val auditBefore = auditCount(s.meetingId)
            val leadBefore = totalAuditCountOf(s.lead.memberId)
            val minutesBefore = totalAuditCountOf(s.minutes.memberId)
            val root = org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME) as Logger
            val appender = ListAppender<ILoggingEvent>().also { it.start() }
            root.addAppender(appender)
            val seen = mutableListOf<String>()
            try {
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = marker).saved shouldBe true
                n
                    .write(
                        s = s,
                        who = s.minutes,
                        itemIndex = 0,
                        expectedVersion = 0,
                        body = "$marker-2",
                    ).also { seen += Json.encodeToString(it) }
                n.write(s = s, who = s.minutes, itemIndex = 0, expectedVersion = 1, body = "$marker-3").saved shouldBe true
                runCatching {
                    n.write(
                        s = s,
                        who = s.lead,
                        itemIndex = 0,
                        expectedVersion = 2,
                        body = marker.repeat(1000),
                    )
                }.exceptionOrNull()?.let {
                    seen +=
                        it.message.orEmpty()
                }
                runCatching {
                    n.write(
                        s = s,
                        who = s.participant,
                        itemIndex = 0,
                        expectedVersion = 2,
                        body = marker,
                    )
                }.exceptionOrNull()?.let {
                    seen +=
                        it.message.orEmpty()
                }
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 2, body = "").saved shouldBe true
                seen += Json.encodeToString(n.list(current = s.lead, meetingId = s.meetingId.toString()))
            } finally {
                root.detachAppender(appender)
            }
            appender.list.forEach { event ->
                event.formattedMessage shouldNotContain marker
                (event.throwableProxy as? ThrowableProxy)?.throwable?.let { t ->
                    generateSequence(t) { it.cause }.forEach { cause -> (cause.message ?: "") shouldNotContain marker }
                }
            }
            // the DTO of a lost race carries the other text on purpose (it is the caller's own colleague); nothing else may carry the text
            seen.filter { it.contains(marker) }.size shouldBe 1
            auditCount(s.meetingId) shouldBe auditBefore
            totalAuditCountOf(s.lead.memberId) shouldBe leadBefore
            totalAuditCountOf(s.minutes.memberId) shouldBe minutesBefore
        }

        test(
            "the note is nowhere in the Protokoll: draft, preview hash, finalised version and archived PDF are the same with and without it",
        ) {
            val s = fx.scene()
            val storage = newStorageRoot()
            try {
                val f = fx.finalOps(storage)
                val n = fx.noteOps()
                val marker = "CANARYprot" + Uuid.random().toString().take(8)
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = marker).saved shouldBe true
                n.write(s = s, who = s.lead, itemIndex = 1, expectedVersion = 0, body = "$marker zweiter Punkt").saved shouldBe true
                val hashWith = s.openAndWrite(final = f)
                val draftWith = Json.encodeToString(fx.protocolOps().get(current = s.lead, meetingId = s.meetingId.toString()))
                draftWith shouldNotContain marker
                // delete the notes: the preview hash must be exactly the same
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 1, body = "").saved shouldBe true
                n.write(s = s, who = s.lead, itemIndex = 1, expectedVersion = 1, body = "").saved shouldBe true
                val hashWithout = f.preview(current = s.lead, meetingId = s.meetingId.toString()).contentSha256
                hashWithout shouldBe hashWith
                // put them back and finalise: the stored version and the archived files never contain the marker
                n.write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = marker).saved shouldBe true
                val result = s.finaliseAs(final = f, who = s.lead)
                Json.encodeToString(result) shouldNotContain marker
                versionRows(s.meetingId).forEach { row -> row.toString() shouldNotContain marker }
                storage
                    .walkTopDown()
                    .filter { it.isFile }
                    .forEach { file -> String(file.readBytes(), Charsets.ISO_8859_1) shouldNotContain marker }
                n
                    .list(current = s.lead, meetingId = s.meetingId.toString())
                    .notes
                    .single()
                    .body shouldBe marker
            } finally {
                storage.deleteRecursively()
            }
        }

        test("the table constraints hold on the real engine: one note per item, version >= 1, body never empty") {
            val s = fx.scene()
            fx.noteOps().write(s = s, who = s.lead, itemIndex = 0, expectedVersion = 0, body = "x")
            val now = kotlinx.datetime.LocalDateTime(2030, 1, 1, 0, 0)

            fun insert(
                body: String,
                version: Long,
                item: Uuid = s.agenda[0],
            ) = transaction {
                runCatching {
                    MeetingPreparationNoteTable.insert {
                        it[id] = Uuid.random()
                        it[meetingId] = s.meetingId
                        it[agendaItemId] = item
                        it[MeetingPreparationNoteTable.body] = body
                        it[MeetingPreparationNoteTable.version] = version
                        it[lastAuthorMemberId] = null
                        it[createdAt] = now
                        it[updatedAt] = now
                    }
                }.isSuccess.also { if (!it) rollback() }
            }
            insert(body = "doppelt", version = 1) shouldBe false
            insert(body = "", version = 1, item = s.agenda[1]) shouldBe false
            insert(body = "ok", version = 0, item = s.agenda[1]) shouldBe false
            transaction {
                MeetingPreparationNoteTable.selectAll().where { MeetingPreparationNoteTable.meetingId eq s.meetingId }.count()
            } shouldBe 1
        }
    })
