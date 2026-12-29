# Claude Code 스킬 · 역할 운영 가이드

작업의 난이도와 위험도에 맞춰 스킬, 하위 에이전트, 모델을 고른다. 정의 파일은 `.claude/skills/*/SKILL.md` 와 `.claude/agents/*.md` 다.
Commerce Foundry 의 구성을 가져와 이 저장소의 단계·계약·브랜치 규칙에 맞게 바꿨다. 개인 권한 설정(`.claude/settings.local.json`)은 저장소에 넣지 않는다.

## 스킬

| 구분 | 스킬 | 용도 |
| --- | --- | --- |
| 진행 | `/orchestrator` | 작업 분류(T0~T3) → 필요한 역할만 호출 → 검증 · 검토 · 통합 |
| 협업 | `/issue` · `/issue-start` · `/pr` | 이슈 등록, 이슈에서 브랜치 시작, PR 생성 |
| 백엔드 | `/backend-feature-bootstrap` · `/backend-multi-agent` | 새 컨텍스트 계획, 큰 작업의 역할 분담 |
| 점검 | `/backend-api-check` · `/hexagonal-guard` | API · 이벤트 계약, 계층 경계 |
| 점검 | `/workflow-guard` · `/publish-guard` | 작업 유실 · 이중 실행, 미승인 공개 · 이중 과금 |
| 클라우드 | `/cloud-supervisor` | 클라우드 세션에 이슈 배정 · PR 점검 (사용자 호출 전용) |

점검 스킬은 코드를 고치지 않고 보고한다. 작업 · 이벤트를 건드리면 `/workflow-guard`, 승인 · 비용 · 공급사 · 발행을 건드리면 `/publish-guard` 를 돌린다.

## 역할과 등급

| 역할 | 등급 (기본 model · effort) | 권한 | 사용 시점 |
| --- | --- | --- | --- |
| `explorer` | 빠름 (haiku · medium) | 읽기 전용 | 파일 위치, 호출 · 이벤트 흐름, 영향 범위 |
| `git-ops` | 빠름 (haiku · low) | git · gh 만 | 브랜치 · 워크트리, 지정 경로 커밋 · 푸시, 이슈 · PR, 머지 후 정리 |
| `architect` | 설계 (fable · xhigh) | 읽기 전용 | 모듈 · 프로세스 경계, 정합성, 계약 설계 |
| `reviewer` | 핵심 (opus · high) | 읽기 전용 | 최종 diff 의 정확성 · 회귀 · 보안 · 테스트 |
| `be-executor` | 핵심 (opus · high) | 쓰기 | 백엔드 실구현과 migration, 테스트 통과까지 |
| `be-hexagonal-reviewer` | 핵심 (opus · high) | 읽기 전용 | 의존 방향, Port/Adapter 경계 |
| `be-db-reviewer` | 핵심 (opus · high) | 읽기 전용 | migration, 제약 · 인덱스, CAS · 락, 채널 FK |
| `be-security-reviewer` | 핵심 (opus · high) | 읽기 전용 | 채널 권한, 토큰, SSRF · 파일 · 프로세스 실행 |
| `be-workflow-reviewer` | 핵심 (opus · high) | 읽기 전용 | 작업 · Kafka · 승인 · 비용 · 발행의 실패 주입 표 |
| `fe-implementer` | 핵심 (opus · high) | 쓰기 | `frontend/` 관리 화면, `workers/render/` 렌더 워커 |
| `fe-reviewer` | 핵심 (opus · high) | 읽기 전용 | 화면 권한 · 충돌 · SSE, 렌더 입력 검증 · 결정성 |

역할 파일의 값은 기본값이다. `/orchestrator` 가 분류 결과로 등급을 정하고 호출마다 `model` · `effort` 를 넘긴다. 위험 신호가 없는 일반 작업은 구현 · 검토 역할을 `sonnet` / `medium` 으로 낮춰 부른다. 등급별 기준은 그 스킬의 `모델 라우팅` 절이 정본이다.

## 모델 버전과 추론

2026-12-23 에 [모델 설정](https://code.claude.com/docs/en/model-config.md) · [하위 에이전트](https://code.claude.com/docs/en/sub-agents.md) · [추론 강도](https://platform.claude.com/docs/en/build-with-claude/effort) 문서로 확인했다.

- Anthropic API 에서 `opus` 는 Opus 5.6, `sonnet` 은 Sonnet 5.6 이다. Claude Code 2.1.354 이상이 필요하다.
- 별칭은 메인 세션의 버전을 따라갈 수 있다. 메인 세션을 이전 Opus 로 고정하면 `opus` 하위 에이전트도 그 버전으로 돈다. 메인 세션은 `opus` 별칭이나 `claude-opus-5-6` 으로 연다.
- Agent 도구의 `model` 인자는 별칭만 받는다. 그래서 역할 파일도 별칭으로 두고 새 버전이 나오면 따라가게 한다.
- 두 모델의 기본 추론은 `medium` 이다(Sonnet 5.5 는 `high` 였다). 같은 단계라도 5.5 와 생각하는 양이 다르므로 `medium` 에서 시작하고, 이득이 있는 곳만 올린다. 이 저장소에서는 위험 신호가 있는 작업을 `high` 이상, `T3` 구현을 `xhigh`~`max` 로 둔다. 이 배분은 실측이 아니라 저장소의 판단이다.
- `/cloud-supervisor` 는 새 세션을 `claude-opus-5-6` · `high` 로 연다. 문서에는 `claude --cloud` 가 `--model` · `--effort` 를 적용한다는 설명이 없으므로 첫 세션 화면에서 실제 값을 확인한다.

## 권한 규칙

- 검토 · 탐색 · 설계 역할은 `tools: Read, Grep, Glob, Bash` 로 둔다. `Write`/`Edit` 를 넣지 않고 본문에서 편집 금지를 명시한다. `Bash` 는 조회 · 검사 실행용이다.
- `git-ops` 외 모든 역할은 커밋 · 푸시 · 이슈 · PR 을 만들지 않는다. 어떤 역할도 하위 에이전트를 다시 만들지 않는다.
- 외부 유료 호출, 계정 연결, 공유 인프라 변경 · 배포, 실제 업로드 · 공개는 어떤 역할에도 맡기지 않는다. 사용자 승인이 먼저다.
- 하위 에이전트의 "통과했다" 를 완료 근거로 쓰지 않는다. 메인 세션이 검증 명령을 다시 돌린다.
- 쓰기 역할은 한 번에 하나만 실행한다. 예외는 소유 경로가 겹치지 않고 워크트리를 격리한 쓰기 병렬뿐이다(`/orchestrator` 의 `병렬 실행` 절).

## 스킬을 고칠 때

- `/issue-start` · `/pr` 은 `context: fork` + `agent: git-ops` 로 새 컨텍스트에서 돈다. 대화 기록을 보지 못하므로 검증 결과 같은 사실을 인자로 넘긴다.
- 스킬에 `context: fork` 없이 `model:` 만 두지 않는다. 대화 전체를 캐시 없이 다시 읽는다.
- `explorer` · `git-ops` 는 `omitClaudeMd: true` 다. 필요한 저장소 좌표와 금지 규칙은 역할 본문에 둔다.
- 스킬과 역할은 통합 브랜치를 `main` 으로 본다(원격에 `develop` 이 없다). 통합 브랜치를 바꾸면 `.claude/` 의 `origin/main` · `--base main` · `--ref main` 과 [기여 가이드](../CONTRIBUTING.md)를 함께 고친다.
- 새 모듈이나 `frontend/` 가 생기면 역할 본문과 `/orchestrator` 의 검증 명령 표를 갱신한다.
