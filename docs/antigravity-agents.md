# Antigravity 스킬, 모델 라우팅 및 커스텀 서브에이전트

기존 Codex([docs/codex-agents.md](codex-agents.md))와 Claude Code([docs/claude-agents.md](claude-agents.md))의 설정과 작업 절차를 그대로 유지하면서, Google Antigravity(`agy`, Antigravity App, Remote Agents)에서 동일한 프로젝트 스킬·서브에이전트·복잡도 라우팅을 사용하기 위한 기준이다. 기계 판독 정책은 [config/agent-routing/antigravity.yaml](../config/agent-routing/antigravity.yaml)에 둔다.

## 1. 공급자별 4등급 모델 라우팅

| 등급 | Claude Code | Codex | Antigravity 선호 모델·추론 | Antigravity 실측 모델 ID (`agy 1.6.7`) |
| --- | --- | --- | --- | --- |
| `ARCHITECTURE` | Fable XHigh | Astra 6.3 High~XHigh | **Carbon High** | `gemini-4-carbon-high` (Carbon은 `low`/`medium`/`high`만 지원, `xhigh` 없음) |
| `CORE` | Opus High | Sol 6.2 High | **Neon High** (위험도 낮으면 Medium) | `gemini-4-neon-high` / `gemini-4-neon-medium` (`gemini-4-neon-xhigh`는 승인 전용) |
| `STANDARD` | Sonnet Medium | Sol 6.2 Medium | **Helium Medium** (단순 Low, 상향 High) | `gemini-helium-medium` (`low`/`high` 선택 가능) |
| `FAST` | Haiku Low~Medium | Terra 6.1 Low~Medium | **Hydrogen Low** (대체: Helium Low) | `gemini-4-hydrogen-low` (필요 시 `gemini-helium-low`) |

- Carbon은 복잡한 아키텍처·모듈 경계·Kafka 계약·정합성 설계의 기본 선호 모델이며, 설계 완료 후 실제 구현은 Neon 또는 Helium에 위임한다.
- 정형 Git/gh/검색/파일 조회는 결정론적 CLI·스크립트를 최우선으로 사용하고, 모델 호출이 필요할 때만 Hydrogen Low(또는 실측 효율에 따라 Helium Low)를 사용한다.

## 2. Orchestrator T0~T3 라우팅 및 상향 규칙

기존 8단계 절차(`CLASSIFY → COMPLEXITY → EXPLORE → PLAN → IMPLEMENT → VERIFY → REVIEW → SHIP`)와 위험 신호·완료 기준(실제 컴파일·테스트·diff·전문 리뷰 근거 필수)을 그대로 유지한다.

| 난이도 / 영역 | Antigravity 기본 모델·추론 | 비고 |
| --- | --- | --- |
| `T0` | Hydrogen Low (또는 Helium Low) | 불필요한 서브에이전트 전체 호출 생략 |
| `T1` | Helium Medium | 일반 단일 모듈 구현·테스트 |
| `T2` (일반) | Helium Medium~High + 대상 검토 1~2개 | 필요 시 High 상향 |
| `T2` (위험 신호) | Neon Medium~High + 영역 전문 검토 | 정합성·권한·Kafka·동시성·승인·비용 |
| `T3` 설계 | Carbon High | `architect` 설계 확정 후 구현 위임 |
| `T3` 핵심 구현 | Neon High | 상태 전이·lease·outbox/inbox·보안·발행 |
| `T3` 일반 구현 영역 | Helium Medium | DTO·단순 매핑·일반 화면·테스트 |
| `T3` 반복 실패(2회 이상) | 실패 원인·재현 근거 확인 후 1단계 상향 | `Neon XHigh`는 기본 비활성화이며 **사용자 승인 후**에만 사용 |

- 무한 재시도와 무제한 모델 상향은 금지한다.
- `scripts/antigravity_routing.py`가 정책과 실제 `agy models` 목록을 대조해 미지원 모델·추론 조합을 `UNSUPPORTED`로 차단한다.

### 내장 Orchestrator와 프로젝트 `/orchestrator` 스킬 분리

Antigravity 내장 **Orchestrator** 모델(`gemini-pro-orchestrator-neon`, `gemini-pro-orchestrator`)과 프로젝트의 `/orchestrator` 스킬은 별개 기능으로 관리한다.

| 작업 유형 | 내장 Orchestrator 권장 조합 | CLI 프리셋 ID (`agy 1.6.7`) |
| --- | --- | --- |
| 일반 복합 작업 | Neon Medium Planner + Helium Medium Executor | `gemini-pro-orchestrator-neon` |
| 복잡한 아키텍처 | Carbon High Planner + Helium Medium Executor | `gemini-pro-orchestrator` |
| 핵심 비즈니스 로직 | Neon High Planner + Helium 또는 Neon Executor | `gemini-pro-orchestrator-neon` |

- 공식 문서([Models](https://antigravity.google/docs/models/)) 기준으로 개별 Planner/Executor 커스텀 조합(`/model`)은 로컬 세션 및 **개인 Google 계정** Remote Agents에서 지원되며, 비즈니스·엔터프라이즈 호스팅 원격 세션에서는 프리셋만 사용한다.
- 내장 Orchestrator에는 독립 `--effort`/`/effort`가 적용되지 않는다.
- 내장 Orchestrator 사용 중 프로젝트 `/orchestrator` 스킬이 동일한 전체 설계를 중복 반복하지 않도록 설계 단계를 한 번만 고정한다.

## 3. `.agents/agents/` 커스텀 서브에이전트 (11개 역할)

공식 커스텀 서브에이전트 문서([Custom subagents](https://antigravity.google/docs/subagents/))에 따라 `.agents/agents/<role>.md`는 공식 frontmatter 속성(`name`, `description`, `tools`, `subagent: true`, `mainAgent: false`, `model: pro|flash|inherit`, `commandExecutionPolicy: sandbox`)만 사용한다. 공식 문서에 없는 임의 `effort` 필드를 작성해 실제 적용된 것처럼 간주하지 않는다.

| 역할 | 선호 모델·추론 | 공식 `model` 티어 | 권한 | 허용 도구 |
| --- | --- | --- | --- | --- |
| `architect` | Carbon High | `pro` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `explorer` | Hydrogen Low | `flash` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `be-executor` | Helium Medium (핵심 Neon High) | `flash` | 쓰기(소유 경로) | `read_file`, `write_file`, `edit_file`, `run_command`, `send_message` |
| `be-hexagonal-reviewer` | Helium Medium | `flash` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `be-db-reviewer` | Neon Medium~High | `pro` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `be-security-reviewer` | Neon High | `pro` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `be-workflow-reviewer` | Neon High | `pro` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `fe-implementer` | Helium Medium | `flash` | 쓰기(소유 경로) | `read_file`, `write_file`, `edit_file`, `run_command`, `send_message` |
| `fe-reviewer` | Helium Medium | `flash` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `reviewer` | Helium Medium (위험 Neon High) | `flash` | 읽기 전용 | `read_file`, `run_command`, `send_message` |
| `git-ops` | Hydrogen Low | `flash` | git·gh 전용 | `read_file`, `write_file`, `run_command`, `send_message` |

- 모든 서브에이전트에서 `invoke_subagent`, `define_subagent`를 제외해 재귀 에이전트 생성과 임의 Remote Agent 생성을 차단한다.
- 실행 기록은 항상 `requested_model`, `requested_effort`, `effective_model`, `effective_effort`, `effective_model_tier`, `verification_status`를 분리해 남긴다. 런타임에서 실제 모델·추론을 확인하지 못하면 `UNCONFIRMED`로 표시한다.
- 참고: `mainAgent: false`로 설정된 서브에이전트는 기본 대화 주체 선택(`agy agents` / `--agent`)에는 나타나지 않고 `invoke_subagent` 위임 전용으로 동작한다.

## 4. 전체 스킬 지원 및 동기화

기존 프로젝트의 11개 스킬(`cloud-supervisor`, `orchestrator`, `issue`, `issue-start`, `pr`, `backend-api-check`, `backend-feature-bootstrap`, `backend-multi-agent`, `hexagonal-guard`, `workflow-guard`, `publish-guard`) 모두 `.agents/skills/`를 통해 Codex(`$이름`)와 Antigravity(`/이름`)에서 공통으로 접근할 수 있다.

- 동기화 명령(기존 명령과 100% 호환):

```bash
python -B -X utf8 scripts/sync_codex_skills.py
python -B -X utf8 scripts/sync_codex_skills.py --check
```

- 자동 생성 대상: `.codex/agents/*.toml`, `.agents/agents/*.md`, `.agents/skills/<10개 공유 스킬>/SKILL.md`
- 보호 대상(덮어쓰기·삭제 금지): `.agents/environment.json`, `.agents/skills/cloud-supervisor/SKILL.md`, `.claude/**`
- UTF-8(no BOM) · LF를 유지하며 2회 이상 반복 실행해도 바이트 단위로 멱등하다.
