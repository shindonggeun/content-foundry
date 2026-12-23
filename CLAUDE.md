# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

[AGENTS.md](AGENTS.md)를 읽고 해당 지침을 적용한다. 현재 단계, 계약과 확인할 문서는 [설계 문서 지도](docs/README.md)에 있다.

## 명령

P0 로컬 기반(`backend/`, `workers/render/`, `deploy/`, `Makefile`)이 있는 트리에서 쓴다. 없으면 아직 반영되지 않은 것이므로 새로 만들지 말고 P0 이슈를 확인한다.

| 목적 | 명령 |
| --- | --- |
| 전체 단위 테스트 | `make test` |
| 로컬 서비스와 API 실행 · 종료 | `make dev` · `make down` |
| 통합 테스트 | `make test-integration` |
| 렌더 확인 (5초 한글 자막 MP4) | `make render-spike` |
| 백엔드 단위 테스트 하나 | `cd backend && ./gradlew :apps:api:test --tests '*클래스명.메서드명'` |
| 백엔드 통합 테스트 하나 | `cd backend && ./gradlew :apps:api:infrastructureTest --tests '*LocalObjectStorageTest'` |
| 렌더 워커 설치 · 타입 검사 | `npm --prefix workers/render ci` · `npm --prefix workers/render run typecheck` |
| 렌더 테스트 하나 | `cd workers/render && node --test --test-name-pattern="이름 일부" tests/timeline.test.ts` |

- Windows Git Bash 에 `make` 가 없으면 `Makefile` 의 명령을 직접 실행한다.
- `test` 는 `@Tag("local-infrastructure")` 테스트를 제외한다. DB · Kafka · MinIO 를 쓰는 테스트에는 이 태그를 붙이고, `test` 성공을 통합 검증으로 보고하지 않는다.
- 통합 테스트와 `make dev` 는 Docker 가 필요하다. 로컬 포트는 PostgreSQL 15432, Kafka 19092, MinIO 19000, API 18080 이고 모두 127.0.0.1 에만 연다.
- Gradle 의존성은 잠겨 있다. 의존성을 바꾸면 `./gradlew :apps:api:dependencies --write-locks` 로 `gradle.lockfile` 도 갱신한다.
- `render-spike` 는 설치된 Chrome 을 쓴다. 다른 위치면 `REMOTION_BROWSER_EXECUTABLE` 로 지정한다.

## 구조

하나의 Kotlin 코드베이스를 API · Orchestrator · 역할별 Worker 프로세스로 나눠 실행하는 모듈러 모놀리스다. 지금 있는 실행 단위는 `backend/apps/api` 하나이고, 나머지는 [구현 계획](docs/implementation-plan.md) 순서로 추가한다.

- **PostgreSQL 이 상태의 원본이다.** 승인, 버전, 작업 상태, 멱등 기록을 모두 여기에 둔다. Kafka 는 실행 지시와 결과를 전달할 뿐이고 같은 메시지가 다시 오는 것을 정상으로 본다. 파일은 MinIO 에 두고 메시지에는 참조만 넣는다.
- **작업 전달 순서는 바꾸지 않는다.** 상태와 outbox 를 같은 트랜잭션으로 커밋 → relay 가 발행 → worker 가 inbox · lease · attempt 를 커밋 → 그 뒤에 offset ACK → 트랜잭션 밖에서 실행 → lease 토큰을 확인하며 결과와 outbox 커밋. 이유와 장애별 동작은 [워크플로 설계](docs/workflow-design.md)에 있다.
- **다음 단계는 사람의 승인으로 열린다.** 주제, 근거 묶음, 대본·장면, 최종 영상, 공개를 따로 승인하고, 승인은 그때의 버전과 해시에 묶인다. 내용이 바뀌면 이전 승인으로 진행하지 않는다.
- **결과를 모르는 외부 요청은 다시 보내지 않는다.** 응답을 잃으면 `NEEDS_RECONCILIATION` 으로 두고 대조한 뒤 재개한다.
- **렌더는 두 부분이다.** Kotlin worker 가 작업 · lease · 저장 · 승인을 맡고, `workers/render`(Remotion · Node)는 타임라인 JSON 과 로컬 파일을 받아 영상만 만든다. Node 에서 DB 나 Kafka 에 직접 붙지 않는다.
- `contracts/` 는 언어 사이의 JSON Schema 다. 바꾸면 양쪽 코드와 [계약 문서](docs/contracts.md)를 함께 맞춘다.

## 스킬과 역할

스킬은 `.claude/skills/`, 하위 에이전트는 `.claude/agents/` 에 있다. 전체 목록과 등급·권한 규칙은 [스킬 · 역할 운영](docs/claude-agents.md)을 따른다.

- 비단순 개발 작업은 `/orchestrator` 로 분류하고 필요한 역할만 부른다.
- 작업 상태·Kafka 를 바꾸면 `/workflow-guard`, 승인·비용·공급사·발행을 바꾸면 `/publish-guard` 를 돌린다.
- 이슈·브랜치·PR 은 `/issue` · `/issue-start` · `/pr` 을 쓴다. 커밋·푸시·이슈·PR 은 요청받았을 때만 만든다.
- 작업 트리를 다른 세션과 같이 쓴다. `git add -A` · `git add .` · `git stash` 를 쓰지 않고 경로를 하나씩 스테이징한다.
- 완료 보고 전에 검증 명령을 실제로 돌린다. 돌리지 않은 것은 미실행으로 적는다.
