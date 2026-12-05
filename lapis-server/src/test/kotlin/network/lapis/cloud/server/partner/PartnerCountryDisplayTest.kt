package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import kotlinx.datetime.LocalDateTime
import network.lapis.cloud.server.db.DatabaseConfig
import network.lapis.cloud.server.db.DevSeedData
import network.lapis.cloud.server.geo.flagAssetPath
import network.lapis.cloud.server.routes.partnerMarkLine
import network.lapis.cloud.shared.domain.PartnerServerKind
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import kotlin.uuid.Uuid

/** V1.9.357 -- the mark line, the flag path and the public pages with a country (direct partner "a", foreign server "b"). */
class PartnerCountryDisplayTest :
    FunSpec({
        beforeSpec {
            DatabaseConfig.connect()
            DevSeedData.seedIfEmpty(force = true)
        }
        beforeTest {
            wipePartnerTables()
            PartnerDisplayEpoch.bump()
        }
        afterSpec { wipePartnerTables() }

        val t = LocalDateTime(2099, 7, 1, 10, 0, 0)

        fun view(
            hops: Int,
            originName: String? = "Bravo",
            kind: PartnerServerKind = if (hops <= 1) PartnerServerKind.PARTNER else PartnerServerKind.FOREIGN,
        ) = PartnerEventView(
            remoteServerId = Uuid.random(),
            remoteEventId = "x",
            title = "T",
            startsAtWall = t,
            startsAtUtc = t,
            endsAtUtc = t,
            online = false,
            place = null,
            summary = null,
            recurrenceSentence = null,
            url = "https://o.beispiel.de/e/x",
            hops = hops,
            originHost = "o.beispiel.de",
            originName = originName,
            rootName = "Alpha",
            timeZone = "UTC",
            via = emptyList(),
            kind = kind,
        )

        test("mark line: direct and indirect, with and without name and country") {
            partnerMarkLine(view = view(1)) shouldBe "Partnerserver: Alpha"
            partnerMarkLine(view = view(1), countryName = "Österreich") shouldBe "Partnerserver: Alpha · Österreich"
            partnerMarkLine(view = view(2)) shouldBe "Fremdserver: Bravo (o.beispiel.de) · über Alpha"
            partnerMarkLine(view = view(2), countryName = "Schweiz") shouldBe "Fremdserver: Bravo (o.beispiel.de) · Schweiz · über Alpha"
            partnerMarkLine(view = view(2, originName = null)) shouldBe "Fremdserver: o.beispiel.de · über Alpha"
            partnerMarkLine(view = view(2, kind = PartnerServerKind.PARTNER)) shouldBe "Partnerserver: Bravo (o.beispiel.de) · über Alpha"
        }

        test("a flag path exists only for a validated code") {
            flagAssetPath("DE") shouldBe "/assets/flag-icons-v7/4x3/de.svg"
            listOf(null, "de", "ZZ", "..", "D/", "DEU").forEach { flagAssetPath(it) shouldBe null }
        }

        test("public page and iCal: country and flag from the cache, category by kind, 'self' images allowed without a logo") {
            val world = FakeWorld()
            addDirectPartner(
                host = "a.beispiel.de",
                partners = listOf("b.beispiel.de"),
                displayName = "Alpha",
                now = realNow(),
                eventIds = emptyList(),
            )
            world.serve(
                host = "b.beispiel.de",
                name = "Bravo",
                eventIds = listOf("e1"),
                startsAt = feedTime(days = 4),
                endsAt = feedTime(days = 4, hour = 21),
            )
            val plain = world.feeds.getValue("b.beispiel.de")
            world.feeds["b.beispiel.de"] = String(plain).replace("\"future\"", "\"country\":\"CH\",\"future\"").toByteArray()
            tickWorld(world)
            transaction { PartnerOriginDirectory.infosFor(listOf("b.beispiel.de")) }.single().countryCode shouldBe "CH"
            partnerPublicApp {
                val response = client.get("/veranstaltungen")
                val body = response.bodyAsText()
                body shouldContain "Fremdserver: Bravo (b.beispiel.de) · "
                body shouldContain "src=\"/assets/flag-icons-v7/4x3/ch.svg\""
                body shouldContain "aria-hidden=\"true\""
                body shouldContain "Schweiz"
                val csp =
                    response.headers
                        .getAll("Content-Security-Policy")
                        .orEmpty()
                        .joinToString(" ")
                csp.substringAfter("img-src").substringBefore(";") shouldContain "'self'"
                val ics = client.get("/veranstaltung.ics?quelle=alle").bodyAsText().replace("\r\n ", "")
                ics shouldContain "CATEGORIES:Fremdserver"
                ics shouldContain "Schweiz"
                ics shouldNotContain "flag-icons"
            }
        }
    })
