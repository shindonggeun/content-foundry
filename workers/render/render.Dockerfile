# 렌더 워커 이미지. 타임라인 스키마가 contracts/ 에 있어 저장소 루트에서 빌드한다.
#   docker build -f workers/render/render.Dockerfile -t content-foundry-render .
# 자원 한도와 실행 방법은 docs/infra-integration.md 의 "렌더 이미지" 에 있다.

# Remotion 4.0.551 이 고정한 Chromium headless shell. Remotion 은 받은 파일을 검사하지 않으므로 여기서 해시로 고정한다.
ARG CHROMIUM_VERSION=158.0.8127.2

FROM scratch AS chromium-amd64
ARG CHROMIUM_VERSION
ADD --checksum=sha256:37efc23c796de6a7ae6360b545434863e1c35d9cabc7fddc8036e8c6e00697e8 \
    https://remotion.media/chromium-headless-shell-linux-x64-${CHROMIUM_VERSION}.zip?clear /chromium.zip

FROM scratch AS chromium-arm64
ARG CHROMIUM_VERSION
ADD --checksum=sha256:9d48943eb88a60d34d0c4213f59ceebc807b182fb28cbb4ee5283c047b81b26b \
    https://remotion.media/chromium-headless-shell-linux-arm64-${CHROMIUM_VERSION}.zip?clear /chromium.zip

FROM chromium-${TARGETARCH} AS chromium

FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7 AS jre

# Remotion 이 고친 Chromium 은 glibc 2.35 이상에서만 쓰인다. trixie 는 2.41 이다.
FROM node:26.15.1-trixie-slim@sha256:a74d637856659a6f5bb7e8e815a0c9c0be1901711ae0d0279c1e8a53e8d0c27e AS node

FROM node AS build
RUN apt-get update && apt-get install -y --no-install-recommends unzip
WORKDIR /app/workers/render
COPY workers/render/package.json workers/render/package-lock.json ./
RUN npm ci --omit=dev --ignore-scripts --no-audit --no-fund
COPY --from=chromium /chromium.zip /tmp/
COPY workers/render/scripts/install-chromium.mjs scripts/
ARG CHROMIUM_VERSION
RUN node scripts/install-chromium.mjs /tmp/chromium.zip "$CHROMIUM_VERSION"

FROM node
# libnss3 과 libexpat1 은 Chromium 이 쓰고, tini 는 종료 신호를 전하고 끝난 자식 프로세스를 거둔다.
# FFmpeg 과 FFprobe 는 Remotion 에 든 것을, 한글 폰트는 fonts/ 의 파일을 쓴다.
# 권한을 올릴 수 있는 setuid 와 setgid 표시는 쓰지 않으므로 지운다.
RUN apt-get update \
    && apt-get install -y --no-install-recommends libexpat1 libnss3 tini \
    && rm -rf /var/lib/apt/lists/* \
    && useradd --uid 10001 --user-group --no-create-home --home-dir /tmp render \
    && find / -xdev -type f -perm /6000 -exec chmod a-s {} +
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
ENV JAVA_HOME=/opt/java/openjdk PATH=/opt/java/openjdk/bin:$PATH HOME=/tmp NODE_ENV=production

# Remotion 은 작업 폴더를 기준으로 Chromium 을 찾는다. 다른 폴더에서 실행하면 다시 받으려고 한다.
WORKDIR /app/workers/render
COPY --from=build /app/workers/render/node_modules node_modules
COPY contracts/timeline.schema.json /app/contracts/
COPY workers/render/package.json workers/render/tsconfig.json ./
COPY workers/render/fonts fonts
COPY workers/render/src src
COPY workers/render/scripts scripts
# 결과와 중간 파일을 쓰는 폴더. 이 폴더와 /tmp 말고는 읽기 전용으로 띄울 수 있다.
RUN install -d -o render -g render out

USER 10001:10001
ENTRYPOINT ["tini", "-g", "--"]
# 렌더 작업을 받는 Kotlin worker 가 생기기 전까지는 5초 한글 영상을 만들어 이미지를 확인한다.
CMD ["node", "scripts/render-spike.mjs"]
