# API 이미지. 관리 화면과 같은 방식으로 저장소 루트에서 빌드한다.
#   docker build -f backend/apps/api/api.Dockerfile -t content-foundry-api:<커밋 SHA> .
# 실행 구성은 docker-compose-api.yml, 절차는 docs/infra-integration.md 의 "API 와 웹 dev 배포" 에 있다.

# jar 는 CPU 구조와 상관없으므로 빌드하는 쪽 구조로 만든다. 마지막 단계에 RUN 을 두지 않아
# x86_64 에서 ARM64 이미지를 만들 때도 에뮬레이터가 필요 없다.
FROM --platform=$BUILDPLATFORM eclipse-temurin:21.0.13.1_2-jdk-noble@sha256:94b1944cddd1829ecf6adec6f7b0dd9eb8727320d91309cf053ee9429baf5630 AS build
WORKDIR /src
# 받을 파일은 api.Dockerfile.dockerignore 가 정한다
COPY backend/ ./
RUN --mount=type=cache,target=/root/.gradle sh gradlew --no-daemon :apps:api:bootJar \
    && java -Djarmode=tools -jar apps/api/build/libs/api.jar extract --layers --destination /layers \
    && mkdir /empty

FROM eclipse-temurin:21.0.13.1_2-jre-noble@sha256:24993b031606539deb2743c4623a63285995177fcabbf8f99378a241dddab5f7
WORKDIR /app
# 파일 주인은 root 다. 실행 사용자는 자기 코드를 고칠 수 없다
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
# ChatGPT 토큰 폴더(docker-compose-api.yml 의 볼륨 자리). 빈 볼륨은 처음 붙일 때 이 폴더의 주인과 권한을 물려받는다
COPY --from=build --chown=10001:10001 --chmod=700 /empty/ /var/lib/content-foundry/chatgpt/
# 컨테이너 안에서만 모든 주소로 연다. 기본값 127.0.0.1 이면 화면 서버가 닿지 못한다. 포트는 호스트에 열지 않는다
ENV SERVER_ADDRESS=0.0.0.0
USER 10001:10001
EXPOSE 18080
# heap 은 메모리 한도의 절반까지 쓰고, 부족하면 종료해 Compose 가 다시 띄우게 한다
ENTRYPOINT ["java", "-XX:MaxRAMPercentage=50", "-XX:+ExitOnOutOfMemoryError", "-jar", "api.jar"]
