package network.lapis.cloud.server.push

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import network.lapis.cloud.server.config.SecretEnv
import java.security.KeyPairGenerator
import java.util.Base64
import kotlin.io.path.createTempFile
import kotlin.io.path.deleteIfExists
import kotlin.io.path.writeText

class PushConfigTest :
    FunSpec({
        val vapid = TestVapid()
        val rsa = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem =
            "-----BEGIN PRIVATE KEY-----\\n" + Base64.getEncoder().encodeToString(rsa.private.encoded) +
                "\\n-----END PRIVATE KEY-----\\n"

        fun serviceAccount(projectId: String = "lapis-test-project") =
            """{"project_id":"$projectId","client_email":"push@lapis.example","private_key":"$pem","token_uri":"http://127.0.0.1/"}"""

        val web =
            mapOf(
                PushConfig.ENV_PRIVATE_KEY to vapid.privateB64,
                PushConfig.ENV_PUBLIC_KEY to vapid.publicB64,
                PushConfig.ENV_SUBJECT to "mailto:admin@example.org",
            )

        fun load(
            env: Map<String, String>,
            box: Boolean = true,
        ) = PushConfig.load(env = { env[it] }, secretBoxAvailable = box)

        test("nothing configured means push is off, even without an encryption key") {
            load(emptyMap(), box = false).shouldBeNull()
        }

        test("a complete configuration loads; toString shows no value") {
            val config = load(web + (PushConfig.ENV_FCM to serviceAccount()))!!
            config.webPushConfigured shouldBe true
            config.fcm!!.projectId shouldBe "lapis-test-project"
            val text = "$config ${config.vapid} ${config.fcm}"
            listOf(vapid.privateB64, "push@lapis.example", "lapis-test-project").forEach { text shouldNotContain it }
        }

        test("FCM alone is allowed") {
            load(mapOf(PushConfig.ENV_FCM to serviceAccount()))!!.webPushConfigured shouldBe false
        }

        test("partial or wrong configurations fail fast and name only the variable") {
            val other = TestVapid()
            val cases =
                listOf(
                    (web - PushConfig.ENV_PUBLIC_KEY) to PushConfig.ENV_PUBLIC_KEY,
                    (web - PushConfig.ENV_PRIVATE_KEY) to PushConfig.ENV_PRIVATE_KEY,
                    (web - PushConfig.ENV_SUBJECT) to PushConfig.ENV_SUBJECT,
                    (web + (PushConfig.ENV_SUBJECT to "http://example.org")) to PushConfig.ENV_SUBJECT,
                    (web + (PushConfig.ENV_PUBLIC_KEY to other.publicB64)) to PushConfig.ENV_PUBLIC_KEY,
                    (web + (PushConfig.ENV_PRIVATE_KEY to "abc")) to PushConfig.ENV_PRIVATE_KEY,
                    mapOf(PushConfig.ENV_FCM to "{") to PushConfig.ENV_FCM,
                    mapOf(PushConfig.ENV_FCM to serviceAccount(projectId = "../evil")) to PushConfig.ENV_FCM,
                )
            for ((env, variable) in cases) {
                withClue(variable) {
                    val error = shouldThrow<IllegalStateException> { load(env) }
                    error.message!! shouldContain variable
                    error.cause.shouldBeNull()
                    env.values.forEach { value -> if (value.length > 10) error.message!! shouldNotContain value }
                }
            }
        }

        test("push without LAPIS_SECRET_ENCRYPTION_KEY is refused") {
            shouldThrow<IllegalStateException> { load(web, box = false) }.message!! shouldContain "LAPIS_SECRET_ENCRYPTION_KEY"
        }

        test("both secrets can be given as _FILE") {
            val keyFile = createTempFile().also { it.writeText(vapid.privateB64 + "\n") }
            val accountFile = createTempFile().also { it.writeText(serviceAccount()) }
            try {
                val env =
                    mapOf(
                        PushConfig.ENV_PRIVATE_KEY + "_FILE" to keyFile.toString(),
                        PushConfig.ENV_FCM + "_FILE" to accountFile.toString(),
                        PushConfig.ENV_PUBLIC_KEY to vapid.publicB64,
                        PushConfig.ENV_SUBJECT to "https://example.org",
                    )
                val config =
                    PushConfig.load(env = { SecretEnv.resolve(name = it, raw = env::get) }, secretBoxAvailable = true)!!
                config.webPushConfigured shouldBe true
                config.fcm!!.clientEmail shouldBe "push@lapis.example"
            } finally {
                keyFile.deleteIfExists()
                accountFile.deleteIfExists()
            }
        }
    })
