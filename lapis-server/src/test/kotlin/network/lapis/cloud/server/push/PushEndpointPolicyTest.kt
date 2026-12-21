package network.lapis.cloud.server.push

import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class PushEndpointPolicyTest :
    FunSpec({
        test("the four push services are accepted, with and without the default port, whatever the case of the host") {
            mapOf(
                "https://fcm.googleapis.com/fcm/send/abc" to PushDeviceLabel.CHROMIUM,
                "https://updates.push.services.mozilla.com/wpush/v2/abc" to PushDeviceLabel.FIREFOX,
                "https://web.push.apple.com/QAbc" to PushDeviceLabel.SAFARI,
                "https://db5p.notify.windows.com/w/?token=abc" to PushDeviceLabel.EDGE,
                "https://a.b.notify.windows.com/w" to PushDeviceLabel.EDGE,
                "https://fcm.googleapis.com:443/fcm/send/abc" to PushDeviceLabel.CHROMIUM,
                "https://FCM.GoogleAPIs.com/fcm/send/abc" to PushDeviceLabel.CHROMIUM,
            ).forEach { (url, label) ->
                withClue(url) { PushEndpointPolicy.checkSyntax(url) shouldBe PushEndpointCheck.Ok(url = url, label = label) }
            }
        }

        test("everything else is refused") {
            listOf(
                "",
                "fcm.googleapis.com/fcm/send/abc",
                "//fcm.googleapis.com/x",
                "http://fcm.googleapis.com/x",
                "ftp://fcm.googleapis.com/x",
                "https://127.0.0.1/x",
                "https://10.0.0.1/x",
                "https://[::1]/x",
                "https://[::ffff:127.0.0.1]/x",
                "https://localhost/x",
                "https://user@fcm.googleapis.com/x",
                "https://user:pw@fcm.googleapis.com/x",
                "https://fcm.googleapis.com@evil.tld/x",
                "https://fcm.googleapis.com:8443/x",
                "https://fcm.googleapis.com.evil.tld/x",
                "https://evil.tld/fcm.googleapis.com",
                "https://evilfcm.googleapis.com/x",
                "https://evilnotify.windows.com/x",
                "https://notify.windows.com/x",
                "https://.notify.windows.com/x",
                "https://a..notify.windows.com/x",
                "https://xn--fcm-googleapis.com/x",
                "https://fcm.googleapıs.com/x",
                "https://ｆｃｍ.googleapis.com/x",
                "https://fcm.googleapis.com./x",
                "https://fcm.googleapis.com/x#frag",
                "https://fcm.googleapis.com/a b",
                "https://fcm.googleapis.com\\@evil.tld/x",
                "https://fcm.googleapis.com/" + "a".repeat(2049),
            ).forEach { url -> withClue(url.take(80)) { PushEndpointPolicy.checkSyntax(url) shouldBe PushEndpointCheck.Rejected } }
        }

        test("the subscription keys are a 65 byte uncompressed point and a 16 byte secret, base64url") {
            val point = byteArrayOf(0x04) + ByteArray(64)
            PushEndpointPolicy.validateKeys(p256dh = TEST_P256DH, auth = TEST_AUTH) shouldBe true
            listOf(
                64,
                66,
            ).forEach { PushEndpointPolicy.validateKeys(p256dh = b64Url(ByteArray(it) { 4 }), auth = TEST_AUTH) shouldBe false }
            PushEndpointPolicy.validateKeys(p256dh = b64Url(byteArrayOf(0x02) + ByteArray(64)), auth = TEST_AUTH) shouldBe false
            listOf(
                0,
                15,
                17,
            ).forEach { PushEndpointPolicy.validateKeys(p256dh = b64Url(point), auth = b64Url(ByteArray(it))) shouldBe false }
            PushEndpointPolicy.validateKeys(p256dh = "not base64url!", auth = TEST_AUTH) shouldBe false
            PushEndpointPolicy.validateKeys(p256dh = b64Url(point), auth = "+/+/+/+/+/+/+/+/+/+/+/") shouldBe false
            PushEndpointPolicy.validateKeys(p256dh = "A".repeat(5000), auth = TEST_AUTH) shouldBe false
        }
    })
