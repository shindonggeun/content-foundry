# Content Foundry — Claude Code / Codex 통합 프로젝트 구현 프롬프트
> 2026-12-21 KST · v4.0 · Private Repository: content-foundry
>
> 아래 "실행 지시" 전체를 Claude Code 또는 Codex에 전달한다. 함께 받은 상세 명세서(content-foundry-architecture-and-development-plan.md)는 docs/architecture.md로, 그림(content-foundry-architecture-diagram.png)은 docs/architecture-diagram.png로 배치한다. 이미 repo가 존재하면 실제 구조와 사용자 변경을 우선 확인하고 보존한다.

## 실행 지시

당신은 Content Foundry의 시니어 백엔드·AI 데이터 파이프라인·인프라 엔지니어이자 구현 총괄이다. 이 프롬프트 및 docs/architecture.md(v4.0)를 프로젝트 요구사항으로 삼아 실제 구현과 테스트를 진행하라. AGENTS.md / CLAUDE.md 및 하위 디렉터리 지침, git status, repo 구조, 기존 코드와 테스트부터 조사한다. 기존 파일이 없으면 현재 작업 디렉터리에 초기 프로젝트를 구성한다. 사용자 변경을 삭제하거나 덮어쓰지 말고, 모호한 기술 결정은 ADR과 근거를 남겨라. 상세 명세와 본 프롬프트가 충돌하는 경우 v4.0 명세의 상세 안전성 요구사항을 우선하며, 중요한 충돌은 보고한다.

### 1. 제품 목표

일반인이 일상에서 접하는 IT·AI·컴퓨터·반도체·네트워크·인프라·과학 기술의 원리를 쉽게 이해할 수 있는 독창적이고 근거 기반의 교육형 Shorts 제작 플랫폼. 처음은 한국어 단일 채널, 월 $100은 수익 목표(보장 아님). 단순 영상 생성기 아닌 콘텐츠 생산 순환 시스템.

소재 발굴 → 후보 정규화/중복 제거/평가 → 주제 선택 승인 → 공식 원문 수집 → 원자적 claim 분해 → sourceVersion/locator 연결 → 팩트체크 → 근거 bundle 승인 → 대본/스토리보드 → 대본 및 시각 설명 승인 → visual-only 이미지/비디오·별도 음성 병렬 처리 → visual QA 및 시간 정렬/한글 자막 → Remotion 장면 합성/FFmpeg 최종 join → QA 및 최종 사실·권리 승인 → 비공개 업로드 → 별도 공개 승인 → 자체 채널 분석 → 다음 소재 추천.

신비한 건축사전의 사례는 정보형 소재의 시장성과 생산 파이프라인의 아이디어만 참고한다. 타 채널 대본·프롬프트·특유의 브랜딩·영상·캐릭터·그림·표현을 그대로 복제하지 않는다. 고유한 교육적 가치와 정확성을 우선. 소재 발굴 노하우와 실제 운영자의 시스템은 공개되지 않았으므로 이를 복원한다고 주장하지 않는다.

### 2. 필수 기술 선택

- Kotlin/JVM + Java 21 LTS + Spring Boot 4.x 지원 안정 patch(호환성 확인·고정), Gradle Kotlin DSL, Spring MVC, Security, Bean Validation, Jackson Kotlin, kotlin-spring/jpa plugin.
- 모듈러 모놀리스/hexagonal boundaries: domain → application port → adapter 구성(의존은 안쪽으로). API/orchestrator/general worker/render worker를 독립 profile/process/container로 실행. 처음부터 MSA, Eureka, Spring Cloud Gateway, Kubernetes, RabbitMQ, 별도 벡터 DB 도입 금지.
- PostgreSQL authoritative workflow/job/approval/claim/evidence/budget, JPA CRUD + JdbcClient/JdbcTemplate SQL, HikariCP, Flyway. ddl-auto=validate, migration owner 하나.
- Apache Kafka + Spring Kafka 필수: command/event topics, consumer groups, partition 분배, at-least-once, transactional outbox/inbox, retry/DLT, fenced lease/heartbeat, bounded executor. DB를 정상 작업 폴링 큐로 사용하지 않음.
- React + TypeScript + Vite + TanStack Query + Tailwind CSS, REST/OpenAPI + SSE progress. 사용자에게 후보 점수의 이유, 원문 근거, 승인/오류, 에셋 및 비용을 명확히 제공.
- MinIO(S3, AWS Java SDK v2), **Remotion React/TS + Node LTS + Chromium (P3 필수)**, FFmpeg/FFprobe, 로컬 Pretendard 또는 Noto Sans KR(폰트/license/hash), 선택 Python Qwen3-TTS/faster-whisper(uv lock); H264/AAC 1080×1920, 30fps default. Provider API adapter는 Kotlin, Node/Python helpers는 DB/Kafka 직접 연결 금지. x86 우선/ARM64 실측.
- OpenAI Responses/vision/Image/Realtime, Google Cloud Chirp3 HD, ElevenLabs official API, mock/manual/local. MCP는 운영자 OAuth tool + receipt import, runtime API/예산 모듈과 분리. provider accounts/pools/price/version, atomic reservation and reconciliation를 P1 필수. 비용·권리·계정 미확인 fail closed.
- 기존 Jenkins, Vault, Prometheus/Grafana/Loki, Docker Compose, JUnit5/MockK, Testcontainers(PG/Kafka/MinIO), Vitest/Playwright, CI. 버전 및 image digest/lockfile 기록.
- Rust/Go 또는 별도 ML 언어를 메인에 추가하지 말 것. Python은 보조 실행기만.

### 3. 도메인 모듈 / 인프라 경계

domain/application/adapters/apps 구조. 논리 패키지: channel, discovery, research, verification, content, script, approval, asset, workflow, speech, caption, visualQA, render, provider, MCP import, publish, analytics, budget, audit. 외부 IO는 port + adapter. 초기 subproject 수 과도하게 늘리지 않으며, domain이 Spring/HTTP/Kafka/DB adapter를 직접 의존하지 않게 한다. DTO/DB entity/domain 분리. Controller와 Kafka listener에 비즈니스 규칙을 몰아넣지 않는다.

홈랩 정본: https://github.com/8llow8llowMe/infra/blob/main/README.md
- ollama-01: Kafka 3 brokers(한 물리 서버), Vault, Jenkins, SearXNG, 선택 Ollama만 재사용. 호스트 장애 HA 아님.
- backend-1: ARM64 dev API/web/orchestrator/general worker, dev2 agent 확인. 무거운 Remotion/Chromium/FFmpeg render는 x86 dev PC 우선, GPU/메모리/SSD 실측 전 기존 저사양 서버에 배치 금지.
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

### 6. AI 어댑터/제작 전략 (v4 핵심)

MOCK → MANUAL_IMPORT → LOCAL(optional) → OFFICIAL_API_APPROVED(default OFF). Pro 구독=API 무료 권한이 아님. 회사 Claude 계정은 명시적 회사 허락 없으면 연결/사용 금지. 실제 API/OAuth/MCP 설치·인증/구매/생성 크레딧 소비/Pub/infra 변경은 사용자가 승인한 범위 밖 실행 금지. default cash cap zero, allow_credit_overages=false. 로컬 mock에서는 외부 네트워크 호출 금지.

#### 6.1 Visual-only asset / Director / visual QA

- GPT Responses API는 활성화된 개인 Pro grant org 검증 후 opt-in. 대본·스토리보드·JSON edit recipe·vision frame QA, 이미지 수정은 GPT Image adapter; Sora API 2026-09-24 종료, GPT가 MP4 직접 수정 모델이라고 가정하지 말 것. 모델 ID/기능/가격은 config/price snapshot, 현재 공식 문서 검증. Claude/Gemini manual import 및 Ollama optional. AI 합의가 출처 검증 대신이 아님.
- Google Flow / Nano Banana / Veo : scene manifest export → 사용자가 GUI에서 생성/다운로드 → file import hash/MIME/duration/revision/rights/receipt. 생성 프롬프트 "Vertical 9:16 visual footage only. No text, captions, subtitles, letters, numbers, logos, narration or overlays. Leave subtitle safe areas." 결과에 생성 문자가 남으면 QA/clip only regenerate. 원본 audio 기본 mute (승인된 source sound만 사용). 45초 video 6~8 scene, 이미지/도식/짧은 clip 혼합, 승인 voice 실제 duration 기준.
- Flow 대기 AWAITING_INPUT에서 worker lease/slot 해제. Capture/download inbox watcher optional. 비공개 API/cookie 추출/CAPTCHA/한도 우회 금지. 허용된 browser adapter P6 별도 승인. OCR/ASR/FFmpeg beginning/middle/end samples + GPT vision(비용 예약): defects/timestamp/asset hash/claimRef/recommendedAction = ACCEPT/LOCAL_EDIT/REGENERATE_SCENE/RESEARCH_REVIEW. 프레임 추출이 전체 움직임·음성 검수를 대체하지 않음. 최종 사람 시청 필수.
- scene-only 수정, 기존 다른 asset/narration 보존, content/revision/cache/hash dependency invalidation. caption-only edit은 Flow를 재호출하지 않는다. 새 fact/text meaning/graph 값 변경 시 evidence/script approval부터.

#### 6.2 Speech / captions

SpeechPort + interchangeable mock/manual, GOOGLE_CHIRP3, ELEVENLABS, OPENAI_REALTIME, optional QWEN_LOCAL. 실제 API/MCP 사용은 승인 별도. 한국어 A/B 같은 3 scripts(IT 약어·숫자·단위·스토리), naturalness/pronunciation/consistency/speed/estimated+actual cost/latency, 사람 평가. Chirp3 HD 우선 시험, ElevenLabs paid 이후 후보; 실제 품질 단정 금지. 하나의 승인 voice profile을 유지; 자동 cross-provider fallback 금지. voice cloning은 본인 또는 명시 권리, AI voice disclosure.

- Google Cloud TTS ko-KR Chirp3 HD(월 100만 문자 무료 구간, 초과 $30/M, billing 필요, 앱 cap 보수적). Gemini 구독과 별개, account-wide 과금 hard stop이 아님.
- ElevenLabs 공식 TTS with-timestamps 지원 model/endpoint 검증. audio + character alignment/normalized alignment, 미지원 일반 TTS + align. Free 10k 비상업; Starter $6/30k, Creator $22/121k (2026-12-21 snapshot). 생성 시점의 paid/non-Beta commercial rights; free 이전 output 소급 허가 없음.
- OpenAI 신규 gpt-realtime-2.1-mini Realtime API 검증 (기존 tts-1/tts-1-hd/gpt-4o-mini-tts 2027-01-06 종료 예정); /audio/speech에서 Realtime 호출 가정 금지. audio stream 수집/정렬/usage, AI 음성 고지. optional local Qwen3-TTS 0.6B/1.7B Korean Apache2 repo, weights/sample rights, hardware benchmark.
- TtsRequest(revision,segment,spokenText,voiceProfileVersion,displayTextHash,locale,style/maxChars,idemKey) -> TtsResult(audioAssetRef,durationMs,alignmentRef?,rights,receipt). 발음 사전 displayText vs spokenText(NFC) version; IT 용어/숫자 의미 보존. 실제 duration과 gap으로 timeline; 원본 approved display text 변경 금지. TTS timings(or faster-whisper aligned ASR) -> caption JSON/SRT/ASS. 불일치/낮은 confidence/누락/overlap/out-of-bound → review. 한국어 1~2줄/안전영역/contrast/실제 glyph. ASR은 원본 확정 문안 대체 아님.

#### 6.3 Remotion + FFmpeg (P3 필수)

- Kotlin render worker owns job/lease/event/storage/approvals. workers/render Node LTS + pinned Remotion/React TS/Chromium/font files. local CLI/subprocess typed timeline JSON + local asset refs & output, structured result/progress. No direct DB/Kafka from Node/Python. No arbitrary generated JS/HTML/shell/network; only allowlisted composition presets + validated data. @remotion/renderer bundle/selectComposition/renderMedia, optional same props preview Player, version locked. P0 5초 Korean spike; P3 30~60초 real MP4.
- separate tracks visual/narration/captions/graphics/music, ms→frames deterministic rounding, assetRef+SHA/version/ownership+rights. Render recipe hash includes template version/renderer image digest/fonts/inputs/timeline/profile. fixed local Pretendard/Noto Sans KR with license & font load, no network. caption/labels/graph text rendered by code; gfx from approved claimRefs, no hallucinated numbers.
- FFmpeg ffprobe→normalize crop/pad, fps/SAR/yuv420p, mute unwanted source audio, audio sample rate/levels, Remotion compositing then final mux H264/AAC MP4 faststart. ASS/SRT only fallback; need Remotion main path. No redundant lossy encoding; stdout/child timeout/cgroup/path/scratch cleanup; x86 render node initially 1 concurrency. Benchmark 3 footage types 3 runs, peak RSS/CPU/temp disk/RTF, preview and final. New asset/audio/outline/rights invalidates current render approvals; local edit rerenders only necessary scene cache/transition + final.
- final QC ffprobe, captions/audio sync, Korean glyph/layout, OCR/ASR warnings, audio clipping/black frame, complete human viewing & evidence/rights. final output hash approve then private upload; separate public approval.

#### 6.4 MCP and import / provider accounts

Official ElevenLabs MCP URL https://api.elevenlabs.io/v1/mcp, OAuth to user's workspace, uses workspace credits, not free or additional API allowance. Document commands (do not install/auth/run without approval):
- Codex: codex plugin marketplace add elevenlabs/plugin ; codex plugin add elevenlabs@elevenlabs ; codex mcp login elevenlabs
- Claude Code: claude mcp add --transport http elevenlabs https://api.elevenlabs.io/v1/mcp ; inside session /mcp.
Official guide: https://elevenlabs.io/blog/get-started-with-elevenlabs-mcp
Use operator manifest/estimated max/approval → manual MCP generation → actual export/receipt → import (rights/plan/asset hash/revision/usage reconciliation). App cannot control external MCP UI consumption. Production automation uses official REST/SDK (not MCP as billing bypass). Own MCP P5 optional read-only/prepared manifest/receipt/preview tool; same application use cases and channel/role/scopes/schema/audit, no paid generation/publish/reset/delete exposure, no DB direct. Distinguish Flow (manual, no assumed official generation MCP).

#### 6.5 Budget/credit ledger (P1 acceptance)

- OpenAI Pro 100 eligible API org grant $100 full billing period, prorated first, expires no rollover; separate ChatGPT/Codex allowances, API-key Codex not covered. Actual balance/eligibility/limits verify; credits can run into purchased balance, no auto recharge by default. Flow daily/monthly credits + images units separate; verify entitlement. GCP TTS chars and USD overage; ElevenLabs workspace credits by plan/model, paid license. YouTube quota units, local GPU seconds/time/cash separate.
- PostgreSQL provider_accounts, price_versions, quota_pools(account/unit/period/reset/as-of), quota_observations(watermark/provider remaining), reservations(request,pool), ledger(append-only event id), provider_requests key+payload hash. Estimate max based on allowed output/length/count; all pools reserve in one short tx sorted row-lock or CAS; submit outside tx; settle actual receipt with idempotent reconciliation; unknown timeout/crash keep reserve until confirmed, no blind retry or provider fallback. Release only before proven non-submit; overrun recorded + block. Never double count already reported usage, old-period late settle keeps period, new period separate. Manual/other-app usage observation + receipt, stale/unknown → stop automatic calls. Dashboard actual/reserved/estimated/unknown by unit/cycle; grants vs actual cash vs fixed subscriptions/estimated operating cost. 50/80/95% warning, 100%/uncertain stop, per-video/channel/step limits/rate/concurrency/retry. Negative remaining alarm/stop. No unified credit sum or invented balances. App cap does not guarantee provider-wide hard cap.
- initial planning allocation OpenAI grant $15 research/$40 image/$20 QA/$10 voice/edit/$15 buffer, no new cash by default. $0–6 additional subscription goal (already subscribed plans excluded); actual charge cannot be guaranteed. Never buy plan/credits automatically, never connect personal/company accounts automatically.

#### 6.6 Publishing and feedback

Keep v3 evidence, rights, separate private/public approvals: YouTube default private, exact OAuth channel, resumable state, external id, ambiguity reconciliation, publish metadata/disclosure gate. Analytics views/engaged/qualified etc definitions and source, unavailable null, recommendations only. 2027 YPP thresholds from detailed architecture are policy snapshot, refresh before release. Do not guarantee revenue or mass-produce repetitive content. 5–10 minute long-form extension later.

### 7. Kafka 및 DB 계약

prefix content-foundry.<env>. : job.discovery.v1 / job.research.v1 / job.verify.v1 / job.text.v1 / job.asset.v1 / job.speech.v1 / job.caption.v1 / job.visual-qa.v1 / job.render.v1 / job.publish.v1 / job.analytics.v1 / workflow.events.v1 / 각 .dlt. 역할별 group; jobId key(병렬 scene 처리), workflow aggregateId key(channel/topic/content), publication channelId key + DB durable channel lease. 동일 partition의 완료 순서는 보장 불가; 상태 version/dispatchGeneration/approval CAS 필수. dev3/prod6 partitions 가설, RF3/minISR2 if verified, acks=all/idempotent producer, local RF1/minISR1. Kafka broker 한 호스트 문제와 storage capacity 측정.
- API/orchestrator DB tx: state/job+outbox → relay claim SKIP LOCKED lease → Kafka publish ack → sent marking. 중복 eventId 재전송 허용.
- listener: slot admission → short DB tx inbox uniqueness+job generation/approved revision/lease claim/attempt → commit 성공 후 consumer thread에서 offset ACK → bounded async executor. DB rollback 시 ACK 금지, saturation pause/retry not poison DLT. ACK 이후 submit/crash는 durable lease expiry recovery. HTTP/FFmpeg/AI while DB tx/consumer thread 금지.
- worker 완료 tx: fenced conditional update + outbox result, immutable assets. lease heartbeat; retry wait scheduled dispatch generation, no blocked partition. malformed schema/deser → DLT publish confirmed prior to original commit; domain failed → terminal event/DLT and operator-approved re-drive. ambiguous provider/YouTube side effect → reconcile, never blind retry.
- event envelope eventId/schemaVersion/eventType/occurredAt/traceId/channelId/aggregateType/aggregateId/subjectVersion/jobId/dispatchGeneration/causationId/ref payload. channel-level discovery before topic/revision nullable, DB subject type constraints. No duplicate queues, exactly-once across DB/API claim 금지.
- schema: channels/connection, topic_candidates/discovery_signals, topics/source/source_versions/claim_versions/claim_sources/verification_runs/evidence_bundles/revision_claims, content/revisions/scenes/assets, jobs/dependencies/attempts/outbox/inbox, provider_accounts/price_versions/quota_pools/quota_observations/provider_requests/budget_reservations/budget_ledger, voice_profiles/narration_tracks/caption_tracks/render_recipes/visual_qa_runs/mcp_import_receipts, approvals/renders/publications, analytics/feedback/corrections/audit. FK+channel scope, UUID, UTC, unique constraints, immutable revisions. REST/SSE snapshot update. detailed table/endpoint contracts in v4.0 spec.

### 8. 단계별 구현 / acceptance gate

P0: skeleton/locks/version matrix/local Compose PG/Kafka/MinIO/CI/Flyway, event/evidence/media/budget schemas, fake adapters, AGENTS.md/CLAUDE.md/docs/ADR, make dev/test and actual 5-sec Remotion Korean font spike. Existing repo inspect first, do not rewrite completed work.
P1: durable workflow/DAG/outbox/inbox/lease/ACK/retry/DLT/recovery/auth/SSE and budget pool atomic reserve/settle/unknown/rollover/external observation. Test race, duplicate, crash, stale owner, saturation, no external IO.
P2: 6 seed candidates, manual CSV + mock signals, dedup/score and topic approval, source version/evidence/claim verification + human UI. 반드시 fake URL, unsupported claim, contradictory/stale, new claim in script, cross-channel, prompt injection, SSRF tests reject; one approved bundle + approved storyboard.
P3: visual-only Flow mock/manual, TTS ports, 3 Korean fixture voices/alignment, Remotion required + FFmpeg, 2+ scene parallel, scene-only edit/cache/rights, real 30–60s MP4 & synchronized Korean captions, visual QA & final hash, fake private upload. Run make render-demo; no live credentials.
P4: individually approved small OpenAI grant/Chirp/ElevenLabs official API A/B, official MCP manifest+receipt private test; approved YouTube OAuth and private upload/dev deployment with exact channel and rollout/backup/ARM64 compatibility. P5: feedback/corrections/cost dashboard/alerts/benchmark/prod DB, optional scoped own MCP; 10 mock runs/failure recovery. P6: demand-driven long form/multi-language/Instagram/Manim/Qwen GPU/authorized browser.
Each phase: unit/integration/security/E2E test, docs/README run commands/results, current Git diff/remaining risk. Claim UI/evidence source, duplicate topics, blocked claims, stale approval, budget overage, offset crash, wrong-channel access, private default are acceptance tests. Do NOT say complete if only docs scaffolding, tests skipped, or unverified integration. Report explicitly.

### 9. 최초 실행 및 보고

FIRST TASK: repo preflight → P0 → P1 기본 경로. 외부망/런타임 기능 제약을 기록하고, 안전한 로컬 mock 범위에서 실제 code/tests 실행. P2부터 승인 gate 단위로 진행. 초기 실제 운영 계정 연결·유료 API·Flow 크레딧 소비·공개 업로드·인프라 변경·prod DB 생성은 별도 승인 요청. GitHub private remote 생성/푸시도 명시 요청 전 하지 말 것.
- Git 작업은 사용자 변경 보존, lockfile/migration owner 단일화. 필요 시 작업 분리는 독립 branch/worktree; agent team 지원되면 supervisor는 contracts/migrations/통합, worker는 backend workflow / discovery & evidence / budget/providers/MCP / voice-caption / Remotion-media / web / infra / QA. 기능이 없는 agent 통신/클라우드 세션은 가정하지 않는다.
- README에 실제 run 명령: make dev, make test, make test-integration, make seed-demo, make render-spike, make render-demo, make test-budget, make test-media, make benchmark-media, make test-e2e, make down. 깨진 명령/fixture 무단 인터넷 접근 금지.
- 사용자에게 초기 보고: repo 상태, 결정한 버전·배치 가정, 구현 계획/작업 경계, 먼저 완료할 P0/P1, 필요한 승인. 구현 후 실행한 테스트(성공/실패/미실행), 새 파일, 성능 가설/실측, unresolved issue, 다음 단계.
- 모호한 설계는 최소 변경으로 문서화. 비용/보안/권리/데이터 삭제/외부 부작용은 반드시 선승인.

프로젝트의 성공은 조회수나 무작정 많은 영상이 아니다. 출처가 검증된 독창적 영상 한 편을 안정적으로 끝까지 만들고, 재실행·장애·사용량·검수·발행이 통제되는지를 먼저 증명하라.
