# 시스템 설계

Content Foundry는 채널별 콘텐츠 제작을 추적한다. 주제, 근거 묶음, 대본·장면, 최종 영상, 공개 여부를 각각 사람이 검수한다. PostgreSQL에 기록된 승인과 버전이 다음 작업의 생성 조건이다. Kafka는 실행 지시와 결과 이벤트를 비동기로 전달한다.

## 실행 단위와 데이터 소유권

| 실행 단위 | 책임 | 상태와 자원 |
| --- | --- | --- |
| Admin Web | 후보 비교, 근거·장면·최종 영상 검수, 작업 진행 및 오류 표시 | Next.js 서버가 정적 페이지를 주고 `/api/v1`을 API로 넘김. REST 변경, SSE로 진행 갱신 |
| API | 인증, 채널 권한, 요청 검증, 상태와 승인 기록, 에셋 import | Spring MVC/Security, PostgreSQL의 상태·감사 원본 |
| Orchestrator | 업무 상태 전이, 의존 작업 fan-out/join, relay, 만료 lease와 예정 retry 복구 | PostgreSQL 트랜잭션, Kafka 결과 수신 및 명령 발행 |
| Role Worker | Discovery, Research, Verify, Text, Asset, Speech, Caption, Visual QA, Render, Publish, Analytics 역할별 실행 | Kafka group 및 제한된 executor, 긴 작업은 DB 트랜잭션 밖에서 실행 |
| PostgreSQL | 버전, 승인, 상태 전이, 멱등 요청, 비용 기록, outbox/inbox·lease·감사 | Flyway로 스키마 관리, UTC 기록 |
| MinIO | 권리 확인 출처 사본, 에셋, 미리보기, 결과 파일 | 비공개 immutable object, SHA-256와 메타데이터는 DB에 저장 |

하나의 코드베이스에서 API, Orchestrator, Worker를 구성별 프로세스로 실행한다. 렌더 이미지는 Node, Chromium, FFmpeg/FFprobe와 폰트를 포함하고 범용 Worker와 자원 한도를 분리한다. Kotlin render worker가 작업, lease, 승인, 저장을 맡고 `workers/render`의 Remotion 실행기를 하위 프로세스로 부른다. Remotion 실행기는 DB와 Kafka에 연결하지 않는다. Python 음성 실행기는 파일과 구조화된 결과를 반환하는 어댑터로 둔다.

```mermaid
flowchart LR
    Web["Admin Web"] -->|REST| API
    API -->|SSE| Web
    API -->|승인 · 상태 · outbox| DB[("PostgreSQL")]
    DB <-->|전이 · 조인 · 복구| Orch["Orchestrator · relay"]
    Orch -->|명령| Kafka["Kafka"]
    Kafka -->|역할별 명령| Worker["Role Worker"]
    Worker -->|inbox · lease · 결과 outbox| DB
    Worker -->|비공개 파일| Store[("MinIO")]
    Orch -->|결과 이벤트| Kafka
    Kafka -->|결과 소비| Orch
```

## 콘텐츠 파이프라인

| 단계 | 입력과 산출물 | 다음 단계 진입 조건 |
| --- | --- | --- |
| Discovery | 수동 seed/CSV, 허용 RSS·공개 데이터 신호 → 채널별 후보, 점수와 근거가 된 신호 | 사람이 주제를 승인 |
| Research / Verify | 승인 주제 → 원문 버전, 주장, 지지·반박 근거 및 검증 이력 | 현재 근거 묶음 승인, 사용 주장 모두 `SUPPORTED` |
| Script / Storyboard | 승인 근거 묶음 → 장면, 내레이션, 캡션, 시각화, 주장 연결 | 사실 변경 검수 및 대본·장면 승인 |
| Media / Render | 승인 revision → 장면별 에셋·음성 병렬 처리, 자막 정렬, 시각 검수, 최종 MP4와 QC | 최종 영상·제작물 해시 및 권리·공개 표시 승인 |
| Private Upload / Publish | 승인 영상 → 비공개 업로드 및 처리 결과 | 채널 확인과 별도 공개 승인, 실행 직전 가드 재검증 |
| Analytics / Correction | 성과 스냅샷, 정정 요청 → 추천 주제, 재조사 또는 새 revision | 추천은 후보로 검수, 정정 승인은 해당 단계에서 다시 진행 |

## 기술 스택과 모듈

| 영역 | 설계 |
| --- | --- |
| JVM | Kotlin/JVM, JDK 21, 호환성 검증 후 Spring Boot 4.x 지원 patch 고정, Gradle Kotlin DSL 및 lock |
| 영속성 | JDBC(`JdbcClient`), HikariCP, Flyway. 업무 CRUD의 Spring Data JPA와 `ddl-auto=validate`는 필요해질 때 추가([ADR-023](decisions.md)) |
| API·메시지 | Spring MVC, Spring Security, OpenAPI 3.x, SSE, Spring Kafka, JSON Schema |
| 웹 | Next.js(App Router), React, TypeScript, TanStack Query와 Tailwind([ADR-030](decisions.md)) |
| 스토리지·미디어 | S3 SDK와 MinIO, Remotion(React/TypeScript, Node LTS, Chromium), FFmpeg/FFprobe와 ASS/SRT, Python/uv 음성 도구(선택) |
| 검증·관측 | JUnit 5, MockK, Testcontainers, Vitest, Playwright, Actuator/Micrometer, 구조화 로그 |
| 환경 | 로컬 Docker Compose, 승인 후 Jenkins/Vault 및 홈랩 관측 재사용 |

백엔드는 아래 [백엔드 패키지](#백엔드-패키지)의 규칙을 따른다. Gradle 모듈은 `backend/apps/api` 하나이고, 프로세스를 나눌 때 모듈을 더한다([ADR-021](decisions.md)). `frontend/`는 API 클라이언트와 검수 흐름을 관리하고, `contracts/`는 언어 사이의 계약을 둔다. [기준 명세](architecture.md) §12의 repository layout은 논리적 경계로 읽는다.

기본 프로필의 공급사는 고정 fixture와 mock으로 동작한다. 수동 import를 우선하고, Ollama 등 선택형 로컬 기능은 자원 검증 이후 켠다. 유료 공급사·운영 계정·외부 발행은 승인과 환경별 설정을 함께 요구한다. 유료 호출은 P1에서 만드는 예산 예약을 거치며, 한도를 넘거나 사용량이 불명확하면 막는다.

### 백엔드 패키지

도메인을 먼저 나누고 그 안에서 계층을 나눈다([ADR-063](decisions.md)).

```text
foundry/
├── ContentFoundryApplication · RoleGuard · ApiExceptionHandler   # 루트에는 이 셋만 둔다
├── domainlayer/<도메인>/
│   ├── adapter/in/{web,cli,kafka,schedule} # 요청 해석과 유스케이스 호출
│   ├── adapter/out/{persistence,…}        # 포트 구현
│   ├── application/port/out               # 어댑터가 구현하는 인터페이스
│   ├── application/service                # 유스케이스와 트랜잭션 경계
│   └── domain/model                       # 값, enum, 예외, 순수 함수. Spring을 모른다
└── global/
    ├── web                                # 오류 본문, 요청 해석, 추적 ID, Host 검사
    ├── persistence                        # 감사·멱등 저장소와 JDBC 헬퍼
    ├── kafka · metrics                    # Kafka 접속 정보와 이름, 지표 도구와 포트
    ├── role                               # 설정에 따라 여러 역할이 함께 쓰는 빈의 조건
    └── error · hash · logging · stream · validation · io · transaction · audit · idempotency
```

- `application/port/in`은 필요한 코드가 생길 때 만든다. 빈 패키지를 미리 만들지 않는다.
- 도메인 안의 방향은 `domain/model ← application/port ← application/service ← adapter`다.
- `in`은 Kotlin 예약어라 `package`와 `import` 줄에 백틱을 쓴다(``foundry.domainlayer.auth.adapter.`in`.web``).
- `global`에서 `web`, `persistence`, `kafka`, `metrics`, `role`을 뺀 패키지는 `application`과 같은 제한을 받는다. HTTP, JDBC, Kafka 타입과 Spring의 환경 설정을 쓰지 않는다. 그런 타입을 쓰는 패키지를 더하면 `ArchitectureTest`의 `globalInfra`에 적는다.

| 도메인 | 책임 | 소유 테이블 | 참조해도 되는 도메인 |
| --- | --- | --- | --- |
| auth | 사용자, 세션, 2단계 인증, 시도 제한, 보안 체인 | `users`, `user_sessions`, `user_mfa`, `mfa_recovery_codes`, `auth_throttles` | 없음 |
| channel | 채널, 멤버 권한, 제작 설정 | `channels`, `channel_members`, `channel_production_settings` | auth |
| connection | ChatGPT 계정 연결과 토큰 파일, 콘텐츠 채널의 YouTube 연결 | `provider_connections`, `channel_connections`, `youtube_oauth_attempts` | auth, channel |
| storage | 객체 저장 포트와 키 | 없음 | 없음 |
| asset | 업로드, 가져오기, 만든 파일 저장, 권리 상태 | `assets` | auth, channel, provider, storage |
| topic | 주제 | `topics` | auth, channel |
| content | 콘텐츠, revision과 그 출처, 장면, 대본 승인, 근거 승인의 기록, 주제·제작 승인의 기록, 최종 영상 승인의 기록과 그에 따른 상태 전이, 대본 문구와 주장의 연결, 장면 영상의 도구와 연결, 이력 | `contents`, `content_revisions`, `content_revision_sources`, `scenes`, `scene_video_tools`, `scene_videos`, `approvals`, `revision_claim_sets`, `revision_claims` | auth, channel, topic |
| audio | 음원과 권리, 사운드 구성 | `audio_tracks`, `audio_track_rights`, `sound_plans`, `sound_plan_items` | asset, auth, channel, content, provider |
| speech | 음성 구간 길이와 승인 자막의 시간 계산, WAV 읽기, 음성 공급사 어댑터, 발음 사전 버전, 승인한 대본의 줄 계획과 트랙, 줄 음성 작업의 접수와 생성, 음성의 상업 이용 판정 | `pronunciation_dictionaries`, `narration_lines`, `narration_tracks`, `narration_track_lines` | asset, auth, budget, channel, content, job, provider |
| production | 1차 확인의 승인 대상 넷과 해시, 접수와 제작의 저장, 접수한 제작이 지금도 유효한지의 판정, 장면마다 그림과 영상을 만드는 작업 | `productions`, `scene_assets`, `scene_regenerations` | asset, auth, budget, channel, content, discovery, job, provider, speech, topic |
| render | 타임라인 구성과 입력 확인, 렌더 실행기 호출과 자원 한도, 합성 작업의 실행, 완성본의 저장과 조회, 완성본에 든 파일 때문에 승인할 수 없는 이유 | `renders` | asset, audio, content, job, notification, production, provider, speech, storage |
| text | 텍스트 생성 포트, 도구 호출, 사용 한도 | `text_provider_pauses` | connection |
| search | 웹 검색과 페이지 읽기, 그 기록 | `web_searches`, `web_search_results`, `web_page_reads`, `web_page_versions` | connection, text |
| prompt | 프롬프트 템플릿, 문체 | `prompt_templates`, `prompt_template_versions`, `channel_writing_styles` | auth, channel |
| conversation | 대화, 답변 스트림, 수동 답변, 답변을 초안이나 조사 회차로 저장, 조사 작업의 실행 | `conversations`, `conversation_messages` | auth, channel, connection, content, discovery, job, prompt, search, text |
| job | 작업 상태, lease, outbox/inbox, 이벤트 봉투 | `jobs`, `job_attempts`, `job_dependencies`, `outbox_events`, `inbox_events` | auth, channel, content |
| notification | 알림, 읽음, 푸시 | `notifications`, `notification_*`, `push_*` | auth, job |
| provider | 생성 공급사 포트와 능력 | 없음 | 없음 |
| budget | 공급사 계정, 단가, 한도, 예약과 원장 | `provider_accounts`, `provider_price_versions`, `provider_requests`, `quota_*`, `budget_*` | auth, job, notification, provider |
| discovery | 소재 출처, 후보, 예약 수집, 조사 회차와 주장 검증, 근거 승인과 그 해시, 유효 판정 | `discovery_*`, `topic_sources`, `topic_candidates`, `claim_*` | auth, channel, connection, content, job, search, topic |
| publishing | 2차 확인의 조회와 접수, 최종 영상 승인의 해시와 유효 판정, 승인할 수 없는 이유의 판정, 게시 후보의 문구·출처와 검증된 주장 대조 | 없음. 결정은 content가 `approvals`에 적음 | audio, auth, channel, content, discovery, production, render, speech |

**다른 도메인을 부르는 방법**

- 표에 있는 도메인의 `application/service`와 `domain/model`을 쓴다. 표에 없는 도메인이 필요하면 표와 `ArchitectureTest`를 같은 PR에서 고치고 이유를 적는다. 순환은 허용하지 않는다.
- storage, provider, text의 포트(`ObjectStorage`, `ProviderPort`, `TextPort`)와 작업 처리기 `JobHandler`는 다른 도메인이 쓰라고 만든 것이라 그대로 쓴다. search의 `ReadPages`도 같다. discovery가 읽은 원문과 인용을 견주고, 원문이 교체됐는지와 근거를 승인한 뒤 바뀐 적이 있는지 정하는 데 쓰고, 모델의 도구가 쓰는 `SearchLog`에 본문 읽기를 더하지 않으려고 나눴다.
- content의 `ApprovedEvidence`는 content가 묻고 discovery가 구현한다. 대본 승인이 근거 승인에 묶여 있는데 discovery가 이미 content를 참조하므로, 반대로 부르면 순환이 생긴다([ADR-079](decisions.md)).
- 다른 도메인의 저장소 포트(`…Store`)를 직접 주입하는 곳을 새로 만들지 않는다. 지금 있는 곳은 그대로 둔다.
- 다른 도메인의 어댑터는 쓰지 않는다. 지금 있는 네 쌍만 허용하고 늘리지 않는다. conversation → prompt(`PromptVariables`), notification → auth(`ClientAddress`), discovery → search(`WebGet` 등), text → connection(ChatGPT HTTP)이다.
- 쓰기 SQL은 자기 테이블에만 쓴다. 다른 도메인 테이블의 조회, 조인, 행 잠금은 영속성 어댑터의 SQL 안에서만 하고, 새로 더하면 PR에 적는다. 예외는 알림 소비자가 자기 역할의 행을 넣는 `inbox_events`다. SQL은 `ArchitectureTest`가 볼 수 없어 검토에서 확인한다.

**코드를 둘 자리**

- 유스케이스는 `application/service`에, 저장소와 외부 연결의 인터페이스는 `application/port/out`에, HTTP 진입점은 `adapter/in/web`에, `Jdbc*`는 테이블을 소유한 도메인의 `adapter/out/persistence`에 둔다. 다른 기술 어댑터는 `adapter/{in,out}/<기술>`이다. 주기 실행은 `adapter/in/schedule`에 둔다. 다만 outbox relay는 Kafka로 내보내기만 하므로 발행기, 설정과 함께 job의 `adapter/out/kafka`에 있고, 상태를 세는 `WorkflowStateGauges`는 job의 `adapter/out/metrics`에, 임시 업로드를 지우는 `TempUploadSchedule`은 `AssetConfig`에 있다. 외부를 부르지 않는 가짜 구현은 `adapter/out/fake`에, 공급사를 고르는 설정은 실제 구현 옆에 둔다. provider에는 아직 실제 구현이 없어 `ProviderConfig`가 `fake`에 있고, 실제 공급사를 더할 때 그 옆으로 옮긴다. 주기 실행까지 함께 조립하는 `PushConfig`와 `DiscoveryConfig`도 실제 구현 옆에 있다. 나가는 어댑터가 `schedule`을 참조하는 곳은 이 둘뿐이고 늘리지 않는다.
- `Actor`와 `Session`처럼 다른 도메인이 널리 쓰는 타입은 포트나 서비스 파일이 아니라 `domain/model`에 둔다. asset과 audio의 모델이 쓰는 `SourceMode`도 여기에 든다. 검사나 판정을 가진 값 타입(`AuthSettings`)도 같다. 어댑터도 던지는 예외(`ConnectionException`)와 다른 도메인의 포트가 쓰는 타입(`UsePurpose`)도 `domain/model`에 둔다. 서비스만 던지는 예외는 서비스 파일에, 규칙이 없고 이 도메인의 포트만 쓰는 값(`User`, `ClientInfo`, `ThrottleScope`)은 포트 파일에 그대로 둔다.
- 저장소 인터페이스가 하나이고 그 값이 위 기준에 들면 인터페이스는 `port/out/<이름>Store.kt`에, 값은 모두 `domain/model`에 둔다(`AssetStore.kt`와 `Asset.kt`). 인터페이스가 여럿이면 `<도메인>Ports.kt`에 모아도 된다(`JobPorts.kt`). 목록의 자리(`AssetPosition`) 같은 값을 따로 떼지 않는다.
- 테스트는 대상 클래스와 같은 패키지에 둔다. DB 없이 API의 모양을 보는 `@ApiServerTest`는 `adapter/in/web`, `@PostgresApiTest`와 `@StorageApiTest`는 API로 불러도 `application/service`에 둔다. 어댑터의 동작을 보는 테스트(`AssetLogTest`)는 그 어댑터를 따라간다. 여러 도메인을 함께 보는 테스트와 `support`는 `foundry`에 남긴다.
- 이름과 소속이 다른 진입점이 둘 있다. `ContentEventController`는 job, `WebActivityController`는 conversation이다. 이름대로 두면 순환이 생긴다.
- `ChatGptText`는 text의 `adapter/out/chatgpt`에 있다. connection의 `Http`와 `Endpoints`를 쓰므로 connection에 두면 text와 순환한다. 나머지 ChatGPT 어댑터와 `cli`는 connection에 있고, `startCli`가 기동 클래스를 참조하는 것은 그대로 두었다.
- 검색 도구의 이름과 칸(`WebToolNames`)은 text의 `domain/model`에 둔다. search의 `SearchTools`와 text의 `FakeText`가 함께 쓰고, search는 text를 참조해도 된다. `const val`은 바이트코드에 남지 않아 text가 search의 상수를 쓰면 순환이 생겨도 테스트가 잡지 못한다.
- Kafka의 공통 코드는 접속 정보와 이름을 정하는 `KafkaSettings`만 `global/kafka`에 둔다. `listenerContainer`와 `EnvelopeReader`는 job만 쓴다. 알림은 결함이 있는 레코드를 넘기므로 구독과 해석을 따로 만들었다.
- 지표는 재는 도구(`ExternalCallMetrics`), 설정, 포트만 `global/metrics`에 두고, 무엇을 재고 실패를 어떻게 나눌지는 도메인의 `adapter/out/metrics`가 정한다. 라벨 값의 목록(`CallTarget`, `CallOperation`, `CallOutcome`)은 한곳에서 보도록 `global/metrics`에 둔다. 포트를 감싸는 `MeteredProvider`는 provider에, `MeteredObjectStorage`는 storage에, 작업과 outbox의 지표와 그 조립(`JobMetricsConfig`)은 job에 둔다.
- `RoleStartupTest`는 Kafka 빈을 패키지 이름의 `kafka`로 찾는다. Kafka를 쓰는 클래스의 패키지에는 `kafka`가 있어야 한다.
- 같은 phase의 `SmartLifecycle` 빈은 등록된 순서로 시작하고 멈추며, 이 순서는 패키지 이름에 따라 바뀐다. 루프와 구독은 서로의 순서에 기대지 않는다. 순서가 필요하면 `MetricsServer`처럼 phase로 정한다.

## 검수 화면과 역할

| 화면 | 운영자가 확인하는 정보 | 변경 권한 |
| --- | --- | --- |
| 후보·리서치 | 중복 후보, 점수와 누락 신호, 원문 버전·locator와 반박 증거 | 채널 내 후보 추가, 승인 권한자의 주제 및 근거 결정 |
| Content Studio | revision 차이, 제목·장면·자막의 claim trace, 누락된 역할·에셋 | 편집 권한자의 새 revision 작성, 검수 권한자의 대본 승인 |
| 작업·오류 | 실제 진행 단계, blocked 이유, 시도 이력, `traceId`, 재시도 조건 | 허용된 범위에서 retry/cancel, 채널 OWNER만 대조와 DLT 복구 요청 |
| 에셋·최종 검수 | 출처, 권리, 렌더 레시피, 미리보기와 QC, 최종 영상 해시 | 편집 권한자의 import, 검수 권한자의 최종 승인 |
| 발행·성과 | 채널명/ID, 실제 원격 상태, 공개 일정·승인, 지표 수집 시각 | 승인된 관리자만 별도 공개 승인, 분석과 추천은 채널 범위 내에서 조회 |

P1의 로컬 단일 관리자 fixture로 API 권한과 작업 상태를 먼저 검증하고, P2부터 근거 검수 UI를 연결한다. 역할 이름과 행동별 최소 역할은 [API 계약의 채널 역할](contracts.md#채널-역할)을 따른다. 버튼 비활성화와 오류 표시는 서버가 반환한 권한·현재 버전·차단 사유를 반영한다.
