# 관리 화면 이미지. OpenAPI 에서 타입을 만들기 때문에 저장소 루트에서 빌드한다.
#   docker build -f frontend/web.Dockerfile -t content-foundry-web:<커밋 SHA> .
# 실행 구성은 docker-compose-web.yml, 절차는 docs/infra-integration.md 의 "API 와 웹 배포" 에 있다.

# 결과가 JS 뿐이라 빌드하는 쪽 구조로 만든다. 마지막 단계에 RUN 을 두지 않아
# x86_64 에서 ARM64 이미지를 만들 때도 에뮬레이터가 필요 없다.
FROM --platform=$BUILDPLATFORM node:26.15.1-trixie-slim@sha256:a74d637856659a6f5bb7e8e815a0c9c0be1901711ae0d0279c1e8a53e8d0c27e AS build
ENV NEXT_TELEMETRY_DISABLED=1
WORKDIR /src/frontend
COPY frontend/package.json frontend/package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY contracts/openapi.yaml ../contracts/
COPY frontend/ ./
# next start 가 next.config.ts 를 읽으려면 SWC 가 필요하고, 없으면 뜰 때마다 인터넷에서 받는다. JS 로 바꿔 둔다
RUN npm run build \
    && rm -rf .next/cache \
    && npx tsc --target es2022 --module esnext --moduleResolution bundler --skipLibCheck --outDir /config next.config.ts
# 선택 의존성(sharp, SWC)은 CPU 구조별 바이너리이고 실행할 때 쓰지 않는다. 뺐는지도 확인한다
RUN --mount=type=cache,target=/root/.npm rm -rf node_modules \
    && npm ci --omit=dev --omit=optional --no-audit --no-fund \
    && ! find node_modules -name '*.node' | grep .

FROM node:26.15.1-trixie-slim@sha256:a74d637856659a6f5bb7e8e815a0c9c0be1901711ae0d0279c1e8a53e8d0c27e
ENV NODE_ENV=production NEXT_TELEMETRY_DISABLED=1
WORKDIR /app
# 파일 주인은 root 다. 실행 사용자는 자기 코드를 고칠 수 없다
COPY --from=build /src/frontend/node_modules node_modules
COPY --from=build /src/frontend/package.json /config/next.config.js ./
COPY --from=build /src/frontend/public public
COPY --from=build /src/frontend/.next .next
USER 10001:10001
EXPOSE 3000
# npm 을 거치지 않아야 종료 신호가 Next.js 에 바로 닿는다
ENTRYPOINT ["node", "node_modules/next/dist/bin/next", "start", "-H", "0.0.0.0", "-p", "3000"]
