package network.lapis.cloud.server.mcp

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotBeBlank
import network.lapis.cloud.server.db.SourceScan
import java.io.File

/**
 * Source-scan tripwire: the version the MCP server reports (`MCP_SERVER_VERSION`) must equal the project version in the root
 * `build.gradle.kts`. The project version is a hard-coded string bumped by hand at each release; 0.61.1 shipped with the old
 * MCP string because nothing compared the two.
 */
class McpServerVersionTripwireTest :
    FunSpec({
        test("MCP_SERVER_VERSION equals the project version in build.gradle.kts") {
            val rootBuild =
                listOf(File("../build.gradle.kts"), File("build.gradle.kts")).first { it.exists() }.readText()
            val versionPattern = Regex("""(?m)^\s*version\s*=\s*"([0-9]+\.[0-9]+\.[0-9]+)"""")
            val projectVersion = (versionPattern.find(rootBuild)?.groupValues?.last()).orEmpty()
            projectVersion.shouldNotBeBlank()
            val protocol =
                File(SourceScan.mainRoot(), "network/lapis/cloud/server/mcp/transport/McpProtocol.kt").readText()
            val mcpPattern = Regex("""MCP_SERVER_VERSION\s*=\s*"([^"]+)"""")
            val mcpVersion = (mcpPattern.find(protocol)?.groupValues?.last()).orEmpty()
            mcpVersion shouldBe projectVersion
        }
    })
