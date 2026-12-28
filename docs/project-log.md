# 설계 및 검증 기록

## 2026-12-21 · 설계 준비

| 확인 항목 | 결과 |
| --- | --- |
| 시작 상태 | Content Foundry `develop`의 시작 커밋 `da2a255`, 로컬 추적 ref `origin/main`. 시작 시 추적 파일은 `README.md` |
| 원격 기준 | `git ls-remote --symref origin HEAD refs/heads/develop`에서 원격 기본 브랜치 `main` 확인 |
| 기준 자료 | D 드라이브의 두 Markdown과 도식 PNG를 분석하고 요청된 `docs/` 이름으로 보존. 도식의 제어 계층, Kafka 파이프라인, 승인을 명세의 상태 및 로드맵과 대조 |
| 시각 자료 해석 | 도식의 DISCOVERY~PUBLISH는 콘텐츠 단계에 해당하고, P0~P6는 구현 로드맵에 해당한다. 도식의 홈랩 배치는 검토 후보로 유지 |
| Infra 참조 | 원격 `main`, 로컬 HEAD, 로컬 추적 ref가 `c71b1e043396daa1c4ffdc5770204d16a53005fa`로 일치. 운영 브로커·공유 서비스·외부 계정의 실제 상태는 확인 대기. [Infra 기준 커밋](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa) |
| Commerce Foundry 참조 | 로컬 `4528eef67`의 기능·버그 이슈와 PR 템플릿에서 제목, 완료 기준, 검증 내역, 운영 영향, 이슈 연결 방식을 가져와 적용 |
| 문서와 템플릿 검증 | 원본 세 파일의 바이트 일치, PNG 3000×1900 무결성, 저장소 내부 Markdown 링크와 이미지, 이슈 템플릿 YAML, PR·커밋 양식 경로, 인수 ID 23개 유일성, Git whitespace 확인 |
| P0/P1 실행 증거 | 미실행. 이번 작업 범위는 설계와 저장소 템플릿이며, 실제 로컬 런타임 및 통합 검증은 각 단계 구현 시 수행 |
| 외부 작업 | 공개 Infra 소스와 GitHub 문서 조회. 공유 인프라 적용, 유료 API, 실제 업로드는 승인 대기 범위 |

## 2026-12-23 · v4.0 명세 반영

| 확인 항목 | 결과 |
| --- | --- |
| 기준 자료 | 2026-12-21 개정한 v4.0 명세, 구현 프롬프트, 도식을 원본 그대로 교체. 두 Markdown은 줄바꿈을 제외하고, PNG는 바이트까지 원본과 일치 |
| 하위 문서 대조 | 자막·시각 검수 토픽, 예산과 음성·자막 테이블, 예산 API, Remotion 렌더 구조, 백엔드 디렉터리 이름을 v4.0에 맞춤 |
| 번호 충돌 | ADR-006, ADR-007의 뜻이 두 문서에서 달라 저장소 결정을 ADR-011~015로 이동. ADR-016에 기록 |
| 인수 ID | P0-07, P1-18~22 추가. 기존 ID의 번호와 뜻은 유지 |
| 실행 증거 | 문서 변경이며 P0/P1 통합 테스트는 이 작업에서 실행하지 않음 |

## 2026-12-23 · 백엔드 뼈대와 CI (#14)

| 확인 항목 | 결과 |
| --- | --- |
| 버전 | JDK 21, Gradle 8.14.3, Kotlin 2.2.21, Spring Boot 4.0.5, Jackson 3.1.0, Flyway 11.14.1, PostgreSQL 17.9(드라이버 42.7.10), Kafka 4.3.1(클라이언트 4.1.2), Testcontainers 2.0.4 |
| 의존성 잠금 | `LockMode.STRICT`. 빠져 있던 `testRuntimeClasspath`를 포함해 모든 구성을 잠금 |
| 로컬 실행 | Windows 11, Docker 없음. 앱 기동과 health, 토픽 목록, 건너뛰기 조건 테스트 4건 통과. 컨테이너 테스트 4건은 건너뜀 |
| P0-02, P0-03 | PostgreSQL migration과 Kafka 왕복은 PR의 `backend-ci`에서 실행. 통과 여부는 해당 실행 결과를 따른다 |
| 인프라 구성 | PostgreSQL, Kafka, MinIO는 Infra 레포가 담당([ADR-018](decisions.md)). 비공개 object 확인(P0-04)은 저장 어댑터 작업으로 이동 |
| 미실행 | Infra 레포의 PostgreSQL에 연결한 `make dev`, ARM64 실행 |

## 2026-12-23 · 한글 자막 렌더 확인 (#15)

| 확인 항목 | 결과 |
| --- | --- |
| 버전 | Node 26.13.0, Remotion 4.0.551, Chromium headless shell 158.0.8127.2, Noto Sans KR 5.3.2, React 19.3.1 |
| P0-07 | Windows 11에서 1080×1920, 30fps, 150프레임, 5.013초, H.264/AAC 48kHz. 연속 2회 렌더의 SHA-256이 `2523fad8…bb0667`로 같음 |
| 육안 확인 | 30, 90프레임 캡처에서 한글 글리프와 두 줄 줄바꿈 정상. 사람의 최종 확인은 PR에서 진행 |
| 입력 거절 | 겹침, 영상 길이 초과, 1프레임 미만, NFC가 아닌 한글, 빈 줄, 3줄, 23자 이상, 누락·추가 필드 거절 |
| 발견한 문제 | 설치된 Chrome 158에서 렌더 도중 브라우저가 종료되어 2회 중 1회 실패. 고정 headless shell로 바꾼 뒤 2회 모두 정상([ADR-019](decisions.md)) |
| 미실행 | Linux·ARM64 렌더, CI 렌더(#17) |

## 2026-12-23 · 계약 스키마와 가짜 공급사 (#16)

| 확인 항목 | 결과 |
| --- | --- |
| 추가한 계약 | OpenAPI 3.1 초안(경로 12개, 작업 13개), 이벤트 봉투·근거·에셋·사용량 스키마 4개와 fixture. 스키마로 막지 못하는 규칙은 [계약 문서](contracts.md)에 정리 |
| P0-05 | 정상 fixture 19건 통과, 잘못된 fixture 95건은 정해 둔 위치에서만 거절. 최상위 키를 하나씩 지운 사례도 모두 거절. 같은 fixture를 Ajv 8.20.0으로, OpenAPI 문서를 `openapi-spec-validator`로 한 번 더 확인해 문제 없음(수동 실행, CI에는 없음) |
| 버전 | Spring Boot 4.0.5 → 4.0.11(CVE-2026-59414, CVE-2026-22753 수정). 함께 바뀐 주요 버전은 Spring Framework 7.0.12, Spring Security 7.0.10, Tomcat 11.0.30, Jackson 3.1.9, Logback 1.5.38, PostgreSQL 드라이버 42.7.15, Testcontainers 2.0.5. Flyway 11.14.1과 Kafka 클라이언트 4.1.2는 그대로 |
| 공급사 | `fake`만 있고 기본값과 대체 경로가 없음. `PROVIDER_MODE`가 없거나 `openai`이면 worker가 기동하지 않음. 같은 요청 키로 다시 제출하면 예외가 나고 제출 횟수가 남음 |
| 인증 | health 조회를 뺀 경로는 인증 없이 부르면 401. 인증 방식은 #18에서 정함 |
| 역할 실행 | 빌드한 jar로 `worker`, `orchestrator` 기동과 `api,worker`, `api,workr` 거절 확인. 두 역할은 아직 할 일이 없어 기동 직후 정상 종료함 |
| 발견한 문제 | `backend/.env`에 적은 `SPRING_PROFILES_ACTIVE`는 무시되고 API로 기동함. `spring.profiles.active`로 적으면 동작하므로 `.env.example`에 안내하고, 테스트는 역할을 고정해 이 파일의 영향을 받지 않게 함 |
| 로컬 실행 | Windows 11, Docker 없음. `./gradlew test bootJar`에서 211건 통과, 컨테이너 테스트 4건 건너뜀 |
| 미실행 | PostgreSQL migration과 Kafka 왕복(봉투를 새 fixture로 바꿈)은 PR의 `backend-ci`에서 실행. 실제 DB에 연결한 API 기동 |

## 2026-12-23 · CI와 실행 절차 (#17)

| 확인 항목 | 결과 |
| --- | --- |
| 환경 | CI는 ubuntu-26.04(x86_64), Temurin JDK 21, Node 26, PostgreSQL 17.9, Kafka 4.3.1. 로컬은 Windows 11, Docker 없음 |
| P0-06 백엔드 | [backend-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51290818468)에서 215건 통과, 건너뜀 0건. 임시 PostgreSQL에 연결한 API를 같은 포트와 DB로 두 번 시작하고 종료. 매번 health 200, 인증 없는 요청 401, SIGTERM 종료 코드 143. `orchestrator`와 `worker`는 종료 코드 0 |
| P0-06 렌더 | [render-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51290818486)에서 타입 검사, 테스트 6건, 5.013초 영상 렌더 통과. Linux 결과의 SHA-256은 Windows와 다름 |
| 실패 감지 | 일부러 깨뜨린 임시 커밋에서 [backend-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51290311218)와 [render-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51290311331)가 모두 실패하고 보고서와 로그를 보관. 임시 커밋은 제거 |
| 자격증명 | dev, prod 자격증명과 저장소 secret 없이 통과. CI DB의 계정은 실행이 끝나면 사라지는 값 |
| README | Windows PowerShell 명령 중 테스트와 렌더를 실제로 실행. API 실행 명령은 접속할 DB가 없어 미실행 |
| 미실행 | Infra 레포의 PostgreSQL에 연결한 API 실행, ARM64 실행, heap 사용량 측정 |

### P0 결과

| 인수 ID | 결과 |
| --- | --- |
| P0-01 | 통과. clean checkout 빌드와 엄격한 의존성 잠금(#14, `backend-ci`) |
| P0-02, P0-03 | 통과. PostgreSQL migration과 Kafka 왕복(`backend-ci`) |
| P0-04 | P0에서 제외([ADR-018](decisions.md)). 2026-12-26에 #42에서 확인 |
| P0-05 | 통과(#16) |
| P0-06 | 통과. 단, heap 사용량은 측정하지 않음 |
| P0-07 | 통과. 렌더와 규격, 입력 거절에 더해 2026-12-25에 사용자가 [render-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51737682841) 영상의 한글 자막을 확인 |

2026-12-25에 P0를 종료하고 P1을 시작했다. ARM64는 배포 대상을 정하는 P4 전에 확인한다.

## 2026-12-25 · 로그인, 채널, 요청 멱등 (#18 첫 PR)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V2 migration, 로그인·로그아웃·세션 조회, CSRF, 채널 등록·목록, 요청 멱등. 발굴 접수와 작업 조회는 둘째 PR |
| 로컬 실행 | Windows 11, Docker 없음. `./gradlew test bootJar --rerun-tasks`에서 328건 중 291건 통과, 실패 0건, 건너뜀 37건(PostgreSQL 35, Kafka 2) |
| CI 실행 | [backend-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51749093131)(ubuntu-26.04)에서 333건 통과, 건너뜀 0건. PostgreSQL 40건과 Kafka 2건 포함. P1-24와 P1-12, P1-15의 채널 등록·목록 부분 확인 |
| 검토 | DB, 보안, 워크플로, 계층, 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 지적은 V2를 머지하기 전에 반영 |
| 남은 위험 | 로그인 시도 제한과 Host 검증이 없음([ADR-022](decisions.md)). 같은 키의 요청이 몰리면 연결 풀 4개가 최대 10초 묶일 수 있음 |

## 2026-12-25 · 발굴 작업 접수와 조회 (#18 둘째 PR)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `POST /api/v1/channels/{channelId}/discovery-runs`, `GET /api/v1/jobs/{jobId}`. 실제 발행은 #19 |
| 로컬 실행 | Windows 11, Docker 없음. `./gradlew test bootJar --rerun-tasks`에서 353건 중 304건 통과, 실패 0건, 건너뜀 49건(PostgreSQL 47, Kafka 2) |
| CI 실행 | [backend-ci](https://github.com/shindonggeun/content-foundry/actions/runs/51751938391)에서 365건 통과, 건너뜀 0건 |
| P1-12(작업 접수) | 같은 키로 동시에 8건을 보내면 커밋된 작업은 1건이고 8건 모두 같은 응답을 받음. 키가 서로 다르면 8건 |
| P1-15(작업 부분) | 멤버가 아닌 채널의 작업과 없는 작업이 `traceId`만 다른 같은 404. 승인과 SSE 부분은 #22 |
| P1-23 | 멱등, 작업, outbox, 감사 INSERT와 응답 저장을 하나씩 실패시키면 네 기록이 모두 남지 않고, 같은 키로 다시 보내면 성공 |
| 남은 위험 | #19 전까지 접수한 작업은 `READY`에 머문다. 채널마다 동시에 진행하는 발굴 수를 제한하지 않는다 |

## 2026-12-25 · ChatGPT 구독 연결 시험 준비 (#33)

시험 도구와 문서만 만들었다. **실제 로그인과 호출은 하지 않았고, 아래 항목은 모두 사용자 확인이 필요하다.** 실행 순서와 판정 기준은 [시험 문서](chatgpt-plan-spike.md)에 있다.

| 시험 항목 | 결과 |
| --- | --- |
| 로그인(`login`) | 미실행(사용자 확인 필요) |
| 모델 목록(`models`) | 미실행(사용자 확인 필요) |
| 스트리밍 호출(`probe stream`) | 미실행(사용자 확인 필요) |
| JSON Schema 출력(`probe json-schema`) | 미실행(사용자 확인 필요). 공식 문서에 지원 여부가 없음 |
| 일반 텍스트를 받아 앱에서 검증(`probe json-text`) | 미실행(사용자 확인 필요) |
| 함수 도구 호출(`probe function-call`) | 미실행(사용자 확인 필요). 검색 결과는 시험용 고정값 |
| 웹 검색(`probe web-search`) | 미실행(사용자 확인 필요) |
| 이미지 입력(`probe image`) | 미실행(사용자 확인 필요) |
| 한국어 긴 대본(`probe korean-long`) | 미실행(사용자 확인 필요) |
| 토큰 갱신(`refresh`) | 미실행(사용자 확인 필요) |
| 연결 해제(`logout`) | 미실행(사용자 확인 필요) |

| 준비 확인 | 결과 |
| --- | --- |
| 시험 도구 | `backend/spikes/chatgpt-plan`. API jar에 들어가지 않고, `CI` 환경변수가 있으면 외부 호출 전에 거절 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar --rerun-tasks`에서 431건 중 382건 통과, 실패 0건, 건너뜀 49건(PostgreSQL 47, Kafka 2). 새 시험 도구의 78건은 모두 실행했고 127.0.0.1의 가짜 서버만 사용 |
| 남은 위험 | 실제 응답 형식이 공식 문서와 다르면 시험이 실패할 수 있음. Windows에서는 실행해 보지 못했고, Windows 줄바꿈만 Linux에서 흉내 내 78건을 통과. 비공개 레포와 홈서버의 허용 여부는 OpenAI 답변이 필요 |

## 2026-12-25 · 관리 화면 뼈대, 로그인, 채널 목록 (#29)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | Next.js 16.5.3 관리 화면(로그인, 로그아웃, 채널 목록과 등록), 화면 서버와 API의 Host 검사, `web-ci`([ADR-030](decisions.md)) |
| 로컬 실행 | Linux x86_64, Node 22.24, Docker 없음. `web/`의 lint, 타입 검사, 테스트 71건, 빌드 통과. `./gradlew test bootJar`에서 452건 중 403건 통과, 실패 0건, 건너뜀 49건(PostgreSQL 47, Kafka 2) |
| 브라우저 확인 | 로컬 PostgreSQL 16과 실제 API, 빌드한 화면에 Chromium을 붙여 7건 통과(360×740). 로그인 전 채널 요청 없음, 두 번 눌러도 채널 1개, 응답을 잃은 뒤 같은 키로 재전송하면 1개이고 고쳐 보내면 409 안내, 세션이 끝나면 로그인 화면, 가로 스크롤 없음, HTML·브라우저 저장소·콘솔에 세션 값 없음 |
| P1-25 | 다른 Host 이름으로 부르면 화면, 정적 파일, 프록시 경로, API가 모두 400. 로그인은 올바른 비밀번호여도 세션이 생기지 않음 |
| SSE 조건 | 1초마다 이벤트를 보내는 임시 서버를 `next start` 뒤에 두고 4초 동안 읽음. gzip을 켜면 0줄, 끄면 이벤트 3건이 바로 도착. 30초 넘게 조용한 응답은 30초에 500으로 끊김 |
| 검토 | 화면, 보안, 전체 diff 검토에서 CRITICAL과 HIGH 0건. LOW 지적은 반영하거나 ADR-030의 남는 위험에 기록 |
| 미실행 | PostgreSQL·Kafka 컨테이너 테스트는 PR의 `backend-ci`에서 실행. 실제 폰에서 홈 화면 설치는 #41에서 확인. 403 `CHANNEL_ACCESS_DENIED`와 404는 화면 테스트의 가짜 응답으로만 확인 |

## 2026-12-25 · outbox 발행과 작업 수락 (#19)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `orchestrator`의 relay, `worker`의 명령 수락과 offset 확정([ADR-032](decisions.md)). 실행기, heartbeat, 완료는 #20, 재시도·lease 회수·DLT·취소는 #21 |
| 로컬 실행 | Linux x86_64, Docker 29.10.2. `./gradlew test bootJar`에서 API 모듈 436건 통과, 건너뜀 0건. PostgreSQL 17.9, Kafka 4.3.1(클라이언트 4.1.2), spring-kafka 4.0.10 |
| P1-02 | 발행 직전에 멈춘 relay의 행을 claim 만료 뒤 다른 relay가 원래 `eventId`로 발행. 토픽에 1건, 저장된 봉투와 같은 본문 |
| P1-03 | ACK 뒤 `SENT` 전에 멈추면 같은 `eventId`가 토픽에 2건. inbox 1건, 시도 1건, 실행 전달 1건이고 확정 offset은 2 |
| P1-04 | 시도 INSERT를 실패시키는 동안 작업 행이 그대로이고 inbox와 시도가 없으며 확정 offset은 0. 같은 파티션의 뒤 명령은 처리되지 않고 다른 파티션은 처리됨. 실패를 없애면 순서대로 수락 |
| P1-05 | 커밋 뒤 ACK 전에 멈추면 확정 offset은 0. 다시 온 명령은 중복으로 처리돼 lease와 시도 횟수가 그대로이고 offset만 확정 |
| P1-10(앞부분) | 깨진 봉투에서 소비를 멈추고 offset을 유지. 다시 시작해도 같은 레코드에서 멈추고 본문은 로그에 없음. DLT는 #21 |
| offset 대조 | 수락 테스트마다 확정 offset 앞의 모든 명령이 inbox에 있는지 확인 |
| 역할 기동 | `backend-startup.sh`에서 두 역할이 떠 있다가 SIGTERM에 143으로 종료하고 relay의 DB 조회에 오류가 없음. 보낼 명령이 없어 브로커에는 접속하지 않음 |
| 발견한 문제 | 레코드를 5개씩 읽으면 한 파티션의 재시도가 다른 파티션까지 17초 넘게 막음. 하나씩 읽게 바꿈. 없는 토픽의 행 4개가 같은 묶음의 정상 명령을 계속 막는 것을 검토에서 재현해, 실패한 토픽은 그 묶음에서 건너뛰게 바꿈 |
| 한계 | 프로세스 종료는 예외로 재현했고 `kill -9`는 쓰지 않음. 공유 브로커와 여러 worker 프로세스는 확인하지 않음 |
| 남은 위험 | 실행기를 넣은 뒤 #21 전에 worker가 죽으면 작업이 `RUNNING`으로 남는다. 깨진 봉투는 #21 전까지 사람이 처리한다 |

## 2026-12-26 · 파일 저장과 미리보기 (#42)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V3 `assets`, S3 저장 어댑터, 파일 접수·올리기·확정·조회·내려받기, 임시 파일 정리. 결정은 [ADR-033](decisions.md), 계약은 [파일 저장](contracts.md#파일-저장) |
| 로컬 실행 | Linux, 임시 PostgreSQL·Kafka·MinIO 컨테이너. `./gradlew test bootJar --rerun-tasks`에서 612건 통과, 실패와 건너뜀 0건. `STORAGE_*` 없이 `backend-startup.sh` 통과. `backend-ci` 결과는 PR에 기록 |
| P0-04 | 통과. 익명 읽기 거절, DB와 저장한 파일의 SHA-256·크기 일치 |
| P3-01~06 | 통과. 512MiB 파일은 heap 512MB에서 왕복 |
| 결함 주입 | 전송 제한 시간, 올리기 마감 조건, 저장소 서명의 로그 차단, 프록시 우회를 하나씩 빼면 해당 테스트가 실패하는 것을 확인 |
| MinIO 동작 | `CopyObject`는 `If-None-Match`를 무시하고 덮어씀. 조건부 `PutObject`는 기존 파일을 지킴 |
| 검토 | DB, 보안, 계층, 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 3건은 반영 |
| 남은 위험 | 홈서버 MinIO의 조건부 쓰기와 버킷 한정 계정은 확인하지 않음. 같은 파일을 다시 올리면 앞의 임시 파일이 최대 25시간쯤 남으므로 버킷 용량 제한이 필요. 사용자별 전송 상한이 없음. 프록시를 거친 큰 파일 전송은 #29에서 확인 |

## 2026-12-26 · 렌더 워커 이미지 (#77 일부)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `workers/render/render.Dockerfile`([ADR-040](decisions.md)). orchestrator와 worker 실행 구성, 작업 복구, 역할별 기동 확인은 #20 뒤 |
| 5초 렌더 | Docker 29.10.2, x86_64. `--network none`, UID 10001, 읽기 전용 루트, 모든 권한 제거 상태에서 1080×1920, 5.013초, H.264/AAC 영상 두 개. 한글 자막을 눈으로 확인 |
| 한도 | 45초 영상에서 메모리 최대 2.3GiB. 3GiB 성공, 2GiB와 1GiB는 메모리 초과로 실패하고 종료 코드 1. 379MiB 영상을 넣으면 메모리 2.5GiB, 임시 디스크 1.7GiB. 권장값과 근거는 [렌더 이미지](infra-integration.md#렌더-이미지) |
| 종료 신호 | 렌더 중 `docker stop`에 0.2초 안에 종료, 코드 143. 호스트에 남은 Chromium 없음. 출력 폴더에 `.build-*`가 남음 |
| 비밀값 | 이미지 설정과 이력, 파일 목록에서 `.env`, 개인키, 프록시 설정 0건. 허용한 폴더에 `.env.local`, `.pem`, `.key`를 넣어도 빌드에 들어가지 않음 |
| 발견한 문제 | `/tmp`를 256MiB tmpfs로 두면 큰 입력 영상에서 공간 부족으로 실패. 검토에서 찾아 재현했고 디스크 볼륨으로 바꾼 뒤 성공 |
| 검토 | 보안, 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 2건과 LOW 지적은 반영 |
| 잘못된 입력 | Chromium 버전이나 해시가 다르면 빌드 실패 |
| ARM64 | QEMU 에뮬레이션에서 빌드와 5초 렌더 성공(315초) |
| 미실행 | 실제 ARM64 장비, cgroup v2 호스트, CI의 이미지 빌드(워크플로 변경은 승인 대기), 레지스트리 업로드와 배포 |

## 2026-12-28 · orchestrator, worker, 렌더의 실행 구성 (#77 일부)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `docker-compose-orchestrator.yml`, `docker-compose-worker.yml`, `docker-compose-render.yml`과 [배포 절차, 한도, 권한 목록](infra-integration.md#orchestrator와-worker-배포)([ADR-049](decisions.md)). 배포하지 않음 |
| 환경 | Linux x86_64 4코어, Docker 29.10.2(cgroup v1), PostgreSQL 17.9, Kafka 4.3.1. 백엔드 이미지는 빌드 중 Maven 저장소가 429를 돌려줘, 호스트에서 만든 같은 커밋의 jar를 넣은 사본으로 만듦. 마지막 단계는 `api.Dockerfile`과 같음 |
| 기동 | 문서의 SQL로 만든 앱 계정과 빈 DB에서 API, orchestrator, worker 순서로 올림. UID 10001, 읽기 전용 루트, 재시작 0회. 두 역할에서 API의 18080 포트에 닿지 않음 |
| 권한 | 권한 없이 띄우면 30초마다 다시 구독하고, `Write`와 `Read`, 그룹 `Read`를 주자 재시작 없이 이어짐. 토픽 3개에 3,020건을 발행하고 그룹 두 개가 3,000건을 소비. worker의 작업 토픽 권한은 구독하는 코드가 없어 확인하지 못함 |
| 자원 | orchestrator 최대 226MiB, worker 149MiB(할 일 없음). 스레드 27개와 14개, 기동 12초와 5초. DB 연결 orchestrator 4개와 API 4개 |
| 종료 | `docker compose stop`에 worker 0.2초, 발행 중인 orchestrator 1.0초. 둘 다 코드 143이고 발행하다 남은 행 없음. 실행 중인 작업이 있는 worker는 코드에 작업이 없어 확인하지 못함 |
| 잘못된 설정 | 필수 변수가 없으면 Compose가 이름을 알리고 멈춤. VAPID 키를 일부만 주면 재시작을 되풀이하는데도 `up --wait`는 0으로 끝나, 재시작 횟수와 로그를 보도록 절차에 적음 |
| 재시작 | 같은 이미지에 `on-failure:3`을 주고 프로세스를 네 번 죽이면 세 번 다시 뜨고 네 번째에 코드 137로 멈춤 |
| 접속 주소 우회 | 다른 브리지의 컨테이너가 호스트에 연 포트에 닿는 것을 재현. `DOCKER-USER` 규칙에서 인터페이스 조건을 빼고 목적지 주소로 바꾸면 막히고, 호스트에서 연 접속은 그대로 됨. 절차의 규칙을 고침 |
| 검토 | 보안, 워크플로, 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 6건 중 5건을 고침: 순서와 되돌리기에서 작업이나 이벤트를 잃는 경우, 재시작이 작업을 계속 묶는 경우, API 절만 보고 배포하는 경우. 나머지 1건(DB 계정 공유)은 받아들인 한계로 적고 나눌 시점을 정함 |
| 렌더 | 5초와 45초 영상 성공, 결과를 꺼낸 뒤 볼륨까지 삭제. 파일 상한을 낮추면 `EFBIG`으로 실패하고 코드 1. 렌더 중 `stop`에 0.2초, 코드 143 |
| ARM64 | QEMU 에뮬레이션에서 두 역할이 CPU 한도 그대로 기동하고 재시작 0회. orchestrator는 두 그룹의 파티션을 받음. 에뮬레이션이라 기동에 199초와 82초가 걸렸고 실제 속도와는 다름 |
| 검토 반영 뒤 확인 | V11이 들어온 main 위에서 다시 만든 이미지로 세 역할의 기동과 종료(코드 143), 5초 렌더, Compose 검사 통과. 이때 Kafka는 띄우지 않음. 이벤트 처리량, 메모리, ARM64, 45초 렌더는 rebase 전의 값 |
| 미실행 | 실제 ARM64 서버, cgroup v2, SASL_SSL로 받는 Kafka, 메모리를 넘어 죽은 작업의 복구(#21), CI의 이미지 빌드(워크플로 변경은 승인 대기) |

## 2026-12-26 · 주제·콘텐츠·장면 저장과 조회 (#62)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V5 migration, 주제 등록, 콘텐츠 생성·목록·조회, revision 조회, 새 revision을 저장하는 내부 유스케이스, 내용 해시 `content-v1`, 상태 전이([ADR-036](decisions.md)). 편집 경로와 승인은 #22 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar --rerun-tasks`에서 507건 중 431건 통과, 실패 0건, 건너뜀 76건(PostgreSQL 74, Kafka 2). 건너뛴 테스트의 `backend-ci` 결과는 PR에 기록 |
| 임시 PostgreSQL 16 | 저장소 밖 사본에서 컨테이너 대신 임시 서버로 이름에 `Postgres`가 든 테스트 98건 통과. 대상 버전 17.9는 `backend-ci`가 확인 |
| 테스트가 결함을 잡는지 | 사본에서 revision 조회의 멤버십 조인을 빼거나 장면 자리 검사를 개수만 세게 바꾸면 해당 테스트가 실패 |
| 검토 | DB, 보안, 계층, 전체 diff 검토에서 CRITICAL과 HIGH 0건. 지적 중 다른 채널의 revision 조회 테스트, 장면 자리 검사, 주제 상태 확인의 잠금, 422의 `path` 표기를 반영 |
| 남은 위험 | V5가 적용된 DB에 더 낮은 번호의 migration이 나중에 들어오면 API가 기동하지 않는다. 사본에서 확인했고 빈 DB를 쓰는 CI는 잡지 못한다. 번호 순서대로 머지하거나 번호를 다시 매긴다 |

## 2026-12-27 · 파일 가져오기와 미리보기 화면 (#75)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 여러 파일 가져오기와 진행률, 이어서 다시 올리기, 미리보기와 내려받기, 이용 권리 표시, 저장소가 꺼졌을 때의 안내. 파일 본문과 확정은 화면 서버가 흘려보냄([ADR-030](decisions.md)) |
| 재현한 문제 | `proxy.ts`를 거치면 200MB가 10,449,920바이트로 잘려 도착하고, 답이 30초를 넘으면 500 |
| 메모리 | 512MiB를 올릴 때 프록시 한도만 늘리면 약 660MB, Route Handler는 약 675MB. 고른 방식은 512MiB 두 개를 동시에 올려 최대 163MB이고 SHA-256이 같음 |
| 로컬 실행 | Linux. lint, typecheck, build 통과, vitest 163건 통과. 임시 PostgreSQL 16과 실제 API로 Playwright 10건 통과. 이 중 파일 2건은 저장소가 없어 가짜 API 사용 |
| 결함 주입 | 완료 조건, 다시 올리기 전 상태 확인, `proxy.ts`의 경로 제외, GET 본문의 길이 표시를 하나씩 빼면 해당 시험이 실패 |
| 검토 | 화면, 보안, 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 1건과 LOW 지적은 반영 |
| 미실행 | 실제 MinIO까지 이어지는 화면 올리기, 실제 폰과 Safari·Firefox, H.264 재생, 5분을 넘는 실제 올리기 |
| 남은 위험 | API가 본문을 다 받기 전에 거절하고 끊으면 가끔 이유 대신 502가 보임. 파일 목록과 저장 용량 API가 없어 찾기와 용량 표시는 만들지 않음 |

## 2026-12-28 · 파일 보관함의 찾기와 저장 용량 화면 (#75 일부)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 채널의 파일 보관함(`/channels/files`), 종류와 이용 권리로 찾기, 전체와 종류별 저장 용량. 결정은 ADR-057. API, DB, 이벤트 변경 없음 |
| 로컬 실행 | Linux. `web/`의 lint, 타입 검사, 테스트 450건, 빌드 통과. 브라우저 테스트 36건 통과. 25건은 실제 API와 PostgreSQL 17.9, 11건은 가짜 API. 새 시험 중 빈 보관함은 실제 API, 거른 뒤 돌아오기는 가짜 API로 확인 |
| 흔들린 시험 | `session.test.tsx`의 만료 시험이 전체 실행 10번 중 1번 실패하고 다시 나타나지 않음. 이번에 바꾸지 않은 시험이고 200ms 뒤 만료되는 실제 시간에 기댐. 만료를 1ms로 줄이면 실패하므로 느린 실행이 원인으로 보이지만, 실패한 때의 로그가 없어 확정하지 못함 |
| 실제 데이터 | 임시 DB에 파일 45건을 넣고 360px와 1280px에서 확인. 20, 20, 5건으로 모두 읽고, 음성이면서 권리를 확인한 7건이 DB의 값과 같음. 용량 합계 일치, 가로 넘침 없음 |
| 돌아오기 | 거른 뒤 파일을 열었다 뒤로 와도 조건이 남음 |
| 저장소 꺼짐 | 저장소 설정이 없는 API에서도 목록과 용량을 보임 |
| 미실행 | 실제 iPhone과 Android 기기, 화면 낭독기, 실제 폰에서 영상을 앞뒤로 넘기는 확인 |
| 검토 | 화면 검토와 전체 diff 검토에서 CRITICAL과 HIGH 0건. MEDIUM 3건(결과를 낭독기에 알리지 않음, 항목의 권리 표시를 보는 시험 없음, 이 기록의 브라우저 테스트 구분)을 고침. 권리를 기록한 뒤 보관함이 앞 판정을 잠깐 보이던 것도 고침 |
| 남은 조건 | 다음 쪽을 받는 중에 가져오기가 끝나면 "더 보기"를 다시 눌러야 할 수 있음. 콘텐츠별 찾기와 장면에 연결하기는 #22 뒤. 증빙 이미지를 보관함에서 고르는 것은 만들지 않음 |

## 2026-12-26 · 2단계 인증과 로그인 시도 제한 (#64)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V6 migration, TOTP 등록·확인·해제, 복구 코드, 로그인과 코드 확인의 시도 제한, 기기 목록과 개별 로그아웃, 최근 2단계 인증 공통 검사([ADR-037](decisions.md)). 이 검사를 부르는 기능(계정 연결, 공개, 한도 변경)과 화면은 뒤 이슈 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test`에서 553건 중 476건 통과, 실패 0건, 건너뜀 77건(PostgreSQL·Kafka) |
| PostgreSQL | 컨테이너 대신 로컬 PostgreSQL 16.16에 연결하도록 바꾼 임시 사본에서 87건 모두 통과. 저장소의 테스트는 그대로 PostgreSQL 17.9 컨테이너를 쓰며, 그 결과는 PR의 `backend-ci`에서 확인 |
| P1-26 | 같은 TOTP 코드와 복구 코드를 동시에 8건 보내 1건만 성공. 등록 확인 중 감사 저장이 실패하면 모두 롤백. DB 행과 로그에 비밀값과 코드 원문 없음 |
| P1-27 | 앱 컨텍스트를 새로 띄워도 차단 유지, 무료 횟수를 다 쓴 뒤 동시 10건 중 비교는 1건, 신뢰하지 않는 주소의 `X-Forwarded-For` 무시 |
| 기동 | `backend-startup.sh`를 암호화 키 없이 로컬 PostgreSQL에서 실행해 통과 |
| 검토 | 계층, 보안, DB, 전체 diff 검토에서 CRITICAL 0건. HIGH 1건은 migration 병합 순서(V3보다 V6이 먼저 적용되면 뒤의 V3에서 기동 실패)라 PR에 적음. MEDIUM 지적은 모두 반영 |
| rebase 뒤 확인 | #19, #29, #42, #62가 들어온 main에 맞춰 다시 실행. 계약의 모든 경로에서 열어 둔 것을 뺀 나머지(파일, 주제, 콘텐츠 포함)가 대기 세션에 401 `MFA_REQUIRED`. `./gradlew test` 877건 중 701건 통과, 실패 0건, 건너뜀 176건. 임시 사본의 로컬 PostgreSQL 테스트 138건 중 129건 통과, Kafka 컨테이너가 필요한 9건은 실행하지 못해 `backend-ci`에서 확인. 화면의 lint, 타입 검사, 테스트, 빌드와 `api,dev` 프로필의 브라우저 확인 7건 통과 |
| 남은 위험 | 로그인 ID를 아는 사람이 소유자의 로그인을 최대 15분씩 늦출 수 있음. 끝난 세션의 접속 주소와 User-Agent를 지우는 기한이 없음. Host 검증과 프록시 구성은 #29, #41 |

## 2026-12-26 · API와 웹의 배포 파일과 절차 (#41 일부)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | API와 웹의 Dockerfile, Compose, [배포 절차](infra-integration.md#api와-웹-dev-배포)([ADR-041](decisions.md)). 실제 서버에는 접속하거나 배포하지 않음 |
| 환경 | 격리된 Linux x86_64 컨테이너, Docker 29.10.2, PostgreSQL 17.9, nginx 1.29. 외부 접속에 쓰는 프록시 인증서만 빌드용 기반 이미지에 더함 |
| 이미지 | x86_64와 ARM64 빌드 통과. ARM64는 QEMU 에뮬레이션에서 API health 200, 화면 200, 화면을 거친 API 401 확인. UID 10001로 돌고 `/app`에 쓸 수 있는 파일과 `.env`가 없음 |
| 기동과 종료 | 읽기 전용 파일 시스템과 자원 한도에서 두 서비스 모두 healthy. SIGTERM에 1초 안에 143으로 종료. 스트리밍 연결이 열린 화면 서버는 15초 뒤 강제 종료(137) |
| 프록시 | TLS nginx를 거쳐 로그인과 채널 조회 200, 로그인 전 401, 다른 Host 400, `/actuator` 404. 가짜 API가 1초마다 보낸 이벤트가 1초 간격으로 도착. 클라이언트가 적은 `X-Forwarded-For`는 전달되지 않음 |
| PR #83 코드 | `api,prod`에서 비밀번호만으로 로그인하면 채널 조회가 401 `MFA_REQUIRED`. `AUTH_MFA_REQUIRED`가 없으면 기동 거절. nginx가 전한 접속 주소가 세션에 기록됨 |
| 파일 업로드 | 처음에는 화면 서버를 거친 20MB가 10,460,392바이트로 잘림. #75가 들어온 main에서 TLS nginx부터 MinIO까지 띄워 다시 확인: 512MiB 두 개 동시 올리기, 확정, 내려받기의 SHA-256 일치, 68초 걸리는 느린 올리기 통과, 513MiB는 nginx가 413. 이때 컨테이너 메모리 최댓값은 API 245MB, 화면 서버 160MB |
| ChatGPT 토큰 폴더 | 빈 볼륨이 UID 10001, 권한 700으로 준비됨. 컨테이너에서 `chatgpt status`와 `logout`, 화면을 거친 상태 조회와 해제 통과. 폴더를 정하지 않으면 `logout`이 실패. 서버 네트워크를 쓰는 실행 방식은 `status`로 확인 |
| rebase 뒤 확인 | #75, #34, #20, #63이 들어온 main(V8)에서 두 이미지를 다시 빌드. x86_64는 기동, 401, `MFA_REQUIRED`, 다른 Host 400, SIGTERM 143 확인. ARM64는 빌드만 함 |
| DB | 앱 계정의 `CREATE TABLE`, `DROP TABLE`, migration 기록 삭제 거절. `log_statement=all`에서도 비밀번호 평문이 로그에 없음. 백업을 새 DB에 복원하고 이름을 바꿔 로그인과 채널 조회 통과. DB와 API가 서로 다른 서버인 구성은 시험하지 않음 |
| 문서의 예시 | 첫 관리자 생성(`compose run`), SSH 터널과 같은 주소에서 Chromium 로그인, `DOCKER-USER` 규칙으로 nginx가 아닌 주소만 차단(`--dport`로는 막히지 않음), 암호화한 백업의 복원. fail2ban 필터는 쿼리나 인코딩을 섞은 로그인 실패도 일치하고, 실제 차단은 실행하지 않음 |
| 검토 | 보안 검토와 전체 diff 검토에서 CRITICAL, HIGH 0건. MEDIUM 지적은 반영하거나 ADR-041의 남는 위험에 기록 |
| 되돌리기 | V6까지 적용한 DB에서 main 이미지가 정상 기동. **2단계 인증을 마치지 않은 세션이 채널 조회 200을 받으므로** 외부 노출을 먼저 닫아야 함 |
| 미실행 | 홈서버의 여유 자원 측정, 실제 ARM64 서버 실행, DNS·인증서·방화벽·Vault·fail2ban 적용, 폰의 이동통신망 접속, 실제 SSE API(#22)의 스트리밍, 컨테이너에서 ChatGPT `login` |

## 2026-12-26 · ChatGPT 계정 연결과 토큰 갱신 (#34)

실제 계정, 실제 OpenAI 서버, 홈서버는 쓰지 않았다. 모든 시험은 127.0.0.1의 가짜 인증 서버로 했다.

| 확인 항목 | 결과 |
| --- | --- |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar --rerun-tasks` 성공. API 506건 중 450건 통과, 실패 0건, 건너뜀 56건(Docker 필요). 구독 시험 도구 78건 통과 |
| 갱신 한 번 | JVM 두 개가 만료된 토큰을 동시에 만나도 갱신 요청은 한 번. 파일 잠금을 없앤 사본에서는 이 시험이 실패 |
| 응답 유실과 강제 종료 | 갱신 응답을 잃거나 요청 뒤 프로세스를 강제로 끝내면 다시 보내지 않고 재로그인 필요로 바뀜 |
| PostgreSQL | 저장소 밖 사본에서 컨테이너 대신 임시 PostgreSQL 16에 연결해 `*Postgres*` 66건 통과. 17.9는 `backend-ci` 결과를 따른다 |
| 명령 | 빌드한 jar의 `status`와 `logout`, 종료 코드 0·1·2·3, `LANG`이 없는 셸의 한글 출력 확인. `login`은 실제 서버로 가므로 jar로 실행하지 않음 |
| rebase 뒤 확인 | V3·V5·V6이 들어온 main에 맞추고, 해제와 예약 작업 동의 켜기에 최근 2단계 인증을 요구. `./gradlew test bootJar --rerun-tasks`에서 API 955건 중 771건 통과, 실패 0건, 건너뜀 184건(Docker 필요). 임시 PostgreSQL 16에서 연결·migration·2단계 인증 55건 통과. 빌드한 jar의 `chatgpt status`가 `AUTH_*` 설정 없이 실행됨 |
| 미실행 | 실제 로그인·갱신·해지, Windows의 폴더 권한과 파일 교체, 컨테이너와 홈서버의 로그인, 전원 차단 |

## 2026-12-28 · GPT 대화 저장과 스트리밍 (#35)

실제 ChatGPT 로그인과 OpenAI 호출은 하지 않았다. 구독 어댑터는 `127.0.0.1`의 가짜 서버로 시험했다.

| 확인 항목 | 결과 |
| --- | --- |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar` 성공. 1562건 중 1224건 통과, 실패 0건, 건너뜀 338건(Docker 필요) |
| PostgreSQL | 저장소 밖 사본에서 컨테이너 대신 임시 PostgreSQL 16에 연결. `*PostgresTest`와 `PostgresMigrationTest` 315건 중 294건 통과, 실패 0건, 건너뜀 21건. 검토 지적을 고친 뒤 대화·구독 어댑터·계약·migration 172건을 다시 돌려 모두 통과. 17.9는 `backend-ci` 결과를 따른다 |
| P2-01~06 | `ConversationPostgresTest`, `AnswerServiceTest`, `AnswerStreamerTest`, `ChatGptTextTest`로 확인 |
| 화면 서버를 거친 스트리밍 | 빌드한 jar와 `next start`로 확인. 답변이 열 조각으로 나뉘어 옴, 같은 키는 저장된 결과만 옴, 도중에 끊으면 `CLIENT_DISCONNECTED`와 받은 글이 남음. 가짜 API로 보면 10초 heartbeat가 있는 42초 응답은 끝까지 오고, 침묵하면 30초에 끊김. `web`의 프록시는 고치지 않음 |
| 관리 화면 | 오류 문구 두 개를 더하고 lint, typecheck, vitest 251건, build 통과. e2e는 `web-ci` 결과를 따른다 |
| 미실행 | 실제 ChatGPT 응답의 형식과 한도 오류, MinIO와 Kafka 테스트, 컨테이너 배포 |

## 2026-12-28 · 프롬프트 내보내기와 답변 가져오기 (#39)

실제 ChatGPT와 Gemini에는 붙여 넣지 않았다. 공급사도 부르지 않았다.

| 확인 항목 | 결과 |
| --- | --- |
| 전체 테스트 | Linux, Docker 사용. `./gradlew test bootJar` 1876건 통과, 실패 0건, 건너뜀 0건. 새 migration V15까지 적용한 DB로 `backend-startup.sh`의 API, orchestrator, worker 기동 통과 |
| 관리 화면 | 화면 코드는 바꾸지 않음. lint, typecheck, vitest 429건, build 통과 |
| P2-11~14 | `ManualAnswerPostgresTest`, `ManualAnswerServiceTest`, `ManualAnswerRequestTest`, `PromptExportTextTest`, `ImportedTextTest`, `JsonSearchTest`로 확인 |
| V15 | postgres:17.9-alpine에서 V12와 견줌. 가져오지 않은 답변 38,976개 조합의 판정 차이 0건. 메시지 5만 건에서 제약 검사 1.2초. 9초짜리 읽기가 있으면 5초 뒤 실패하고 남는 것이 없음. V14를 먼저 적용해도 성공 |
| 큰 대화 조회 | heap 384MB에서 이모지 100,000자 답변 50개를 한 쪽으로 느리게 읽는 연결 십여 개에 API가 메모리 부족으로 종료됨. 한 쪽을 400,000자로 자른 뒤 응답이 20MB에서 2.0MB로 줄고 연결 180개에도 정상 |
| 멈춘 본문 | 빌드한 jar에서 완전히 멈추면 60초, 58초에 한 바이트를 보내고 멈추면 118초에 400. 전에는 500이었음 |
| 보호 장치 확인 | 저장소 밖 복사본에서 검토 뒤에 고친 25가지를 하나씩 되돌리면 모두 테스트가 실패 |
| 검토 | 보안, DB, 계층, 전체 diff 검토와 `/publish-guard`에서 CRITICAL, HIGH 0건. MEDIUM 4건과 LOW를 고치고, 고친 부분을 다시 검토해 나온 MEDIUM 1건과 LOW도 고침 |
| 남은 위험 | 공급사의 모델이 가져온 글의 지시를 따르지 않는다는 보장은 없음. 코드 블록 밖의 `["x", {"a":1}, 2]`는 객체 하나로 봄. 이전 앱으로 되돌리면 가져온 답변이 든 대화는 500 |

## 2026-12-27 · 병렬 작업 실행과 완료 결합 (#20)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 실행 자리와 구독 멈춤, lease heartbeat, 토큰을 확인하는 완료, `JOB_SUCCEEDED` 결과 이벤트, 후속 작업을 여는 결합([ADR-042](decisions.md)). 가짜 작업은 테스트에만 있음. 재시도·lease 회수·DLT·취소는 #21 |
| 로컬 실행 | Linux x86_64, Docker 29.10.2. `./gradlew test bootJar`에서 985건 통과, 건너뜀 0건 |
| P1-01 | worker 두 개가 파티션을 하나씩 받아 형제를 하나씩 실행하고 두 시도의 시간이 겹침. 어느 쪽이 늦게 끝나도 후속 작업은 명령 1건, 시도 1건. 후속 작업은 미리 만들어 두고 한 번만 여는 방식 |
| P1-08 | 새 소유자가 생긴 뒤와 token, generation, 만료, 상태를 하나씩 어긴 경우 모두 이전 소유자의 heartbeat와 완료가 거절되고 작업, 시도, outbox가 그대로. 산출물 파일 테이블을 쓰는 작업이 아직 없어 파일 참조는 확인 대상이 없음 |
| P1-09 | 자리 2개가 찬 뒤 온 명령 3건은 수락되지 않고 확정 offset이 그대로. 자리가 비면 재개해 같은 파티션은 순서대로 수락하고 모두 1번씩 성공. 재시도와 DLT 없음 |
| 역할 기동 | `backend-startup.sh` 통과. 브로커 없이 orchestrator가 결과 이벤트를 구독한 채 떠 있다가 SIGTERM에 143으로 종료 |
| 발견한 문제 | 완료를 `UPDATE` 하나로 하면, 다른 트랜잭션이 행을 잠그기만 하고 끝났을 때 만료된 lease로도 완료됨. 행을 먼저 잠그고 검사하게 바꿈 |
| 검토 | 워크플로, DB, 계층, 전체 diff 검토와 `/workflow-guard`에서 CRITICAL과 HIGH 0건. 재현된 MEDIUM 3건을 고침: 종료 때 중단한 작업이 예외 없이 돌아오면 성공으로 커밋됨, heartbeat가 계속 실패하면 만료된 뒤에도 실행이 이어짐, DB가 응답 없이 멈추면 쿼리 제한이 듣지 않아 자리가 풀리지 않음 |
| 보호 장치 확인 | 저장소 밖 복사본에서 만료·token·자리 반납·결합 조건 등 24가지를 하나씩 빼면 모두 테스트가 실패 |
| rebase 뒤 확인 | #34가 들어온 main에 맞춰 다시 실행. `./gradlew test`에서 1142건 통과, 건너뜀 0건. `backend-startup.sh` 통과. `cli` 역할에는 발행, 구독, 작업 실행 빈이 없고, 빌드한 jar의 `chatgpt status`가 Kafka 설정 없이 0으로 끝남 |
| 한계 | worker 두 개는 한 JVM의 앱 컨텍스트 두 개로 확인. 프로세스 강제 종료, 공유 브로커, 앱을 띄운 채 DB를 멈춘 경우는 확인하지 않음 |
| 남은 위험 | #21 전까지 worker가 죽거나 업무가 예외로 끝나면 작업은 `RUNNING`, 후속 작업은 `WAITING_DEPENDENCY`로 남음. 돌아오지 않는 작업은 자리를 계속 잡음 |

## 2026-12-26 · 채널별 제작 설정 (#63)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V8 `channel_production_settings`, 설정 조회와 변경 API([ADR-039](decisions.md)). 제작 시작과 예약 실행은 만들지 않음 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar --rerun-tasks`에서 1137건 중 920건 통과, 실패 0건, 건너뜀 217건(PostgreSQL, Kafka, MinIO). `web/`의 lint, 타입 검사, 테스트 78건, 빌드 통과. 건너뛴 테스트의 `backend-ci` 결과는 PR에 기록 |
| 임시 PostgreSQL 16 | 저장소 밖 사본에서 이름에 `Postgres`가 든 테스트 148건 통과, 17건은 Kafka가 없어 건너뜀. 대상 버전 17.9는 `backend-ci`가 확인 |
| 테스트가 결함을 잡는지 | 사본에서 버전 비교, 저장 경합 확인, 같은 값 비교, 기존 채널의 기본값 채우기를 하나씩 빼면 해당 테스트가 실패 |
| 검토 | DB, 보안, 계층, 전체 diff 검토에서 CRITICAL, HIGH, MEDIUM 0건. LOW 중 CHECK를 빠져나가던 `24:00`과 첫 자리가 1이 아닌 배열, 설명 문구를 고침 |
| 남은 조건 | 제작이 쓴 설정 버전의 기록은 제작 시작(#53)이, 실제 음색 등록은 #51이, 시각과 하루 건수의 반영은 #47과 #54가 확인 |
| 남은 위험 | 자막 프리셋만 바꾸는 PR에서는 `backend-ci`가 돌지 않아 백엔드 목록과의 어긋남이 다음 백엔드 변경에서 드러남 |

## 2026-12-28 · 프롬프트 템플릿과 채널 말투 (#37)

실제 ChatGPT 로그인과 OpenAI 호출은 하지 않았다. 공급사는 테스트의 가짜 구현이다.

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V14, 템플릿·말투·미리보기 API, 템플릿으로 메시지 보내기, 기본 템플릿 5종([ADR-053](decisions.md)). 화면은 #40 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test bootJar` 성공. 1733건 중 1320건 통과, 실패 0건, 건너뜀 413건(Docker 필요). 최신 main(`f98533a`)으로 rebase한 뒤의 결과다 |
| PostgreSQL | 저장소 밖 사본에서 컨테이너 대신 임시 PostgreSQL 16에 연결. 템플릿, 대화, migration 80건 통과, 건너뜀 0건. 17.9는 `backend-ci` 결과를 따른다 |
| P2-07~10 | `PromptTemplatePostgresTest`, `PromptComposerTest`, `AnswerServiceTest`, `PostgresMigrationTest`로 확인 |
| 관리 화면 | 바뀐 계약으로 타입을 다시 만들어 lint, 타입 검사, 테스트 429건, 빌드 통과 |
| 검토 | 보안, DB, 계층, 전체 diff 검토와 `/publish-guard`에서 CRITICAL과 HIGH 0건. 짧은 변수를 되풀이한 템플릿으로 메모리를 채울 수 있던 문제, V14의 잠금 대기 제한 누락, 미리보기에서 보이지 않는 글자를 고침 |
| 미실행 | 실제 ChatGPT 응답, 로컬의 MinIO와 Kafka 테스트, 컨테이너 배포 |

## 2026-12-27 · 알림함과 푸시 알림 (#65)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V10 migration, 알림 요청의 수락과 알림함, 푸시 구독, 종류 끄기와 조용한 시간, 웹 푸시 전송([ADR-043](decisions.md)). 계약은 [알림과 푸시](contracts.md#알림과-푸시). 알림을 요청하는 기능과 화면(#55)은 뒤 이슈 |
| 로컬 실행 | Linux, Docker 없음. `./gradlew test`에서 1134건 중 907건 통과, 실패 0건, 건너뜀 227건(PostgreSQL·Kafka·MinIO). 건너뛴 테스트의 `backend-ci` 결과는 PR에 기록 |
| PostgreSQL과 Kafka | 컨테이너 대신 로컬 PostgreSQL 16.16과 Kafka 4.1.2에 연결하도록 바꾼 임시 사본에서 215건 모두 통과. 저장소의 테스트가 쓰는 PostgreSQL 17.9와 Kafka 4.3.1은 `backend-ci`가 확인 |
| P3-07~12 | 위의 실행에서 통과. 푸시는 `127.0.0.1`의 가짜 서버로만 보냄 |
| 테스트가 결함을 잡는지 | 사본에서 저장하기 전에 offset을 확정하거나 보내기 직전의 권한 확인을 빼면 해당 테스트 5건이 실패. 검토에서 고친 부분을 고치기 전 동작으로 되돌리면 13건이 실패 |
| 기동 | `backend-startup.sh`를 `PUSH_VAPID_*` 없이 로컬 PostgreSQL의 새 DB에서 실행해 통과. 복구 절차의 명령으로 만든 키로 `api`와 `orchestrator`가 뜨고, 하나를 빼면 `orchestrator`가 이름만 알리고 멈춤 |
| rebase 뒤 확인 | #20, #34, #63이 들어온 main에 맞춰 다시 실행. `./gradlew test`에서 1394건 중 1126건 통과, 실패 0건, 건너뜀 268건(Docker 필요). 로컬 PostgreSQL 16과 Kafka 4.1.2에 연결한 임시 사본에서 DB·Kafka 테스트 277건 통과, 자체 컨테이너를 띄우는 `KafkaRoundTripTest`는 미실행. `backend-startup.sh` 통과. `cli`와 `worker`에는 알림 구독과 푸시 전송이 없음 |
| 남은 위험 | 실제 푸시 서비스와 기기(특히 홈 화면에 설치한 iPhone)는 확인하지 않음. V10이 적용된 DB에 V9가 나중에 들어오면 기동하지 않으므로 비어 있는 V9는 쓰지 않음. Infra 레포에 토픽 `workflow.notifications.v1`과 그룹 `notification-v1`의 권한을 더해야 함. 알림 소비자의 Kafka 설정은 `ListenerContainer.kt`와 겹쳐 뒤에 합칠 것 |

## 2026-12-28 · 채널 제작 설정 화면 (#74)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 채널 목록에서 여는 `/channels/settings`. 이슈 #74의 채널 설정 구역만 만들었고 나머지 구역은 다른 PR에서 진행 |
| 로컬 실행 | Linux. `web/`의 lint, 타입 검사, 테스트 190건, 빌드 통과 |
| 브라우저 | 임시 PostgreSQL 16과 실제 API에 붙여 Playwright 17건 통과. 360px와 1280px에서 저장 뒤 새로 고침, 다른 창이 먼저 저장한 409, 등록되지 않은 프리셋의 422를 확인하고 화면을 캡처해 봄 |
| 저장 충돌 | 고치기 시작할 때 읽은 버전으로만 저장. 창에 돌아와 최신 설정을 읽은 뒤에도 옛 버전으로 보내 409를 받음. 값을 고른 것만으로는 저장하지 않음 |
| 응답 유실 | 다시 읽은 값과 견줘 저장됨, 저장되지 않음, 충돌을 구분. 다시 읽지 못하면 확인할 때까지 입력과 저장을 막음 |
| 검토 | CRITICAL, HIGH 0건. MEDIUM 2건(결과를 모르는 동안 되돌린 값이 되살아남, 결함을 못 잡는 테스트)과 LOW 5건을 고침 |
| 남은 조건 | 음색과 프리셋의 선택지, 내 채널 역할, 채널 하나를 읽는 API가 없어 ID를 직접 적고 권한은 저장할 때 알게 됨. 음색 비교 듣기와 발음 사전은 #51, #59 뒤에 만듦 |

## 2026-12-27 · 배경 음악과 효과음, 이용 권리 (#69)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | V11 migration, 음악·효과음 등록과 권리 기록 API, 음악과 효과음을 고르는 소리 계획, 공개 전 권리 검사, 타임라인의 효과음과 음량 검사([ADR-044](decisions.md)). 소리 계획과 공개 전 검사를 부르는 기능(타임라인 생성, 공개)은 뒤 이슈 |
| 로컬 실행 | Linux, Docker 있음. `./gradlew test` 1021건 통과, 실패와 건너뜀 0건(PostgreSQL·Kafka·MinIO 컨테이너 포함). 렌더 타입 검사와 테스트 60건, 화면의 lint, 타입 검사, 테스트 78건, 빌드 통과 |
| P3-13 | 권리 기록 없음, 공개 불가, 만료, 철회인 음악과 효과음을 고르지 않음. 계획 뒤에 철회되거나 만료되면 공개 전 검사가 이유와 함께 막음. 만료 시각과 같은 순간, 예약 시각, 예약보다 늦은 실행도 확인 |
| P3-14 | 같은 요청을 동시에 8건 보내 계획 1건. 다른 콘텐츠의 계획, 새 revision, 음악 없는 계획이 끼어도 같은 음악 유지 |
| P3-15 | 다른 채널의 파일과 증빙은 422, 등록과 계획은 404. 앱을 거치지 않은 행은 복합 FK가 거절 |
| P3-16 | `render-spike`의 45초 영상 두 개에서 음성과 음악의 차이 13.50 LU, 13.69 LU, 트루 피크 -10.31, -11.28dBTP. 음악의 `gainDb`를 0으로 바꾼 입력은 인코딩 전에 거절. 효과음 8개가 지정한 시각에 있는지는 파형으로 확인. 소리를 귀로 듣지는 않음 |
| 검토 | 계층, DB, 보안, 렌더, 전체 diff 검토와 `/publish-guard`에서 CRITICAL 0건. HIGH 1건(3초가 넘는 소리의 음량을 틀리게 재 묻히는 음성이 통과함)과 MEDIUM 지적은 수정하거나 ADR에 남는 위험으로 기록 |
| rebase 뒤 확인 | V7, V8, V10이 들어온 main에 맞춰 다시 실행. `./gradlew test` 1563건 통과, 건너뜀 0건. 렌더 타입 검사와 테스트 60건, `render-spike` 통과. 채널 제작 설정(#63), 작업 실행(#20)과 겹치는 테이블이나 규칙 없음 |
| 남은 확인 | 실제 음악과 실제 음성으로 12 LU, 15 LU, 효과음 -12dB 확정. `m4a` 음량 측정. 사용할 음악과 구하는 곳 결정 |

## 2026-12-28 · 채널의 파일 목록과 저장 용량 조회 (#101)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `GET /channels/{id}/assets`, `GET /channels/{id}/storage-usage`, V13 인덱스. 결정은 ADR-052. 이벤트, 외부 호출, 화면 변경 없음 |
| 로컬 실행 | Linux, Docker 있음. `./gradlew test` 1570건 통과, 실패와 건너뜀 0건(PostgreSQL·Kafka·MinIO 컨테이너 포함). 새 시험 7건은 저장소 설정이 없는 서버에서 실행. `web/`의 lint, 타입 검사, 테스트 345건, 빌드 통과 |
| 권한과 대상 | 비멤버와 없는 채널은 두 경로 모두 같은 404(P3-04). 접수만 한 파일, 만료된 파일, 다른 채널의 파일은 목록과 용량에 없음. 저장소 키가 응답에 없음 |
| 이어 읽기 | 확정 시각이 같은 파일이 쪽 경계에 걸리고, 읽는 도중 먼저 접수한 파일을 확정해도 처음에 있던 파일이 한 번씩만 나옴 |
| 실행 계획 | 채널 2개에 4,800건씩 넣은 시험에서 목록은 거르기 조합마다 `assets_channel_ready_idx`를 정렬 없이 쓰고, 용량은 Index Only Scan. PostgreSQL 17.9에 10만 건(채널마다 2만 건)을 넣은 별도 확인에서 목록 0.1ms 미만, 용량 4ms |
| 검토 | DB 검토와 전체 diff 검토에서 CRITICAL 0건. HIGH 1건은 V12(#35) 뒤에 머지하는 조건이고 ADR-052에 적음. MEDIUM 1건(쪽이 나뉘었는지 보지 않는 시험)은 고치고, 결함 2개를 넣은 사본에서 실패하는 것을 확인 |
| 남은 조건 | V12(#35)는 이 PR보다 먼저 main에 들어감. 콘텐츠별 찾기, 용량 한도와 삭제, 화면(#75)은 뒤에 만듦 |

## 2026-12-28 · 보안과 ChatGPT 연결 화면 (#74)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `/security`(2단계 인증 등록과 해제, 복구 코드, 로그인된 기기)와 `/connections`(ChatGPT 연결 상태, 해제, 예약 작업 동의). 2단계 인증이 남은 로그인은 코드 확인이나 등록 화면으로 감. 결정은 ADR-048 |
| 로컬 실행 | Linux. `web/`의 lint, 타입 검사, 테스트 249건, 빌드 통과 |
| 브라우저 | 임시 PostgreSQL 16과 실제 API에 붙여 Playwright 21건 통과. 이 가운데 2단계 인증 등록부터 ChatGPT 해제까지의 2건(360px, 1280px)은 가짜 API로 실행 |
| 실제 API | 암호화 키를 설정한 API에서 등록, 복구 코드로 로그인, 10분이 지난 세션의 재인증과 ChatGPT 해제, 복구 코드 재발급, 2단계 인증 해제를 브라우저로 확인. 토큰 파일이 없는 상태로 실행해 외부 요청은 보내지 않음 |
| 비밀값 | 복구 코드는 새로 고치면 보이지 않고, 브라우저 저장소가 비어 있음. 비밀번호, 코드, 비밀값, 복구 코드가 react-query 캐시에 없음을 테스트로 확인 |
| 검토 | 화면과 보안 검토에서 CRITICAL, HIGH 0건. MEDIUM 3건(확인한 동작이 새 연결의 해제로 바뀜, 재인증이 올리던 파일을 멈춤, 초점 상실)과 LOW를 고침. 방어 코드를 하나씩 뺀 사본에서 테스트가 실패하는 것도 확인 |
| 미실행 | 실제 ChatGPT 연결의 해지와 예약 작업 동의(계정 연결 필요), 실제 인증 앱, 실제 iPhone과 Android 기기 |
| 남은 조건 | 확인한 연결만 해제하게 하는 서버의 전제 조건이 없음. 알림 설정, 크레딧과 한도(#46), 일시 정지(#66), YouTube와 ElevenLabs 연결(#54, #59)은 뒤에 만듦 |

## 2026-12-28 · 음악과 효과음 등록, 이용 권리 기록 화면 (#75 일부)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 채널의 소리 목록(`/channels/sounds`), 가져온 음성의 등록(`/sounds/new`), 상세와 권리 기록(`/sounds/view`). 결정은 ADR-051. API, DB, 새 의존성 변경 없음 |
| 로컬 실행 | Linux. `web/`의 lint, 타입 검사, 테스트 345건, 빌드 통과 |
| 브라우저 | 임시 PostgreSQL 17.9와 실제 API에 붙여 Playwright 28건 통과. 소리 화면은 7건이고 이 가운데 6건은 가짜 API로 실행. 등록부터 권리 기록까지와 403은 360px, 1280px에서 가로 넘침이 없는 것도 확인 |
| 실제 API | 실제 API와 MinIO로 360px, 1280px에서 확인. 직접 만든 6초 WAV 가져오기, 음악 등록, 증빙 이미지 올리기, 권리 기록 뒤 DB의 만료 시각과 `rights_status` 대조. EDITOR의 403과 다른 탭에서 먼저 남긴 기록의 감지도 확인 |
| 검토 | 화면 검토와 전체 diff 검토에서 CRITICAL, HIGH 0건. MEDIUM 2건(화면을 떠나면 결과를 모르는 요청을 새 키로 또 보낼 수 있음, 만료 표시의 시험 없음)과 LOW를 고침. 방어 코드 6곳을 하나씩 망가뜨린 사본에서 테스트가 실패하는 것도 확인. `publish-guard` 지적 없음 |
| 미실행 | 실제 iPhone과 Android 기기, 화면 낭독기, 실제로 쓸 음악의 등록 |
| 남은 조건 | API가 마지막 권리 기록만 주어 지난 기록은 볼 수 없음. 동시에 남긴 기록을 막는 서버의 전제 조건이 없음(#75 댓글). 파일 전체 목록과 저장 용량, 장면에 연결하기(#22 뒤)는 뒤에 만듦 |

## 2026-12-28 · GPT 프롬프트 작업실 화면 (#36)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 채널의 대화 목록과 대화창, 답변 스트리밍과 중지, 사람이 누르는 다시 보내기, ChatGPT 연결과 한도 안내, 쓰던 글의 임시 보관([ADR-056](decisions.md)). 템플릿, 초안 저장, 답변 붙여넣기는 #40 |
| 로컬 실행 | Linux. main(ee9795e) 위에서 `web/`의 lint, 타입 검사, 테스트 530건, 빌드 통과 |
| 브라우저 | 임시 PostgreSQL 16과 실제 API, 가짜 공급사에 붙여 Playwright 41건 통과. 360px와 1280px에서 대화 시작부터 답변 완료까지, 폰에서 하던 대화를 PC에서 열기, 두 번 누르기, 끊긴 답변, HTML 미실행을 확인. iOS 키보드는 `visualViewport`를 흉내 내 확인 |
| 실제 API | 받던 연결을 끊으면 답변이 `INTERRUPTED`(`CLIENT_DISCONNECTED`)로 끝나고 받은 글이 남음. 같은 키로 동시에 두 번 보내도 메시지는 한 쌍 |
| 검토 | 화면, 보안, 전체 diff 검토와 `/publish-guard`에서 CRITICAL 0건. HIGH 2건(U+2028이 든 글에서 받던 답변을 끊음, 보안 화면의 이 기기 로그아웃이 쓰던 글을 남김)과 MEDIUM, LOW를 고침. 방어 코드를 하나씩 빼는 확인 25번에서 모두 테스트가 실패. 첫 `web-ci`에서 드러난 결함 1건(대화를 조회하는 틈에 온 조각이 다음 조각까지 화면에서 빠짐)도 고침 |
| 미실행 | 실제 ChatGPT 호출, 실제 iPhone과 Android 기기의 키보드, Safari와 Firefox, 화면 낭독기 |
| 남은 조건 | 지금 쓰는 공급사와 한도가 풀리는 시각, 채널에서 내 역할을 조회할 API가 없어 이슈에 남김 |

## 2026-12-28 · 알림 설정과 푸시 화면 (#74)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | `/notifications/settings`(종류별 끄기, 조용한 시간, 이 기기의 푸시, 등록한 기기), 푸시를 띄우는 service worker, 누른 알림 하나를 읽음으로 바꾸며 보이는 `/notifications/{id}`, 로그아웃할 때 이 기기의 푸시 끄기([ADR-050](decisions.md)) |
| 로컬 실행 | Linux. `web/`의 lint, 타입 검사, 테스트 331건, 빌드 통과 |
| 브라우저 | 임시 PostgreSQL 16과 실제 API에 붙여 Playwright 27건 통과. 종류와 조용한 시간은 실제 API에 저장. 푸시 켜기는 가짜 구독과 가짜 API로, 받은 푸시는 실제 service worker에 개발자 도구로 넣어 확인 |
| 실제 API | 임시 푸시 키를 넣은 API에서 등록, 알림 읽음, 서버 키를 바꾼 뒤 자동으로 다시 등록, 로그아웃 뒤 등록 0건을 DB에서 확인. 브라우저의 구독은 가짜이고 실제 푸시 서비스로 나간 요청 0건 |
| 검토 | 화면, 보안, 전체 diff 검토에서 CRITICAL, HIGH 0건. 코드의 MEDIUM 2건(로그아웃이 최대 3초 늦게 나감, 실패한 로그아웃 뒤 서버의 등록이 남음)과 LOW를 고침. 방어 코드 7곳을 하나씩 빼면 테스트가 실패함 |
| 미실행 | 실제 푸시 서비스의 전달, 실제 iPhone과 Android 기기, Safari와 Firefox, 실제로 알림을 누르는 동작 |
| 남은 조건 | 푸시 본문의 계약 파일만 바뀌면 `web-ci`가 돌지 않아 service worker 테스트를 건너뜀. 알림 목록과 제작 확인 화면은 #55 |

## 2026-12-28 · 재시도와 만료 lease 복구 (#21, 첫 PR)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 실패 분류와 재시도, 만료 lease 회수, 잃은 결합 복구, `JOB_FAILED` 이벤트([ADR-046](decisions.md)). DLT, 재시도·취소·대조 API는 둘째 PR. migration 없음 |
| 로컬 실행 | Linux x86_64, Docker 29.10.2. main(e471a8e) 위에서 `./gradlew test` 1791건 통과, 건너뜀 0건. `backend-startup.sh` 통과 |
| P1-06 | ACK 뒤 시작하지 못한 작업이 lease 만료 뒤 새 generation으로 한 번 실행됨. 시도를 다 쓴 작업은 `FAILED`와 `JOB_FAILED` 1건. 이전 소유자의 heartbeat, 완료, 실패 기록은 거절 |
| P1-07 | 유예 0초 종료와 실행 중 rebalance에서 작업은 한 번 완료되고 확정 offset과 inbox가 맞음 |
| P1-07 강제 종료 | 검토 지적을 반영하기 전 코드로, 저장소 밖에서 한 번. 운영 설정의 `orchestrator`와 `worker`를 따로 띄우고 실행 20초 뒤 `kill -9`. 56초 뒤 회수, 57초 뒤 다른 worker가 완료, 60초 뒤 후속 작업까지 완료. 시도는 `LEASE_EXPIRED`와 `SUCCEEDED` 하나씩 |
| P1-11 | 시각 전에는 실행하지 않고, 스캔 넷이 겹쳐도 명령 1건. 10초, 30초 뒤 다시 실행하고 세 번째 실패에 `FAILED`. 이전 generation 재처리와 감사는 둘째 PR |
| P1-17 | 응답을 잃거나 기록 전에 종료된 외부 작업은 `NEEDS_RECONCILIATION`에 머물고 제출은 1회. 관리자 대조는 둘째 PR |
| P1-28 | 결과 이벤트가 없어도 유예 뒤 후속 작업이 한 번 열림. 뒤늦은 이벤트는 다시 열지 않음 |
| 잃은 결합 스캔 | 100만 행에 막힌 작업 500개. 메모리 200MB에서 35~36초가 약 1초로, 1GB에서 2.4~4.8초가 0.3~0.4초로 줄어듦 |
| 보호 장치 확인 | 저장소 밖 복사본에서 lease 조건, 시각 조건, 외부 효과 분기, generation 증가, 스캔 잠금 등 36가지와 검토 뒤에 더한 19가지를 하나씩 바꾸면 모두 테스트가 실패 |
| 검토 | 워크플로, DB, 계층, 전체 diff 검토와 `/workflow-guard`, `/publish-guard`에서 CRITICAL 0건. HIGH 1건(잃은 결합 스캔이 행이 많으면 10초 제한을 넘겨 계속 되돌아감)과 MEDIUM, LOW를 고침 |
| 남은 위험 | heartbeat를 보내며 돌아오지 않는 handler는 회수되지 않고, lease를 잃고도 돌아오지 않으면 회수된 작업이 그 worker 뒤에서 기다림. 명령을 잃은 `READY`는 자동으로 살아나지 않음. 잃은 결합 스캔은 `jobs`를 모두 읽음 |

## 2026-12-28 · 결함 레코드의 DLT와 작업 재시도·취소·대조 (#21, 둘째 PR)

| 확인 항목 | 결과 |
| --- | --- |
| 범위 | 봉투 결함의 DLT 발행, `POST /jobs/{jobId}/retry`, `/cancel`, `/reconcile`, 감사 기록([ADR-046](decisions.md)). migration 없음 |
| 로컬 실행 | Linux x86_64, Docker 29.10.2. 첫 PR 위에서 `./gradlew test` 1864건 통과, 건너뜀 0건. `backend-startup.sh` 통과. `web/`의 lint, 타입 검사, 테스트 429건, 빌드 통과 |
| P1-10 | 실제 broker에서 결함 레코드가 `.dlt`로 옮겨지고 뒤의 명령이 이어서 실행됨. DLT 발행을 확인하지 못하면 offset이 그대로이고, 고치면 이어짐. 1MiB를 넘는 본문과 깨진 UTF-8 400KB도 파티션을 막지 않음 |
| P1-11 | 재시도와 대조가 새 generation의 명령 하나를 내고 이전 generation의 명령은 무시됨. 감사에 이전 상태와 generation이 남음. 자동 재시도는 첫 PR |
| P1-13 | 취소와 완료, 회수, 재시도 스캔, 실패 기록을 두 순서로 고정하고 동시에 20회씩 겹쳐도 하나만 적용됨. 상태, 시도, 명령, 이벤트, 감사가 일치 |
| P1-17 | 응답을 잃은 외부 작업은 `OWNER`의 대조로만 풀림. 확인한 상태나 generation이 지금과 다르거나 앞 lease가 끝나기 전이면 409 |
| 보호 장치 확인 | 저장소 밖 복사본에서 DLT 확인, 행 잠금, 상태와 generation 비교, 권한, 시도 닫기, lease 대기, 크기 제한 등을 하나씩 빼면 모두 테스트가 실패(첫 구현 27가지, 검토 뒤 21가지) |
| 반복 | 동시성과 DLT 테스트를 포함한 4개 클래스를 10회. 매번 104건 통과 |
| 검토 | 워크플로, 보안, DB·계층, 전체 diff 검토와 `/workflow-guard`, `/publish-guard`에서 CRITICAL 0건. HIGH 1건(확인한 뒤 상태가 바뀐 외부 요청을 다시 제출함)과 MEDIUM 2건(취소 직후의 이중 제출, 큰 결함 레코드가 파티션을 막음)을 고치고 재현 코드로 다시 확인 |
| 미실행 | 외부 효과가 있는 작업 종류가 없어 실제 공급사로는 확인하지 않음. 공유 Kafka의 `.dlt` 토픽과 권한은 Infra 레포에서 만들어야 함 |
| 남은 위험 | interrupt를 무시하는 handler는 취소한 뒤에도 요청을 보낼 수 있어 worker 로그를 확인해야 함. 취소한 외부 작업의 409가 언제 풀리는지 조회 응답에 없음. 첫 외부 효과 종류를 더할 때 `nextRunAt`을 보여 줌 |

## 남은 작업

| 단계 | 해결할 작업 | 종료 근거 |
| --- | --- | --- |
| P1 | job·outbox/inbox·lease/retry/DLT·취소·승인·auth·SSE·예산 통제 구현, 실패 복구와 mock DAG 끝까지 수행 | P1-01~25 실제 결과 |
| P2 | 허용 fixture, 근거 최신성 기준, 원천 독립성, claim diff와 검수 UI 구현 | 승인된 근거 묶음 및 대본, 차단 경로 테스트 |
| P3 | 로컬 렌더, 제작물 권리·QC·최종 해시, fake private upload | 실제 MP4와 FFprobe 결과 |
| P4 승인 전 | 공유 Kafka 인증·ACL·quota 상태, Vault 정책, 유효 배치 호스트·DNS·인그레스·SSE, 운영 담당자 확인 | 승인된 계획과 격리 검증 기록 |
| P5 승인 전 | 운영 DB 후보, 자원 예산, backup/restore, 외부 계정·프로바이더 정책과 비용 | 복구 리허설 및 변경 승인 |
| GitHub 게시 | 기본 브랜치에서 이슈·PR 템플릿이 선택되는지 UI 확인 | 승인된 템플릿 반영 이후 표시 여부 |
