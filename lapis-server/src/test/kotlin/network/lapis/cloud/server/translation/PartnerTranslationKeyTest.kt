package network.lapis.cloud.server.translation

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import kotlin.uuid.Uuid

class PartnerTranslationKeyTest :
    FunSpec({
        val server = Uuid.parse("11111111-1111-4111-8111-111111111111")

        test("the key is deterministic and has version 8 and the RFC variant") {
            val a = PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "evt-1")
            a shouldBe PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "evt-1")
            val bytes = a.toByteArray()
            ((bytes[6].toInt() shr 4) and 0x0F) shouldBe 8
            ((bytes[8].toInt() shr 6) and 0x03) shouldBe 2
        }

        test("another server id or another event id gives another key") {
            val a = PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "evt-1")
            PartnerTranslationKey.of(
                remoteServerId = Uuid.parse("22222222-2222-4222-8222-222222222222"),
                remoteEventId = "evt-1",
            ) shouldNotBe a
            PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "evt-2") shouldNotBe a
        }

        test(
            "the separator makes a collision between (server, 'a<NUL>b') and a shifted split impossible, and a local event uuid never equals it",
        ) {
            PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "a\u0000b") shouldNotBe
                PartnerTranslationKey.of(remoteServerId = server, remoteEventId = "a")
            PartnerTranslationKey.of(remoteServerId = server, remoteEventId = server.toString()) shouldNotBe server
        }
    })
