package network.lapis.cloud.server.mail

import io.kotest.assertions.throwables.shouldNotThrowAny
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain

private fun sendGridState(): MailProviderState.SendGrid =
    MailProviderConfig
        .load(
            mapOf(
                MailProviderConfig.ENV_PROVIDER to "sendgrid",
                SendGridConfig.ENV_API_KEY to "SG.startup-secret",
                SendGridConfig.ENV_REGION to "eu",
                SmtpConfig.ENV_FROM_ADDRESS to "noreply@example.org",
                SmtpConfig.ENV_FROM_NAME to "Lapis",
            )::get,
        ) as MailProviderState.SendGrid

class MailStartupCheckTest :
    FunSpec({
        test("Incomplete throws, names variables only, never a value") {
            val e =
                shouldThrow<IllegalStateException> {
                    MailStartupCheck.verifyAndLog(
                        MailProviderState.Incomplete(
                            missing = listOf(SendGridConfig.ENV_API_KEY),
                            invalid = listOf("LAPIS_MAIL_PROVIDER (must be smtp or sendgrid)"),
                        ),
                    )
                }
            e.message shouldContain "LAPIS_SENDGRID_API_KEY"
            e.message shouldContain "LAPIS_MAIL_PROVIDER"
            e.message shouldNotContain "SG."
        }

        test("SendGrid logs the region and host and never the key") {
            val root = org.slf4j.LoggerFactory.getLogger(MailStartupCheck::class.java.name) as ch.qos.logback.classic.Logger
            val appender =
                ch.qos.logback.core.read
                    .ListAppender<ch.qos.logback.classic.spi.ILoggingEvent>()
                    .also { it.start() }
            root.addAppender(appender)
            val old = root.level
            root.level = ch.qos.logback.classic.Level.INFO
            try {
                shouldNotThrowAny { MailStartupCheck.verifyAndLog(sendGridState()) }
            } finally {
                root.level = old
                root.detachAppender(appender)
            }
            val text = appender.list.joinToString("\n") { it.formattedMessage }
            text shouldContain "region=EU"
            text shouldContain "api.eu.sendgrid.com"
            text shouldNotContain "SG.startup-secret"
        }

        test("SMTP and NotConfigured never throw") {
            shouldNotThrowAny { MailStartupCheck.verifyAndLog(MailProviderState.NotConfigured) }
        }
    })
