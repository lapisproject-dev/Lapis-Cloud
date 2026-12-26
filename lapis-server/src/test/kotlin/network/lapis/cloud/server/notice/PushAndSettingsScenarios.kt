package network.lapis.cloud.server.notice

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.shouldBe
import kotlinx.datetime.LocalDateTime
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.MeetingRsvpTable
import network.lapis.cloud.server.db.generated.PushOutboxTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.push.PushDeviceLabel
import network.lapis.cloud.server.push.PushDeviceStore
import network.lapis.cloud.server.routes.MANIFEST_THEME_COLOR
import network.lapis.cloud.server.routes.manifestShortName
import network.lapis.cloud.server.routes.webManifestJson
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.RuleCommitteeFixture
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.server.testdb.TestDatabase
import network.lapis.cloud.shared.domain.MeetingRsvpAnswer
import network.lapis.cloud.shared.domain.NotificationCategory
import network.lapis.cloud.shared.domain.NotificationChannel
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.io.File
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.uuid.Uuid

/** V1.9.396 -- push categories and lifetime, the own settings, the meeting answers and the manifest, on H2 and PostgreSQL alike. */
abstract class PushAndSettingsScenarios(
    private val db: TestDatabase,
) : FunSpec({
        val fx = CommitteeSeatFixture()
        val meetings = RuleCommitteeFixture(fx)
        val box = SecretBox(ByteArray(SecretBox.KEY_SIZE_BYTES) { 7 })
        beforeSpec {
            db.activate()
        }
        beforeTest { db.assertActive() }
        afterSpec {
            transaction {
                NotificationSettingsCleanup.delete(fx.memberIds)
                fx.memberIds.forEach { PushDeviceStore.deleteForMemberInTx(it) }
                SessionTable.deleteWhere { SessionTable.memberId inList fx.memberIds }
                MeetingRsvpTable.deleteWhere { MeetingRsvpTable.memberId inList fx.memberIds }
            }
            meetings.cleanUp()
            fx.cleanUp()
            db.deactivate()
        }

        fun memberWithDevice(): Uuid {
            val member = fx.member()
            val session = SessionStore.sessionIdOf(SessionStore.createSession(member).rawToken)!!
            transaction {
                PushDeviceStore.registerInTx(
                    memberId = member,
                    sessionId = session,
                    channel = "WEB",
                    label = PushDeviceLabel.CHROMIUM,
                    token = "https://fcm.googleapis.com/fcm/send/${Uuid.random()}",
                    box = box,
                    now = DbClock.nowLocalDateTime(),
                )
            }
            return member
        }

        fun outbox() = transaction { PushOutboxTable.selectAll().toList() }

        fun clearOutbox() = transaction { PushDeviceStore.deleteAllOutboxInTx() }

        fun pushOff(
            member: Uuid,
            category: NotificationCategory,
        ) = transaction {
            NotificationSettings.setInTx(
                memberId = member,
                category = category,
                channel = NotificationChannel.PUSH,
                enabled = false,
                now = DbClock.nowLocalDateTime(),
            )
        }

        fun claim(at: LocalDateTime = DbClock.nowLocalDateTime()) = transaction { PushDeviceStore.claimInTx(now = at, limit = 10) }

        test("coalescing collects the categories in one row and keeps the longer lifetime") {
            clearOutbox()
            val member = memberWithDevice()
            val now = DbClock.nowLocalDateTime()
            transaction {
                PushDeviceStore.enqueueForMemberInTx(memberId = member, now = now)
                PushDeviceStore.enqueueForMemberInTx(
                    memberId = member,
                    now = now,
                    category = NotificationCategory.DECISIONS,
                    deliverUntil = now.plusNotice(1.hours),
                )
            }
            val row = outbox().single()
            row[PushOutboxTable.categories].toInt() shouldBe 3
            // A message has no own limit, so the merged row has none either.
            row[PushOutboxTable.deliverUntil] shouldBe null
        }

        test("delivery respects the switches at send time, the lifetime and the TTL bounds") {
            clearOutbox()
            val member = memberWithDevice()
            val now = DbClock.nowLocalDateTime()

            fun enqueue(until: LocalDateTime?) =
                transaction {
                    PushDeviceStore.enqueueForMemberInTx(
                        memberId = member,
                        now = now,
                        category = NotificationCategory.DECISIONS,
                        deliverUntil = until,
                    )
                }
            enqueue(now.plusNotice(2.hours))
            claim(now).single().ttlSeconds shouldBe 7200
            clearOutbox()
            enqueue(now.plusNotice(3.days))
            claim(now).single().ttlSeconds shouldBe 86_400
            clearOutbox()
            enqueue(now.minusNotice(1.hours))
            claim(now).shouldBeEmpty()
            pushOff(member = member, category = NotificationCategory.DECISIONS)
            enqueue(null)
            claim(now).shouldBeEmpty()
            outbox().shouldBeEmpty()
        }

        test("own settings default to on and are stored per category and channel") {
            val member = fx.member()
            transaction {
                NotificationSettings.isEnabled(
                    memberId = member,
                    category = NotificationCategory.APPOINTMENTS,
                    channel = NotificationChannel.MAIL,
                ) shouldBe true
            }
            pushOff(member = member, category = NotificationCategory.APPOINTMENTS)
            pushOff(member = member, category = NotificationCategory.APPOINTMENTS)
            transaction {
                NotificationSettings.stored(member) shouldBe
                    mapOf((NotificationCategory.APPOINTMENTS to NotificationChannel.PUSH) to false)
            }
        }

        test("a meeting answer is one row per member and can be withdrawn") {
            val committee = fx.committee()
            val member = fx.member()
            val meeting = meetings.meeting(committee = committee)
            val now = DbClock.nowLocalDateTime()
            transaction {
                MeetingRsvpStore.setInTx(meetingId = meeting, memberId = member, answer = MeetingRsvpAnswer.YES, now = now)
                MeetingRsvpStore.setInTx(meetingId = meeting, memberId = member, answer = MeetingRsvpAnswer.NO, now = now)
                MeetingRsvpStore.answersOf(meeting) shouldBe mapOf(member to MeetingRsvpAnswer.NO)
                MeetingRsvpStore.setInTx(meetingId = meeting, memberId = member, answer = null, now = now)
                MeetingRsvpStore.answersOf(meeting) shouldBe emptyMap()
            }
        }

        test("the manifest points at the application, cuts the short name by code points and uses the theme tokens") {
            val json = Json.parseToJsonElement(webManifestJson("Partei der Vernunft")).jsonObject
            json.getValue("start_url").jsonPrimitive.content shouldBe "/app"
            json.getValue("scope").jsonPrimitive.content shouldBe "/app"
            json.getValue("short_name").jsonPrimitive.content shouldBe "Partei der V"
            json.getValue("icons").jsonArray.size shouldBe 3
            manifestShortName("😀".repeat(20)) shouldBe "😀".repeat(12)
            val css =
                File("../lapis-client/src/jsMain/resources/theme.css")
                    .let { if (it.exists()) it else File("lapis-client/src/jsMain/resources/theme.css") }
                    .readText()
            Regex("""--lapis-accent:\s+(#\w+);""").find(css)!!.groupValues[1] shouldBe MANIFEST_THEME_COLOR
        }
    })
