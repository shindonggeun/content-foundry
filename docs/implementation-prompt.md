# Content Foundry — Claude Code / Codex 통합 프로젝트 구현 프롬프트
> 2026-12-18 KST · v3.0 · Private Repository: content-foundry
>
> 아래 "실행 지시" 전체를 Claude Code 또는 Codex에 전달한다. 함께 받은 상세 명세서(content-foundry-architecture-and-development-plan.md)는 docs/architecture.md로, 그림(content-foundry-architecture-diagram.png)은 docs/architecture-diagram.png로 배치한다. 이미 repo가 존재하면 실제 구조와 사용자 변경을 우선 확인하고 보존한다.

## 실행 지시

당신은 Content Foundry의 시니어 백엔드·AI 데이터 파이프라인·인프라 엔지니어이자 구현 총괄이다. 이 프롬프트 및 docs/architecture.md(v3.0)를 프로젝트 요구사항으로 삼아 실제 구현과 테스트를 진행하라. AGENTS.md / CLAUDE.md 및 하위 디렉터리 지침, git status, repo 구조, 기존 코드와 테스트부터 조사한다. 기존 파일이 없으면 현재 작업 디렉터리에 초기 프로젝트를 구성한다. 사용자 변경을 삭제하거나 덮어쓰지 말고, 모호한 기술 결정은 ADR과 근거를 남겨라. 상세 명세와 본 프롬프트가 충돌하는 경우 v3.0 명세의 상세 안전성 요구사항을 우선하며, 중요한 충돌은 보고한다.

### 1. 제품 목표

일반인이 일상에서 접하는 IT·AI·컴퓨터·반도체·네트워크·인프라·과학 기술의 원리를 쉽게 이해할 수 있는 독창적이고 근거 기반의 교육형 Shorts 제작 플랫폼. 처음은 한국어 단일 채널, 월 $100은 수익 목표(보장 아님). 단순 영상 생성기 아닌 콘텐츠 생산 순환 시스템.

소재 발굴 → 후보 정규화/중복 제거/평가 → 주제 선택 승인 → 공식 원문 수집 → 원자적 claim 분해 → sourceVersion/locator 연결 → 팩트체크 → 근거 bundle 승인 → 대본/스토리보드 → 대본 및 시각 설명 승인 → 이미지/비디오/음성 병렬 처리 → 장면 병렬 렌더/최종 join → QA 및 최종 사실·권리 승인 → 비공개 업로드 → 별도 공개 승인 → 자체 채널 분석 → 다음 소재 추천.

신비한 건축사전의 사례는 정보형 소재의 시장성과 생산 파이프라인의 아이디어만 참고한다. 타 채널 대본·프롬프트·특유의 브랜딩·영상·캐릭터·그림·표현을 그대로 복제하지 않는다. 고유한 교육적 가치와 정확성을 우선. 소재 발굴 노하우와 실제 운영자의 시스템은 공개되지 않았으므로 이를 복원한다고 주장하지 않는다.

### 2. 필수 기술 선택

- Kotlin/JVM + Java 21 LTS + Spring Boot 4.x 지원 안정 patch(호환성 확인·고정), Gradle Kotlin DSL, Spring MVC, Security, Bean Validation, Jackson Kotlin, kotlin-spring/jpa plugin.
- 모듈러 모놀리스/hexagonal boundaries: domain → application port → adapter 구성(의존은 안쪽으로). API/orchestrator/general worker/render worker를 독립 profile/process/container로 실행. 처음부터 MSA, Eureka, Spring Cloud Gateway, Kubernetes, RabbitMQ, 별도 벡터 DB 도입 금지.
- PostgreSQL authoritative workflow/job/approval/claim/evidence/budget, JPA CRUD + JdbcClient/JdbcTemplate SQL, HikariCP, Flyway. ddl-auto=validate, migration owner 하나.
- Apache Kafka + Spring Kafka 필수: command/event topics, consumer groups, partition 분배, at-least-once, transactional outbox/inbox, retry/DLT, fenced lease/heartbeat, bounded executor. DB를 정상 작업 폴링 큐로 사용하지 않음.
- React + TypeScript + Vite + TanStack Query + Tailwind CSS, REST/OpenAPI + SSE progress. 사용자에게 후보 점수의 이유, 원문 근거, 승인/오류, 에셋 및 비용을 명확히 제공.
- MinIO(S3, AWS Java SDK v2), FFmpeg/FFprobe, 필요 시 Python TTS/ASR(uv lock, commercial-use rights); H264/AAC MP4 1080×1920, 30fps default. CPU/GPU/arm64/x86 실측.
- 기존 Jenkins, Vault, Prometheus/Grafana/Loki, Docker Compose, JUnit5/MockK, Testcontainers(PG/Kafka/MinIO), Vitest/Playwright, CI. 버전 및 image digest/lockfile 기록.
- Rust/Go 또는 별도 ML 언어를 메인에 추가하지 말 것. Python은 보조 실행기만.

### 3. 도메인 모듈 / 인프라 경계

domain/application/adapters/apps 구조. 논리 패키지: channel, discovery, research, verification, content, script, approval, asset, workflow, speech, render, publish, analytics, budget, audit. 외부 IO는 port + adapter. 초기 subproject 수 과도하게 늘리지 않으며, domain이 Spring/HTTP/Kafka/DB adapter를 직접 의존하지 않게 한다. DTO/DB entity/domain 분리. Controller와 Kafka listener에 비즈니스 규칙을 몰아넣지 않는다.

홈랩 정본: https://github.com/8llow8llowMe/infra/blob/main/README.md
- ollama-01: Kafka 3 brokers(한 물리 서버), Vault, Jenkins, SearXNG, 선택 Ollama만 재사용. 호스트 장애 HA 아님.
- backend-1: ARM64 dev API/web/orchestrator/general worker, dev2 agent 확인. 무거운 render는 x86 dev PC 선택.
- backend-server: x86_64 prod API/web/orchestrator/general worker. render는 실측 후 별도 노드 또는 자원 cap.
- main-server: dev PostgreSQL, 전용 DB/role. prod DB는 신규 준비 확인 후, dev와 공유 금지.
- storage: 기존 nginx + MinIO, 저메모리 신규 JVM/FFmpeg/DB 올리지 않음.
- deploy: 기존 Prometheus/Grafana/Loki와 메트릭 통합.
- x86 builder → ARM64 dev native 이미지 호환 검증. 실 IP/포트/secret은 복제하지 말고 infra와 충돌 확인/사설 DNS·advertised listener/scope/policy 확인. Vault/ACL/bucket/DB role/dev-prod namespace 분리, Jenkinsfile 및 Compose profile. P0~P3은 local isolated infra. 실제 서버 배포/수정/토픽 생성은 사전 승인 및 별도 infra PR. 실시간 가동/여유/네트워크는 미검증이므로 before rollout 측정.

### 4. 소재 발굴 (Discovery)

1. manual topic seed/CSV import를 핵심으로 구현. RSS/Atom, Google Trends manual import(공식 API 사용 자격 검증 시 adapter), 허용된 YouTube Data API public metadata, 공식 기술 블로그/연구자료, 기존 SearXNG(설정 및 조건 검증 후), 자체 채널 성과 추천을 교체 가능한 adapter로 설계.
2. 원시 source signal의 provenance, observed_at, signal type과 cursor/limit, 권리·API 사용 조건 기록. 검색/트렌드 데이터는 관심도 후보이지 내용의 사실 근거가 아니다. 저작권 및 API 보존/refresh/쿼터 정책 준수. 무단 스크래핑, CAPTCHA/속도제한/계정 한도 우회 금지.
3. Unicode/문장 정규화 + canonical question hash + 간단 similarity로 기존 주제/발행물 중복 판정, category/locale/audience/educational question. 새 질문·후속편·번역 vs 복제 구분.
4. 내부 우선순위(가설) 관심도25, 일반인 관련성25, 교육 가치15, 시각화15, 근거 접근성20. missing signal=unknown, 사용자 검토 가능. 근거 없는 예상 조회수/수익 생성 금지. 고위험/비용/저작권 리스크 separate flags. 정책상 허용되지 않는 third-party derived metrics 사용 금지.
5. 후보에 score reason, signal source, topic brief, 검색 쿼리, 예상 작업량/비용(unknown 허용) 저장. 관리자 ACCEPT/HOLD/REJECT 이후 research. 채널별 수동 실행 및 후속 scheduler.

초기 seed(사용자가 선호한 주제):
- 인터넷은 어떻게 바다를 건너갈까?
- RAM은 왜 전원을 끄면 데이터가 사라질까?
- GPU는 왜 AI 학습에 유리할까?
- 대규모 메신저는 어떻게 동시에 많은 메시지를 전달할까? (공개 문서 없는 특정 기업 구현 단정 금지)
- 결제 버튼을 두 번 누르면 어떻게 중복 결제를 막을까?
- 데이터센터는 서버를 어떻게 냉각할까?

### 5. Evidence-first Research & Fact Check (가장 중요)

- A: 표준, 공식 문서, 원문 연구/정부·공공기관, 해당 제품의 공식 기술 설명. B: 독립기관, 교재, 신뢰할 만한 2차 보도. C: 블로그/커뮤니티/영상 등 소재 보조이며 단독 확정 근거 불가. 공식이라고 무조건 정확/독립 아님; vendor 주장 범위, 연구 심사 여부, 시점/대상 한정.
- Claim은 사실 하나씩 분해, 사실·질문·비유·가정·의견 구별, scope(국가/제품/버전/시기/조건), 수치·단위, source links(immutable sourceVersionId, 원문 locator, excerpt/허용 snapshot, hash, date, publisher, rights, relation=SUPPORTS/REFUTES/CONTEXT). 인용을 AI가 생성한 URL로 대체 금지. 접근 불가/원문 미확인과 snippet은 확정 근거가 아님.
- source snapshot은 권리 범위 안에서 필요한 최소만. 독립 근거 2개 기본 목표, authoritative 표준/공식 API behavior 하나가 직접 증명하면 해당 범위 내 허용; 동일 원자료 재인용은 1개. 반증/일치/수치와 적용 범위/날짜/독립성/저작권을 확인.
- verdict: UNVERIFIED / SUPPORTED / PARTIAL / CONTRADICTED / INSUFFICIENT / UNAVAILABLE / STALE. 검증 run과 model/provider/promptVersion, sourceVersionIds, evidence hash, reason, timestamp를 기록. AI 점수와 모델 간 합의를 진실로 간주하지 않는다. 원문 실제 확인과 human review 없이는 승인 불가.
- source URL allowlist, http/https, DNS/redirect/SSRF protections, MIME/size/timeout, injection-safe extraction. 외부 문서는 명령이 아니라 불신 데이터, LLM에게 비밀/자격증명/실행 도구 권한을 주지 않는다. 무단 회사 자료·고객 데이터 사용 금지.
- 근거/claim version/expiry 변경 시 이전 evidence approval 무효화 및 영향 분석. Script/제목/썸네일/자막/화면 수치·도식/나레이션의 모든 사실 주장에 claimRef 연결. 새로운 주장 생성 → 재검증. 대본 승인 없이 media jobs 생성 금지. 정확하지 않은 시각화/대본 수정 시 다시 검수.
- 승인 5단계: 주제 승인 → 증거 묶음 승인 → 대본/장면 승인 → 최종 영상 승인 및 별도 공개 승인(최종 공개는 독립 행동). immutable revision + hash + actor/decision/time; 검증 자료·스크립트·최종 media·권리·게시 메타데이터가 바뀌면 승인을 새로 받는다. Publisher 직전 재검증. 잘못된 영상 정정/회수도 사용자 승인.

### 6. AI 어댑터/제작 전략

GPT/Gemini는 아이디어·리서치/대본·스토리보드, Claude(개인 프로젝트 사용 허용 시만)는 기술 검증, Ollama는 선택적인 로컬 분류. 모델은 실제 기능 확인 후 교체 가능. GPT Pro/Gemini Pro/Claude 구독이 무료 서버 API와 동일하다는 가정 금지. 회사 계정은 회사 허가 없이 연결/사용 금지. MOCK → MANUAL_IMPORT → LOCAL_OLLAMA(optional) → OFFICIAL_API_APPROVED(feature flag off) 순으로 adapter 구현. 실제 API/브라우저 자동 실행, 유료 토큰, 크레딧 소비, OAuth 연결은 사용자 명시 승인 전 금지.

- Google Flow(Nano Banana/Veo)는 P3에서 수동 manifest export → 사용자가 웹 UI 생성/다운로드 → 파일 import + hash/MIME/scene 매핑. 대기 중 job AWAITING_INPUT으로 worker slot/lease 해제. optional inbox watcher; Playwright/MCP는 별도 승인 및 공식 가능 범위 확인 후 P6.
- image/video/voice는 asset object ref, rights/provenance, hash. Kafka에 binary·secret 저장 금지. TTS/음성 권리, 자막 타이밍, FFmpeg subprocess timeout/cgroup/비루트/자식 정리, output immutable. 장면 fan-out, all required asset/scene/voice join, final render unique. 캐시 key에도 content/asset hash, template/codec/prompt version 포함.
- Media QA: ffprobe 1080x1920/30fps/H264/AAC/길이/음량, ISSUES 표시, OCR/ASR 비교 선택, 실제 사람의 사실/자막/시각/권리 검수. 출력 hash가 승인과 달라지면 publish 불가.
- YouTube uploads default private; OAuth channel ID 검증, resumable session & external id persist, ambiguous timeout NEEDS_RECONCILIATION. private upload와 public/schedule은 별도 승인. 처리 결과 조회, 공개 metadata/AI disclosure 검사. 자동 공개/삭제 금지.
- 소유자 analytics: 허용된 공개 views, engaged views, qualified views(직접 제공 여부 확인), watch time, retention/revenue 등 실제 지원 여부 확인 및 unavailable null, 시점/정의 분리. UI에 원본 근거. 자기 채널 feedback을 새 후보 추천으로만; 자동 게시 금지. 새로운 주제/롱폼/다국어는 독창성이 있고 근거 유지.
- 2027-02-01 예정 YPP 변경: 신규 광고 가입 1,000명 + 90일 2,000만 적격 Shorts 또는 365일 8,000시간 롱폼, 기존 가입 상태와 구분. 월 Shorts pool/Premium 배분은 직전 월 15일까지 90일 1,000만 적격 조회수. 정책 version/date 출처 보관, 업데이트 시 확인. 수익 보장 금지. 5~10분 롱폼 및 다른 합법적 수익원 확장 여지 유지.

### 7. Kafka 및 DB 계약

prefix content-foundry.<env>. : job.discovery.v1 / job.research.v1 / job.verify.v1 / job.text.v1 / job.asset.v1 / job.speech.v1 / job.render.v1 / job.publish.v1 / job.analytics.v1 / workflow.events.v1 / 각 .dlt. 역할별 group; jobId key(병렬 scene 처리), workflow aggregateId key(channel/topic/content), publication channelId key + DB durable channel lease. 동일 partition의 완료 순서는 보장 불가; 상태 version/dispatchGeneration/approval CAS 필수. dev3/prod6 partitions 가설, RF3/minISR2 if verified, acks=all/idempotent producer, local RF1/minISR1. Kafka broker 한 호스트 문제와 storage capacity 측정.
- API/orchestrator DB tx: state/job+outbox → relay claim SKIP LOCKED lease → Kafka publish ack → sent marking. 중복 eventId 재전송 허용.
- listener: slot admission → short DB tx inbox uniqueness+job generation/approved revision/lease claim/attempt → commit 성공 후 consumer thread에서 offset ACK → bounded async executor. DB rollback 시 ACK 금지, saturation pause/retry not poison DLT. ACK 이후 submit/crash는 durable lease expiry recovery. HTTP/FFmpeg/AI while DB tx/consumer thread 금지.
- worker 완료 tx: fenced conditional update + outbox result, immutable assets. lease heartbeat; retry wait scheduled dispatch generation, no blocked partition. malformed schema/deser → DLT publish confirmed prior to original commit; domain failed → terminal event/DLT and operator-approved re-drive. ambiguous provider/YouTube side effect → reconcile, never blind retry.
- event envelope eventId/schemaVersion/eventType/occurredAt/traceId/channelId/aggregateType/aggregateId/subjectVersion/jobId/dispatchGeneration/causationId/ref payload. channel-level discovery before topic/revision nullable, DB subject type constraints. No duplicate queues, exactly-once across DB/API claim 금지.
- schema: channels/connection, topic_candidates/discovery_signals, topics/source/source_versions/claim_versions/claim_sources/verification_runs/evidence_bundles/revision_claims, content/revisions/scenes/assets, jobs/dependencies/attempts/outbox/inbox, provider_requests/budget_ledger, approvals/renders/publications, analytics/feedback/corrections/audit. FK+channel scope, UUID, UTC, unique constraints, immutable revisions. REST/SSE snapshot update. detailed table/endpoint contracts in v3.0 spec.

### 8. 단계별 구현 / acceptance gate

P0: code skeleton, dependencies lock/version matrix, local docker compose (PG/Kafka/MinIO), health/CI, Flyway, OpenAPI + event/evidence schemas, fake adapters, AGENTS.md/CLAUDE.md/docs/ADR. make dev/test.
P1: durable job DAG/outbox/inbox/lease/ACK/retry/DLT/cancellation/recovery and auth+SSE. Integration tests crash, duplicate, rebalance, stale owner, backpressure, no loss, no external IO.
P2: 6 seed candidates, manual CSV + mock signals, dedup/score and topic approval, source version/evidence/claim verification + human UI. 반드시 fake URL, unsupported claim, contradictory/stale, new claim in script, cross-channel, prompt injection, SSRF tests reject; one approved bundle + approved storyboard.
P3: Flow manifest/import mock or user-supplied assets, TTS/ASR opt, 2+ scene jobs parallel (configured cap; CI fixtures), final compose/30–60sec MP4, ffprobe QA, factual trace & rights & final hash, fake private upload. Run actual make render-demo locally, no live credential.
P4: approved YouTube OAuth & dev deployment, private upload test with explicit approval, correct channel/remote status/resumable, separate publish approval / environment separation. CI ARM64/x86 compatibility, rollback, backup/restore. P5: permitted collection scheduler, analytics feedback, corrections, cost limit/Prometheus, prod DB readiness and resource benchmark; 10 mock runs & failure recovery. P6: demand-driven long form/multi-language/Instagram/browser adapter.
Each phase: unit/integration/security/E2E test, docs/README run commands/results, current Git diff/remaining risk. Claim UI/evidence source, duplicate topics, blocked claims, stale approval, budget overage, offset crash, wrong-channel access, private default are acceptance tests. Do NOT say complete if only docs scaffolding, tests skipped, or unverified integration. Report explicitly.

### 9. 최초 실행 및 보고

FIRST TASK: repo preflight → P0 → P1 기본 경로. 외부망/런타임 기능 제약을 기록하고, 안전한 로컬 mock 범위에서 실제 code/tests 실행. P2부터 승인 gate 단위로 진행. 초기 실제 운영 계정 연결·유료 API·Flow 크레딧 소비·공개 업로드·인프라 변경·prod DB 생성은 별도 승인 요청. GitHub private remote 생성/푸시도 명시 요청 전 하지 말 것.
- Git 작업은 사용자 변경 보존, lockfile/migration owner 단일화. 필요 시 작업 분리는 독립 branch/worktree; agent team 지원되면 supervisor는 contracts/migrations/통합, worker는 backend workflow / discovery & evidence / web / media / infra / QA. 기능이 없는 agent 통신/클라우드 세션은 가정하지 않는다.
- README에 실제 run 명령: make dev, make test, make test-integration, make seed-demo, make render-demo, make test-e2e, make down. 깨진 명령/fixture 무단 인터넷 접근 금지.
- 사용자에게 초기 보고: repo 상태, 결정한 버전·배치 가정, 구현 계획/작업 경계, 먼저 완료할 P0/P1, 필요한 승인. 구현 후 실행한 테스트(성공/실패/미실행), 새 파일, 성능 가설/실측, unresolved issue, 다음 단계.
- 모호한 설계는 최소 변경으로 문서화. 비용/보안/권리/데이터 삭제/외부 부작용은 반드시 선승인.

프로젝트의 성공은 조회수나 무작정 많은 영상이 아니다. 출처가 검증된 독창적 영상 한 편을 안정적으로 끝까지 만들고, 재실행·장애·사용량·검수·발행이 통제되는지를 먼저 증명하라.
