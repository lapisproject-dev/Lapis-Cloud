package network.lapis.cloud.server.routes

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.withCharset
import io.ktor.server.application.ApplicationCall
import io.ktor.server.http.content.LocalFileContent
import io.ktor.server.http.content.suppressCompression
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import network.lapis.cloud.server.clientversion.ClientBuildId
import java.io.File

/** V1.9.394 -- the main bundle is stored but revalidated (ETag) unless the request names the current build. */
internal const val CLIENT_BUNDLE_NO_CACHE = "no-cache"

/**
 * V1.9.394 -- directory of the lazy webpack chunks under the client dist root and URL prefix. Also in
 * `lapis-client/webpack.config.d/output-chunks.js` and `verifyClientChunkLayout` (`lapis-client/build.gradle.kts`);
 * `ClientBundleRoutesTest` keeps them together.
 */
internal const val CLIENT_CHUNK_DIR = "chunks"

/**
 * `<id>.<20 hex contenthash>.js`, nothing else: no separator, no source map, no licence file, no precompressed sibling. The
 * name carries the content hash, so a chunk URL never changes its bytes.
 */
internal val CLIENT_CHUNK_NAME = Regex("^[0-9a-z_-]{1,64}\\.[0-9a-f]{20}\\.js$")

/** Upper bound of list entries parsed from `Accept-Encoding` and `If-None-Match` (both are attacker-controlled). */
private const val MAX_HEADER_ENTRIES = 32

/** The encodings the client build prepares (`lapis-client/build-tools/precompress.mjs`), in the order the server prefers them. */
internal enum class ClientEncoding(
    val token: String,
    val suffix: String?,
) {
    BROTLI("br", "br"),
    GZIP("gzip", "gz"),
    IDENTITY("identity", null),
}

/**
 * The best encoding of [available] that [acceptEncoding] allows: br before gzip before identity. `q=0` (or a malformed `q`)
 * excludes a coding; `*` stands for every coding not listed by name. Identity is the answer whenever nothing else fits (it is
 * never refused). Only the first [MAX_HEADER_ENTRIES] entries are read.
 */
internal fun chooseEncoding(
    acceptEncoding: String?,
    available: Set<ClientEncoding>,
): ClientEncoding {
    if (acceptEncoding == null) return ClientEncoding.IDENTITY
    val qualities = HashMap<String, Double>()
    acceptEncoding.splitToSequence(',').take(MAX_HEADER_ENTRIES).forEach { entry ->
        val parts = entry.split(';')
        val token = parts[0].trim().lowercase()
        if (token.isEmpty()) return@forEach
        val q = parts.drop(1).map { it.trim() }.firstOrNull { it.startsWith("q=", ignoreCase = true) }
        qualities[token] = if (q == null) 1.0 else q.substring(2).trim().toDoubleOrNull() ?: 0.0
    }
    return ClientEncoding.entries.firstOrNull { encoding ->
        encoding != ClientEncoding.IDENTITY &&
            encoding in available &&
            (qualities[encoding.token] ?: qualities["*"] ?: 0.0) > 0.0
    } ?: ClientEncoding.IDENTITY
}

/** Weak comparison of `If-None-Match` against [weakTag] (RFC 9110 13.1.2): comma list, optional `W/`, or `*`. */
internal fun ifNoneMatchMatches(
    header: String?,
    weakTag: String,
): Boolean {
    if (header == null) return false
    val opaque = weakTag.removePrefix("W/")
    return header.splitToSequence(',').take(MAX_HEADER_ENTRIES).any { entry ->
        val candidate = entry.trim()
        candidate == "*" || candidate.removePrefix("W/") == opaque
    }
}

/**
 * V1.9.394 "Client delivery" -- the client's own JavaScript, with caching and precompressed variants. Both routes are public
 * (the SPA loads them before anyone signs in) and set no CSP (the policy belongs to the shell).
 *
 * `GET /main.bundle.js`: `?v=<build id>` (stamped by [network.lapis.cloud.server.clientversion.ClientVersionHtml]) of the
 * CURRENT build is `immutable`; anything else is `no-cache`. The query value is compared only, never echoed or logged. The
 * `ETag` is weak on purpose: br, gzip and identity share it. The build id is computed once per process, so a client rebuilt
 * under a running server (development only) needs a restart.
 *
 * `GET /chunks/<name>`: `immutable`, because the content hash is part of the name (and the build id covers the names, since
 * the main bundle holds the chunk hash map). An unknown name -- an old tab after a deploy -- is an uncacheable 404, never
 * another chunk's code.
 */
internal fun Route.registerClientBundleRoutes(
    clientDistRoot: File,
    buildIdProvider: () -> String?,
) {
    val bundle = File(clientDistRoot, ClientBuildId.BUNDLE_FILE_NAME)
    val chunkDir = File(clientDistRoot, CLIENT_CHUNK_DIR)

    get("/${ClientBuildId.BUNDLE_FILE_NAME}") {
        val buildId = buildIdProvider()
        if (buildId == null || !bundle.isFile) {
            call.respondUncachedNotFound()
            return@get
        }
        val version = call.request.queryParameters["v"]
        val cacheControl =
            if (ClientBuildId.isWellFormed(version) && version == buildId) CLIENT_ASSETS_IMMUTABLE_CACHE_CONTROL else CLIENT_BUNDLE_NO_CACHE
        val tag = "W/\"$buildId\""
        call.response.header(HttpHeaders.CacheControl, cacheControl)
        call.response.header(HttpHeaders.ETag, tag)
        call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
        if (ifNoneMatchMatches(header = call.request.headers[HttpHeaders.IfNoneMatch], weakTag = tag)) {
            call.respond(HttpStatusCode.NotModified)
            return@get
        }
        call.respondClientScript(bundle)
    }

    // Direct requests for the variants: the catch-all excludes them with a 403, a plain 404 says nothing about them.
    listOf("br", "gz").forEach { suffix ->
        get("/${ClientBuildId.BUNDLE_FILE_NAME}.$suffix") { call.respondUncachedNotFound() }
    }

    // The tailcard takes everything under the prefix, so nothing there ever falls through to the root catch-all.
    get("/$CLIENT_CHUNK_DIR/{path...}") {
        val name = call.parameters.getAll("path")?.singleOrNull()
        val chunk = name?.takeIf { CLIENT_CHUNK_NAME.matches(it) }?.let { File(chunkDir, it) }
        if (chunk == null || !chunk.isFile) {
            call.respondUncachedNotFound()
            return@get
        }
        call.response.header(HttpHeaders.CacheControl, CLIENT_ASSETS_IMMUTABLE_CACHE_CONTROL)
        call.response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
        call.respondClientScript(chunk)
    }
}

private suspend fun ApplicationCall.respondUncachedNotFound() {
    response.header(HttpHeaders.CacheControl, "no-store")
    respond(HttpStatusCode.NotFound)
}

/** Sends [file] or its best precompressed sibling; identity stays open to the global `Compression` plugin as the fallback. */
private suspend fun ApplicationCall.respondClientScript(file: File) {
    val variants =
        ClientEncoding.entries
            .mapNotNull { encoding ->
                encoding.suffix?.let { suffix -> File(file.path + "." + suffix).takeIf { it.isFile }?.let { encoding to it } }
            }.toMap()
    val encoding = chooseEncoding(acceptEncoding = request.headers[HttpHeaders.AcceptEncoding], available = variants.keys)
    val variant = variants[encoding]
    val type = ContentType.Text.JavaScript.withCharset(Charsets.UTF_8)
    val content: OutgoingContent =
        if (variant == null) {
            LocalFileContent(file, type)
        } else {
            suppressCompression()
            response.header(HttpHeaders.ContentEncoding, encoding.token)
            LocalFileContent(variant, type)
        }
    respond(content)
}
