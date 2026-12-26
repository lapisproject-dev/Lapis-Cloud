package network.lapis.cloud.server.routes

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.head
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.readRawBytes
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.http.content.staticFiles
import io.ktor.server.plugins.autohead.AutoHeadResponse
import io.ktor.server.plugins.compression.Compression
import io.ktor.server.plugins.partialcontent.PartialContent
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import network.lapis.cloud.server.lapisDefaults
import network.lapis.cloud.server.security.LapisSecurityHeaders
import java.io.File
import java.nio.file.Files
import java.util.zip.GZIPInputStream

private const val BUILD_ID = "0123456789abcdef"
private const val CHUNK = "345.0123456789abcdef0123.js"
private const val PLAIN_CHUNK = "396.ffffffffffffffffffff.js"
private val BUNDLE_TEXT = "var bundle = 1;\n".repeat(400)
private val CHUNK_TEXT = "var chunk = 2;\n".repeat(400)

private fun repoFile(rel: String): File = File("../$rel").let { if (it.exists()) it else File(rel) }

/** V1.9.394 -- `/main.bundle.js` and `/chunks/`, wired like `Application.kt` (same plugins, catch-all behind). */
class ClientBundleRoutesTest :
    FunSpec({
        fun serve(
            buildId: String? = BUILD_ID,
            block: suspend HttpClient.(File) -> Unit,
        ) {
            val root = Files.createTempDirectory("lapis-client-bundle").toFile()
            try {
                File(root, "main.bundle.js").writeText(BUNDLE_TEXT)
                File(root, "main.bundle.js.br").writeText("BR-BUNDLE")
                File(root, "main.bundle.js.gz").writeText("GZ-BUNDLE")
                File(root, "favicon.ico").writeText("icon")
                File(root, "secret.txt").writeText("not under chunks")
                val chunks = File(root, CLIENT_CHUNK_DIR).apply { mkdirs() }
                File(chunks, CHUNK).writeText(CHUNK_TEXT)
                File(chunks, "$CHUNK.br").writeText("BR-CHUNK")
                File(chunks, "$CHUNK.gz").writeText("GZ-CHUNK")
                File(chunks, "$CHUNK.map").writeText("{}")
                File(chunks, "$CHUNK.LICENSE.txt").writeText("licence")
                File(chunks, PLAIN_CHUNK).writeText(CHUNK_TEXT)
                testApplication {
                    application {
                        install(LapisSecurityHeaders)
                        install(Compression) { lapisDefaults() }
                        install(PartialContent)
                        install(AutoHeadResponse)
                        routing {
                            registerClientBundleRoutes(clientDistRoot = root, buildIdProvider = { buildId })
                            staticFiles("/", root) { exclude { it.extension == "br" || it.extension == "gz" } }
                        }
                    }
                    client.block(root)
                }
            } finally {
                root.deleteRecursively()
            }
        }

        suspend fun HttpClient.fetch(
            path: String,
            acceptEncoding: String? = null,
            ifNoneMatch: String? = null,
        ): HttpResponse =
            get(path) {
                acceptEncoding?.let { header(HttpHeaders.AcceptEncoding, it) }
                ifNoneMatch?.let { header(HttpHeaders.IfNoneMatch, it) }
            }

        fun HttpResponse.single(name: String): String? = headers.getAll(name)?.also { it.size shouldBe 1 }?.single()

        test("only v=<current build id> is immutable; anything else revalidates and is never echoed") {
            serve {
                fetch("/main.bundle.js?v=$BUILD_ID").single(HttpHeaders.CacheControl) shouldBe CLIENT_ASSETS_IMMUTABLE_CACHE_CONTROL
                listOf("", "?v=fedcba9876543210", "?v=%3Cscript%3E", "?v=").forEach { query ->
                    val response = fetch("/main.bundle.js$query")
                    response.status shouldBe HttpStatusCode.OK
                    response.single(HttpHeaders.CacheControl) shouldBe CLIENT_BUNDLE_NO_CACHE
                    response.headers.entries().none { entry -> entry.value.any { it.contains("script>") } } shouldBe true
                    response.single(HttpHeaders.ETag) shouldBe "W/\"$BUILD_ID\""
                    response.single(HttpHeaders.Vary) shouldBe HttpHeaders.AcceptEncoding
                }
            }
        }

        test("If-None-Match answers 304 without a body and with the caching headers") {
            serve {
                listOf("W/\"$BUILD_ID\"", "\"$BUILD_ID\"", "\"other\", W/\"$BUILD_ID\"", "*").forEach { condition ->
                    val response = fetch("/main.bundle.js?v=$BUILD_ID", acceptEncoding = "br", ifNoneMatch = condition)
                    response.status shouldBe HttpStatusCode.NotModified
                    response.readRawBytes().size shouldBe 0
                    response.single(HttpHeaders.ETag) shouldBe "W/\"$BUILD_ID\""
                    response.single(HttpHeaders.CacheControl) shouldBe CLIENT_ASSETS_IMMUTABLE_CACHE_CONTROL
                    response.single(HttpHeaders.Vary) shouldBe HttpHeaders.AcceptEncoding
                }
                fetch("/main.bundle.js", ifNoneMatch = "\"other\"").status shouldBe HttpStatusCode.OK
            }
        }

        test("the precompressed variant matches Accept-Encoding, with the JavaScript type, one Vary and nosniff, without CSP") {
            serve {
                listOf("br" to "BR-BUNDLE", "gzip, deflate, br" to "BR-BUNDLE", "gzip" to "GZ-BUNDLE", "br;q=0, gzip" to "GZ-BUNDLE")
                    .forEach { (accept, expected) ->
                        val response = fetch("/main.bundle.js", acceptEncoding = accept)
                        String(response.readRawBytes()) shouldBe expected
                        response.single(HttpHeaders.ContentEncoding) shouldBe if (expected.startsWith("BR")) "br" else "gzip"
                        (response.single(HttpHeaders.ContentType) ?: "") shouldContain "text/javascript"
                        response.single(HttpHeaders.Vary) shouldBe HttpHeaders.AcceptEncoding
                        response.single("X-Content-Type-Options") shouldBe "nosniff"
                        response.headers["Content-Security-Policy"] shouldBe null
                    }
                val identity = fetch("/main.bundle.js")
                identity.headers[HttpHeaders.ContentEncoding] shouldBe null
                String(identity.readRawBytes()) shouldBe BUNDLE_TEXT
            }
        }

        test("without a .gz sibling the Compression plugin compresses on the fly") {
            serve { root ->
                File(root, "main.bundle.js.gz").delete()
                val response = fetch("/main.bundle.js", acceptEncoding = "gzip")
                response.single(HttpHeaders.ContentEncoding) shouldBe "gzip"
                GZIPInputStream(response.readRawBytes().inputStream()).readBytes().decodeToString() shouldBe BUNDLE_TEXT
                response.single(HttpHeaders.ETag) shouldBe "W/\"$BUILD_ID\""
            }
        }

        test("HEAD works, a Range request is not corrupted, and without a build the bundle is an uncacheable 404") {
            serve {
                head("/main.bundle.js").status shouldBe HttpStatusCode.OK
                val range = get("/main.bundle.js") { header(HttpHeaders.Range, "bytes=0-9") }
                when (range.status) {
                    HttpStatusCode.PartialContent -> String(range.readRawBytes()) shouldBe BUNDLE_TEXT.take(10)
                    else -> String(range.readRawBytes()) shouldBe BUNDLE_TEXT
                }
            }
            serve(buildId = null) {
                val response = fetch("/main.bundle.js")
                response.status shouldBe HttpStatusCode.NotFound
                response.single(HttpHeaders.CacheControl) shouldBe "no-store"
            }
        }

        test("a chunk is immutable, typed as JavaScript and sent as br, gzip or identity") {
            serve {
                listOf("br" to "BR-CHUNK", "gzip" to "GZ-CHUNK", null to CHUNK_TEXT).forEach { (accept, expected) ->
                    val response = fetch("/$CLIENT_CHUNK_DIR/$CHUNK", acceptEncoding = accept)
                    response.status shouldBe HttpStatusCode.OK
                    String(response.readRawBytes()) shouldBe expected
                    response.single(HttpHeaders.CacheControl) shouldBe CLIENT_ASSETS_IMMUTABLE_CACHE_CONTROL
                    (response.single(HttpHeaders.ContentType) ?: "") shouldContain "text/javascript"
                    response.single(HttpHeaders.Vary) shouldBe HttpHeaders.AcceptEncoding
                }
                fetch("/$CLIENT_CHUNK_DIR/$PLAIN_CHUNK", acceptEncoding = "br").headers[HttpHeaders.ContentEncoding] shouldBe null
            }
        }

        test("everything else under the chunk prefix is an uncacheable 404, never a file") {
            serve {
                listOf(
                    "/chunks/$CHUNK.map",
                    "/chunks/$CHUNK.LICENSE.txt",
                    "/chunks/$CHUNK.br",
                    "/chunks/$CHUNK.gz",
                    "/chunks/345.js",
                    "/chunks/999.0123456789abcdef0123.js",
                    "/chunks/345.0123456789ABCDEF0123.js",
                    "/chunks/%2e%2e/secret.txt",
                    "/chunks/..%2fsecret.txt",
                    "/chunks/sub/$CHUNK",
                    "/chunks/",
                ).forEach { path ->
                    val response = fetch(path)
                    (path to response.status) shouldBe (path to HttpStatusCode.NotFound)
                    response.single(HttpHeaders.CacheControl) shouldBe "no-store"
                }
            }
        }

        test("the variants are not reachable under their own names, and other root files are served as before") {
            serve {
                fetch("/main.bundle.js.br").status shouldBe HttpStatusCode.NotFound
                fetch("/main.bundle.js.gz").status shouldBe HttpStatusCode.NotFound
                val icon = fetch("/favicon.ico")
                icon.status shouldBe HttpStatusCode.OK
                icon.headers[HttpHeaders.CacheControl] shouldBe null
            }
        }

        test("chooseEncoding prefers br, honours q=0 and *, and reads a bounded number of entries") {
            val all = setOf(ClientEncoding.BROTLI, ClientEncoding.GZIP)

            fun choose(
                accept: String?,
                available: Set<ClientEncoding> = all,
            ): ClientEncoding = chooseEncoding(acceptEncoding = accept, available = available)
            choose(accept = null) shouldBe ClientEncoding.IDENTITY
            choose(accept = "") shouldBe ClientEncoding.IDENTITY
            choose(accept = "gzip;q=1.0, br;q=0.1") shouldBe ClientEncoding.BROTLI
            choose(accept = "BR") shouldBe ClientEncoding.BROTLI
            choose(accept = "br; q=0, gzip") shouldBe ClientEncoding.GZIP
            choose(accept = "br;q=abc") shouldBe ClientEncoding.IDENTITY
            choose(accept = "*") shouldBe ClientEncoding.BROTLI
            choose(accept = "*;q=0") shouldBe ClientEncoding.IDENTITY
            choose(accept = "br, gzip", available = setOf(ClientEncoding.GZIP)) shouldBe ClientEncoding.GZIP
            choose(accept = "x,".repeat(32) + "br") shouldBe ClientEncoding.IDENTITY
            choose(accept = "x,".repeat(31) + "br") shouldBe ClientEncoding.BROTLI
        }

        test("ifNoneMatchMatches compares weakly and reads a bounded number of entries") {
            fun matches(header: String?): Boolean = ifNoneMatchMatches(header = header, weakTag = "W/\"a\"")
            matches(header = null) shouldBe false
            matches(header = "\"a\"") shouldBe true
            matches(header = " W/\"a\" ") shouldBe true
            matches(header = "\"b\"") shouldBe false
            matches(header = "\"x\",".repeat(32) + "\"a\"") shouldBe false
        }

        test("the chunk directory and name pattern agree with the webpack configuration and the build guard") {
            repoFile("lapis-client/webpack.config.d/output-chunks.js").readText() shouldContain
                "\"$CLIENT_CHUNK_DIR/[id].[contenthash:20].js\""
            val buildScript = repoFile("lapis-client/build.gradle.kts").readText()
            buildScript shouldContain "resolve(\"$CLIENT_CHUNK_DIR\")"
            buildScript shouldContain "[0-9a-z_-]{1,64}\\\\.([0-9a-f]{20})\\\\.js"
            CLIENT_CHUNK_NAME.pattern shouldBe "^[0-9a-z_-]{1,64}\\.[0-9a-f]{20}\\.js$"
        }
    })
