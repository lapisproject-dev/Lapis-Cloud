package network.lapis.cloud.server.deploy

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.io.File

/** V1.9.390 -- the generic compose template carries the container-operations settings, and the JVM flags are what the docs say. */
class ExampleComposeOperationsTest :
    FunSpec({
        val repoRoot = File("..").canonicalFile
        val compose = File(repoRoot, "deploy/example/docker-compose.yml").readText()

        test("lapis-server has a /healthz healthcheck with start_period and a 30 s stop grace period") {
            compose shouldContain "healthcheck:"
            compose shouldContain "/healthz"
            compose shouldContain "start_period:"
            compose shouldContain "stop_grace_period: 30s"
        }

        test("the pool and JVM settings are passed through") {
            compose shouldContain "LAPIS_DB_POOL_SIZE:"
            compose shouldContain "LAPIS_DB_CONNECTION_TIMEOUT_MS:"
            compose shouldContain "JAVA_OPTS:"
        }

        test(".env.example documents the three variables") {
            val env = File(repoRoot, "deploy/example/.env.example").readText()
            env shouldContain "LAPIS_DB_POOL_SIZE"
            env shouldContain "LAPIS_DB_CONNECTION_TIMEOUT_MS"
            env shouldContain "LAPIS_JAVA_OPTS"
        }

        test("the start script defaults exit on OOM, fix the heap share explicitly and never enable heap dumps") {
            val gradle = File(repoRoot, "lapis-server/build.gradle.kts").readText()
            gradle shouldContain "-XX:+ExitOnOutOfMemoryError"
            gradle shouldContain "-XX:MaxRAMPercentage="
            gradle shouldNotContain "\"-XX:+HeapDumpOnOutOfMemoryError\""
        }
    })
