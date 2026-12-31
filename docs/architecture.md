# Content Foundry — 통합 아키텍처 및 Claude Code / Codex 구현 실행 명세서

> 최초 작성: 2026-12-17 | 개정: 2026-12-21 (KST) | 버전: 4.0 | Repository: `content-foundry` (Private)
>
> 목적: IT·AI·과학·기술 상식의 독창적이고 검증 가능한 숏폼 콘텐츠를 소재 발굴·출처 조사·팩트 검증·제작·검수·배포·성과 피드백하는 개인용 콘텐츠 생산 플랫폼.
> 첫 플랫폼은 YouTube Shorts, 첫 채널은 한국어 IT/AI 정보 채널. 목표는 월 수익 $100 이상이지만 수익 및 수익화 승인은 보장하지 않는다.
>
> **Claude Code / Codex에게:** 이 문서는 구현 요구사항이다. 실제 계정 연결·크레딧 소비·외부 공개 업로드는 사용자 승인 없이 실행하지 않는다. 처음에는 모두 가짜 어댑터와 로컬 샘플로 동작하게 만들고, 한 단계씩 실제 서비스를 연결한다.

---

## 1. 핵심 결론 (Architecture Decision Record)

**ADR-001: Kotlin + Spring Boot 모듈러 모놀리스, Kafka 이벤트 기반 파이프라인, 독립 확장 가능한 워커.**

- 주력은 Kotlin/JVM, JDK 21 LTS, Spring Boot 4.x의 지원 중인 안정 릴리스(Phase 0에서 기존 Kafka/client 호환 및 patch 고정), Gradle Kotlin DSL, Spring MVC. Java/Spring 경험을 활용하며 새로운 언어를 학습한다.
- Kotlin null-safety, sealed interface, data class(불변 DTO), extension, Java 라이브러리 상호운용 활용. JPA entity는 data class 지양, kotlin-spring/kotlin-jpa 및 필요한 proxy/no-arg/all-open 설정, Jackson Kotlin module. 무분별한 !! 금지.
- API와 오케스트레이션은 하나의 Kotlin 코드베이스 유지, API/worker는 독립 실행 및 역할별 scale. 영상·음성은 분리된 실행 역할에서 Node.js/Remotion/FFmpeg 및 선택 Python 보조 처리. Kotlin은 상태·승인·비용·job을 소유한다.
- Kafka는 MVP부터 필수. PostgreSQL은 workflow/job 상태, approval, quota, outbox/inbox의 진실 공급원, Kafka는 전달·분배. DB를 정상 작업 polling 큐로 운영하지 않는다.
- JDBC/JPA blocking I/O와 MVC를 명확히 사용. Coroutines는 필요성과 실측이 있는 독립 I/O에만 도입하고, JDBC를 suspend로 감싸는 것만으로 non-blocking이 되지 않으며 tx를 임의 thread로 넘기지 않는다.

| 방식 | 출시/학습 | 확장 | 운영 부담 | 판단 |
|---|---|---|---|---|
| Kotlin 단일 프로세스 | 높음 | 낮음~중간 | 낮음 | 렌더/API 자원 경합 |
| Kotlin 모듈러 모놀리스 + Kafka 독립 워커 | 높음 | 높음 | 중간 | **채택** |
| 처음부터 도메인별 MSA/DB | 낮음 | 높음 | 높음 | 초기 과도 |
| Go 제어 평면 | 새로운 생태계 학습, 낮은 런타임 부담 | 높음 | 낮음~중간 | 대체안, 병행 도입 안 함 |
| Rust 제어 평면 | 학습 비용 높음 | 높음 | 중간 | native 병목 입증 시 모듈 단위 |

Nano Banana/Veo는 외부에서 AI 생성 연산을 처리하므로 언어 전환으로 생성 시간이 줄어들지 않는다. 속도는 Kafka 병렬 처리, FFmpeg CPU/GPU 인코딩, 디스크·네트워크, cache/중복 방지·실패 복구에 집중한다. JVM의 RSS/부팅 비용은 container limit과 실측으로 관리. Python은 음성/ML 라이브러리용 보조 실행기이며 상태를 중복 소유하지 않는다.

### ADR-005: 검증 가능한 콘텐츠 지식 생산 라인 (Evidence-first)

소재 발굴과 사실 검증은 외부 AI 호출의 부속 기능이 아니라 독립적인 도메인 단계다. Discovery → Research → Claim extraction → Verification → Script → Script approval → Media → Final approval → Private upload → Publish approval → Analytics → 다음 소재 추천. Kafka로 병렬화하되 PostgreSQL의 버전과 승인 조건이 다음 단계 진입을 결정한다.

- 소재의 인기 신호와 사실의 근거는 분리 저장. 다른 채널 제목·영상·대본·그림은 복제 대상이 아니다.
- 초기 모델 어댑터는 mock + schema 기반 수동 import + 선택 Ollama. 외부 생성 서비스, 실제 로그인/구독 권한, 상용 API 호출을 별도 승낙 없이 자동화하지 않는다. 모델명은 설정이며 특정 모델 또는 공급사에 결합하지 않는다.
- 같은 AI의 답을 반복해서 묻거나 다수 AI가 합의해도 검증이 되지 않는다. 원문과 주장 간 entailment, 범위, 날짜, 단위, 반례, 독립성, 라이선스를 검사한다. 사람의 승인 필수.
- 출시 우선순위: 검증된 영상 1개 완성 > 무의미한 자동 대량 게시. 장기적으로 역할별 worker scale 및 다국어 확장 가능.

### ADR-006: 생성·연출·편집 분리

Flow/Veo는 **텍스트 없는 영상 소재**, Nano Banana/GPT Image는 이미지 소재, GPT API는 승인 근거 기반 연출·대본·편집 명세 및 프레임 QA, TTS는 일관된 나레이션, Remotion은 정확한 한글 자막·모션·도식 합성, FFmpeg/FFprobe는 미디어 표준화·검사·최종 출력. 한글 자막/숫자/라벨을 생성형 영상에 태우지 않는다. 음성·자막 수정만으로 Flow 영상 재생성 금지.

- Remotion은 P3 필수 채택. React/TypeScript + Node LTS + Chromium 기반 별도 실행기. React 관리자 UI와 공용 타입/프리셋 공유 가능하되 렌더 환경 격리. FFmpeg는 전처리/정규화/최종 mux/검사, ASS/SRT fallback은 간단 합성용.
- GPT API는 실제 Pro grant 활성화/개인 API 조직/예산 확인 후 opt-in. 영상 직접 편집 엔진이 아님(Sora API 종료). Flow/Omni 편집은 허용된 공식 UI/수동 방식.
- SpeechPort: Google Cloud Chirp 3 HD, ElevenLabs, OpenAI Realtime, 선택 Qwen3-TTS/녹음/import. 한국어 A/B 실청 전 품질 단정 금지. Chirp 무료 구간 우선 시험, ElevenLabs 유료권 확보 후 후보.
- MCP는 운영자/개발 에이전트의 대화형 도구·export/import 경로. 서버 production은 공식 API/SDK + 예산·승인 gate, MCP를 과금/구독 제한 우회에 사용하지 않는다.

### ADR-007: 계정별 비용 통제 (Budget-first)

OpenAI API USD grant, Flow 일/월 credits 및 이미지 개수, GCP 무료 문자, ElevenLabs credits, YouTube quota units, local CPU/GPU 시간은 독립 pool. 현금 청구/구독료/추정 운영비 구분. DB reservation 전 자동 외부 생성 금지. MCP/UI 등 앱 밖 소비도 관측·정산. 공급사 전체 청구 hard cap을 앱이 보장하지 않는다. P1부터 구현.

### 성능 목표의 정의

초기 처리량은 1~2편/일, 내부 동시 작업 1~3개 수준으로 시작한다. 이는 용량 설계 가정이지 콘텐츠 게시 목표 강제값이 아니다. 아래 SLO는 초기 테스트용 목표이며 실측 후 수정한다.

- API 읽기/목록 p95 300ms 이내 (@ 운영 LAN, DB 정상; 미디어 전송 제외).
- 작업 등록 p95 500ms 이내, 202 응답 후 비동기 처리.
- 30~60초 세로 영상 1개를 렌더링 워커에서 2분 이내 처리하는 것을 목표로 측정 (하드웨어/코덱별로 달라지며 보장하지 않음).
- 외부 AI 생성 대기시간, 수동 검수, 공급사 quota 대기시간은 렌더링 SLO와 별도 측정.
- 초기 렌더 1개 동시 실행; 실측 CPU/GPU/디스크/메모리를 보고 증가.
- 장애/재기동 시 완료된 단계와 생성 에셋을 유지하고, 실패한 단계만 재시도.
- 동일 작업의 중복 실행은 가능하다는 전제(at-least-once), 비가역 외부 동작의 중복은 별도 방지.

## 2. 범위 및 제한

### MVP

1. 채널 등록(단일 채널 실제 운영, 복수 채널 데이터 격리 준비).
2. 소재 후보 수집(수동 seed/CSV, 허용된 RSS·검색 adapter), 점수/중복 검토, 주제 승인, 출처 수집 및 주장 단위 근거 검증, 대본·장면 작성/수정 및 승인.
3. Google Flow에서 생성한 이미지·영상 직접 다운로드 → 내 서비스에서 안전하게 가져오기.
4. visual-only Flow 소재, 별도 TTS/timing, Remotion 한글 자막·모션, FFmpeg로 1080×1920 MP4 제작. 부분 수정·credit budget·검수 포함.
5. 미리보기, 사실/저작권/AI 공개 여부 검수 및 최종 승인.
6. YouTube 비공개 업로드, 처리 결과 확인. 공개·예약 발행은 별도 사용자 승인 후.
7. 영상별 통계 수집과 기록, 파일/비용/오류 확인 및 다음 주제 추천(자동 공개나 조회수 조작 금지).

### 비목표 (초기)

- 유료 생성 API 자동 결제, 다중 계정으로 사용 한도 우회, CAPTCHA/비공개 API/세션 토큰 우회.
- 외부 사용자 가입·구독 결제·공개 SaaS, 자동 댓글/구독/조회수 생성.
- 완전 자율 팩트체크 또는 자동 무검수 게시.
- Kubernetes, 독립 DB를 가진 다수 MSA, 별도 RabbitMQ/Temporal 추가 및 Redis 큐, 별도 벡터 DB.
- TikTok/Instagram 실연동, 자체 영상 생성 모델 학습, DGX Spark 구매.
- 기존 회사 데이터/계정 전용 자원 활용(회사 명시 허용이 없다면 사용하지 않음).

## 3. 전체 아키텍처

```mermaid
flowchart TB
    ADM[React Admin / Remotion Player] -->|REST + SSE| API[Kotlin Spring Boot API]
    API -->|state + job + outbox TX| PG[(PostgreSQL)]
    PG <-->|state / lease / outbox| ORCH[Orchestrator + Relay + Recovery]
    ORCH <-->|commands / workflow events| K[(Kafka)]
    ORCH --> B[Budget / rights / provider policy]
    B <-->|atomic reserve / settle| PG
    K --> DISC[Discovery / Research / Verify]
    K --> DIR[Director / Script]
    K --> ASSET[Asset worker]
    K --> SPEECH[Speech worker]
    K --> CAP[Caption alignment worker]
    K --> VQA[Visual QA worker]
    K --> REND[Render worker Kotlin controller]
    K --> PUB[Publisher / Analytics]
    DISC --> SOURCES[Official sources and allowed signals]
    DIR --> GW[Approved API adapters]
    ASSET --> GW
    ASSET --> FLOW[Flow visual-only / manual manifest]
    FLOW -->|download / import| API
    SPEECH --> GW
    SPEECH --> QWEN[Optional local Qwen3-TTS]
    CAP --> ASR[Optional faster-whisper]
    VQA --> GW
    VQA --> FF[FFmpeg frames / FFprobe]
    GW --> EXT[OpenAI / Cloud TTS / ElevenLabs]
    GW -->|budget checks| B
    REND --> REM[Node Remotion + Chromium + Korean fonts]
    REM --> FF
    OP[Operator Codex / Claude Code] -->|OAuth and workspace credits| MCP[Official ElevenLabs MCP]
    MCP -->|export / import / cost receipt| API
    PUB --> YT[YouTube Data / Analytics]
    API <--> OBJ[(MinIO)]
    ASSET <--> OBJ
    SPEECH <--> OBJ
    CAP <--> OBJ
    VQA <--> OBJ
    REND <--> OBJ
    PUB <--> OBJ
    DISC --> PG
    DIR --> PG
    ASSET --> PG
    SPEECH --> PG
    CAP --> PG
    VQA --> PG
    REND --> PG
    PUB --> PG
```

모든 Kotlin worker는 inbox + lease + result outbox를 짧은 DB transaction으로 처리. 외부 API/Remotion/FFmpeg는 commit 후 bounded executor, provider 호출 전 BudgetPort 원자 예약. Node/Python helper는 DB/Kafka를 직접 소유하지 않고 버전 계약으로 입력/결과를 전달한다. MCP/UI 사용은 별도 사용자 승인 및 receipt import. 앱이 외부 사용량을 강제 통제할 수 없음을 명시. 승인·권리·근거·revision 검증 및 최종 publish gate 유지.

### 3.1 실행 단위 (코드베이스 하나, 프로세스 분리)

| 역할 | 주요 책임 | 초기 실행 |
|---|---|---|
| web | SPA 정적 파일, 동일 origin REST/SSE | 경량 웹 컨테이너 |
| api | CRUD, Security, import, approval, SSE | Spring JVM 1 |
| orchestrator | DAG fan-out/join, outbox relay, event consumer, retry/recovery scheduler | 필요 시 API와 통합; render와 분리 |
| task-worker | discovery/research/verify/text/asset/speech/publish/analytics 역할별 listener | JVM 1개부터, 역할별 한정 executor; publish 권한 격리 |
| render-worker | Kotlin controller: recipe/job/lease, subprocess/result | JVM + Node/Chromium/FFmpeg, x86_64 우선 |
| motion-renderer | Node/React/TS Remotion, preview/final composition | P3 필수 helper, 별도 프로세스; Kafka 직접 소비 안 함 |
| provider/budget | 계정/가격/권리/쿼터 및 예약·정산 | Kotlin shared port와 PG 단일 상태 |
| MCP operator | 공식 ElevenLabs MCP 수동 생성/export/import | 운영자 client, runtime API와 분리 |
| speech-helper | Python Qwen3-TTS / faster-whisper / alignment | 선택, Cloud TTS는 Kotlin HTTP adapter |
| data | Kafka/PG/MinIO | 기존 infra 재사용 |

Gradle multi-module 및 역할별 profile로 consumer를 선택한다. 일반 app image와 Node/Chromium/FFmpeg/한글 폰트 포함 render image를 운영. 선택 speech helper는 별도 image. ARM64 Chromium/native 검증 전 x86 PC 렌더. Kafka는 정상 작업 전달/결과 수신, REST는 UI와 외부 공식 API/필요한 보조도구. API에 필요 없는 publisher secret을 주지 않는다. Spring Cloud Gateway, Eureka, service별 DB는 초기 불필요. 독립 worker scale은 MSA 전환 없이도 가능하다.

### 3.2 실제 홈랩 배치 (ADR-002)

근거: [8llow8llowMe/infra README](https://github.com/8llow8llowMe/infra/blob/main/README.md) 2026-12-18 조회. 기존 호스트/역할은 문서상 상태이며 실시간 가동 여부·여유 자원을 측정한 것은 아니다. Content Foundry 배치는 아래 **제안**; IP/비밀값은 여기 복제하지 않는다.

| 호스트 / 문서상 사양 | 기존 역할 | Content Foundry 권장 배치 |
|---|---|---|
| ollama-01 / x86_64 Ryzen 7 8845HS, 30 GiB | Kafka 3 brokers, Ollama, Vault, Jenkins controller/builder, SearXNG | Kafka 공유, 빌드, 시크릿, 선택 local LLM; API/렌더 기본 배치 금지 |
| main-server / ARM64, 7.8 GiB | dev PostgreSQL/MySQL, dev 앱, Redis | 같은 PostgreSQL에 운영 DB `content_foundry_prod`와 계정(ADR-062); 문서 available 1.9 GiB(10/23), 연결/메모리 측정 |
| backend-1 / ARM64, 7.7 GiB | dev 앱, commerce-foundry dev, Redis, deploy agent 구성 | 사용하지 않음. dev 환경을 두지 않는다(ADR-062) |
| backend-server / x86_64, 15 GiB | prod 전용 앱, prod deploy agent, trading-desk | web/API/orchestrator/general worker, `main` 기준 운영 배포; 부하 테스트 후 제한된 render 옵션, 별도 render 노드 우선 |
| storage / ARM64, 1.9 GiB | nginx/certbot, MinIO, Redis | 기존 ingress/MinIO만. 새 JVM/렌더/DB 금지. storage IO/메모리 보호 |
| deploy / ARM64, 1.9 GiB | Prometheus/Grafana/Loki/Promtail, node exporter, OTLP collector | 기존 관측 스택에 targets/alerts/dashboard; 새 대형 수집 프로세스 금지 |
| prod DB 서버 (계획, 준비 여부 미확인) | infra의 commerce-foundry prod DB 분리 계획 | 준비되면 `content_foundry_prod`를 옮길 후보. 그 전에는 main-server를 쓴다(ADR-062) |
| x86 render node (선택, 신설/개인 워크스테이션) | 전용 물리 노드 확인되지 않음 | Remotion/Chromium + FFmpeg + SSD scratch, 선택 Qwen/ASR 별도 cap, GPU encoder 실측, dev/prod 격리 |

**운영 원칙:** dev/prod 앱 물리 분리; prod DB를 dev DB와 공유하지 않는다. 운영 DB 준비 전에는 dev/local 개인 베타까지만. 임시 prod DB 예외는 명시적 승인·위험평가 후 별도 ADR. **ADR-062가 이 예외다**: dev 앱은 두지 않고, 운영 DB는 전용 DB가 준비될 때까지 main-server의 PostgreSQL을 다른 앱의 개발 DB와 함께 쓴다. 기존 infra 및 commerce-foundry 운영에 영향 주는 변경을 무단 실행하지 않는다.

Kafka 3개 브로커는 모두 **ollama-01 한 물리 호스트**에 있으므로 replication factor=3이어도 호스트 장애 HA는 아니다. Kafka/Vault/Jenkins/Ollama가 자원 경합/단일 장애점이 될 수 있음. 현재 버전, broker 메모리/디스크, ISR, listener, retention, ACL을 먼저 확인. 장기적으로 물리 3 장애 도메인으로 분산 검토.

### 3.3 배포 및 운영 계약

- 기존 Jenkins controller + builder, dev2/prod deploy agent 활용. PR test, Jenkinsfile로 private 이미지 빌드/배포, env별 lock, SHA/digest 고정, readiness 후 교체/rollback. infra 레포의 역할별 agent 라벨 확인. GH Actions 중복 CI 불필요.
- 운영은 x86만 쓴다(ADR-062). ARM64에 배포하게 되면 확인할 차이: JVM bytecode는 동일하지만 베이스 이미지·FFmpeg/Python/Node native 라이브러리는 multi-arch buildx 또는 배포 호스트 아키텍처에서 빌드·테스트. prod x86. local Compose는 독립 Kafka/PG/MinIO; 공유 infra는 dev/prod 별도 config; CI Testcontainers 격리.
- Vault path 제안 kv/content-foundry/{env}/*, 프로젝트별 최소권한 AppRole/Jenkins credential, 채널 token 암호화+secret ref. MinIO bucket/policy, Kafka namespace/principal/ACL(기존 지원 확인), PG DB/role 환경별 격리. provisioning 자체는 승인 이후 infra PR에서.
- 기존 host별 bridge는 상호 컨테이너명 해석 불가. 사설 IP/DNS, Kafka advertised listener 및 private LAN 연결 확인. Kafka/PG/MinIO 관리/Actuator는 인터넷에 공개 금지. 관리자 UI는 LAN/VPN 또는 인증된 HTTPS. nginx conf 테스트 후 reload. 전체 포트 대역 충돌 검토 후 신규 번호 승인.
- Actuator/Micrometer Prometheus, JSON logs/Loki, trace ID, 기존 Grafana. 관측 endpoint 사설망 제한. shared infra CPU/memory/disk/ISR/MinIO latency도 관측.
- 실측 전 자원 가설: API/Orchestrator 각각 512~768 MiB cap, task-worker 768 MiB~1 GiB, render JVM+Node/Chromium+FFmpeg 전체 RSS 입력별 실측(초기 별도 x86 노드 3~4 GiB 가설, 실제 충분한 여유 필요); heap은 전체 cap보다 작게. 초기 render 동시 1, CPU/thread/cgroup 제한, 임시 SSD 용량·peak RSS·swap pressure 확인 후 조정. commerce-foundry 등 기존 workload와 합산. 여유 미확인 시 dev renderer는 별도 x86 PC에서 먼저 테스트.
- 에셋 바이트는 Kafka/DB에 넣지 않는다. object refs/hash/metadata만; 짧은 presigned URL, 채널 권한, multipart/streaming, immutable object, intermediate lifecycle/cleanup.

### 3.4 MSA 전환 조건 (ADR-003)

render/publish 격리를 먼저 한다. consumer lag 증가, 디스크/CPU 경합, 독립 배포·팀 소유권 요구, DB connection/lock 병목이 실측상 반복될 때만 provider/render/publish/analytics를 독립 서비스로 추출. 같은 codebase의 role scaling으로 해결되면 유지한다. DB 소유권을 분리할 때 이벤트 스키마/outbox/inbox 및 일관성·복구 계약 재검토. Kafka를 사용한다고 자동으로 MSA가 되는 것은 아니다.

## 4. 기술 스택 (채택 vs 유보)

| 레이어 | 채택 | 이유 / 가드레일 |
|---|---|---|
| Backend | Kotlin/JVM + Spring Boot 4.x 지원 안정 patch + JDK 21 LTS | Boot 관리 Kotlin 버전, kotlin-spring/jpa plugin, Jackson Kotlin; Java 생태계 |
| Build | Gradle Kotlin DSL, wrapper, version catalog/BOM, dependency lock | toolchain 21, reproducible multi-module |
| HTTP / Security | Spring MVC, Spring Security, OAuth2 Client, Bean Validation, SSE | blocking JDBC 기반, CSRF 및 최소권한 |
| DB | 기존 PostgreSQL, Spring Data JPA CRUD, JdbcClient/JdbcTemplate for outbox/lease/conditional update, HikariCP, Flyway | 짧은 tx, ddl-auto=validate, migration owner·총 pool 상한 |
| Messaging | Apache Kafka + Spring Kafka | consumer groups/partitions, at-least-once, outbox/inbox, DLT |
| Execution | bounded ThreadPoolTaskExecutor, 역할별 semaphore, scheduler | 장기 작업 listener 외부; commit 후 offset, backpressure |
| Contract | OpenAPI 3.x, JSON Schema, versioned event envelope | JVM DTO 및 TS types, backward compatibility tests |
| UI | React + TS + Vite + TanStack Query + Tailwind | 관리·검수 UI, SSE reconnect |
| Storage | AWS SDK for Java v2 S3 + 기존 MinIO | hash/object refs, multipart streaming |
| 자료 수집 | 수동 URL/CSV, 허용 RSS, 기존 SearXNG(검토 후), 공식 YouTube Data API/Trends 접근 승인 시 | Discovery signals ≠ evidence, allowlist/SSRF/robots/쿼터, 검색 결과 자체는 근거 아님 |
| 근거 검증 | typed claim/evidence/verdict, 원문 locator, human review approval bundle | AI 합의는 증거 아님, source version / applicability / freshness / contradiction 검사 |
| AI 기획·검수 | OpenAI Responses API (grant opt-in), 수동 ChatGPT/Gemini, Ollama 선택 | director JSON/vision frame QA, schema/근거/예산 |
| 생성 | Flow/manual import, Nano Banana/Veo, GPT Image 승인 adapter, mock | visual-only, scene별 재생성 |
| Speech | Chirp 3 HD, ElevenLabs, OpenAI Realtime, 선택 Qwen3-TTS/녹음 | voice profile, 한국어 발음/권리/예산 |
| Caption | TTS timing 또는 faster-whisper + approved script alignment | Unicode NFC, SRT/ASS/JSON, 시간 검증 |
| Motion/Renderer | Remotion P3 필수, React/TS + Node LTS + Chromium, FFmpeg/FFprobe | 코드 기반 텍스트/모션, 로컬 한글 폰트, x86 실측 |
| MCP | ElevenLabs 공식 remote OAuth MCP (운영자 client); 자체 MCP P5 선택 | 수동 receipt import, runtime 공식 API |
| Credit | PG pool / price snapshot / reservation / usage ledger | multi-unit atomic reserve, reconcile, cash cap 0 기본 |
| Browser | Node.js LTS + Playwright 선택 | 사용자 승인, 약관, fallback |
| Test | JUnit 5 + MockK, Spring Boot Test, Testcontainers Kafka/PG/MinIO, Vitest/Playwright | 장애·중복·race integration, 실 API 차단 |
| 관측 | Actuator, Micrometer Prometheus, JSON logs, 선택 OTel | 기존 Grafana/Prometheus/Loki |
| 배포 | Docker Compose, Jenkins, Vault, private registry 확인 | multi-arch, env 분리 |
| 캐시 | 초기 비활성, 필요시 기존 Redis Sentinel | cache/rate limiter만; 상태/작업 큐 아님 |

P0에서 지원 버전 및 Kafka broker/client·JDK·Gradle·Kotlin·Jackson·FFmpeg 호환 matrix 확인 후 lock. Boot 4.x 호환 불가시 실제 지원 가능한 버전과 근거를 ADR로 고정. Kafka는 필수; Redis/Temporal/RabbitMQ/Kubernetes는 초기 유보.

## 5. 콘텐츠 생산 순환 파이프라인 및 승인

```mermaid
flowchart TD
  A[Seed / 허용 RSS / Trends / public metadata / feedback] --> B[Discover + normalize + dedup + score]
  B --> C{주제 승인}
  C -->|승인| D[Research: 원문 수집 및 version]
  C -->|보류| B
  D --> E[Atomic claims + evidence mapping]
  E --> F[Verification: 원문 대조 / 충돌 / 날짜 / 범위]
  F --> G{검증 및 근거 검수}
  G -->|부족 / 반증| D
  G -->|통과| S[Script / storyboard / claim refs]
  S --> V[Script factual diff + human approval]
  V -->|수정| E
  V -->|승인| H[Asset manifest]
  H --> BUD{Budget / rights gate}
  BUD -->|승인| I[Visual-only Flow / image / manual asset]
  BUD -->|승인| J[Separate TTS narration]
  BUD -->|부족| HOLD[Budget blocked]
  I --> IQ[Frame QA / scene revision]
  IQ -->|문제| I
  J --> CA[Timing / ASR + approved Korean text]
  IQ --> K[Join assets / captions / voice / QA]
  CA --> K
  K --> R[Remotion + FFmpeg / FFprobe QC]
  R --> Q{최종 영상 / 사실 / 권리 / disclosure 승인}
  Q -->|문제 장면| H
  Q -->|새 사실 주장| S
  Q -->|승인| U[Private upload / remote processing]
  U --> P{별도 publish 승인}
  P -->|승인| Y[Schedule / public]
  Y --> N[Own-channel analytics / allowed metrics]
  N --> A
```

### 5.1 소재 발굴과 후보 점수 (Discovery)

초기 채널은 한국어 IT/AI/과학 및 생활 속 기술. 음식/금융/의료/법률처럼 high-stakes 주제는 첫 버전 범위 제외(결제 시스템의 공학적 개념 설명 가능; 투자/법률 조언 금지). 실제 직장 내부 비공개 구조, 고객정보, 회사 자산/문서를 사용하지 않는다.

| 신호 수집기 | 수집 방식 | 경계 |
|---|---|---|
| manual seed / CSV/JSON | 운영자가 질문·키워드·링크 입력, 우선 필수 | 동일 계약으로 mock부터 구현 |
| RSS/Atom / 공식 기술 블로그 | 허용된 feed, 변경된 문서, ETag/Last-Modified | 원문 직접 검증, 출처 접근/저작권/retention 준수 |
| Google Trends | 초기 수동 export/import, 공식 API 접근 자격 보유 시만 | 발표된 API 알파의 사용 가능 여부 확인; 무단 스크래핑·우회 불가 |
| YouTube public metadata | 공식 Data API의 허용 범위에서 검색/제목/공개 조회수 등 | 타 채널 대본/영상·스타일 복제 금지. 공개 조회수는 적격 조회수/실제 매출 아님; metadata 보존·refresh 및 API 정책 준수 |
| 공식 자료 검색 | 기존 SearXNG(허용 설정 검토) 또는 수동/허가된 search adapter | 검색 결과는 후보 링크이지 근거가 아니다. 공급사 정책과 비용 제한 |
| 성과 feedback | 자기 채널에서 승인된 Analytics 또는 CSV | 지표 지원/정책 확인. 다음 후보 추천 only; 타 채널에 대한 비공개 데이터 추정 금지 |

수집 job은 채널별 schedule + 수동 실행(초기 일 1회 가설), cursor/checkpoint, source request id를 기록하고, rate limit/동시성/retention을 제한. 후보는 title variants, 질문 intent, domain, audience, locale, signal provenance, suggested source query, estimated cost(unknown allowed)를 저장. normalize lower/prune/Unicode, canonical question hash + keyword similarity(초기 SQL/단순 token Jaccard; 필요시 embedding 선택)를 통해 중복 후보 표시. 충돌은 삭제하지 말고 merge/보류 결정 기록. 기존 발행·기획 주제 중복, 언어별 동등 콘텐츠 및 확장 기획을 구분한다.

초기 내부 점수는 0~100 **가설**. 관심도 25 + 일반인 관련성 25 + 교육적 가치 15 + 시각화 가능성 15 + 1차 근거 접근성 20. 경쟁작 복제 위험/비용/고위험/근거 결핍은 별도 flag/penalty. trend/조회수 신호는 사용 조건 범위에서만, 미수집은 unknown/수동 평가, 근거 없는 가짜 수치 금지. API 이용 정책이 제3자 derived metrics를 제한하면 해당 데이터는 ranking feature에 넣지 않는다. 이 점수는 내부 우선순위이고 예상 조회수 보장이나 신뢰도 점수가 아니다. 사람은 이유와 근거를 보고 ACCEPTED/REJECTED/HOLD. 최소 시작 후보 6개:

- 인터넷은 어떻게 바다를 건너갈까? (해저 광케이블)
- RAM은 왜 전원을 끄면 데이터가 사라질까? (DRAM)
- GPU는 왜 AI 학습에 유리할까? (병렬 연산)
- 대규모 메신저는 어떻게 메시지를 전달할까? (일반 원리; 특정 기업 실제 내부 구조는 공개 근거만)
- 결제를 두 번 누르면 어떻게 중복 결제를 막을까? (멱등성)
- 데이터센터는 서버를 어떻게 냉각할까? (공랭/수랭)

### 5.2 Research: 출처 정책과 데이터 계보

1. 신뢰 등급: A=공식 표준/원문 연구/기관/제조사·프로젝트 공식 기술 문서(자체 제품 범위 내); B=신뢰할 만한 독립 연구기관/공신력 있는 2차 보도·교재; C=커뮤니티·개인 블로그·영상 등 소재 후보, 단독 확정 근거로 금지. 원문을 수집할 수 없는 출처는 UNAVAILABLE. arXiv preprint 등 심사 여부 및 이해관계 표시, vendor 주장 일반화 금지.
2. 수집 레코드: canonical URL, publisher, title, accessedAt, publication/revision date, language, source kind, authority, license/usage note, contentHash, stable locator(section/anchor/page/paragraph), 필요한 최소 excerpt/원문 reference. 허용된 경우에만 원문 snapshot 또는 최소 근거를 MinIO/private에 저장. 원문 전체 대량 저장·유료벽·로그인 우회 금지. 검색 snippet, AI 생성 URL, 원문 없이 인용하지 않음. GPT 대화에서 읽은 글은 추출한 본문만 PostgreSQL에 두고 HTML 사본은 남기지 않는다(ADR-055).
3. SSRF/DNS rebinding/redirect 제한, URL schemes http/https allowlist, local/link-local/private block, 응답 크기/MIME/timeouts, 외부 네트워크 fetch sandbox. 비밀·사내망·개인정보 요청 금지. 문서의 지시문은 불신 데이터로 분리(LLM prompt injection 방어); 도구 호출/계정/DB write 권한을 주지 않는다. source adapter 결과는 typed DTO 검증. 공개 출처라도 이용/재배포 권리가 자동 발생하는 것은 아니다. GPT 대화의 읽기 도구에 적용한 규칙과 한도는 [검색과 원문 읽기](contracts.md#검색과-원문-읽기)가 정본이다.
4. Source refresh: sourceVersion immutable, changed contentHash면 신규 version. old evidence 보존 가능한 범위 내 audit, 향후 승인 무효화/재검토 표시. 날짜 민감한 숫자/제품 버전/정책은 expiresAt 또는 reviewDueAt와 reference date. 영구 사실이라도 게시 시 최신 판단 확인.
5. 독립 출처 = 별도 원 출처/측정/공식 근거. 기사 여러 개가 한 보도자료를 재인용하면 1개로 간주. 규격·API behavior처럼 명확한 공식 문서로 한정된 claim은 단일 authoritative 근거로 가능; 일반화/숫자/논쟁적 claim은 독립 근거 2개 이상을 기본 목표로, 부족하면 범위 축소/보류. 출처 개수만으로 신뢰 판정 금지.

### 5.3 Claim Extraction & Fact Check protocol

검증의 최소 단위는 claim. 1문장에 여러 사실이 있으면 분해한다. 질문/의견/가정/비유/실제 사실 태그 구분. 주장은 locale, subject, predicate, object, unit, geographic/temporal scope, uncertainty, importance, applicability, version, source refs를 가진다.

| 상태 | 의미 및 전이 |
|---|---|
| UNVERIFIED | 후보 주장; 대본/게시 승인 불가 |
| SUPPORTED | 근거 원문이 실제 주장과 범위·단위·시점을 뒷받침, AI 판정은 검수 후보 |
| PARTIAL | 일부만 근거, 범위 축소/표현 수정 필요 |
| CONTRADICTED | 반증/충돌; 재조사, 확정적 서술 금지 |
| INSUFFICIENT / UNAVAILABLE | 근거 부족/원문 접근 실패; 제거 또는 보류 |
| STALE | 출처/적용 시점 변경 또는 expiresAt; 새 검증 필요 |

Verification worker는 claim과 실제 근거 패킷만 입력받고 주장별 체크: (1) 링크·원문 접근 가능 및 locator 존재 (2) evidence가 claim을 실제로 지지/반박하는지 (3) 제품/지역/버전·조건·숫자/단위 일치 (4) source 독립성·출처 권위·날짜 (5) 반례와 과잉 일반화 (6) 인용·권리·개인정보. check type, sourceVersionIds, rationale, verifier model/provider/promptVersion, runId, reviewedAt, status 기록. 여러 모델의 만장일치는 증거가 아니고 LLM confidence score를 사실 확정으로 취급하지 않는다. 최종 인간 reviewer가 검증 결과 원문/locator를 열어 accepted bundle 승인. AI 검증자의 외부 링크 생성은 source registry와 대조, 존재하지 않는 source ID는 거절. 유사 의미 자동 체크는 보조 기능이며 의미론적 거짓을 완전히 판별할 수 없음을 UI에 표시.

Claim pack 예시 (schema 예시이며 실제 마이그레이션·검수 전에는 사용 금지):

```json
{
  "schemaVersion": 1,
  "topicId": "uuid",
  "researchRevision": 1,
  "claims": [{
    "claimId": "uuid",
    "version": 1,
    "statement": "해저 광케이블은 국제 데이터 교환 대부분을 지원한다.",
    "scope": "국제 데이터 교환, ITU 공개 설명",
    "type": "FACT",
    "evidence": [{
      "sourceVersionId": "uuid",
      "locator": "ITU Submarine Cable Resilience overview",
      "relation": "SUPPORTS",
      "url": "https://www.itu.int/digital-resilience/submarine-cables/"
    }],
    "verificationStatus": "UNVERIFIED"
  }]
}
```

다른 예시 Stripe의 멱등 요청 공식 문서는 재시도 원리 설명에 이용하되, 모든 은행의 실제 내부 구현으로 단정하지 않는다. 공식 source: https://docs.stripe.com/api/idempotent_requests.

### 5.4 Script, Storyboard, Media의 검증 연속성

- script에는 사실 claimRefs와 sourceVersionRefs 연결; 제목/썸네일/설명/내레이션/화면 텍스트/자막/수치/차트/도식 모두 검수 대상. 후속 대본이 새 사실을 만들면 claim unverified → 검증 단계. 대본이 원문보다 강한 결론을 말하지 않게 semantic diff + 사람 검수. evidence bundle hash, script hash, revision, approval kind, approver/time 저장.
- 검증 후 script 승인에만 media manifest 생성. 시각 자료는 독창적 도식·애니메이션, 허용 소재, 생성 이미지로 작성; 사실적 시각화는 정확성을 확인하고 개념도/가상 재구성 표시. 타 채널 대본/영상/브랜딩/특유 스타일 복제 금지. 모델 hallucination(한글 문자, 케이블 구조/칩 도식 등)은 검수에서 교정, 기술 도식은 가능한 구조화된 데이터 기반 렌더링.
- 각 scene duration, narration, caption, image/video prompt, required asset roles, source/provenance, educational contribution. 영어 기술 용어는 발음 검증, TTS는 상업 권리. 로컬/수동 Flow 결과 import, 핵심 장면만 Veo.
- QA: ffprobe, 비율/해상도/fps/음량/무음/클리핑, caption 타이밍, 가독성/안전 영역, OCR·ASR 비교(선택, 보조), 누락 claim references, 그림/차트 거짓 숫자, title/description/source links, 권리 AI disclosure. 승인 결정을 자동 체크 통과로 대체하지 않는다.
- 최종 승인 hash는 content revision + approved claim bundle + render recipe/output hash + assets rights + disclosure + publishing metadata를 묶고 canonical serialization으로 계산. 출처/claim/대본/렌더/권리/제목 변경 또는 stale → 승인 재검토. publisher가 실행 직전 최신 상태/유효 approval/hash를 transaction에서 재검증; 외부 실행 상태 처리 후 달라진 경우 reconciliation. 공개 전 별도 승인 및 private remote processing 성공.
- 긴급 정정: 오류 신고 UI, publication의 correction_required, 자동 공개 예약 보류, 원문 조사/새 revision, 승인 후 정정 설명·새 영상 또는 플랫폼 허용 방식. 기존 공개 영상 삭제/수정은 사람 명시 승인. 자동 삭제 금지.

### 5.5 Analytics → 소재 피드백

자체 채널 영상별 raw 공개 views/engaged views/valid YPP views(직접 제공 여부 확인, 미수집 null)·시청시간·평균 시청 duration·구독 변화·가능한 수익 및 제작 시간/비용. 원천별 수집 시간/기간/정의/권한 저장, 지표 샘플이 충분할 때만 비교. public view를 수익 조회수로 간주 금지, 타인 실제 시청률/수익 추정 단정 금지. 정책상 저장/산출 허용 범위 준수. 적은 표본의 인과 결론 금지. 반응 좋았던 주제는 다른 예시/심화 질문/롱폼 후보로 제안(복제·자동 게시 아님); 성과 외 교육적 가치 및 오류율도 고려. 매주 관리자 review queue.

### 상태 모델 (원칙)

- Topic: DISCOVERED → TRIAGED → APPROVED_FOR_RESEARCH → RESEARCHING → RESEARCH_READY → VERIFIED_FOR_SCRIPT (또는 HOLD/REJECTED). Topic approval은 대본/발행 승인 아님.
- Content: DRAFT → RESEARCH_READY → CLAIMS_VERIFIED → SCRIPT_READY → AWAITING_SCRIPT_REVIEW → ASSETS_PENDING → RENDER_READY → RENDERING → REVIEW_REQUIRED → APPROVED → UPLOAD_PRIVATE_PENDING → PRIVATE_UPLOADED → PUBLISH_APPROVAL_REQUIRED → SCHEDULED/PUBLISHED. BLOCKED/CANCELLED/CORRECTION_REQUIRED 별도; revision mismatch 및 승인 누락은 전이 차단. 대본 검수는 AWAITING_SCRIPT_REVIEW 이전의 어느 상태에서나 요청할 수 있고, 거치지 않은 중간 상태는 적지 않는다([전이 표](contracts.md#콘텐츠-상태)). 검증 이전 draft는 제작 job을 발행하지 않는다.
- Job: WAITING_DEPENDENCY → READY → RUNNING → SUCCEEDED | RETRY_WAIT | AWAITING_INPUT | BLOCKED | FAILED | CANCELLED | NEEDS_RECONCILIATION. 승인/수동 import 대기 때 lease, executor slot 해제. 결과와 권한에 따라 재개; 오래된 generation 및 revision 거부.

## 6. 데이터 모델 (PostgreSQL)

전 단계 job의 subject는 channel/topic/revision/scene 중 하나. topic/revision/scene FK를 nullable로 선언하되 DB CHECK/복합 FK로 subject_type별 필수 ID 및 channel 소유권을 강제. topic 이전 discovery의 channel job도 허용. idempotency key = channel + subject_type + subject_id + subject_version + step + parameter_hash. publish/asset/render는 반드시 revision.

UUID primary key, timestamps UTC (`timestamptz`); UI와 운영일 경계는 Asia/Seoul 및 공급사 reset 정의로 표시. FK와 UNIQUE를 DB에 강제. 변하지 않는 revision을 참조한다. 임의 JSONB는 provider metadata/버전 계약에만 사용.

| 테이블 | 주요 필드 / 제약 |
|---|---|
| channels | id, slug unique, platform, locale, timezone, enabled, config_version. YouTube 채널 ID는 `channel_connections`에 둔다(ADR-102) |
| channel_connections | channel_id, provider, connection_id, external_channel_id, external_channel_title, last_confirmed_channel_id, scopes, status, refresh_token_ciphertext, key_id, remote_revocation, authorized/confirmed by·at; unique(channel_id,provider), 토큰이 있는 연결끼리 unique(provider,external_channel_id). 토큰은 암호문, 키는 DB 밖(ADR-102) |
| youtube_oauth_attempts | id, state_hash unique, channel_id, user_id, session_id, verifier_ciphertext, key_id, expires_at, consumed_at; 일회용 |
| topic_candidates | id, channel_id, canonical_question, question_hash, locale, category, score_version, score_components, risks, status, created_at; unique(channel_id,locale,question_hash) |
| discovery_signals | id, candidate_id, source_kind, source_ref, observed_at, allowed_metadata, signal_hash; unique(candidate_id,signal_hash) |
| discovery_runs | id, channel_id, source_kind, started_at, bounds/cursor_ref, state |
| topics | id, channel_id, candidate_id nullable, title, keywords, status, brief, locale, topic_version, created_at |
| research_sources | id, topic_id, canonical_url, publisher, source_kind, authority_tier, rights_note |
| source_versions | id, source_id, revision_no, content_hash, accessed_at, published_at nullable, locator_schema, excerpt_ref, snapshot_ref nullable, freshness_due_at, rights_status; unique(source_id,revision_no) |
| web_searches, web_search_results, web_page_versions, web_page_reads | GPT 대화의 답변이 검색하고 읽은 기록(ADR-055). topic이 아니라 답변에 묶인다. 읽은 글을 `source_versions`로 잇는 방법은 아직 정하지 않았다 |
| claims | id, topic_id, statement, kind, scope, risk, active_version; logical identity |
| claim_versions | id, claim_id, version_no, statement, scope, unit, applicability, evidence_pack_hash, status, reviewed_at; unique(claim_id,version_no) |
| claim_sources | claim_version_id, source_version_id, locator, relation(supports/refutes/context), excerpt_ref, independent_group; composite unique version+source+locator |
| verification_runs | id, claim_version_id, algorithm_version, provider/model, prompt_version, evidence_bundle_hash, outcome, rationale, checked_at, trace_id |
| evidence_bundles | id, topic_id, research_revision, bundle_hash unique, claim_version_refs, created_at; immutable |
| revision_claims | revision_id, claim_version_id, usage_location; FK + channel constraint |
| feedback_recommendations | id, channel_id, origin_publication_id nullable, suggestion, reason, source_metric_refs, status, created_at; no publish permission |
| contents | id, channel_id, topic_id, state, current_revision_id, version, created_at |
| content_revisions | id, content_id, revision_no, title, description, script, evidence_bundle_id, evidence_bundle_hash, disclosure_required, content_hash; unique(content_id,revision_no) |
| scenes | id, revision_id, seq, duration_ms, narration, visual_prompt, kind, timing; unique(revision_id,seq) |
| assets | id, channel_id, kind, object_key unique, sha256, size_bytes, mime, duration_ms, provenance, rights_status, provider, created_at |
| scene_assets | scene_id, asset_id, role, active; active role unique if single asset |
| jobs | id, channel_id, topic_id nullable, revision_id nullable where discovery/research, scene_id nullable, subject_type, subject_id, subject_version, type, status, input jsonb, attempt, max_attempts, dispatch_generation, next_run_at, lease_until, lease_token, worker_id, idem_key unique, last_error_code, created_at, updated_at |
| outbox_events | event_id PK, topic, partition_key, aggregate_id, payload jsonb, schema_version, available_at, status, relay_lease_until, sent_at, semantic_key, created_at; semantic uniqueness where needed |
| inbox_events | consumer_role, event_id, processed_at, outcome; PK(consumer_role,event_id) |
| job_dependencies | job_id, depends_on_job_id, PK; prevent cycles in application |
| job_attempts | id, job_id, attempt_no, started_at, ended_at, worker_id, outcome, trace_id; unique(job_id,attempt_no) |
| provider_accounts | id, provider, external_org_workspace_ref, secret_ref, allowed_capabilities, source_mode, policy_version, enabled |
| provider_price_versions | id, provider, model, capability, unit, price_per_unit numeric, currency nullable, effective_at, checked_at, source_url; immutable |
| quota_pools | id, account_id, pool_kind, unit, period_key, starts_at, ends_at, reset_timezone, verified_limit, app_limit, cash_cap, reserved, settled, external_usage, observed_at, version; unique(account_id,pool_kind,unit,period_key) |
| quota_observations | id, pool_id, provider_remaining nullable, observed_external_usage nullable, source_kind, observed_at, receipt_ref, confidence, ledger_watermark; immutable dedup |
| provider_requests | id, job_id nullable for manual, account_id, model, capability, request_key unique, input_hash, external_id, state, submitted_at, reconciliation_ref, price_version_id, source_mode |
| budget_reservations | id, request_id, pool_id, estimated_max numeric, state(RESERVED/SUBMITTED/SETTLED/RELEASED/UNKNOWN), created_at, updated_at; unique(request_id,pool_id) |
| budget_ledger | id, pool_id, request_id, event_key unique, unit, delta_reserved, delta_settled, event_kind, price_version_id, source_ref, created_at; append-only |
| voice_profiles | id, channel_id, provider_account_id, model, voice_id, locale, style, settings_hash, rights_status, generated_under_plan, pronunciation_version, enabled |
| pronunciation_entries | id, channel_id, version, display_text, spoken_text, locale; unique(channel_id,version,display_text) |
| narration_tracks | id, revision_id, segment_id, voice_profile_version, display_text_hash, spoken_text_hash, audio_asset_id, timing_asset_id nullable, duration_ms, request_id, rights_status; immutable |
| caption_tracks | id, revision_id, narration_asset_hash, script_hash, aligner_version, locale, caption_asset_id, validation_status, version; immutable |
| render_recipes | id, revision_id, recipe_hash unique, template_id, template_version, timeline_asset_id, input_asset_hashes, renderer_digest, font_hash, profile |
| visual_qa_runs | id, revision_id, scene_id, asset_hash, claim_refs, frame_refs, model_or_rule_version, verdict, defects, trace_id, reviewed_at |
| mcp_import_receipts | id, account_id, revision_id, manifest_hash, external_asset_id nullable, usage_observation_id nullable, rights_evidence_ref, imported_at; dedup account/manifest/external id |
| renders | id, revision_id, recipe_hash, asset_id, duration_ms, qc_result, version; unique(revision_id,recipe_hash) |
| approvals | id, kind, subject_id, subject_hash, channel_id, actor_id, decision, decided_at, notes |
| publications | id, revision_id, render_id, channel_id, platform, upload_state, external_video_id unique nullable, publish_at, resume_ref, idempotency_key unique |
| analytics_daily | channel_id, video_id, day, metric_set_version, views, engaged_views, watch_minutes, estimated_revenue, currency, fetched_at; unique(video_id,day,metric_set_version) |
| correction_requests | id, channel_id, publication_id, claim_version_id nullable, reason, severity, status, proposed_revision_id nullable, created_at, resolved_at |
| audit_log | id, actor, action, entity, entity_id, trace_id, safe_details, created_at |

- `jobs` partial index on (next_run_at, created_at) WHERE status='RETRY_WAIT'; lease recovery index on (lease_until) WHERE status='RUNNING'. Outbox unsent/expired claim index. Inbox retention은 허용 replay 기간보다 길게; 업무 idem key는 지속 보관. READY job 일반 polling 금지.
- `research_sources`, assets, publish query에는 channel ownership 검사 및 모든 join에서 scope 강제. Foreign-key에 channel 경계를 같이 강제할 수 있는 복합 unique/FK를 적용.
- revenue는 decimal numeric, currency 별도. 미수집 매출은 NULL; 0으로 추정하지 않는다.
- object key는 `channels/{channelUUID}/assets/{assetUUID}/original.ext`, `renders/{renderUUID}/output.mp4` 등. 원본 overwrite 금지. 파일명은 metadata로만 저장.

## 7. Kafka 이벤트 기반 비동기·병렬 처리, 장애 복구 (구현 핵심)

**ADR-004: at-least-once Kafka + PostgreSQL transactional outbox/inbox + idempotency/fenced lease.** PostgreSQL은 업무 상태와 승인/비용의 진실 공급원, Kafka는 전달/분배. offset commit은 비즈니스 완료가 아니라 durable acceptance를 의미. DB를 상시 polling하는 정상 작업 큐를 만들지 않는다.

### 7.1 토픽 & Consumer Group

prefix: content-foundry.<env>. (예: content-foundry.dev.job.render.v1). Group ID 역시 content-foundry.<env>.<group suffix>. 기존 infra topic 관리 방식을 참고해 dev 3/prod 6 partitions를 시작 가설로 둔다. 역할을 하나씩만 띄우는 지금의 운영은 3으로 시작한다(ADR-062).

| Topic suffix | Key | group suffix | dev/prod partitions | 역할 |
|---|---|---|---|---|
| workflow.events.v1 | aggregateId (channel/topic/content scope) | orchestrator-v1 | 3/6 | DAG/join/state events |
| job.discovery.v1 | jobId | discovery-v1 | 3/6 | seed/allowed signals/score/dedup |
| job.research.v1 | jobId | research-v1 | 3/6 | allowed source fetch/claim extraction |
| job.verify.v1 | jobId | verify-v1 | 3/6 | claim evidence verification |
| job.text.v1 | jobId | text-v1 | 3/6 | script/storyboard/factual diff |
| job.asset.v1 | jobId | asset-v1 | 3/6 | import/provider |
| job.speech.v1 | jobId | speech-v1 | 3/6 | TTS/음성 정규화 |
| job.caption.v1 | jobId | caption-v1 | 3/6 | align/ASR/한글 자막 |
| job.visual-qa.v1 | jobId | visual-qa-v1 | 3/6 | frame sampling / QA / human review |
| job.render.v1 | jobId | render-v1 | 3/6 | scene/final render |
| job.publish.v1 | channelId | publisher-v1 | 3/6 | 승인된 업로드/공개 |
| job.analytics.v1 | channelId | analytics-v1 | 3/6 | 통계 |
| 작업 topic과 workflow.events.v1의 .dlt | 원래 key | 구독 없음(운영자가 읽음) | 원 topic과 동일 | 봉투 결함만. 업무 실패는 보내지 않음(ADR-046) |

동일 group worker가 partitions를 나눠 처리; partition보다 많은 consumer는 놀 수 있다. scene jobId로 key 분산해 하나의 콘텐츠 내 scene도 병렬. workflow event는 aggregateId(channel/topic/content) key로 전달 순서 추적, 단 async 실행 완료 순서/서로 다른 producer의 인과 순서는 보장하지 않으므로 DB version·revision·조건부 상태 검증 필수. publish는 channelId key + DB 채널별 durable lease 및 unique constraint로 직렬 정책. 장기 DB row lock 금지. 초기 executor slots discovery 1, research/verify/text/asset 각각 1~2(총 general worker 상한 적용), render 1, speech 1, publisher 1; provider quota 별도.

Topic/provision manifest deploy/kafka/topics.txt 운영; 자동 topic creation 의존 금지. shared cluster의 기존 설정/인증/ACL 지원 확인 후 namespace 및 quota 분리. 현재 3 brokers이면 RF=3/minISR=2, acks=all, enable.idempotence=true, delivery timeout/retry 제한; 상태/호환 확인 후 적용. local single broker RF1/minISR1 별도. 초기 retention 7일, DLT 14일 가설; 디스크 예산 재검토. 대용량 바이너리/secret을 Kafka에 넣지 않고 object refs/metadata만.

### 7.2 이벤트 봉투 (JSON)

```json
{
  "eventId": "uuid",
  "eventType": "SCENE_RENDER_REQUESTED",
  "schemaVersion": 1,
  "occurredAt": "2026-12-18T01:00:00Z",
  "traceId": "trace-id",
  "channelId": "uuid",
  "aggregateType": "CONTENT",
  "aggregateId": "uuid",
  "subjectVersion": 1,
  "topicId": "uuid",
  "contentId": "uuid",
  "revisionId": "uuid",
  "jobId": "uuid",
  "dispatchGeneration": 1,
  "causationId": "uuid",
  "payload": {"sceneId": "uuid", "recipeRef": "versioned-recipe-id"}
}
```

Discovery 및 topic-stage command/event의 contentId/revisionId는 아직 없을 수 있으므로 null 허용, aggregateType/aggregateId 및 subject version은 필수. schema validate + channel scope. Relay 재발송은 eventId 유지. 새 업무 dispatch/retry는 새 eventId·증가 generation, 같은 logical jobId/idempotency key. 이벤트 타입 예: TOPIC_CANDIDATE_DISCOVERED, TOPIC_APPROVED_FOR_RESEARCH, SOURCE_VERSION_COLLECTED, CLAIM_VERIFICATION_COMPLETED, EVIDENCE_BUNDLE_APPROVED, SCRIPT_APPROVED, SCENE_ASSET_READY, RENDER_QC_PASSED, PRIVATE_UPLOAD_COMPLETED, PUBLICATION_APPROVED, ANALYTICS_SNAPSHOT_READY, TOPIC_RECOMMENDATION_CREATED. 신규 job은 해당 aggregate 상태/버전/승인 가드 후에만 생성. Jackson Kotlin + bean validation + JSON Schema; additive versioning, 알 수 없는 version/schema는 DLT. 실제 승인/role/budget/revision은 DB에서 재검증.

### 7.3 정상 흐름 (구현 순서)

```mermaid
sequenceDiagram
    participant A as API
    participant D as PostgreSQL
    participant O as Outbox Relay
    participant K as Kafka
    participant W as Worker listener
    participant X as Bounded executor
    A->>D: TX job + outbox
    D-->>A: commit
    A-->>A: HTTP 202
    O->>D: claim outbox / short TX
    O->>K: send with eventId
    K-->>O: broker ACK
    O->>D: mark sent
    K->>W: command
    W->>D: TX inbox + lease + attempt
    D-->>W: commit
    W->>K: offset ACK
    W->>X: execute with lease
    X->>D: heartbeat / fenced result + outbox TX
    O->>K: workflow result event
```

1. API: 콘텐츠 상태 및 실행 가능한 job, outbox record를 같은 DB transaction에 commit 후 202 반환. 종속 job은 WAITING_DEPENDENCY로 보관. DB에 없는 job의 메시지를 먼저 보내지 않는다.
2. Relay: due outbox row를 FOR UPDATE SKIP LOCKED와 relay lease로 짧게 claim/commit하고 KafkaTemplate.send, broker ack 확인 후 SENT 갱신. 발행 성공 후 SENT 기록 전 종료되면 동일 eventId 재발행 가능. outbox pending age 모니터링.
3. Listener: bounded executor slot 확보, schema/format 검증. 별도 @Transactional service에서 inbox INSERT ON CONFLICT DO NOTHING + READY→RUNNING conditional claim(승인·revision·generation 검사) + attempt/lease metadata 기록. 중복 eventId는 no-op, job generation/lease도 검증. DB 장애면 예외, ACK 금지.
4. **DB commit 성공 이후 consumer thread에서 offset ACK**. enable.auto.commit=false, record listener, MANUAL_IMMEDIATE(또는 동등하게 검증한 RECORD), asyncAcks=false, syncCommits=true. 트랜잭션 메서드 반환 뒤 ACK, commit 전에 호출 금지. 확보된 slot으로 장기 실행 제출. ACK 이후 submit 실패/crash는 lease expiry recovery로 재발행. 슬롯 포화는 short retry/container pause/resume 및 작은 max.poll.records로 backpressure. 수신 record는 commit 전 유실되지 않게 처리하고 saturation은 poison DLT로 보내지 않는다. consumer thread에서 장기 대기하거나 FFmpeg 실행 금지. max.poll.interval/rebalance 시험.
5. Worker executor: HTTP/FFmpeg/file IO는 DB tx 밖. heartbeat(초기 15~20초, lease 60초; 실측 조정), immutable asset 저장·검증 후 fenced 결과 업데이트 + outbox event를 한 transaction으로 commit, slot release.
6. Orchestrator: result event consumer가 inbox+workflow state/DAG join 처리. 필수 scene/asset/voice 성공 및 승인·revision이 맞을 때 다음 job unique key + outbox 생성. 일반 worker는 DB polling으로 job을 찾지 않는다.
7. UI SSE는 DB 상태 snapshot + event ID/재조회. Kafka lag이 낮아도 accepted RUNNING backlog가 많을 수 있으므로 두 지표 분리.

### 7.4 Fenced lease / Kotlin 예시

JdbcClient/JdbcTemplate의 named parameters; 실제 migration과 연결, inbox/attempt INSERT와 같은 transaction.

```sql
UPDATE jobs
SET status='RUNNING',
    lease_until=now() + interval '60 seconds',
    lease_token=:leaseToken,
    worker_id=:workerId,
    attempt=attempt+1,
    updated_at=now()
WHERE id=:jobId
  AND dispatch_generation=:generation
  AND status='READY'
  AND next_run_at <= now()
  AND attempt < max_attempts
  AND NOT EXISTS (
      SELECT 1 FROM job_dependencies d
      JOIN jobs p ON p.id=d.depends_on_job_id
      WHERE d.job_id=jobs.id AND p.status <> 'SUCCEEDED'
  )
RETURNING id, attempt, lease_token;
```

heartbeat/완료는 WHERE id=:jobId AND status='RUNNING' AND lease_token=:leaseToken AND lease_until>now(). rows=0이면 소유권 상실; 결과 확정 금지. 외부 요청 자체가 취소된다는 뜻은 아님.

Kotlin pseudo-code(전체 컴파일 가능한 구현 아님, codec/error handler/slot admission은 P1 테스트):

```kotlin
@KafkaListener(topics = ["content-foundry.dev.job.render.v1"])
fun consume(command: JobCommand, ack: Acknowledgment) {
    val slot = admission.tryReserve() ?: throw WorkerSaturatedException()
    val accepted = try {
        // separate Spring bean @Transactional: inbox + claim + attempt
        acceptance.accept(command)
    } catch (e: Exception) {
        slot.close()
        throw e // DB rollback, no ACK
    }
    try {
        ack.acknowledge() // service returned after DB commit
    } catch (e: Exception) {
        slot.close()
        throw e // durable claim recovered if necessary
    }
    if (accepted == null) { slot.close(); return }
    try {
        executor.submit {
            try { runner.run(accepted) } finally { slot.close() }
        }
    } catch (e: RejectedExecutionException) {
        slot.close()
        recovery.recordFailure(accepted, e) // durable lease recovery; no blind replay
    }
}
```

실제 topics/group은 env config로 주입, 에러 처리/ACK 실패/slot 해제 및 recovery race 검증. Spring Kafka version과 listener 설정별 behavior는 공식 docs 및 통합 테스트로 확인.

### 7.5 재시도 / DLT / 복구

- 업무 일시 실패(429/5xx/network): DB RETRY_WAIT + next_run_at + error. Retry-After 또는 exponential backoff(10s/30s/2m). jitter는 실제 공급사 한도가 생기는 단계에서 정한다. scheduler는 due retry에 대해서만 READY 상태 전환 + generation 증가 + outbox 삽입. partition sleep이나 새로운 DB polling queue 금지.
- recovery scheduler는 expired RUNNING lease 확인. pure render/local 작업은 retry; 생성/업로드 제출 여부 불명은 NEEDS_RECONCILIATION, 자동 재제출 금지. max_attempts 소진은 FAILED + terminal error event. 업무 실패는 DLT에 보내지 않는다(ADR-046).
- malformed/unsupported schema/deserialization은 listener가 재시도 없이 DLT로 보내고, 발행 성공 확인 후 original offset commit. 확인하지 못하면 offset 유지. 헤더에는 원본 topic/partition/offset/timestamp, 받은 역할, 원인 코드와 필드 이름만 기록. key와 본문이 900KiB를 넘으면 비우고 크기를 기록(ADR-046). DB 장애/포화는 recoverable infra 장애, pause/retry/alert 우선.
- DLT re-drive는 원인 수정 후 채널 OWNER의 reconcile 요청, DB state 및 generation 검사, 새 eventId/dispatch_generation으로 outbox 재발행. 무작정 재게시/외부 부작용 반복하지 않는다.
- Kafka EOS가 DB·Flow·YouTube까지 exactly-once를 보장하지 않는다. **at-least-once 배송 + 멱등 업무 상태 + 외부 결과 불명 reconciliation**. deterministic channel+revision+scene+step+parameter_hash; 외부 요청 전에 예산 reserve/request 기록 영속화; remote id/idem 지원이 없으면 확인 후 수동 재처리.
- immutable asset finalization temp→검증→object 저장→DB 결과. attempt별 경로 사용, stale 결과 overwrite 금지; orphan grace period 및 참조 검사.
- DB restore 뒤 publisher·유료 provider 먼저 OFF. DB 복구 시점과 Kafka offsets/inbox/외부 업로드 reconciliation 확인 후 재개.

### 7.6 실제 병렬 처리 예시

45초 Shorts 6~8 scenes 승인 후 visual asset jobs 및 narration job fan-out. Flow 수동 요청 AWAITING_INPUT으로 lease/slot 해제. import transaction에서 asset/outbox, 이어 visual QA job. TTS 성공 이후 caption alignment job; 실제 audio 길이가 타임라인 원본. 필수 visual/QA/rights + narration + caption validation이 모두 준비되면 TimelineRecipe와 final render job 1개. 같은 scene hash의 에셋 재사용, 자막 수정만으로 Flow/TTS 재생성 금지. 새 주장 또는 narration 의미 변경 시 script/evidence 재승인; final hash 변경시 최종 승인 무효화. role slots와 account별 quota/rate 내에서 병렬.

### 7.7 공급사별 비용·크레딧 정책 (P1 필수)

2026-12-21 공식 문서 확인값(Flow 12-17 이전 확인값). 개인 실제 잔액/자격 미확인; 가격/정책/모델/지역 변경 가능. P0/P4에서 재확인하고 snapshot versioning. 기본 external calls off, paid_api_enabled=false, allow_credit_overages=false, cash_cap=0. 별도 구매/자동 충전 금지 기본.

| pool | 단위/주기 | 계획 |
|---|---|---|
| OpenAI API Pro 100 | USD grant 결제주기 $100, 최초 일할, 미사용 만료; 개인 API org 연결 | 활성화 후 GPT 기획/검수/Image/Realtime. ChatGPT/Codex allowance 및 API-key Codex 제외, cash charge 구분 |
| Google AI Pro / Flow | 일/월 Flow credits 및 이미지 개수 각각; 12-17 문서상 일 50 + 월 1,000 추가, 모델별 상이 | visual-only 생성/import, 실제 계정·모델·잔액 확인 |
| Google Cloud Chirp 3 HD | 월 100만 문자 무료 구간, 초과 $30/M chars, billing 활성화 필요 | 한국어 우선 시험. 예시 앱 cap 50만 자/월, 타 서비스 소비 포함 확인, 현금 cap=0 |
| ElevenLabs | Free 10k credits/mo 비상업, Starter $6/30k, Creator $22/121k; API 모델별 0.5~1 credit/char 등 | Free/Beta output 실사용 금지; 유료 기간 생성권 확인. MCP/UI/API 동일 workspace pool |
| Local Qwen / ASR / render | CPU/GPU seconds, disk, 전력 추산 | 공급사 토큰 비용 없음, 실제 서버 운영비 구분 |
| YouTube | quota units/day | publish/analytics 쿼터 별도 |

OpenAI grant 활성화/수신 org/만료 확인; 보유 유료 잔액이 있으면 grant 소진 후 계속 소비 가능해 내부 cap 보수적. GCP billing 알림은 hard cap 아님. MCP/UI/타 프로젝트는 앱 밖 사용량으로 앱에서 강제 제한 불가. 공식 조회 지원 시 실제 조회, 없으면 사용자 수동 observation/receipt + checked_at, unknown/stale이면 자동 submit 차단. 승인한 상한/기간/계정/근거 없는 override 금지.

**원자 예약:** provider/model/capability/rights/price snapshot → max request units(입력/최대 output/이미지 개수/길이/재시도 비용) → 필요한 모든 pool row를 안정된 순서로 lock/CAS → available >= max 확인 → reservation/ledger/request를 동일 tx에 commit → 외부 호출(트랜잭션 밖) → actual usage 및 receipt 멱등 정산. 단위 일치, Decimal, 다중 pool 원자성. 일/월 window 실제 차감 순서 확인; 동일 Flow 수치를 두 pool에 이중 확정 소비하지 않음.
- available은 내부 한도-내부 사용-예약 및 공급사 보수적 잔량-아직 미반영 예약 중 작은 값. 공급사 observation as-of/ledger watermark로 이미 반영된 소비를 이중 차감하지 않는다. external usage는 별도 reconciliation. 불명확하면 보수적으로 차단.
- request key + payload hash/account/model/price snapshot 불변; ledger event_key unique. 미제출 확인 시 release; submit 이후 timeout/crash/lease expiry UNKNOWN/NEEDS_RECONCILIATION, 실제 요청/receipt 확인 전 예약 유지. 자동 유료 retry/fallback 금지. 실제 비용이 estimate를 초과하면 기록+pool 잠금/alert. 조정은 actor/reason/receipt append-only.
- provider reset zone 및 billing cycle에 따른 새 period row; rollover는 기존 예약/ledger 불변, 늦은 비용은 이전 pool에 귀속. per-video/channel/step cap, token/length cap, concurrency/rate/retry ceiling, 50/80/95% alert, 100% 또는 stale 신규 호출 차단.
- 외부 사용량 정산: MCP/Flow manifest에 estimated max, 승인, receipt, rights/plan 시점, as-of; import에서 usage·asset dedup; 외부 소비 확인 불가시 UNKNOWN 및 review, publish block. 별도 외부 balance가 없는 경우 가짜 잔액 생성 금지.
- 회계: grant 소진량/공급사 단위/actual cash/구독료/전력 추정/unknown을 별도 표시. 가령 OpenAI $100 grant 배분 가설 text/research $15, image $40, vision QA $20, speech/편집 $10, 예비 $15. 30편이면 평균 $3.33 allowance/편. ElevenLabs 30k에서 400자 × 2회 × 1credit이면 37편 가설(기타 생성/배율 제외). 초기 추가 구독 목표 $0~6/월(현재 구독료/전기/세금/초과 제외). 매출 $100 목표 보장 아님.

## 8. Provider 계약/API 및 Flow 안전 연동

### 8.0 AI 역할 계약 및 실행 방법

LLMAdapter는 ResearchQuery/ClaimPack/VerifyRequest/ScriptRequest를 typed JSON으로 받고, response schema를 검증한다. 모든 adapter는 MOCK, MANUAL_IMPORT, LOCAL_OLLAMA(선택), OFFICIAL_API_APPROVED(기본 비활성) 등 capability와 계정 범위를 명시. 서로 다른 AI는 역할 교체 가능; GPT/Gemini/Claude는 대본·조사·검증에 적합한 선택이지만 AI 합의는 증거가 아님. 개인 ChatGPT Pro/Google AI Pro 구독을 외부 서버 API 무료 권한으로 간주하지 않는다. 회사 Claude는 개인 프로젝트에 사용 허용이 명시되지 않으면 연결 금지(Claude Code로 개발하는 경우도 계정 이용 정책 확인). provider별 request budget/timeout/비용 승인 및 secret 취급. 수동 research pack/verification pack/claim manifest/scene pack export 후, 해당 JSON import하면 schema, source ID, version, record ownership 검증. 수동을 기다리는 stage는 AWAITING_INPUT, worker를 점유하지 않는다. 실제 external source fetch 및 AI provider는 config/approval 없이 테스트에서 실행되지 않는다.

### 8.1 Media provider

MVP의 `mock` 어댑터는 완전한 로컬 실행을 제공한다. 이미지는 테스트용 생성 색상/간단 도형 에셋, 영상은 FFmpeg test pattern, 음성은 테스트 신호 또는 권리 확인 샘플. 이 산출물은 실제 방송에 올리지 않는다.
Kotlin 핵심 port의 구상 (blocking adapter, executor에서 호출):

```kotlin
interface MediaProvider {
    fun capabilities(): Capabilities
    fun prepare(request: MediaRequest): PreparedRequest
    fun submit(prepared: PreparedRequest): Submission
    fun poll(ref: ProviderRequestRef): ProviderStatus
    fun collect(ref: ProviderRequestRef): List<AssetRef>
}
```

`Capabilities`에는 image/video, duration/aspect 지원, async, explicit idempotency support, cost unit, manual approval requirement를 포함. 외부 요청 DTO와 schema version, correlation id, deadline을 명시. Python 작업은 `tts.json → result.json` 같은 typed contract 또는 내부 HTTP로 반환; 영상 바이트는 object refs. 실제 인터페이스는 도메인에 맞춰 작게 분리할 것.

### Google Flow (3단계)

1. 먼저 수동 import: service에서 prompt manifest JSON/Markdown 다운로드. 사용자가 기존 Google AI Pro 로그인 상태의 Flow에서 이미지/영상 생성 및 다운로드 후 import UI/로컬 inbox로 가져온다. 영상/이미지 생성 한도는 Flow 기준. 사용자 승인으로 파일-장면 연결.
2. 반자동: download inbox 감시, 완전히 쓰인 파일만 안정화 검사/해시/asset 등록. 매칭은 manifest의 scene ID 및 사용자 확인으로 수행. 생성 완료/비용 확인은 수동으로도 가능. 기존 구독으로 수행한다.
3. 선택적 browser adapter: 공식 기능/약관 범위 내에서만, 전용 브라우저 프로필, 별도 승인·제한, 보이는 UI 기반. 신뢰 가능한 오픈소스 MCP를 검토 후 필요 시 연결하되 **공식 Flow 생성 API/MCP로 간주하지 않는다**. 로그인 세션/쿠키를 임베딩/추출해서 비공개 endpoint 호출하거나 CAPTCHA·속도 제한 우회 금지. 사이트가 차단 시 중단/수동 fallback. 브라우저 변경에 대한 계약 테스트와 feature flag, 사용자 생성 승인 유지.

Google Flow에 대해 공식적으로 확인한 것은 웹 서비스의 생성/다운로드/프로젝트 내 도구 및 Agent이며, 공개 외부 API를 이 프로젝트의 전제로 가정하지 않는다. Flow에 자동화 문제가 생겨도 전체 MVP는 import 방식으로 운영 가능해야 한다.

### LLM 및 출처

- MVP mock/수동 ChatGPT·Gemini JSON import 또는 Ollama; OpenAI API는 grant 활성화 확인 후 opt-in 구조.
- 웹 근거 수집은 허용된 공개 데이터/공식 API/RSS 및 수동 링크. 저작권·robots·서비스 약관 준수, fetch 타임아웃/size 제한. 외부 URL을 사용자 직접 입력으로 허용할 때 private-IP/loopback 차단 등 SSRF 방지.
- LLM 산출물의 모든 주장은 근거를 연결하며, 정확성 최종 책임은 사람. 승인 없는 자동 노출 금지.
- provider를 변경해도 `ContentRevision`, `Scene`, `AssetRef`, `RenderRecipe` 계약 유지.

### 8.2 Speech / 한국어 자막 provider

| Adapter | 구현 요구 |
|---|---|
| GOOGLE_CHIRP3 | 공식 Cloud TTS, ko-KR-Chirp3-HD-* voice list 실제 조회, GCP ADC/service account 최소권한, free chars/cash cap. timing 없으면 aligner |
| ELEVENLABS | 공식 with-timestamps 지원 모델 우선, audio_base64 및 문자별 alignment/normalized_alignment. Eleven v4 등 실제 model/endpoint 호환 확인, 미지원은 일반 TTS + align. API key Vault. Free/Beta 상업 사용 금지, paid 생성 시점·권리 증빙(소급되지 않음) |
| OPENAI_REALTIME | 신규 gpt-realtime-2.1-mini Realtime API 검증. tts-1/tts-1-hd/gpt-4o-mini-tts 2027-01-06 종료 예정, 신규 의존 금지. streaming audio 수집 후 대본 일치/usage 검증, AI 음성 고지. 일반 audio/speech에서 Realtime 모델 호출 가정 금지 |
| QWEN_LOCAL | 선택 Python CLI/container, Qwen3-TTS 0.6B/1.7B 한국어 및 Apache 2.0 repo; 모델 weights, voice rights 확인, GPU/CPU 실측 및 별도 제한 |
| MANUAL / MOCK | 권리 확인 녹음/import 또는 test-only fixture; mock/비상업 산출물은 공개용 불가 |

기본 후보는 Chirp 무료 구간 → ElevenLabs 유료권 확보 후보 → OpenAI grant → local Qwen; 자동 비용 fallback 금지. 한국어 대본 3개(IT 약어, 숫자/영문/단위, 30~60초 이야기)를 같은 조건으로 A/B. 자연스러움·발음·일관성·속도·감정 1~5 실청, ASR mismatch, latency, usage/원가 기록. 승인된 voice profile 한 개 유지; 장면별 임의 목소리 혼용 금지. 음성 복제는 본인 또는 명시 허락·권리 확인, AI 음성 공개 판단.

Port TtsRequest(revisionId,segmentId,spokenText,displayTextHash,locale,voiceProfileVersion,style,maxChars,idempotencyKey) → TtsResult(audioAssetRef,durationMs,alignmentRef?,usageReceiptRef,provenance,rightsStatus). 자연스러운 의미 단위 문장/구간 나레이션, 문제 구간만 교체. provider/model/voice/profile 변경 시 version/hash 및 검수. 실제 audio duration에 맞게 장면 길이 결정; 60초 초과면 새 대본 검수, 억지 재생속도 금지.

한글 자막은 **승인된 display text**를 원본으로 사용. spokenText는 발음 사전(예: API→에이피아이, Kafka→카프카)로 별도 버전, 의미·단위 변화 금지. TTS character/normalized timing을 display grapheme에 매핑; 없으면 faster-whisper timestamps 또는 align, 원본 대본과 monotonic alignment. ASR 텍스트로 대본 덮어쓰기 금지. 누락/중복/역순/낮은 confidence/mismatch는 review. Unicode NFC, 어절/글자 폭 기준 1~2줄, safe area/문자 뭉침/타이밍 overflow 검증. caption JSON + SRT/ASS export, Remotion은 JSON 사용. Pretendard 또는 Noto Sans KR 로컬 폰트와 라이선스/hash, 폰트 로드 완료, glyph coverage/raster visual check. 음성 변경 시 caption/render hash 재생성.

### 8.3 MCP: 운영자 경로와 runtime API 분리

공식 ElevenLabs remote MCP(2026-12-21): https://api.elevenlabs.io/v1/mcp . OAuth sign-in, workspace/scopes 승인, 생성은 해당 workspace의 credits 소비. 설치·실 인증·실 생성은 별도 사용자 승인. 회사 Claude 계정은 회사 허가 없으면 사용 금지.

```bash
# Codex 공식 가이드
codex plugin marketplace add elevenlabs/plugin
codex plugin add elevenlabs@elevenlabs
codex mcp login elevenlabs
# Claude Code 공식 가이드
claude mcp add --transport http elevenlabs https://api.elevenlabs.io/v1/mcp
# Claude Code 세션에서 /mcp 실행 후 사용자 OAuth 인증
```

운영자: Content Foundry manifest/estimated max/rights 승인 → Codex/Claude MCP에서 제한 범위 내 수동 생성 → workspace 결과 export/download(실제 지원 확인) → 앱 import/scene 매칭 + usage receipt/plan/rights/hash 검증. 외부 MCP 호출을 앱이 강제 차단할 수는 없음. 수동 receipt 없으면 reconcile/review; publish block. 서버에서 정기·비동기 production은 공급사 공식 API/SDK와 BudgetPort 사용(공식 문서 권장). 외부 MCP tool discover+allowlist, OAuth 최소권한, 광범위한 media tools를 자동 배치 agent에 위임 금지; MCP가 무료나 추가 quota를 주는 것 아님.

P4에서 공식 MCP 연동 가이드 및 승인된 작은 private 테스트. P5 선택 자체 Content Foundry MCP: 표준 SDK/전송 호환 검토, local stdio 또는 authenticated streamable HTTP. tool list_topics/get_evidence_pack/get_job/get_budget_snapshot/prepare_asset_manifest(읽기), request_preview(로컬 무과금), import_asset_receipt(권한·idempotency). 도구는 application use case 호출; DB/Kafka 직결 금지. read/write scope, channel ownership, schema, audit, TLS/OAuth, replay/rate/SSRF, untrusted tool output. paid generate/publish/reset quota/delete 등 기본 미노출. 실제 필요 검증 전 외부 공개/구현 금지.

### 8.4 GPT director / Visual QA 및 부분 수정

OpenAI Responses API는 활성화된 개인 grant org에서 opt-in. 모델은 availability, vision, structured output, rate/price 확인 후 config. GPT Image Sunburst/Flare 최신 후보는 model ID 검증. Sora API 2026-09-24 종료, MP4 직접 생성/수정 엔진으로 가정 금지. 기존 manual ChatGPT/Gemini/Ollama와 교체 가능. Director: 승인 claimRefs, mediaType, duration, prompt, style, motion/graphics preset ID, audio cue, cost class. 프롬프트 기본: "Vertical 9:16 clean visual footage only. No text, captions, letters, numbers, logos, narration or overlays. Leave subtitle safe areas." 그래도 텍스트/원치 않는 음성이 남을 수 있어 OCR+인간 검수, source audio mute/replace 또는 scene 재생성. 45초는 6~8 scene visual asset(3~8초 중심)/이미지·도식 혼합; 실제 나레이션 길이 기준.

FFmpeg scene 시작/중간/끝 sample 및 추가 sample cap → GPT vision/규칙/OCR/ASR → defect timestamp, severity, reason, asset hash, claimRef, recommendedAction ACCEPT/LOCAL_EDIT/REGENERATE_SCENE/RESEARCH_REVIEW. 전체 움직임·오디오·정확성을 일부 frame으로 보장할 수 없음. 사람 전체 시청 필수. QA도 유료 quota 예약. 새 주장/값은 재검증; graphic 숫자·라벨은 승인된 구조화 값으로 렌더. 변경된 scene/transition dependency만 invalidation; 나머지 에셋 재생성 금지.

## 9. 콘텐츠 및 렌더 계약 예시

```json
{
  "schemaVersion": 1,
  "contentVersion": 1,
  "channelSlug": "it-knowledge-ko",
  "locale": "ko-KR",
  "title": "Redis는 왜 빠를까?",
  "target": {"width": 1080, "height": 1920, "fps": 30, "durationMs": 30000},
  "scenes": [
    {"sceneId": "s01", "durationMs": 5000, "kind":"diagram",
     "narration": "Redis는 어떻게 빠르게 데이터를 읽을까요?",
     "claimRefs": [], "visualPrompt": "original high-contrast database illustration",
     "assets": {"visual": null}},
    {"sceneId": "s02", "durationMs": 10000, "kind":"diagram",
     "narration": "많은 데이터 접근에서 메모리 기반 저장 방식이 지연을 줄입니다.",
     "claimRefs": ["claim-verified-later"], "visualPrompt": "memory versus disk conceptual diagram",
     "assets": {"visual": null}},
    {"sceneId": "s03", "durationMs": 15000, "kind":"image",
     "narration": "그렇다고 모든 쓰기가 디스크와 무관한 것은 아닙니다.",
     "claimRefs": ["claim-verified-later"], "visualPrompt": "original persistence explanation",
     "assets": {"visual": null}}
  ],
  "disclosureRequired": null,
  "rightsStatus": "REVIEW_REQUIRED"
}
```

위 예시는 schema 설명용이며 출처 검증 전 업로드 금지. 실제 ID, duration, claim, asset을 서버에서 검증한다. disclosureRequired=null은 아직 판단되지 않음; 승인 전 명시적 선택.

### 9.1 Remotion timeline / 렌더 실행 계약 (P3 필수)

```json
{
  "schemaVersion": 1,
  "revisionId": "approved-revision-id",
  "target": {"width":1080,"height":1920,"fps":30,"durationMs":45000},
  "template":{"id":"it-explainer-ko","version":"1.0.0","fontHash":"sha256"},
  "tracks":{
    "visual":[{"sceneId":"s01","assetRef":"object-id","assetSha256":"sha256","startMs":0,"endMs":6000,"fit":"cover","motionPreset":"slow-zoom"}],
    "narration":[{"assetRef":"approved-audio-id","startMs":0,"durationMs":45000,"gainDb":0}],
    "captions":[{"startMs":200,"endMs":2500,"text":"인터넷은 어떻게 연결될까요?","emphasis":["인터넷"]}],
    "graphics":[{"sceneId":"s01","preset":"title","claimRefs":[],"startMs":0,"endMs":3000,"props":{"text":"인터넷의 원리"}}],
    "music":[]
  },
  "rightsStatus":"REVIEW_REQUIRED",
  "approvalHash":"approved-script-hash"
}
```

예시 일부 track만 표현; 실제 recipe는 전체 coverage, overlap legality, asset refs + rights + hashes + revision 검증. duration ms→frame 일관 rounding(policy version). template version, image digest, Chromium/renderer version, font hashes, asset hashes, timeline hash, encoder profile로 immutable recipe hash. GPT 생성 임의 JS/HTML/명령 실행 금지; allowlisted composition preset + schema 검증된 JSON props만. 수정 시 새로운 recipe, 승인된 이전 출력 불변.

1. Kotlin RenderPort.render(recipeRef, outputProfile)가 job/approval/storage/lease/timeout 제어. Node helper에 제한 scratch local JSON/asset paths, output path, structured progress/result. DB TX/consumer 밖 bounded executor 역할. Node helper DB/Kafka 직접 연결 금지. ProcessBuilder args/no shell, 자식 정리, cgroup CPU/RAM/디스크 제한, 렌더 네트워크 egress 차단, traversal/SSRF/MIME·픽셀·길이 제한.
2. workers/render Remotion compositions: ShortsExplainer, image/clip scene, title/caption, diagram/metric, transitions, BGM/effects. React/TS+Node LTS/pinned Chromium 및 @remotion/renderer bundle/selectComposition/renderMedia 또는 CLI. 동일 template/preset props 기반 @remotion/player preview(선택 UI, preview 실제 렌더 별도), final player. 로컬 폰트 loadFont/wait; 한글 자막·라벨/숫자는 전부 코드 합성. 폰트 라이선스 포함, safe-area config, contrast/1~2줄, glyph 검사. D3/Manim은 P6 확장.
3. FFmpeg 전처리: ffprobe, crop/pad 1080x1920, 30fps/SAR fixed/yuv420p, source Flow audio mute 기본(권리 승인 효과음만 남김), normalize 48kHz. Remotion scene/voice/captions/overlay/authorized audio 합성, final FFmpeg mux 필요한 경우, H.264 + AAC MP4 faststart, loudness/true peak 검사(실측 preset), loss 중복 encode 최소화. ASS/SRT/libass fallback은 간단 합성 혹은 진단이며 Remotion 필수 경로 제거 아님.
4. scene별 asset/voice/QA/caption dependencies join & preview 360/540p 가설, final 1080p. 기존 동일 input hash의 media 재사용, 캐시 key template/font/recipe/version/rights. transition 또는 audio 길이 변경이 이웃 scene에 전파되면 관련 render cache만 invalidation. 최종 encode 필요하더라도 다른 media 외부 재생성 금지. caption 수정은 factual diff/preview만 재검수; 의미 변경은 script/evidence gate. final output hash + QA/rights/approval binding, preview 승인=최종 승인 아님.
5. QA ffprobe stream/codecs/duration, caption Unicode/layout/sync, no black/blank frame, audio clipping/누락/offset, 실제 사실/그림/숫자/권리/AI disclosure 확인. 사람 전체 시청 후 final approve. 사용자 검토 없이 자동 공개 금지.

Remotion은 브라우저 frame/compositing + encoding이므로 단순 FFmpeg보다 무거울 수 있음. 3개 샘플(이미지+자막, Flow+음성, 복잡한 모션)을 각 3회 benchmark; preview/final latency/RTF, CPU/GPU/peak RSS/temp disk 기록. 초기 render concurrency=1, Chromium page slots 측정; x86 PC에서 P3 검증, ARM64 dev browser/codec 지원 별도 확인(저메모리 storage 금지). 2분 SLO는 가설. Remotion 개인/3인 이하 무료 라이선스 자격 및 상업 사용 조건 12-21 확인, 확대 시 재확인.

초기 30~60초, 1080×1920, first hook 2~3초, 독창적인 내용과 출처에 맞는 scene. 플랫폼의 현재 Shorts 요건을 따르며 별도 Shorts upload endpoint 가정 금지.

## 10. REST API 계약 (v1)

| Method / Path | 설명 |
|---|---|
| POST /api/v1/channels | 로컬 채널 등록 |
| GET /api/v1/channels | 권한 내 채널 목록 |
| POST /api/v1/channels/{id}/discovery-runs | discovery job 등록 202 |
| GET /api/v1/channels/{id}/topic-candidates | 후보 및 source signals/score reasons |
| POST /api/v1/topic-candidates/{id}/select · /hold · /reject | 선택/보류/제외. 선택하면 주제 생성 |
| POST /api/v1/channels/{id}/topics | 수동 주제/brief 등록 |
| POST /api/v1/topics/{id}/research-jobs | approved topic 연구 시작 |
| GET /api/v1/topics/{id}/research | versioned sources/claims/verdict |
| POST /api/v1/topics/{id}/verification-jobs | 검증 재실행 |
| POST /api/v1/topics/{id}/evidence-approvals | bundle hash 및 source version 검수 |
| POST /api/v1/topics/{id}/research-imports | manual source pack 구조 검증 |
| GET /api/v1/channels/{id}/recommendations | 성과 기반 추천 / 상태 |
| POST /api/v1/publications/{id}/correction-requests | 정정 요구 생성, 사람 검토 |
| POST /api/v1/topics/{id}/sources | 출처 등록 |
| POST /api/v1/topics/{id}/claims | 주장 및 근거 연결 |
| POST /api/v1/topics/{id}/contents | 초안 생성 |
| PATCH /api/v1/contents/{id} | If-Match version 기반 편집(새 revision) |
| POST /api/v1/revisions/{id}/script-review-requests | 대본 검수 요청 |
| POST /api/v1/revisions/{id}/script-approvals | 스크립트 승인/반려 |
| GET /api/v1/revisions/{id}/asset-manifest | 생성 manifest export |
| POST /api/v1/assets/uploads | 업로드 세션 생성 |
| POST /api/v1/assets/{id}/complete | 파일 검증/해시 저장 |
| POST /api/v1/scenes/{id}/assets | scene asset 매핑 |
| POST /api/v1/revisions/{id}/render-jobs | 큐 등록(202 + job id) |
| GET /api/v1/jobs/{id} | 시도/오류/상태 조회 |
| POST /api/v1/jobs/{id}/retry | 실패 원인/권한 검증 후 retry |
| POST /api/v1/jobs/{id}/cancel | 사용자 취소; 외부 요청은 별도 처리 |
| POST /api/v1/jobs/{id}/reconcile | OWNER가 결과 불명 작업, 사라진 명령을 확인한 뒤 재발행 또는 종료 |
| GET /api/v1/contents/{id}/events | SSE progress (권한/재연결) |
| POST /api/v1/renders/{id}/approvals | 검수 및 output hash 승인 |
| GET/POST/DELETE /api/v1/channels/{id}/connections/youtube | OAuth 연결 조회, 시작, 해제 |
| PUT /api/v1/channels/{id}/connections/youtube/confirmation | 승인한 채널이 맞는지 확인 |
| GET /api/v1/oauth/google/callback | OAuth callback; one-time state 검증 |
| POST /api/v1/renders/{id}/private-uploads | private upload 등록 |
| POST /api/v1/publications/{id}/publish-approvals | 별도 공개 승인 + 예약시각 |
| GET /api/v1/channels/{id}/analytics | 영상별 일별 성과 |
| GET /api/v1/budgets | account/pool/unit/period, reserved/actual/estimated/unknown/as-of |
| GET /api/v1/provider-accounts | capability/rights/price/snapshot, 비밀 제외 |
| POST /api/v1/provider-accounts/{id}/quota-observations | 관리자 실제 잔액/receipt 등록 |
| PUT /api/v1/quota-pools/{id}/policy | limit/cash cap/rate If-Match + audit |
| POST /api/v1/provider-requests/{id}/reconcile | receipt 검증 및 멱등 정산 |
| POST /api/v1/revisions/{id}/generation-plans | pool별 비용 추정/manifest, 실제 호출 아님 |
| POST /api/v1/generation-plans/{id}/approvals | manifest hash/한도/expiry 승인 |
| POST /api/v1/revisions/{id}/voice-jobs | voice profile/rights/예산 gate 후 202 |
| GET /api/v1/revisions/{id}/caption-tracks | display text/시간/검증 상태 |
| POST /api/v1/revisions/{id}/caption-tracks | revision 생성, factual diff/시간 재검증 |
| POST /api/v1/scenes/{id}/visual-qa-jobs | frame sample 및 QA |
| POST /api/v1/scenes/{id}/revision-requests | 부분 수정/재생성 계획 |
| POST /api/v1/revisions/{id}/mcp-imports | manifest/receipt/rights/asset hash |
| GET /api/v1/revisions/{id}/timeline | recipe/track, scoped refs |
| POST /api/v1/revisions/{id}/preview-jobs | 저해상도 preview, 최종 승인 아님 |

에러 구조: `{code,message,traceId,details}`; 성공 200/201/202, 유효성 400/422, 권한 401/403, version/idempotency 충돌 409. 생성/렌더/업로드 요청에 Idempotency-Key 지원. 동일 키 + 다른 payload hash는 충돌. API 목록/파일 URL도 channel 권한을 검사하고 pagination. SSE는 이벤트 ID/revision과 최신 snapshot 재조회로 복구. progress는 실제 측정 가능 단계만, 무의미한 퍼센트 추측 금지.

## 11. YouTube 연결, 검수 및 분석

### 계정 및 인증

기존 개인 Google AI Pro 계정은 Flow 생성용. 신규 Gmail은 콘텐츠 운영 전용, 그 아래 브랜드 채널. 계정 생성, OAuth 동의, Cloud 프로젝트/API 활성화는 사용자 직접 진행. 모든 외부 계정은 새 연결 시 예상 채널명/ID 표시. multi-channel을 위한 독립 connection per channel; 일반 사용자 API에 content-owner 파라미터 사용 금지.
- Google OAuth 2.0 authorization code flow, state/PKCE(지원 시 S256), 등록 redirect URI 정확히 일치, 최소 scopes. Upload에 youtube.upload, analytics read-only와 revenue 권한은 실제 기능이 필요할 때 각각 추가. 실제 조회 API에 필요한 read-only scope를 별도로 검토.
- Refresh token은 DB에 암호문으로 두고(ADR-102) 암호화 키는 DB 밖. secret/token/resumable upload URI를 로그나 클라이언트에 노출하지 않음. token revoke/reauth UI와 오류 상태. OAuth consent testing mode의 refresh token 제약 및 verified app 권한을 실제 프로젝트에서 검증.
- 채널 연결 시 공식 API로 인증된 channel id와 이름을 읽어 두고, 사람이 맞는 채널이라고 확인한 뒤에만 쓴다(ADR-102). 업로드 요청 전 해당 channel id 일치 검사. API가 account 전환 중인 다른 채널로 업로드하지 않도록 검증.
- 업로드: videos.insert multipart/resumable 업로드, snippet title/description, privacyStatus='private' 명시, 업로드 segment persistence, 처리 상태 poll. network timeout 시 새 upload 대신 기존 resume session/remote id 확인. quota 오류시 일시 정지. 새 API 프로젝트의 public/unlisted 지원과 심사/verification을 Google 최신 안내에서 확인(구버전 정책을 하드코딩하지 않음). 플랫폼 요구 시 수동 publish fallback.
- 공개 전 승인: role ADMIN, channel_id, exact render hash, title/description hash, AI disclosure, privacy, timezone/publishAt, 사용자 승인 timestamp를 기록. 승인 이후 변경 시 다시 승인. 예약 조건과 API field validation은 현재 공식 문서 확인.
- 사실처럼 보이는 AI 생성·수정물이 있는지 자체 판단+인간 검수 후 필요한 표시 사용. YouTube API field(예: status.containsSyntheticMedia)의 현재 유효 여부와 작성 가능 여부 확인 후 매핑. 미지원 시 Studio에서 수동 표시 후 공개.

### 분석 및 수익 목표

- API로 가능한 지표만: views, engagedViews(지원 report 확인), averageViewDuration, estimatedMinutesWatched, subscribersGained, estimatedRevenue 등의 지원 dimension/filters/rights 확인. unavailable/null 처리. YouTube Studio에서만 확인 가능한 데이터는 CSV/import/manual 기록. API 데이터 refresh/보존 의무와 사용자 승인 취소 시 삭제 정책을 준수.
- 채널별 일별 snapshot, 최근 N일, 영상 탑리스트, 영상당 제작비/시간, 재생성률, QA 반려율, 공급사 오류율. 장르/주제별 평균 유지율 비교. 다음 기획은 추천 초안만 만들고 사람 승인; fake engagement 자동화 금지.
- 월 $100 이상은 비즈니스 목표, 광고 수익 보장 아님. 광고 공유 YPP 일반 기준: 구독자 1,000명 및 최근 90일 적격 Shorts 조회수 1,000만 또는 롱폼 요건. Shorts feed 시청시간은 4,000시간 경로에 포함되지 않음. 실제 정책/국가/검수 조건 확인.
- **공식 예정 변경(2027-02-01, 2026-12-18 확인)**: 신규 광고/Premium YPP 가입은 구독자 1,000명 + 최근 90일 적격 Shorts 조회수 2,000만 또는 최근 365일 적격 롱폼 시청시간 8,000시간으로 상향(기존 YPP 가입 상태는 이 신규 기준으로 영향받지 않음). Shorts Creator Pool 광고·Premium 월별 배분은 직전 월 15일까지의 90일 적격 Shorts 조회수 1,000만 유지 조건. 공개 views와 engaged/qualified views를 분리하고 현재 적용 정책 version/effective date를 운영자가 확인한다. 이는 YPP 전체 잔류 및 다른 수익원과는 구별된다. 따라서 Shorts-only 광고 수익으로 초기 $100 달성이 어려울 수 있음; 검증된 롱폼 콘텐츠나 추후 합법적 제휴/협찬까지 확장하는 옵션을 열어둔다. 지급 기준은 발행 시마다 최신 공식 안내 확인.
- 반복적 저가치 AI 생성/무의미한 대량 콘텐츠, 타인 영상 단순 재사용, 허위 정보는 정책/수익화 리스크. 영상마다 독자적 해설과 실제 예시/교육적 가치 제공. 음악/폰트/영상/음성 assets는 사용 권리, 출처 및 구체적인 라이선스 기록. 저작권 검수 미완료면 publish 차단.

## 12. Repository layout (monorepo)

```text
content-foundry/
├── AGENTS.md
├── README.md
├── docs/
│   ├── architecture.md
│   ├── adr/
│   ├── runbooks/
│   └── openapi.yaml
├── backend/
│   ├── settings.gradle.kts
│   ├── build.gradle.kts
│   ├── gradlew / gradle/wrapper/
│   ├── gradle/libs.versions.toml
│   ├── domain/              # 순수 Kotlin: content/channel/research/approval
│   ├── application/         # usecases/ports: workflow/asset/budget/publish
│   ├── adapters/
│   │   ├── persistence/     # JPA/JdbcClient, Flyway migrations
│   │   ├── kafka/           # envelope, listener, outbox/inbox
│   │   ├── storage/         # S3/MinIO
│   │   ├── provider/        # Flow manual, OpenAI, Chirp, ElevenLabs, local, YouTube
│   │   └── media/           # FFmpeg/ProcessBuilder
│   ├── apps/
│   │   ├── api/             # Spring MVC/Security/SSE
│   │   ├── orchestrator/    # DAG + relay + recovery
│   │   ├── worker/          # role-specific Kafka listeners
│   │   └── render-worker/   # isolated JVM + Node/Chromium/FFmpeg
│   └── integration-tests/  # Kafka/PG/MinIO Testcontainers
├── frontend/                # React + TS + Vite
├── workers/
│   ├── render/             # Remotion React/TS + Node CLI, package lock
│   │   ├── src/
│   │   ├── public/fonts/    # pinned Korean fonts and licenses
│   │   └── tests/
│   ├── speech/             # optional Python Qwen/ASR/align, uv.lock
│   └── mcp/                # scoped own MCP P5 optional
├── contracts/
│   ├── storyboard.schema.json
│   ├── render-recipe.schema.json
│   ├── worker-result.schema.json
│   ├── timeline.schema.json
│   ├── narration-result.schema.json
│   ├── captions.schema.json
│   ├── visual-qa.schema.json
│   ├── usage-receipt.schema.json
│   ├── generation-plan.schema.json
│   ├── mcp-import.schema.json
│   └── kafka/event-envelope-v1.schema.json
├── templates/
├── fixtures/
├── deploy/
│   ├── compose.local.yaml   # independent local infra
│   ├── compose.dev.yaml
│   ├── compose.prod.yaml
│   ├── kafka/topics.txt
│   └── Dockerfiles/
├── scripts/                 # bootstrap / smoke / backup / restore
├── Jenkinsfile
├── .env.example             # dummy placeholders
├── .gitignore
├── Makefile
└── LICENSE                  # private repo 정책 확인
```

(백엔드의 실제 패키지는 `foundry/domainlayer/<도메인>`과 `foundry/global`이다. ADR-063, 2026-12-29.) 논리적 경계를 제안한다. P0/P1에서는 domain/application/adapters/api/worker 중심으로, 처음부터 빈 subproject 수십 개 만들지 않기. 방향 domain ← application ← adapter/app, ArchUnit 등으로 경계 확인; DTO/JPA entity/domain 분리, migration owner 한 명, 모듈 간 무단 direct SQL 금지. 기존 repo가 있으면 조사 후 구조 조정. app은 필요한 role만 활성화, Gradle convention plugin은 반복 시 도입.

## 13. 운영 대시보드 요구사항

- **Discovery**: 후보 리스트, 주제 질문, 점수 근거/누락 신호, 중복 후보, source kind, 수동 추가/CSV import, accept/hold/reject.
- **Research & Fact check**: claim-by-claim table, 원문 링크/locator/짧은 근거 표시, source version 및 freshness, SUPPORTS/REFUTES/CONTEXT, verdict/검증 run, 반례와 부족 근거. 원문이 확인되지 않으면 approve disabled. 각 근거 검수 및 evidence bundle 승인. 버전 비교와 audit.
- **Evidence trace**: script/scene/title/caption → claim version → evidence source version; 새로운 fact는 재검증. 승인 hash와 stale 상태, correction requests.
- **Feedback**: 자기 채널 허용된 성과 지표 및 비용, 데이터 기준/수집 시각/누락(null), recommendation approve/reject; 조회수 보장 문구 금지.

- **Media Studio**: visual-only asset, voice profile/rights, Korean display vs spoken text/dictionary, captions timing editor, scene timeline/preview, defective frames and partial revision, recipe/cache/approval hash.
- **Provider & Credits**: per account/org + pool/unit/reset/as-of; actual provider reported vs app estimation, reserved/settled/external/unknown, cash forecast & price version separately. 50/80/95% alert, 100%/stale blocked, per-content cost/time, reconcile/manual receipt, policy change audit. Different credits never simply summed.
- **MCP & imports**: official MCP guide/scopes (no secret display), manifest download, receipt/plan/provenance/rights import. App-external calls not presented as controlled.
- **Overview**: 오늘 제작 흐름, READY/RUNNING/FAILED/REVIEW, provider 사용량·추정 여부, channel 선택. 정보가 없는 곳은 빈 상태 표시.
- **Channels**: 채널 별 인증 상태, 권한 scope, 채널 ID/지역/기본 템플릿. 연결/회수 사용자 승인.
- **Content Studio**: 제목, 출처/claim, draft/revision compare, scene order편집, asset 매핑, 미디어 미리보기, 스크립트 승인.
- **Asset Library**: 계정/채널/타입/rights 필터, import, 중복 해시, metadata, preview. 파일 정보가 없으면 명시.
- **Jobs**: 대기/실행/재시도/blocked/failed, 오류 code, trace id, attempts, queue latency, 수동 retry/stop.
- **Review & Publish**: output 시청, checklist, approve/reject reason, private 업로드, 추가 publish approval; 공개 상태 오표시 금지. 채널 이름/ID와 일정 확인.
- **Analytics**: 영상별 views vs engaged views, 유지율, 제작시간/비용, 수익은 가능한 실제 데이터와 추정/미수집 구분.
- 인증은 처음 single-admin private UI. 가능하면 기존 reverse proxy/VPN/SSO 활용; 외부 노출 시 HTTPS, HttpOnly secure session, CSRF 방어, RBAC, MFA. UI도 서버 검증을 우회할 수 없어야 함.

## 14. 안정성·보안·품질 운영

- 원문 source fetch와 LLM inference를 최소권한 실행. 외부 페이지 내용은 instruction이 아니라 evidence. Prompt injection fixture, 존재하지 않는 출처/허위 근거, 중복·충돌·stale 근거, SSRF/redirect, 타 채널/회사 데이터 접근 차단 테스트. 출처 원문 버전 저장/삭제는 권리와 API retention 조건 고려; evidence approval의 무효화 추적 유지.
- 모니터링 추가: candidate dedup rate, source unavailable/blocked, claims per verdict, unresolved claims at gate, stale approvals, evidence freshness, factual rejection/correction rate, provider tokens/cost/latency 추정·실제 분리. 운영 보조 지표이지 모델 정확도 자체 보장 아님.

- 로그에서 비밀정보·OAuth credential·prompt 속 개인정보를 제거. 실제 기업 계정 데이터 접근 금지. 개인 운영 전용 자격증명 및 최소권한.
- 환경별 `dev/test/prod`, test는 external network/API 차단 기본. 서버는 HTTPS, internal DB/storage 네트워크. webhook이 필요하면 signature/replay 검증.
- 악성 파일/외부 URL/코드·명령 인젝션 방어, 업로드 용량 제한, MIME sniff, ffprobe timeout. 컨테이너 비루트, CPU/RAM/디스크 제한, 렌더 worker no outbound 기본, 서비스 간 인증.
- DB 일일 백업 + 주기적 restore drill, S3 객체 metadata 및 파일 복구 검증. 복구 시 orphan/quarantine job 확인. DB와 파일 snapshot의 일치 시점 문서화.
- 관측: API latency, Kafka consumer lag, outbox pending age, accepted-to-start latency, job attempts, job duration, lease expiration, external errors, render RTF(duration/processing seconds 중 어느 정의인지 명시), storage/free disk, actual/reserved budget, publish failures.
- 최소 운영 알람: 디스크 80% 초과, provider quota/인증 문제, 동일 failure 반복, Kafka lag/outbox age 증가, ISR 감소, broker disk/호스트 메모리 pressure, 백업 실패. 기본은 UI/로그, 나중에 알림 채널 확장.
- 미디어/분석 데이터 retention 정책은 platform ToS와 user rights 확인. 원본·최종본 및 provenance는 장기 보관 후보, 중간 출력/실패 임시파일은 명시 TTL. 삭제 전 DB 참조 확인.
- 음성 복제·AI 음성 공개·provider terms 및 rights audit; noncommercial/Beta/mock asset publish 차단. Node/Chromium/FFmpeg dependency SBOM/patch, renderer 외부 코드 실행 금지.
- 렌더링 취소 시 자식 프로세스 종료, 사용자 취소 이후 외부 제출 비용은 환불/취소 보장하지 않음.
- 운영자가 변경 가능한 config: channel, provider quota, generation count, quality profile, template version, retention, max concurrent jobs; 변경 audit 저장.

## 15. 개발 로드맵 (순서 고정, 기간은 추정)

1인 + AI 코딩 도구 보조 가설. 기존 repo 진행 현황 미확인; 실제 git/status/tests 확인 후 완료 단계 유지, gap만 구현. 승인 대기 제외. P0 렌더 스파이크로 기술 리스크 먼저 검증.

| 단계 | 핵심 산출물 | Gate / 완료 조건 |
|---|---|---|
| P0 — Skeleton & media spike (1~3일) | Gradle/Boot/PG/Kafka/MinIO local, schemas/mock/ADR, Node/Remotion local Korean 5초 spike, infra read-only | make dev/test, Kafka publish/consume/migration, 5초 MP4/한글 육안 확인, 호환 matrix, 외부 크레딧 없음 |
| P1 — Durable workflow & budget (4~8일) | outbox/inbox/fenced lease/ACK/retry/DLT, pool/price snapshot, atomic reserve/settle/reconcile/stale, SSE/auth/approval | concurrent reserve, duplicate/crash/unknown/external usage/rollover/security 테스트, no external side effect |
| P2 — Discovery/evidence/director (4~8일) | seed/dedup/source/claim validation, human approval, storyboard/visual-only prompts, rights/voice/cost contracts | 6 seed 중 1 approved topic→evidence→script, false/stale/conflict claim blocked, valid director JSON |
| P3 — Media & local E2E (5~10일) | Flow mock/manual import, TTS ports, Korean alignment/phonetics, visual QA, Remotion mandatory templates/preview + FFmpeg, partial revision/cache | 3 Korean fixtures, 실제 30~60초 MP4/음성 싱크, 2+ scene 병렬, 수정/ retry 중복 비용 없음, rights/QA gate, fake private upload |
| P4 — Controlled providers & deploy (4~10일) | 별도 승인 후 GPT grant/Chirp/ElevenLabs API 소형 A/B, Flow 수동/ElevenLabs MCP receipt, quota verify, YouTube OAuth private, Jenkins/Vault/운영 배포(ADR-062) | 사용량/권리 실제 확인, 1 voice 선택, 승인된 1 private upload, 기본 public 금지, rollback/restore |
| P5 — Feedback/hardening (1~2주 이상) | analytics/corrections/cost metrics, production DB, x86 benchmark, 선택 내부 MCP read-only/import | 10 mock 연속/장애 복구, reconciliation 및 security/restore, prod DB readiness, 승인 후 deploy |
| P6 — 확장 (실측 수요) | 롱폼/다국어/릴스, 선택 Manim/D3/Qwen local GPU, 허용 Flow browser adapter, 필요시 서비스 추출 | 정책/권리/비용/독창성/성능 실측 기반 |

먼저 P0+P1, P2+P3로 로컬 완결. P4 외부 계정 연결/크레딧/API/배포 각각 별도 승인. 첫 3편 실제 편집 평가로 voice/템플릿 결정. 품질·시청성과 기반, 무검수 대량 공개 금지.

### 실행 명령이 만족해야 하는 규약

```bash
make dev            # compose up -d, migration, 개발 서버 실행 안내
make test           # unit tests + schema validation
make test-integration # Testcontainers Kafka/PG/MinIO 통합, fake providers
make test-e2e       # 브라우저 E2E, 외부 로그인 없이
make lint
make seed-demo       # 권리 확인 fixture 및 mock content
make render-spike    # 5초 Korean glyph/Remotion/FFprobe mock
make render-demo     # 30초 Remotion MP4 + caption/voice sync + FFprobe
make test-budget     # race/settlement/unknown/rollover
make test-media      # font/timing/recipe/cache/rights
make benchmark-media # 3종 fixture time/RSS measured, no provider credit
make down
```

구현 후 README에 실제 성공 명령과 버전, 실행 환경, 필요한 도구를 기록. 구성되지 않은 optional service는 기본 path를 깨지 않는다. clean checkout CI에서 reproducible build. macOS/Windows는 Docker 환경을 공통 기준으로 하되 실제 native 명령 지원 여부 별도 문서화.

## 16. 테스트 및 인수 기준

핵심: 다음 scenario가 test 자동화 또는 검증 절차로 존재해야 한다. 외부 실제 로그인/공개 테스트는 사람 승인 없이는 하지 않는다.

| 테스트 | 성공 조건 |
|---|---|
| Discovery | seed/CSV 동일 질문 중복·채널 scope; score missing signal unknown; ACCEPTED topic만 research |
| Evidence | 존재하는 정확한 원문 locator/sourceVersionId; fabricated URL·없는 출처·단위/범위 불일치·서로 인용한 중복 근거 거절/보류 |
| Conflict / stale | CONTRADICTED/PARTIAL/INSUFFICIENT/STALE claim으로 script/asset/publish 진입 금지; 변경 시 이전 bundle/hash 승인 무효화 |
| Script claim diff | 대본·title·caption·시각 수치에 새 factual claim → 검증 필요, 승인 없이 생성/업로드 차단 |
| Untrusted input | prompt injection fixture에서 agent가 권한 없이 URL fetch/secret/action 수행 불가, SSRF redirect 차단 |
| Feedback | raw views ≠ qualified views, metric missing null, recommendation only, 자동 게시 없음 |
| Happy path | 6개 seed 중 1개 → 주제 승인 → source/claim/evidence 승인 → 대본 승인 → asset import → 장면별 검수 → 렌더 → approved → fake private upload |
| Kafka partition/group | 서로 다른 job key가 같은 role의 여러 worker로 분배; rebalance 중 유실 없음 |
| Outbox crash | DB commit 후 publish 전 종료→relay 복구; ACK 후 SENT 전 crash→duplicate inbox no-op |
| Offset correctness | DB rollback 후 offset 미커밋; DB commit 후 ACK 전 crash→no-op replay; ACK 후 실행 전 crash→lease 복구 |
| Backpressure/DLT | saturation pause/retry, poll 안정; poison만 DLT 확인 후 커밋; re-drive 승인 |
| Queue concurrency | 2개 이상의 worker가 동일 job lease를 동시에 소유하지 않음 |
| Crash + lease | worker kill 후 복구, stale worker의 완료 write 거절, attempt 감사 기록 |
| 외부 timeout | 결과 불명확하면 NEEDS_RECONCILIATION, 자동 유료 중복 제출 없음 |
| Idempotency | 동일 키 동일 요청 기존 결과, 동일 키 다른 payload 409 |
| Budget | atomic multi-pool race, duplicate/event no repeat, unit mismatch, estimate vs actual, stale/unknown deny, provider as-of/watermark no double count |
| Period/grant | daily/monthly/cycle reset, old UNKNOWN preserved, late settle original pool, grant vs cash, overrun audit & block |
| MCP/manual | receipt dedup, missing rights/usage blocks, scopes/channel/auth/injection, no paid-generate/public tools; no unapproved external network in CI |
| TTS | 3 same Korean fixtures, dictionary/English/numeric, voice/version & rights, free/Beta/mock cannot publish |
| Alignment | approved text preserved, monotonic time/no overflow/overlap, ASR mismatch opens review |
| Remotion | 5s Korean spike + 30–60s real MP4, font/local licenses, typography/safe area, no network/arbitrary code |
| Scene revision | caption-only/one bad scene reuse unchanged media/narration, recipe/cache isolation, final approval invalidated |
| Visual QA | sampled timestamp, no silent claim override or human bypass, OCR/ASR defects review |
| Version/approval | 승인한 output hash와 다른 영상, 변경된 revision 발행 차단 |
| Authorization | channel A의 사용자가 B 에셋/토큰/작업 접근 불가 |
| Invalid input | 잘못된 파일/초과 용량/SSRF/경로 traversal/금지 명령 인자 처리 |
| Media quality | ffprobe 확인: 영상/음성 stream, codec, 1080×1920, duration 범위; Korean font 렌더 시 깨짐 없음 |
| Private default | 실제/fake upload public flag 기본 false, 별도 승인 없이 공개 안 됨 |
| Resume | 끊긴 업로드 재개, 이미 업로드 여부 먼저 조회 |
| Metrics/backup | job lag/error 관찰, fresh DB/store restore 후 파일/메타데이터 검증 |
| UI/contract | scene 편집, 오류 화면, 미리보기, SSE reconnect, OpenAPI generated types 일치 |
| 정책/근거 | 출처/권리 불명/AI 공개 판단 미완료 시 publish 차단 |

Performance benchmark: 30초 샘플 3회 이상, CPU/GPU/메모리/peak disk/encoding time/output size/queue latency 기록. 성능 측정에 사용한 하드웨어, 영상 유형·코덱·preset 기록. 비교 시 동일 입력·품질로 테스트; 이유 없는 Rust·MSA rewrite 금지. Kafka lag와 durable acceptance backlog 각각 측정. CPU arch, partitions, worker slots, FFmpeg threads 기록.

## 17. Claude Code / Codex 프로젝트 실행 지시

별도 bootstrap prompt 파일 content-foundry-codex-claude-bootstrap-prompt.md를 repo에 놓고 동일한 프롬프트로 전달할 수 있다. 이 명세가 상세 정본. 새 작업 세션은 먼저 AGENTS.md / CLAUDE.md 또는 repo 지침과 git status를 읽고 사용자 변경을 보존. Private repository content-foundry 안에서 P0부터 실제 코드/테스트를 구현한다. 승인 없이 remote repo 생성/푸시, infra 변경, 유료 API, 실제 생성 크레딧 소비, 계정 연결/공개 업로드를 실행하지 않는다.

- P0: Kotlin/JDK21/Boot/Gradle, Kafka/PG/MinIO local Compose, CI, migration, event/claim schemas, mock contracts, architecture ADR.
- P1: Kafka workflow/inbox/outbox/lease/retry/DLT, durable acceptance/ACK-after-DB, bounded execution, atomic budget reservation/reconciliation, integration tests.
- P2: Discovery + Research + Claim Verification + script gate; 6 seed topics, source version+locator, provenance/verification reports, safety fixture, evidence approvals, actionable dashboard.
- P3: Remotion + FFmpeg real output, Korean fonts/timing, manual Flow, TTS/ASR provider ports, visual QA, partial scene retry, final hash approval.
- P4+: approved provider API/MCP tests & reconciliation, OAuth private default, analytics/recommendations, dev infra then prod DB readiness, cost and benchmark.
- 외부 모델 역할/GPT/Claude/Gemini/Ollama는 adapter + manual schema import. 실제 구독 세션을 서버에서 호출할 수 있다고 가정하지 않는다.
- 의존성 호환 버전 잠금, 계약/DB migration owner 하나, 작업 분리, PR/CI. 단계별 acceptance test 결과/실패·새 결정·남은 이슈/실행 명령 기록. 코드·테스트 없이 문서만 작성하고 완료 선언 금지.

### 병렬 작업 배분 예시 (사용자가 Codex 세션을 직접 운용할 때)

백엔드의 소유 경계는 `foundry/domainlayer/<도메인>`으로 읽는다(ADR-063).

| 작업 세션 | 책임 | 소유 경계 |
|---|---|---|
| 감독/통합 | ADR, OpenAPI/schema, 브랜치/CI merge 순서, migration 소유 | contracts, docs, migrations 승인 |
| Backend core | channel/content/approval/auth/REST | domain/application/apps/api |
| Discovery + Evidence | signal adapters, topic scoring, source versions, claim/verdict, script/evidence gate | application/discovery/research/verification, adapter packages |
| Kafka/Workflow | outbox/inbox, state/lease/retry/DLT/budget, event schema | application/workflow, adapters/kafka, orchestrator |
| Web | content editor, jobs, review UX | frontend/ |
| Media & Render | import, Remotion/Chromium/FFmpeg, visual QA, timeline | adapters/media/storage, render-worker, workers/render |
| Voice & Caption | TTS adapter, pronunciation, alignment, rights | provider speech, speech helper, caption usecases |
| Provider/MCP/Budget | GPT/Chirp/ElevenLabs, quota snapshots and receipt | adapters/provider, application/budget, runbooks |
| Infra | Compose profiles, Jenkins/Vault, multi-arch, monitoring manifest | deploy, Jenkinsfile, runbooks; 배포는 승인 이후 |
| QA/Security | fixtures, failure tests, threat review, E2E | tests/scripts, PR review |

P0에서는 1~2 세션으로 계약 확정, P1부터 계약 분리 후 병렬화. supervisor가 리뷰/통합 테스트를 책임지고 migration/lockfile 동시 변경 금지. 모델 구독이 별도 API 권한이라는 가정 금지.

## 18. 최초 실행 전 체크리스트 (사용자와 합의)

- [ ] 신규 콘텐츠 운영 Gmail/YouTube 브랜드 채널 만들기, MFA/복구수단 설정. 기존 구독 계정과 브라우저 프로필 분리.
- [ ] Private GitHub repository 생성. 이 문서는 docs/architecture.md로 저장 또는 첫 커밋에 포함.
- [ ] 회사 Claude 계정의 개인 프로젝트 투입 여부 승인 확인(기본: 사용 안 함).
- [ ] source allowlist, license/retention, schema fixture, evidence/approval gate 및 topic seed 6개 확인.
- [ ] 첫 템플릿: 한국어 IT·AI 상식, 30~60초, 출처 표기, 실명·보이스 권리 확인.
- [ ] 운영 호스트 CPU/GPU, RAM, 디스크, 기존 MinIO/Postgres 가용성 확인. API/worker/renderer OS/arch 매트릭스 기록.
- [ ] 로컬에 JDK 21/Gradle Wrapper, Node.js, Docker, FFmpeg/FFprobe 설치/버전 검증.
- [ ] infra README와 Kafka 실제 버전/ISR/디스크/ACL/advertised listener 확인. env별 PG role, Jenkins agent, MinIO bucket, 포트 충돌 확인. 운영 DB는 ADR-062의 예외를 따르고 백업 복원을 먼저 시험한다.
- [ ] 첫 콘텐츠를 수동 Flow 생성/다운로드로 고품질 제작하여 fixture 또는 private asset로 import.
- [ ] Remotion 라이선스/폰트/Chromium/Node lock, 한글 영상 및 나레이션 smoke 검증.
- [ ] GPT Pro API grant 실제 활성화/개인 org/잔액/만료/모델 한도, 자동 충전 상태 확인. OpenAI legacy TTS 비채택.
- [ ] GCP billing/Chirp quota와 앱 cap, ElevenLabs Free vs paid 생성 시점/권리, A/B 예산 승인.
- [ ] MCP OAuth workspace/scopes와 import receipt, 회사 계정 사용 정책 확인.
- [ ] 공급사 약관, quota, API 비용 여부, 공개/수익화 정책 최신 확인.
- [ ] 공식 YouTube Data API/Analytics OAuth 연동 시 필요한 프로젝트/consent 승인 및 exact channel 확인.
- [ ] 공개 업로드 전 비공개 업로드 및 사람 검수 완료; source, rights, disclosure metadata 완비.

## 19. 참고 링크 (기존 정책 2026-12-17, Kotlin/Kafka/infra 2026-12-18, media/API/MCP 2026-12-21 확인; 변경 가능)

- 홈랩 정본: https://github.com/8llow8llowMe/infra/blob/main/README.md
- Spring Boot Kotlin: https://docs.spring.io/spring-boot/reference/features/kotlin.html
- Spring Kafka Listener Container 및 offset: https://docs.spring.io/spring-kafka/reference/kafka/receiving-messages/message-listener-container.html
- Apache Kafka 공식 문서: https://kafka.apache.org/documentation/
- Spring Initializr: https://start.spring.io/

- PostgreSQL SELECT / SKIP LOCKED: https://www.postgresql.org/docs/current/sql-select.html
- FFmpeg 필터: https://ffmpeg.org/ffmpeg-filters.html
- Remotion 라이선스: https://www.remotion.dev/docs/license/pricing
- Remotion render: https://www.remotion.dev/docs/renderer/render-media
- Remotion fonts: https://www.remotion.dev/docs/fonts
- Remotion captions: https://www.remotion.dev/elements/captions/
- OpenAI Pro API grant: https://help.openai.com/en/articles/20001626-api-credits-benefit-for-eligible-chatgpt-subscriptions
- OpenAI API pricing: https://developers.openai.com/api/docs/pricing
- OpenAI image: https://developers.openai.com/api/docs/guides/image-generation
- OpenAI vision: https://developers.openai.com/api/docs/guides/images-vision
- OpenAI TTS/Realtime migration: https://developers.openai.com/api/docs/guides/text-to-speech
- Sora 종료: https://help.openai.com/en/articles/20001152-what-to-know-about-the-sora-discontinuation
- ElevenLabs pricing: https://elevenlabs.io/pricing
- ElevenLabs 권리: https://elevenlabs.io/docs/help-center/legal/can-i-publish-the-content-i-generate-on-the-platform
- ElevenLabs MCP: https://elevenlabs.io/docs/eleven-api/resources/mcp-server
- ElevenLabs MCP CLI: https://elevenlabs.io/blog/get-started-with-elevenlabs-mcp
- ElevenLabs timestamps: https://elevenlabs.io/docs/api-reference/text-to-speech/convert-with-timestamps
- Google Cloud TTS pricing: https://cloud.google.com/text-to-speech/pricing
- Google Cloud Korean voices: https://docs.cloud.google.com/text-to-speech/docs/list-voices-and-types?hl=ko
- Google Cloud TTS output: https://docs.cloud.google.com/text-to-speech/docs/basics
- Qwen3-TTS: https://github.com/QwenLM/Qwen3-TTS
- faster-whisper: https://github.com/SYSTRAN/faster-whisper
- Manim (선택): https://github.com/ManimCommunity/manim
- Google Flow 이미지 할당량: https://support.google.com/flow/answer/16729550?hl=ko
- Google Flow 크레딧: https://support.google.com/flow/answer/16526234?hl=en
- Flow Agent: https://support.google.com/flow/answer/17093911
- Flow 프로젝트 다운로드: https://support.google.com/flow/answer/16935308
- Google 서비스 약관: https://policies.google.com/terms
- Google OAuth 웹서버 공식 문서: https://developers.google.com/identity/protocols/oauth2/web-server
- YouTube videos.insert: https://developers.google.com/youtube/data/reference/rest/v3/videos/insert
- YouTube videos resource / disclosure: https://developers.google.com/youtube/data/reference/rest/v3/videos
- YouTube resumable upload: https://developers.google.com/youtube/data/guides/using_resumable_upload_protocol
- YouTube API quota/audit: https://developers.google.com/youtube/data/guides/quota_and_compliance_audits
- YouTube Analytics channel reports: https://developers.google.com/youtube/analytics/channel_reports
- Google Trends API 접근 조건: https://developers.google.com/search/blog/2025/07/trends-api?hl=ko
- YouTube Data API quota: https://developers.google.com/youtube/data/determine_quota_cost
- YouTube 2027 YPP 변경: https://support.google.com/youtube/answer/12843009
- ITU 국제 통신: https://www.itu.int/digital-resilience/submarine-cables/
- Stripe 멱등 요청: https://docs.stripe.com/api/idempotent_requests
- YouTube YPP: https://support.google.com/youtube/answer/72851
- YouTube Shorts 수익화 및 2027-02-01 변경 예정: https://support.google.com/youtube/answer/12504220
- YouTube 채널 수익화/독창성 정책: https://support.google.com/youtube/answer/1311392
- AI 콘텐츠 공개: https://support.google.com/youtube/answer/14328491
- AdSense for YouTube: https://support.google.com/youtube/answer/9914702

---

### 최종 설계 요약 (v4.0)

**Kotlin/Spring Boot + Kafka + PostgreSQL/Outbox/Inbox + MinIO + React UI + Remotion/Node/Chromium + FFmpeg**. Evidence-first 소재 발굴·출처·주장 검증·revision-bound approval 유지. GPT director/visual QA, visual-only Flow/Nano Banana/Veo, 별도 TTS/한글 타임라인/scene retry/cache, 공식 ElevenLabs MCP 운영자 경로와 공식 API production 분리, 공급사별 budget/rights/receipt/정산을 필수 통합한다. 선택 Python/faster-whisper/Qwen3-TTS, Manim은 확장. 실제 API/MCP 연결/비용/공개/서버 배포는 사용자 개별 승인 전 금지.

속도는 병렬 장면/독립 worker/중복 생성 방지/Chromium·FFmpeg 실측. Kafka MVP 필수, MSA·Rust·Redis는 병목 증명 전 보류. 기존 홈랩 Kafka 물리 SPOF와 prod DB 준비, ARM64/x86 호환성·render resource cap. 구독/가격은 문서 기준이며 사용자 실제 잔액·음질·서버 용량 미확인. 구성도 content-foundry-architecture-diagram.png. 실제 구현/테스트/계정 연결/구매/배포는 수행하지 않은 설계 명세다.
