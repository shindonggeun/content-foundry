# Antigravity Remote Agents 감독, 사용량 정책 및 플러그인 검증

기존 Codex Cloud([docs/codex-cloud-supervisor.md](codex-cloud-supervisor.md))와 Claude Code on the Web 감독을 유지하면서, **Antigravity Remote Agents**를 동일한 권한 세대·OS 잠금·작업 장부(`~/.codex/cloud-supervisor/<범위>/supervisor.sqlite3`)에 연동하는 운영 절차다.

## 1. 실행 환경 구분과 Cloud-Only 정책

| 환경 | 공급자 | Remote Agents 여부 | 비고 |
| --- | --- | --- | --- |
| `CODEX_LOCAL` | Codex | 아니오 | 로컬 감독·조회·단일 제어 |
| `CODEX_CLOUD` | Codex | 아니오 (Codex Cloud) | 기존 `codex_cloud_supervisor.py` 관리 |
| `CLAUDE_LOCAL` | Claude Code | 아니오 | 로컬 감독·조회 |
| `CLAUDE_WEB` | Claude Code | 아니오 (Claude Cloud) | 기존 `.claude/skills/cloud-supervisor/` 관리 |
| `ANTIGRAVITY_LOCAL` | Antigravity | 아니오 | 로컬 감독·CLI 능력/사용량 조회 |
| `ANTIGRAVITY_REMOTE_AGENTS` | Antigravity | **예** | Google 관리 클라우드 원격 개발 작업자 |
| `ANTIGRAVITY_REMOTE_CONTROL` / `ANTIGRAVITY_SSH` | Antigravity | **아니오** | 로컬/호스트 장비 제어이므로 Remote Agents 슬롯 등록 차단 |

- **Cloud-Only 원칙**: 사용량 부족(`CRITICAL`)이나 CLI 비대화형 제약(`UNSUPPORTED`)을 이유로 로컬 개발 워커를 자동 실행하지 않는다. 사용자가 명시 승인한 예외나 Codex/Claude Cloud로의 작업 이관만 허용한다.
- 폴더 이름이나 `AGENTS.md` 존재 여부만으로 런타임을 추측하지 않고 `scripts/antigravity_routing.py:detect_runtime()`의 명시적 런타임 신호를 사용한다.

## 2. Antigravity CLI 능력 검증 (`agy 1.6.7` + 공식 문서 기준)

| 기능 | 상태 | 명령 / 경로 | 제약 및 처리 |
| --- | --- | --- | --- |
| CLI 버전 조회 | `SUPPORTED` | `agy --version` | 로컬 `agy 1.6.7` 실측 완료 |
| 모델 목록 조회 | `SUPPORTED` | `agy models` | 로컬 계정 23개 모델 ID 실측 완료 |
| 사용량 JSON 조회 | `SUPPORTED` | `agy usage --json` | 모델 그룹·5시간/주간 잔여 비율·초기화 시각 실측 완료 |
| 로컬 플러그인·MCP 목록 | `SUPPORTED` | `agy plugin list --json`, `agy mcp list` | **로컬 상태만 표시**. Remote Agents 검증 대체 불가 |
| 원격 세션 대화형 실행 | `PARTIALLY_SUPPORTED` | `agy --remote-agent --project="Content Foundry" [--conversation=<id>]` | 프로젝트 미일치 시 `CLI Project (<hostname>)`로 폴백되므로 저장소 일치 검증 필수 |
| 원격 대화 현황 조회 | `PARTIALLY_SUPPORTED` | `agy agentview --remote-agent` | 대화형 TUI (`v1.6.0+`) |
| 원격 비대화형 실행(`--print`) | `UNSUPPORTED` | `agy --remote-agent --print` | 공식 문서 명시 제한. 감독이 호출을 차단(`HEADLESS_REMOTE_UNSUPPORTED`) |
| 원격 프로젝트 생성·선택 | `MANUAL_REQUIRED` | 원격 세션 내 `/projects` 또는 App/Web | 확인한 프로젝트 ID·저장소를 `project` 명령으로 장부 등록 |
| 원격 플러그인 OAuth 연결 | `MANUAL_REQUIRED` | 원격 세션 내 `/plugin`, `/plugin list` | 개인 Google 계정에서 직접 승인 |
| 세션 이름 변경 | `MANUAL_REQUIRED` | 내부 장부 논리 이름 `Content Foundry AGY S<n> - YYYYMMDD` | 비대화형 CLI 미지원 |
| 원격 작업 배정 제출 | `MANUAL_REQUIRED` | `dispatch-prepare` → 대화형 제출 → `confirm-dispatch` | 제출 전 `effect(IN_FLIGHT)`·`job(SUBMITTING)` 커밋, 응답 유실 시 `UNKNOWN` 기록 |

## 3. 공유 장부 연동과 보호 경계

`scripts/antigravity_cloud_supervisor.py`는 기존 `scripts/cloud_supervisor_state.py`의 `Store`, `authority.lock`, `ownership`, `history`, `job`, `effect` 테이블을 그대로 공유한다.

- **기존 호환성**: Codex `worker`·`job` 테이블과 기존 `codex_cloud_supervisor.py` 동작을 전혀 변경하지 않는다. Antigravity 프로젝트·AGY S1~S10 슬롯·AGY 작업(`agy:jobs`)·사용량·플러그인 상태는 `settings`의 `agy:*` 키에 격리해 Codex `watch_prs`/`retry`와 상태가 어긋나지 않게 한다.
- **중복 배정·경로 충돌 방지**: 배정 전 같은 OS 잠금(`authority.lock`) 안에서 Codex `job` 테이블과 Antigravity `agy:jobs`를 함께 대조해 동일 이슈·브랜치와 겹치는 소유 경로·API 계약·마이그레이션을 차단한다.
- **감독 권한 인계**: Codex와 동일한 `ownership.generation` 및 `STALE_OWNER`/`HANDOFF_PREPARED` 검증을 따른다.
- **동시 예약 실행 보호**: Codex 스케줄러 `runner` heartbeat가 활성(35초 이내)이면 Antigravity 자동 예약 배정을 `CONCURRENT_PROVIDER_SCHEDULE_BLOCKED`로 차단한다.
- **기존 세션 재사용과 환경 변경**: 검증된 `READY` 유휴 세션을 우선 재사용한다. 환경 설정 해시가 바뀌면 `invalidate-env`로 유휴 `READY` 슬롯만 `VERIFY_REQUIRED`로 전환하고, `WORKING` 세션은 강제 종료하지 않는다.

## 4. 복사해서 사용할 수 있는 초기 설정·운영 명령

```bash
# 1. CLI 능력·모델 목록·지원 상태 확인 (읽기 전용)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py capabilities

# 2. 현재 감독 세션 등록 (UUID는 현재 감독 세션 ID 사용)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> enter

# 3. 검증된 Content Foundry 원격 프로젝트 등록 (기본 프로젝트 CLI Project 폴백 차단)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> project \
  --id <REMOTE_PROJECT_ID> --name "Content Foundry" --repo shindonggeun/content-foundry \
  --evidence "/projects에서 shindonggeun/content-foundry 연결 확인"

# 4. 사용량 및 플러그인 상태 갱신
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> usage-refresh
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> plugins-refresh

# 5. 원격 대화 슬롯 등록 (VERIFY_REQUIRED 상태로 시작)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> register-slot S1 \
  --session-id <REMOTE_CONVERSATION_ID> --runtime-type ANTIGRAVITY_REMOTE_AGENTS \
  --project-id <REMOTE_PROJECT_ID> --model gemini-helium-medium --effort medium \
  --evidence "agy --remote-agent 대화 생성"

# 6. 원격 세션 내부에서 `bash scripts/verify-environment.sh --provider antigravity --json` 실행 후 검증 기록
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> verify-slot S1 \
  --repo shindonggeun/content-foundry --branch main --checkout-clean --runtimes-ok --skills-ok \
  --env-version <ENVIRONMENT_VERSION_HASH> --effective-model gemini-helium-medium --effective-effort medium \
  --evidence "원격 verify-environment.sh 통과"

# 7. 작업 배정 준비 (충돌·사용량·환경 검증 및 effect/job 사전 커밋 후 대화형 명령·프롬프트 출력)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> dispatch-prepare \
  318 feat/infra/318-agy-supervisor scripts/antigravity_cloud_supervisor.py --complexity T2 --phase core_impl

# 8. 원격 세션 전달 결과 확정 (응답 유실 시 uncertain -> UNKNOWN, 중복 제출 금지)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> confirm-dispatch \
  <EFFECT_ID> --result submitted --evidence "원격 대화에서 작업 수락 확인"

# 9. 작업 완료 처리 또는 환경 변경 무효화 (WORKING 슬롯은 강제 중단하지 않음)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> complete-slot S1 \
  --issue 318 --result done --evidence "PR 머지 확인"
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> invalidate-env \
  --env-version <NEW_ENVIRONMENT_VERSION_HASH>

# 10. 변화가 있을 때만 보고표 출력 (--only-if-changed는 권한 세대 검증 포함)
python -B -X utf8 scripts/antigravity_cloud_supervisor.py --session-id <UUID> report --only-if-changed
```

## 5. 사용량 기반 운영 정책 (`agy usage --json`)

로컬 `agy 1.6.7` 실측 결과 `agy usage --json`은 `command.data.groups[]` 아래 모델 그룹별 버킷(`window: "5h" | "weekly"`, `remaining_fraction`, `reset_time`)을 반환한다. `Gemini Models` 그룹은 **Gemini Neon, Carbon, Helium, Hydrogen, Orchestrator(Neon/Carbon)가 한도를 공유**하므로 개별 모델별 임의 소모 배율을 가정하지 않는다.

### 운영 모드 (확인된 5시간·주간 잔여 비율 중 더 낮은 값 기준, 사용자 설정 가능)

| 모드 | 기준 | 동시 원격 작업자 상한 | 정책 |
| --- | --- | --- | --- |
| `NORMAL` | `> 40%` | 기본 **2개** (잔여 ≥ 60% 여유 + burst 허용 시 최대 **3개**) | 일반 운영. 단, Carbon High + Neon High 합계 최대 **1개** |
| `CONSERVE` | `> 15% ~ ≤ 40%` | **1개** | 경량 모델(Helium Low/Medium, Hydrogen Low) 우선. 필수 보안·정합성 검토는 강제 하향 금지 |
| `CRITICAL` | `≤ 15%` | **0개** (신규 보류) | 진행 중 작업은 강제 중단하지 않고 안전 완료·체크포인트. 로컬 워커 자동 실행 금지. 승인 시 Codex/Claude Cloud 이관 |
| `UNKNOWN` | 조회 실패·불완전·노후(>15분) | **1개** (보수 운영) | 이전 관측값은 `previous_observation`에 분리 보관. 중복 제출 금지 |

- 등록 슬롯 상한 10개(`AGY S1~S10`), 세션별 동시 서브에이전트 최대 2개, 재귀 에이전트 호출 금지, `auto_xhigh=false`, `allow_paid_credits=false`.
- 기존 Codex와 Claude Code의 동시 실행 정책은 변경하지 않는다.

## 6. 플러그인·MCP 검증 상태 (로컬 실측 vs Remote Agents 구분)

| 플러그인 | 분류 | 로컬 `agy 1.6.7` 실측 | Remote Agents 상태 | 일반 작업 차단 여부 | 비고 |
| --- | --- | --- | --- | --- | --- |
| **GitHub** | 계정 OAuth Marketplace | `NOT_INSTALLED` (로컬 목록 미포함) | `MANUAL_REQUIRED` | 아니오 | 개인 Google 계정 Remote Agents에서 `/plugin` 또는 App Marketplace로 OAuth 승인 필요 |
| **Context7** | 파트너 Marketplace + 원격 MCP (`https://mcp.context7.com/mcp`) | `ENABLED` (`context7@antigravity-plugins-partners` 1.0.1) | `UNCONFIRMED` (원격 `/plugin list`·실호출 전) | 아니오 | 계정 단위 원격 연결 우선, 세션마다 `npm install` 반복 금지 |
| **Context Mode** | 로컬 `stdio` MCP (`npx -y context-mode@1.0.169`) + Hooks | `ENABLED` (`mcp list` stdio) | `UNSUPPORTED` (로컬 stdio는 원격 자동 이월 안 됨) | 아니오 | 공식 `remote-agents.md`: 로컬 전용 MCP/플러그인 미이월 |
| **TokenEconomizer** | 실험적 Hook 플러그인 (`SessionStart`/`PreInvocation`/`Stop`) | `ENABLED` (`0.1.0`, `EXPERIMENTAL`) | `EXPERIMENTAL` (대화 간 `~/.tokeneconomizer` 학습 지속 불가) | 아니오 | 원격 대화마다 새 환경이므로 세션 간 학습 지속 가정 금지. Tool pruning 미지원 |

- **Hook 충돌 검토**: Context Mode(`PreToolUse`/`PostToolUse`)와 TokenEconomizer(`SessionStart`/`PreInvocation`/`Stop`, `PreToolUse`/`PostToolUse` 미등록)는 직접 Hook 이벤트가 겹치지 않는다. 다만 둘 다 컨텍스트 주입·최적화를 수행하므로 Remote Agents에서는 실제 검증된 범위만 선택 적용한다.
- **비차단 원칙**: 선택 플러그인의 `UNCONFIRMED`/`UNSUPPORTED`/`EXPERIMENTAL` 상태로 일반 개발 작업 배정을 차단하지 않는다. 단, 필수 런타임이나 핵심 프로젝트 스킬 검증 실패 시에는 배정을 보류한다.

## 7. 향후 전역 `agent-supervisor` 연동 계약

`scripts/supervisor_provider_contract.py`는 향후 여러 저장소·공급자를 통합 관리할 전역 `agent-supervisor`가 소비할 최소 교환 필드(`EXCHANGE_FIELDS` 22개)와 상태 enum(`CAPABILITY_STATES`, `SESSION_STATES`, `PLUGIN_STATES`, `USAGE_MODES`)을 정의한다. `antigravity_cloud_supervisor.py status`의 `exchange_records` 배열을 통해 프로젝트 탐색·공급자·세션·환경 해시·모델/추론·사용량·이슈/소유 경로·감독 권한 세대를 일관된 JSON 형식으로 읽을 수 있다.
