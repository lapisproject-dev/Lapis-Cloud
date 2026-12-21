package network.lapis.cloud.server.push

import network.lapis.cloud.server.crypto.SecretBox
import network.lapis.cloud.server.db.DbClock
import network.lapis.cloud.server.db.generated.DirectMessageBlockTable
import network.lapis.cloud.server.db.generated.DirectMessageTable
import network.lapis.cloud.server.db.generated.OrganizationSettingsTable
import network.lapis.cloud.server.db.generated.PushDeviceTable
import network.lapis.cloud.server.db.generated.SessionTable
import network.lapis.cloud.server.federation.SafeFederationTarget
import network.lapis.cloud.server.rpc.CommitteeSeatFixture
import network.lapis.cloud.server.rpc.ORGANIZATION_SETTINGS_ID
import network.lapis.cloud.server.security.SessionStore
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update
import java.math.BigInteger
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.security.interfaces.ECPrivateKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECGenParameterSpec
import java.util.Base64
import kotlin.uuid.Uuid

internal fun b64Url(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

private fun fixed32(value: BigInteger): ByteArray {
    val raw = value.toByteArray()
    val out = ByteArray(32)
    val length = minOf(raw.size, 32)
    raw.copyInto(destination = out, destinationOffset = 32 - length, startIndex = raw.size - length)
    return out
}

/** A fresh P-256 pair in the operator's two environment formats. */
internal class TestVapid {
    private val pair = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1")) }.generateKeyPair()
    val privateKey = pair.private as ECPrivateKey
    val publicKey = pair.public as ECPublicKey
    val publicRaw: ByteArray = byteArrayOf(0x04) + fixed32(publicKey.w.affineX) + fixed32(publicKey.w.affineY)
    val privateB64: String = b64Url(fixed32(privateKey.s))
    val publicB64: String = b64Url(publicRaw)
    val keys = VapidKeys(privateKey = privateKey, publicKeyRaw = publicRaw, publicKeyB64Url = publicB64)
}

internal val TEST_P256DH: String = b64Url(byteArrayOf(0x04) + ByteArray(64) { 1 })
internal val TEST_AUTH: String = b64Url(ByteArray(16) { 2 })

internal fun testEndpoint(suffix: String = Uuid.random().toString()): String = "https://fcm.googleapis.com/fcm/send/$suffix"

internal val PUBLIC_TEST_ADDRESS: InetAddress = InetAddress.getByAddress(byteArrayOf(203.toByte(), 0, 113, 7))

internal val ALLOWING_NETWORK_CHECK: PushNetworkCheck = {
    SafeFederationTarget(originalHost = "fcm.googleapis.com", pinnedAddress = PUBLIC_TEST_ADDRESS)
}

/** Records every request; answers [status] (or throws). No request leaves the JVM. */
internal class FakePushHttp(
    var status: Int = 201,
    var body: String = "",
) : PushHttp {
    class Request(
        val url: String,
        val headers: Map<String, String>,
        val contentType: String?,
        val body: ByteArray,
    )

    val requests = mutableListOf<Request>()
    var failure: Exception? = null
    var onPost: suspend (Request) -> Unit = {}

    override suspend fun post(
        target: SafeFederationTarget,
        url: String,
        headers: Map<String, String>,
        contentType: String?,
        body: ByteArray,
    ): PushHttpResponse {
        val request = Request(url = url, headers = headers, contentType = contentType, body = body)
        synchronized(requests) { requests += request }
        onPost(request)
        failure?.let { throw it }
        return PushHttpResponse(status = status, body = this.body)
    }
}

/** Members, sessions and devices of one spec; [cleanUp] removes everything that references the members. */
internal class PushFixture {
    val members = CommitteeSeatFixture()
    val box = SecretBox(ByteArray(SecretBox.KEY_SIZE_BYTES) { 7 })

    fun member() = members.member()

    fun token(memberId: Uuid): String = SessionStore.createSession(memberId).rawToken

    fun sessionId(memberId: Uuid): Uuid = SessionStore.sessionIdOf(token(memberId))!!

    fun device(
        memberId: Uuid,
        sessionId: Uuid = sessionId(memberId),
        endpoint: String = testEndpoint(),
    ): Uuid =
        transaction {
            PushDeviceStore.registerInTx(
                memberId = memberId,
                sessionId = sessionId,
                channel = "WEB",
                label = PushDeviceLabel.CHROMIUM,
                token = endpoint,
                box = box,
                now = DbClock.nowLocalDateTime(),
            )
        }

    fun setPushEnabled(enabled: Boolean) {
        transaction {
            OrganizationSettingsTable.update({ OrganizationSettingsTable.id eq ORGANIZATION_SETTINGS_ID }) { it[pushEnabled] = enabled }
        }
    }

    fun deviceCount(memberId: Uuid): Int =
        transaction {
            PushDeviceTable
                .selectAll()
                .where { PushDeviceTable.memberId eq memberId }
                .count()
                .toInt()
        }

    fun cleanUp() {
        PushTrigger.sink = null
        setPushEnabled(false)
        transaction {
            val ids = members.memberIds
            ids.forEach { PushDeviceStore.deleteForMemberInTx(it) }
            SessionTable.deleteWhere { SessionTable.memberId inList ids }
            DirectMessageBlockTable.deleteWhere { (blockerMemberId inList ids) or (blockedMemberId inList ids) }
            DirectMessageTable.deleteWhere { (senderId inList ids) or (recipientId inList ids) }
        }
        members.cleanUp()
    }
}
