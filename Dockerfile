# Lapis Cloud -- production image for lapis-server (V1.9.93: built once per release tag by CI --
# .github/workflows/release-image.yml -- and published to ghcr.io; the servers pull it and no longer build), with the lapis-client production bundle baked
# in (served by the server itself via LAPIS_CLIENT_DIST_ROOT, same convention the pre-Docker
# systemd deployment already used -- see deploy/production/README.adoc).
#
# Two-stage build: JDK 25 build stage (Gradle needs a full JDK; also builds the Kotlin/JS client,
# which needs Node -- the Kotlin Gradle plugin downloads it into the Gradle cache automatically,
# no separate Node image needed) -> slim JDK 25 JRE runtime stage. Debian-based (not Alpine/musl):
# this app renders PDFs via Apache PDFBox (invoice/donation-receipt generation, see
# BeitragsrechnungPdfGenerator), which needs AWT font/rendering support that is unreliable on
# musl-based images without extra fontconfig plumbing -- not worth the risk for a document-
# generation feature this app actually depends on in production.
#
# Base images come from AWS's public ECR mirror of Docker's official images (Docker Hub's anonymous pull rate
# limit already broke the Postgres CI lane once, 2026-10-09) and are pinned by digest of the multi-arch index.
# To update: `docker buildx imagetools inspect public.ecr.aws/docker/library/eclipse-temurin:25-jdk` (and `25-jre`),
# copy the top-level Digest into the two FROM lines below, rebuild. There is no automatic update.
#
# V1.9.160: the registry is a build argument. The default is the ECR mirror; when its anonymous pull limit is hit (v0.37.0 and v0.37.2), CI
# runs scripts/ci-pick-base-registry.sh and passes the first registry that serves the pinned digests (mirror.gcr.io, then Docker Hub). The digest
# is the same on all of them, so only the origin of the bytes changes.
ARG BASE_REGISTRY=public.ecr.aws/docker/library

FROM ${BASE_REGISTRY}/eclipse-temurin:25-jdk@sha256:8c0a84ea11c8f6ed52600fc19f1040121f2a162998e9f50a5faebbbad9172dcc AS build
WORKDIR /workspace

# Copy build configuration first (Gradle wrapper, settings, version catalog, per-module
# build.gradle.kts) so dependency resolution layers cache independently of source changes.
COPY gradlew gradlew.bat build.gradle.kts settings.gradle.kts gradle.properties ./
COPY gradle ./gradle
COPY lapis-shared/build.gradle.kts ./lapis-shared/build.gradle.kts
COPY lapis-server/build.gradle.kts ./lapis-server/build.gradle.kts
COPY lapis-client/build.gradle.kts ./lapis-client/build.gradle.kts
COPY lapis-detekt-rules/build.gradle.kts ./lapis-detekt-rules/build.gradle.kts
COPY docs-render/build.gradle.kts ./docs-render/build.gradle.kts

# Now the full source tree.
COPY lapis-shared ./lapis-shared
COPY lapis-server ./lapis-server
COPY lapis-client ./lapis-client
COPY lapis-detekt-rules ./lapis-detekt-rules
COPY docs-render ./docs-render

# Step 1: JVM-only build -- compiles lapis-server and produces installDist. Split from the
# webpack step so the JVM exits completely before webpack starts, freeing ~1-2 GB RAM.
# Without the split, Gradle JVM + Node webpack worker together exceed the VPS RAM ceiling
# (no swap) and trigger the OOM killer (observed 2026-09-27 on netcup VPS 1000 G12, 8 GB RAM).
RUN ./gradlew --no-daemon :lapis-server:installDist

# Step 2: Kotlin/JS compile and webpack production bundle, in two separate RUN steps. Gradle cache from
# step 1 is preserved in the layer filesystem so npm/yarn packages are not re-downloaded.
# History of the Node heap cap: 3 GB, raised to 4 GB (2026-09-29): the bundle outgrew the old cap after a
# heavy day of client-side waves (Gliederungsverwaltung, Mitfahrerzentrale, an untrusted-text sanitization
# pass across 16 files) -- observed ERR_WORKER_OUT_OF_MEMORY on pdv2 (31 GB host) at 3072 MB.
# Raised again for V1.9.97 (2026-10-10): the first CI image build of the tag v0.31.0 failed with
# ERR_WORKER_OUT_OF_MEMORY at 4096 MB (the bundle grew with the encounter-room waves V1.9.90 -- V1.9.97).
# The cap is a build argument now: 6144 MB is the default, the release workflow passes 8192 MB (a
# GitHub-hosted runner has 16 GB). Only a heap ceiling, not a reservation.
# Split into two RUNs (V1.9.341, 2026-11-28): the first attempt of the v0.57.0 image build failed with
# 'cannot allocate memory' (a rerun succeeded). `--no-daemon` only affects the Gradle daemon; the Kotlin
# compile daemon (kotlin.daemon.jvmargs=-Xmx7g in gradle.properties) is still spawned and lingers idle,
# holding memory next to the 8 GB Node heap on a 16 GB runner. Step 2a runs the Kotlin/JS compile only, so
# that daemon lives and dies inside its RUN. Step 2b then runs webpack in a fresh process tree with a
# 1 GB Gradle JVM, so Node gets the memory. Same method as the Karma job in .github/workflows/ci.yml.
# Step 2a: Kotlin/JS compile only (also runs kotlinNpmInstall), no Node webpack.
RUN ./gradlew --no-daemon :lapis-client:jsProductionExecutableCompileSync

# Step 2b: webpack only. The ARG sits here so a changed Node heap does not invalidate the 2a layer.
ARG NODE_MAX_OLD_SPACE_MB=6144
# V1.9.394: precompressClientBundle also writes .br/.gz next to the bundle, the chunks and the WASM (brotli q11, slow on purpose).
RUN NODE_OPTIONS=--max-old-space-size=${NODE_MAX_OLD_SPACE_MB} ./gradlew --no-daemon -Dorg.gradle.jvmargs=-Xmx1g :lapis-client:jsBrowserProductionWebpack :lapis-client:precompressClientBundle

FROM ${BASE_REGISTRY}/eclipse-temurin:25-jre@sha256:fcd7fd7b387f94bb2ac461478a7436ad8e349924c374ea8313919624dceae636 AS runtime

# V1.0 Videokonferenzen, Wave 2 "Aufzeichnung": ConferenceRecordingConfig.probeFfmpegAvailable
# shells out to a plain `ffmpeg` on PATH to compose the raw per-track Egress recordings into a
# single gallery video -- see that class's own KDoc "Why an external ffmpeg binary, not
# org.bytedeco:ffmpeg-platform". Without this, the server degrades honestly (recording composition
# simply unavailable, logged once as a WARN at startup) rather than failing to start, but Wave 2
# needs the binary actually present to do anything. --no-install-recommends + apt list cleanup keeps
# this from dragging in X11/GUI dependencies ffmpeg's default recommends would otherwise pull in.
#
# Deliberately UNPINNED, unlike every image tag in deploy/production/docker-compose.yml (this
# repo's usual pin-exact-versions posture) -- apt, unlike a Docker registry, does not keep old
# package versions available once the base image's Debian release moves its own repo snapshot
# forward, so a hard `ffmpeg=<version>` pin would eventually break the build outright rather than
# drift quietly. Accepted tradeoff: whatever `ffmpeg` build the base image's Debian release ships
# at build time. Re-evaluate if this ever needs a specific ffmpeg feature/fix version.
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*

RUN groupadd --system lapiscloud && useradd --system --gid lapiscloud --home /app lapiscloud

WORKDIR /app
COPY --from=build /workspace/lapis-server/build/install/lapis-server ./server
COPY --from=build /workspace/lapis-client/build/kotlin-webpack/js/productionExecutable ./client
COPY --from=build /workspace/lapis-client/build/processedResources/js/main/index.html ./client/index.html

# Review finding: the webpack productionExecutable directory also contains main.bundle.js.map
# (~9.5MB) and main.bundle.js.LICENSE.txt. The Ktor server's staticFiles("/", clientDistRoot) would
# happily serve both to anyone -- unnecessary attack surface (reveals internal Kotlin/JS module/file
# structure via the source map) and image bloat, not a secrets leak but no reason to ship it either.
# V1.9.360: the lazy chunks have the same two files. V1.9.394: they live under chunks/, so both directories are covered.
RUN rm -f ./client/*.js.map ./client/*.js.LICENSE.txt ./client/chunks/*.js.map ./client/chunks/*.js.LICENSE.txt

# LAPIS_DOCUMENT_STORAGE_ROOT / LAPIS_EGRESS_OUTPUT_HOST_DIR targets -- named volumes are mounted
# here in production compose so uploaded documents / raw Egress recordings survive container
# recreation (image rebuilds, redeploys). egress-out is shared with the sibling `egress` container
# (mounted there at ConferenceRecordingConfig's outputContainerDir, `/out`) -- both paths point at
# the SAME underlying volume, see that class's KDoc "Two deliberately separate output-directory env
# vars" for why they are never collapsed into one.
RUN mkdir -p /app/document-storage /app/egress-out && chown -R lapiscloud:lapiscloud /app

USER lapiscloud

# V1.9.38: the storage zone of every class-A system timestamp. Never change on an existing instance --
# see docs/architecture/time-and-timezones.adoc. (Also pinned in the start script via -Duser.timezone=UTC.)
ENV TZ=UTC
ENV LAPIS_CLIENT_DIST_ROOT=/app/client
ENV LAPIS_DOCUMENT_STORAGE_ROOT=/app/document-storage
ENV LAPIS_EGRESS_OUTPUT_HOST_DIR=/app/egress-out

EXPOSE 8080

ENTRYPOINT ["/app/server/bin/lapis-server"]
