package network.lapis.cloud.server.mail

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import network.lapis.cloud.server.config.SecretEnv
import java.nio.file.Files

private val SMTP_ENV =
    mapOf(
        SmtpConfig.ENV_HOST to "mail.example.invalid",
        SmtpConfig.ENV_USERNAME to "user@example.org",
        SmtpConfig.ENV_PASSWORD to "smtp-pass",
        SmtpConfig.ENV_FROM_ADDRESS to "noreply@example.org",
        SmtpConfig.ENV_FROM_NAME to "Lapis",
    )

private val SG_ENV =
    mapOf(
        MailProviderConfig.ENV_PROVIDER to "sendgrid",
        SendGridConfig.ENV_API_KEY to "SG.secret-key-value",
        SmtpConfig.ENV_FROM_ADDRESS to "noreply@example.org",
        SmtpConfig.ENV_FROM_NAME to "Lapis",
    )

private fun load(env: Map<String, String>) = MailProviderConfig.load(env::get)

class MailProviderConfigTest :
    FunSpec({
        test("no variable at all: not configured, and not 'configured'") {
            load(emptyMap()) shouldBe MailProviderState.NotConfigured
            MailProviderState.NotConfigured.isConfigured shouldBe false
        }

        test("only SMTP variables: exactly what SmtpConfig.load says") {
            val state = load(SMTP_ENV).shouldBeInstanceOf<MailProviderState.Smtp>()
            state.isConfigured shouldBe true
            state.sender.fromAddress shouldBe "noreply@example.org"
            val direct = SmtpConfig.load(SMTP_ENV::get).shouldBeInstanceOf<SmtpConfigState.Configured>()
            state.config.toString() shouldBe direct.config.toString()
            load(mapOf(SmtpConfig.ENV_HOST to "x")).shouldBeInstanceOf<MailProviderState.Incomplete>().isConfigured shouldBe false
        }

        test("the provider value is case/space tolerant: smtp, empty and SMTP all mean smtp; SendGrid means sendgrid") {
            load(SMTP_ENV + (MailProviderConfig.ENV_PROVIDER to " SMTP ")).shouldBeInstanceOf<MailProviderState.Smtp>()
            load(SMTP_ENV + (MailProviderConfig.ENV_PROVIDER to "")).shouldBeInstanceOf<MailProviderState.Smtp>()
            load(SG_ENV + (MailProviderConfig.ENV_PROVIDER to "SendGrid")).shouldBeInstanceOf<MailProviderState.SendGrid>()
        }

        test("an unknown provider is Incomplete") {
            val state = load(mapOf(MailProviderConfig.ENV_PROVIDER to "mailgun")).shouldBeInstanceOf<MailProviderState.Incomplete>()
            state.invalid.single() shouldBe "LAPIS_MAIL_PROVIDER (must be smtp or sendgrid)"
        }

        test("sendgrid: a valid configuration needs NO SMTP host, region defaults to global, reply-to is optional") {
            val state = load(SG_ENV).shouldBeInstanceOf<MailProviderState.SendGrid>()
            state.isConfigured shouldBe true
            state.config.region shouldBe SendGridRegion.GLOBAL
            state.sender.replyTo shouldBe null
            load(SG_ENV + (SmtpConfig.ENV_REPLY_TO to "board@example.org"))
                .shouldBeInstanceOf<MailProviderState.SendGrid>()
                .sender.replyTo shouldBe "board@example.org"
        }

        test("sendgrid: region eu / EU with spaces, us is invalid") {
            load(SG_ENV + (SendGridConfig.ENV_REGION to "eu")).shouldBeInstanceOf<MailProviderState.SendGrid>().config.region shouldBe
                SendGridRegion.EU
            load(SG_ENV + (SendGridConfig.ENV_REGION to " EU ")).shouldBeInstanceOf<MailProviderState.SendGrid>().config.region shouldBe
                SendGridRegion.EU
            load(SG_ENV + (SendGridConfig.ENV_REGION to "us")).shouldBeInstanceOf<MailProviderState.Incomplete>().invalid shouldContain
                "LAPIS_SENDGRID_REGION (must be global or eu)"
        }

        test("sendgrid: missing key / from address / from name are reported by name") {
            load(SG_ENV - SendGridConfig.ENV_API_KEY).shouldBeInstanceOf<MailProviderState.Incomplete>().missing shouldContainExactly
                listOf("LAPIS_SENDGRID_API_KEY")
            load(SG_ENV - SmtpConfig.ENV_FROM_ADDRESS).shouldBeInstanceOf<MailProviderState.Incomplete>().missing shouldContainExactly
                listOf("LAPIS_SMTP_FROM_ADDRESS")
            load(SG_ENV - SmtpConfig.ENV_FROM_NAME).shouldBeInstanceOf<MailProviderState.Incomplete>().missing shouldContainExactly
                listOf("LAPIS_SMTP_FROM_NAME")
        }

        test("sendgrid: an invalid from address, reply-to, or a display name with a line break is invalid") {
            load(SG_ENV + (SmtpConfig.ENV_FROM_ADDRESS to "nope")).shouldBeInstanceOf<MailProviderState.Incomplete>().invalid shouldContain
                "LAPIS_SMTP_FROM_ADDRESS"
            load(SG_ENV + (SmtpConfig.ENV_REPLY_TO to "nope")).shouldBeInstanceOf<MailProviderState.Incomplete>().invalid shouldContain
                "LAPIS_SMTP_REPLY_TO"
            load(
                SG_ENV + (SmtpConfig.ENV_FROM_NAME to "a\r\nBcc: x"),
            ).shouldBeInstanceOf<MailProviderState.Incomplete>().invalid shouldContain
                "LAPIS_SMTP_FROM_NAME"
        }

        test("sendgrid: a key with control characters or whitespace is invalid and the message never contains the value") {
            for (bad in listOf("SG.ab\r\ncd", "SG.ab cd", "SG.ab\tcd", "x".repeat(513))) {
                val state = load(SG_ENV + (SendGridConfig.ENV_API_KEY to bad)).shouldBeInstanceOf<MailProviderState.Incomplete>()
                state.invalid shouldContain "LAPIS_SENDGRID_API_KEY"
                state.toString() shouldNotContain "SG.ab"
            }
        }

        test("leftovers of the other provider are a configuration error") {
            val sgWithHost =
                load(
                    SG_ENV + (SmtpConfig.ENV_HOST to "mail.example.invalid"),
                ).shouldBeInstanceOf<MailProviderState.Incomplete>()
            sgWithHost.invalid.single() shouldBe "LAPIS_SMTP_HOST (set although LAPIS_MAIL_PROVIDER=sendgrid)"
            for (k in listOf(SmtpConfig.ENV_PORT, SmtpConfig.ENV_USERNAME, SmtpConfig.ENV_PASSWORD)) {
                load(SG_ENV + (k to "465")).shouldBeInstanceOf<MailProviderState.Incomplete>()
            }
            val smtpWithKey = load(SMTP_ENV + (SendGridConfig.ENV_API_KEY to "SG.k")).shouldBeInstanceOf<MailProviderState.Incomplete>()
            smtpWithKey.invalid.single() shouldBe "LAPIS_SENDGRID_API_KEY (set although LAPIS_MAIL_PROVIDER is not sendgrid)"
            load(mapOf(SendGridConfig.ENV_REGION to "eu")).shouldBeInstanceOf<MailProviderState.Incomplete>()
        }

        test("toString of the config and the state never shows the key") {
            val state = load(SG_ENV)
            state.toString() shouldNotContain "SG.secret-key-value"
            (state as MailProviderState.SendGrid).config.toString() shouldNotContain "SG.secret-key-value"
        }

        test("the API key can come from a _FILE variable (it is on the secret list)") {
            val dir = Files.createTempDirectory("sg-secret")
            try {
                val f = dir.resolve("key").also { Files.write(it, "SG.from-file".toByteArray()) }
                val env = (SG_ENV - SendGridConfig.ENV_API_KEY) + ("${SendGridConfig.ENV_API_KEY}_FILE" to f.toString())
                val state = MailProviderConfig.load(SecretEnv.resolving(env::get)).shouldBeInstanceOf<MailProviderState.SendGrid>()
                state.config.apiKey shouldBe "SG.from-file"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
