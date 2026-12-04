package network.lapis.cloud.server.federation

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.crypto.ECDSASigner
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.util.JSONObjectUtils
import com.nimbusds.jwt.JWTClaimsSet
import com.nimbusds.jwt.SignedJWT
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe

/**
 * [OidcJwks.findRsaPublicKeyPem] against a foreign (attacker-controlled) JWKS: only an RSA key with the wanted `kid` ever comes
 * out. V1.9.352: since nimbus-jose-jwt 10.11 an EC key with an unsupported curve name no longer makes `JWKSet.parse` fail for the
 * whole set (before that the lookup returned `null` even though the wanted RSA key was present).
 */
class OidcJwksTest :
    FunSpec({
        val rsaKid = "rsa-kid"
        val keyPair = FederationKeyPairGenerator.generate()
        val rsaJwk = singleKey(OidcJwks.buildJwksJson(publicKeyPem = keyPair.publicKeyPem, kid = rsaKid))
        val ecKey = ECKeyGenerator(Curve.P_256).keyID("ec-kid").generate()
        val ecJwk = ecKey.toPublicJWK().toJSONString()
        // Syntactically valid base64url coordinates, curve name unknown to every library.
        val unknownCurveJwk =
            """{"kty":"EC","crv":"P-999","kid":"weird-kid","x":"${ecKey.x}","y":"${ecKey.y}"}"""

        fun jwks(vararg keys: String): String = """{"keys":[${keys.joinToString(",")}]}"""

        fun find(
            json: String,
            kid: String,
        ): String? = OidcJwks.findRsaPublicKeyPem(jwksJson = json, kid = kid)

        test("the RSA key is found") {
            find(jwks(rsaJwk), rsaKid)?.trim() shouldBe keyPair.publicKeyPem.trim()
        }

        test("an EC key with an unknown curve in the same set does not hide the RSA key") {
            find(jwks(unknownCurveJwk, rsaJwk), rsaKid)?.trim() shouldBe keyPair.publicKeyPem.trim()
        }

        test("an EC key under the wanted kid yields null, known and unknown curve alike") {
            find(jwks(rsaJwk, ecJwk), "ec-kid").shouldBeNull()
            find(jwks(rsaJwk, unknownCurveJwk), "weird-kid").shouldBeNull()
        }

        test("a symmetric (oct) key under the wanted kid yields null") {
            find(jwks("""{"kty":"oct","kid":"oct-kid","k":"c2VjcmV0LXNlY3JldC1zZWNyZXQtc2VjcmV0"}"""), "oct-kid").shouldBeNull()
        }

        test("an unknown kid yields null") {
            find(jwks(rsaJwk), "nobody").shouldBeNull()
        }

        test("unparseable JSON yields null") {
            find("{\"keys\":[", rsaKid).shouldBeNull()
            find("not json", rsaKid).shouldBeNull()
        }

        test("a validly signed ES256 token is refused by the federation verification") {
            val token = SignedJWT(JWSHeader.Builder(JWSAlgorithm.ES256).keyID(rsaKid).build(), JWTClaimsSet.Builder().subject("s").build())
            token.sign(ECDSASigner(ecKey))

            val result = OidcJwt.verifySignature(compact = token.serialize(), publicKeyPem = keyPair.publicKeyPem)

            result shouldBe OidcJwt.VerificationResult.Invalid("UNSUPPORTED_ALG")
        }
    })

private fun singleKey(jwksJson: String): String {
    val keys = JSONObjectUtils.getJSONObjectArray(JSONObjectUtils.parse(jwksJson), "keys")
    return JSONObjectUtils.toJSONString(keys.single())
}
