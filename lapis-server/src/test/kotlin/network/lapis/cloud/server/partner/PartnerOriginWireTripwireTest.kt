package network.lapis.cloud.server.partner

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import network.lapis.cloud.shared.domain.PartnerOriginInfoDto

/** V1.9.357 -- the origin info a member gets for a hint is exactly host, kind and country: never a partner list, a path or a status. */
class PartnerOriginWireTripwireTest :
    FunSpec({
        test("PartnerOriginInfoDto has exactly host, kind, countryCode") {
            val descriptor = PartnerOriginInfoDto.serializer().descriptor
            (0 until descriptor.elementsCount).map { descriptor.getElementName(it) } shouldBe listOf("host", "kind", "countryCode")
        }
    })
