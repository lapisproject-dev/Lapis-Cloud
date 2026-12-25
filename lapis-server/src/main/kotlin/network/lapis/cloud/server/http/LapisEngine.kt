package network.lapis.cloud.server.http

import io.ktor.server.application.Application
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.connector
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationEngine

/**
 * V1.9.392 -- the Netty engine settings of the real server, in one place so a test can start the very same engine on a free port.
 *
 * Time budget of `docker stop` (30 s grace): Netty <= 7 s, pollers <= 10 s, mail drain <= 8 s, pool close < 1 s.
 *
 * `callGroupSize` is deliberately left at Ktor's default: request bodies do not run on the call group (see [installRequestOffload]).
 */
internal fun NettyApplicationEngine.Configuration.applyLapisEngineSettings(
    port: Int = 8080,
    host: String = "0.0.0.0",
) {
    connector {
        this.port = port
        this.host = host
    }
    shutdownGracePeriod = 2_000
    shutdownTimeout = 5_000
}

/** V1.9.392 -- the only way the server builds its engine; `extraConfig` is for tests (for example a small `callGroupSize`). */
internal fun lapisEmbeddedServer(
    port: Int = 8080,
    host: String = "0.0.0.0",
    extraConfig: NettyApplicationEngine.Configuration.() -> Unit = {},
    module: Application.() -> Unit,
): EmbeddedServer<NettyApplicationEngine, NettyApplicationEngine.Configuration> =
    embeddedServer(
        factory = Netty,
        configure = {
            applyLapisEngineSettings(port = port, host = host)
            extraConfig()
        },
        module = { module() },
    )
