package network.lapis.cloud.server.push

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.server.application.ApplicationCall
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.generated.AuditLogEntryTable
import network.lapis.cloud.server.db.generated.MemberTable
import network.lapis.cloud.server.encounter.NO_PULPIT_RECORDING
import network.lapis.cloud.server.federation.FederationInboxRateLimiter
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.rpc.OrganizationSettingsService
import network.lapis.cloud.server.security.CurrentMember
import network.lapis.cloud.server.security.SessionStore
import network.lapis.cloud.shared.domain.AccountRole
import network.lapis.cloud.shared.domain.MemberStatus
import network.lapis.cloud.shared.rpc.ConflictException
import network.lapis.cloud.shared.rpc.ForbiddenException
import network.lapis.cloud.shared.rpc.PushDeviceRejectedException
import network.lapis.cloud.shared.rpc.RateLimitedException
import network.lapis.cloud.shared.rpc.UnauthenticatedException
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import kotlin.time.Duration.Companion.minutes

/** Runs [action] inside a real Ktor call that carries either a session token or the test-only member header. */
private suspend fun <T> inCall(
    token: String? = null,
    member: String? = null,
    action: suspend (ApplicationCall) -> T,
): Result<T> {
    var result: Result<T>? = null
    testApplication {
        application {
            routing {
                get("/test/run") {
                    result = runCatching { action(call) }
                    call.respondText("ok")
                }
            }
        }
        client.get("/test/run") {
            if (token != null) header("Authorization", "Bearer $token")
            if (member != null) header("X-Member-Id", member)
        }
    }
    return result!!
}

class PushServiceTest :
    FunSpec({
        val fx = PushFixture()
        val vapid = TestVapid()
        val config = PushConfig(vapid = vapid.keys, subject = "mailto:admin@example.org", fcm = null)

        beforeSpec { DatabaseConfig.connect() }
        afterSpec { fx.cleanUp() }
        beforeTest { fx.setPushEnabled(true) }

        fun service(
            call: ApplicationCall,
            pushConfig: PushConfig? = config,
            limiter: FederationInboxRateLimiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes),
            networkCheck: PushNetworkCheck = ALLOWING_NETWORK_CHECK,
        ) = PushService(call = call, config = pushConfig, secretBox = fx.box, registerLimiter = limiter, networkCheck = networkCheck)

        test("register, list and remove with a real session; the endpoint is never returned") {
            val member = fx.member()
            val token = fx.token(member)
            val endpoint = testEndpoint()
            val device =
                inCall(
                    token = token,
                ) { service(it).registerWebPushDevice(endpoint = endpoint, p256dh = TEST_P256DH, auth = TEST_AUTH) }.getOrThrow()
            device.label shouldBe "CHROMIUM"
            device.isThisSession shouldBe true
            device.endpointHash shouldBe PushDeviceStore.tokenHash(endpoint)
            device.toString().contains(endpoint) shouldBe false
            // idempotent
            inCall(token = token) {
                service(it).registerWebPushDevice(endpoint = endpoint, p256dh = TEST_P256DH, auth = TEST_AUTH)
            }.getOrThrow().id shouldBe
                device.id
            val other = fx.token(member)
            inCall(token = other) { service(it).listOwnPushDevices() }.getOrThrow().single().isThisSession shouldBe false

            // a foreign, unknown or malformed id is answered like a success and removes nothing
            val stranger = fx.member()
            listOf(
                device.id,
                kotlin.uuid.Uuid
                    .random()
                    .toString(),
                "nonsense",
            ).forEach { id ->
                inCall(token = fx.token(stranger)) { service(it).removePushDevice(id) }.getOrThrow()
            }
            fx.deviceCount(member) shouldBe 1
            inCall(token = token) { service(it).removePushDevice(device.id) }.getOrThrow()
            fx.deviceCount(member) shouldBe 0
        }

        test("registration needs a real session, an organization membership and push being available") {
            val member = fx.member()

            suspend fun register(
                token: String? = null,
                header: String? = null,
                pushConfig: PushConfig? = config,
            ) = inCall(token = token, member = header) {
                service(
                    it,
                    pushConfig = pushConfig,
                ).registerWebPushDevice(endpoint = testEndpoint(), p256dh = TEST_P256DH, auth = TEST_AUTH)
            }.exceptionOrNull()

            register(header = member.toString()).shouldBeInstanceOf<UnauthenticatedException>()
            register().shouldBeInstanceOf<UnauthenticatedException>()
            register(token = fx.token(member), pushConfig = null).shouldBeInstanceOf<ConflictException>()
            fx.setPushEnabled(false)
            register(token = fx.token(member)).shouldBeInstanceOf<ConflictException>()
            fx.setPushEnabled(true)
            val token = fx.token(member)
            transaction { MemberTable.update({ MemberTable.id eq member }) { it[status] = MemberStatus.WITHDRAWN } }
            register(token = token).shouldBeInstanceOf<ForbiddenException>()
            fx.deviceCount(member) shouldBe 0
        }

        test("bad endpoints, bad keys and inward addresses get the same refusal; the rate limit bites") {
            val member = fx.member()
            val token = fx.token(member)

            suspend fun refusal(
                endpoint: String = testEndpoint(),
                p256dh: String = TEST_P256DH,
                auth: String = TEST_AUTH,
                check: PushNetworkCheck = ALLOWING_NETWORK_CHECK,
            ) = inCall(token = token) {
                service(it, networkCheck = check).registerWebPushDevice(endpoint = endpoint, p256dh = p256dh, auth = auth)
            }.exceptionOrNull()

            val refusals =
                listOf(
                    refusal(endpoint = "https://evil.example/x"),
                    refusal(p256dh = "abc"),
                    refusal(auth = "abc"),
                    refusal(check = { null }),
                )
            refusals.forEach { it.shouldBeInstanceOf<PushDeviceRejectedException>() }
            refusals.map { it!!.message }.toSet() shouldHaveSize 1
            fx.deviceCount(member) shouldBe 0

            val limiter = FederationInboxRateLimiter(maxRequests = 10, window = 1.minutes)
            repeat(10) {
                inCall(token = token) {
                    service(it, limiter = limiter).registerWebPushDevice(endpoint = testEndpoint(), p256dh = TEST_P256DH, auth = TEST_AUTH)
                }.getOrThrow()
            }
            inCall(token = token) {
                service(it, limiter = limiter).registerWebPushDevice(endpoint = testEndpoint(), p256dh = TEST_P256DH, auth = TEST_AUTH)
            }.exceptionOrNull()
                .shouldBeInstanceOf<RateLimitedException>()
        }

        test("getPushConfig: available only with operator config, switch and membership; hasDevices always") {
            val member = fx.member()
            val token = fx.token(member)

            suspend fun state(pushConfig: PushConfig? = config) =
                inCall(token = token) { service(it, pushConfig = pushConfig).getPushConfig() }.getOrThrow()

            state().let {
                it.available shouldBe true
                it.vapidPublicKey shouldBe vapid.publicB64
                it.hasDevices shouldBe false
            }
            fx.device(memberId = member)
            state(pushConfig = null).let {
                it.available shouldBe false
                it.vapidPublicKey.shouldBeNull()
                it.hasDevices shouldBe true
            }
            fx.setPushEnabled(false)
            state().available shouldBe false
            fx.setPushEnabled(true)
            transaction { MemberTable.update({ MemberTable.id eq member }) { it[status] = MemberStatus.WITHDRAWN } }
            state().available shouldBe false
            val own = inCall(token = token) { service(it).listOwnPushDevices() }.getOrThrow()
            own shouldHaveSize 1
            inCall(token = token) { service(it).removePushDevice(own.single().id) }.getOrThrow()
            fx.deviceCount(member) shouldBe 0
        }

        test("the admin state is for administrators, the switch is audited on a change only") {
            val member = fx.member()
            inCall(token = fx.token(member)) { service(it).getPushAdminState() }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            val adminId = fx.members.member(role = AccountRole.ADMIN)
            val adminToken = fx.token(adminId)
            val state = inCall(token = adminToken) { service(it).getPushAdminState() }.getOrThrow()
            state.operatorConfigured shouldBe true
            state.enabled shouldBe true
            inCall(token = adminToken) { service(it, pushConfig = null).getPushAdminState() }.getOrThrow().operatorConfigured shouldBe false

            fun audits() =
                transaction {
                    AuditLogEntryTable
                        .selectAll()
                        .where { AuditLogEntryTable.entityId eq ORGANIZATION_SETTINGS_ID }
                        .count { (it[AuditLogEntryTable.afterSnapshot] ?: "").contains("pushEnabled") }
                }

            fun setInTx(
                enabled: Boolean,
                actor: CurrentMember,
            ) = transaction {
                PushEnabledSwitch.setInTx(
                    enabled = enabled,
                    actor = actor,
                    now =
                        network.lapis.cloud.server.db.DbClock
                            .nowLocalDateTime(),
                )
            }

            val admin = SessionStore.resolve(adminToken).shouldNotBeNullValue()
            val plain = SessionStore.resolve(fx.token(member)).shouldNotBeNullValue()
            val before = audits()
            setInTx(true, admin) shouldBe false
            audits() shouldBe before
            setInTx(false, admin) shouldBe true
            audits() shouldBe before + 1
            runCatching { setInTx(true, plain) }.exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            transaction { PushEnabledSwitch.load() } shouldBe false
        }

        test("updatePushEnabled: administrators only; switching on is refused without an operator configuration") {
            val adminToken = fx.token(fx.members.member(role = AccountRole.ADMIN))
            val memberToken = fx.token(fx.member())

            suspend fun update(
                token: String,
                enabled: Boolean,
                configured: Boolean,
            ) = inCall(token = token) {
                OrganizationSettingsService(call = it, pulpitRecording = NO_PULPIT_RECORDING, pushOperatorConfigured = configured)
                    .updatePushEnabled(enabled)
            }

            update(memberToken, false, true).exceptionOrNull().shouldBeInstanceOf<ForbiddenException>()
            update(adminToken, false, false).getOrThrow().pushEnabled shouldBe false
            update(adminToken, true, false).exceptionOrNull().shouldBeInstanceOf<ConflictException>()
            update(adminToken, true, true).getOrThrow().pushEnabled shouldBe true
        }
    })

private fun <T : Any> T?.shouldNotBeNullValue(): T {
    this.shouldNotBeNull()
    return this!!
}
