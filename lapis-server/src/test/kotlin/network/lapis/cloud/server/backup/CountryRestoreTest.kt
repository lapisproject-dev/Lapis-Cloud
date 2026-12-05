package network.lapis.cloud.server.backup

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** V1.9.357 -- restore of the two country columns: the own value is strict, the cached foreign one is merely dropped. */
class CountryRestoreTest :
    FunSpec({
        fun row(
            column: String,
            value: String,
        ) = JsonObject(mapOf(column to JsonPrimitive(value)))

        test("organization_settings.country_code: missing becomes null, a valid code stays, anything else is refused") {
            withValidOrganizationCountryCode(JsonObject(emptyMap()))["country_code"] shouldBe JsonNull
            val valid = row(column = "country_code", value = "DE")
            withValidOrganizationCountryCode(valid) shouldBe valid
            listOf("de", "ZZ", "DEU", "").forEach {
                shouldThrow<RestoreIncompleteException> { withValidOrganizationCountryCode(row(column = "country_code", value = it)) }
            }
        }

        test("partner_server.remote_country_code: an invalid value becomes null") {
            val valid = row(column = "remote_country_code", value = "CH")
            withValidRemoteCountryCode(valid) shouldBe valid
            listOf("ch", "ZZ", "<x>").forEach {
                withValidRemoteCountryCode(row(column = "remote_country_code", value = it))["remote_country_code"] shouldBe JsonNull
            }
        }
    })
