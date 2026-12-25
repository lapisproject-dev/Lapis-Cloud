# Lapis Cloud egress template: a stock fork of livekit/egress v1.13.0 template-default (Apache-2.0)
# plus one CSS file, see NOTICE.adoc. Served by nginx for the egress service (`template_base`).
#
# Base images are pinned by digest (resolved 2026-12-14, identical on public.ecr.aws, mirror.gcr.io and
# docker.io; scripts/ci-pick-base-registry.sh picks the registry). To bump: pull the tag, copy the
# top-level digest here. There is no automatic update.
ARG BASE_REGISTRY=public.ecr.aws/docker/library

FROM ${BASE_REGISTRY}/node:22-alpine@sha256:2dcba0c1231f6aeb65339ab6c76a46f4c1e5f697de5a48243abdcbf50edbc498 AS build
WORKDIR /app
# pnpm version matches the lockfile (lockfileVersion 9.0, as upstream).
RUN npm install -g pnpm@9.15.9
COPY package.json pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile --ignore-scripts
COPY . .
RUN pnpm build

FROM ${BASE_REGISTRY}/nginx:1.28-alpine@sha256:a8b39bd9cf0f83869a2162827a0caf6137ddf759d50a171451b335cecc87d236
COPY nginx.conf /etc/nginx/nginx.conf
COPY --from=build /app/build /usr/share/nginx/html
RUN nginx -t -c /etc/nginx/nginx.conf
USER nginx
EXPOSE 8080
# The stock entrypoint scripts rewrite files under /etc/nginx as root; with USER nginx and a read-only
# root filesystem they must not run.
ENTRYPOINT []
CMD ["nginx", "-g", "daemon off;"]
