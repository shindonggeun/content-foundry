---
name: backend-multi-agent
description: content-foundry 백엔드의 큰 작업(신규 모듈·worker, DB/API/이벤트/보안이 함께 걸린 변경, 작업 상태·승인·비용·발행 흐름 변경, 대형 리팩토링)을 Leader / Executor / Hexagonal·DB·Security·Workflow Reviewer 역할로 나눠 설계·구현·검증한다. 단일 파일 수정 같은 작은 작업에는 사용하지 않는다.
---

# Backend Multi-Agent Playbook

백엔드 작업이 구현과 검토를 역할로 나눌 만큼 클 때 사용한다.

## When to Use

- 새 백엔드 모듈·역할 worker 또는 주요 컨텍스트 추가
- DB / API / 이벤트 스키마 / docs 가 함께 바뀌는 작업
- outbox·lease·재시도, 승인, 비용 예약, 발행처럼 실수 비용이 큰 흐름 변경
- 사용자가 명시적으로 멀티 에이전트/팀 방식을 요청할 때

사용하지 않는다: 단일 파일 수정, 명확한 버그 1건, 문구·로그·API 설명 정리.

## Read First

1. [docs/system-design.md](../../../docs/system-design.md)
2. [docs/contracts.md](../../../docs/contracts.md)
3. [docs/implementation-plan.md](../../../docs/implementation-plan.md), [docs/verification-plan.md](../../../docs/verification-plan.md)
4. 해당 시 [workflow-design.md](../../../docs/workflow-design.md), [editorial-review.md](../../../docs/editorial-review.md), [media-and-publication.md](../../../docs/media-and-publication.md)

## Roles

| 역할 | 에이전트 | 권한 | 하는 일 |
|------|----------|------|---------|
| Leader | (메인 세션) | — | 범위·out-of-scope·공개 계약·모듈 경계 고정, 검토 의견 수용/반려, 최종 통합 |
| Executor | `be-executor` | 쓰기 | domain~adapter·migration 실구현, test 통과 |
| Hexagonal Reviewer | `be-hexagonal-reviewer` | 읽기 전용 | 의존 방향, Port/Adapter 경계 |
| DB Reviewer | `be-db-reviewer` | 읽기 전용 | migration, 제약·인덱스, CAS·락, 채널 FK |
| Security Reviewer | `be-security-reviewer` | 읽기 전용 | 채널 권한, 토큰, SSRF·파일·프로세스 실행 (해당 시) |
| Workflow Reviewer | `be-workflow-reviewer` | 읽기 전용 | outbox/inbox·lease·승인·비용·외부 제출 정합성 (해당 시) |

## Role Set by Task Shape

| 작업 | Role Set |
|------|----------|
| 단일 모듈 기능 추가 | Leader + Executor + Hexagonal |
| migration·쿼리·인덱스 변경 | Leader + Executor + DB + Hexagonal |
| 인증·채널 권한·OAuth 변경 | Leader + Executor + Security + Hexagonal |
| 작업 상태·Kafka·재시도 변경 | Leader + Executor + **Workflow** + DB |
| 승인·비용·공급사 제출·발행 변경 | Leader + Executor + **Workflow** + DB + Security |
| 신규 모듈 / 대형 리팩토링 | Leader + Executor + DB + Hexagonal (+ 필요 시 Security·Workflow) |

## Procedure

1. **분류** — 위 표에서 작업 모양을 고른다.
2. **Leader 고정** — 단계와 인수 ID, 범위, out-of-scope, 공개 계약(REST·이벤트·DB), 모듈 경계, 보존할 동작을 먼저 적는다.
3. **구현** — Executor 한 명만 쓴다. 같은 파일을 두 역할이 동시에 고치지 않는다.
   모듈 소유권이 겹치지 않는 구현이 둘 이상이면 `/orchestrator` `병렬 실행` (c) 의 조건과 합치기 규칙을 지켜
   Executor 를 동시에 돌릴 수 있다. PR 조각이 나뉘면 (d) 파이프라인으로 앞 조각 검토와 다음 조각 구현을 겹친다.
4. **검토** — 해당 Reviewer 들과 최종 `reviewer` 는 읽기 전용이므로 **한 메시지에서 병렬로** 부른다. 각자 파일·행·근거가 있는 보고만 낸다.
5. **통합** — Leader 가 지적을 수용/반려한다. CRITICAL/HIGH 만 Executor 가 고치고 다시 검증한다.
6. **검증** — Leader 가 직접 명령을 다시 돌린다. 하위 에이전트의 "통과했다" 를 완료 근거로 쓰지 않는다.

## Execution Rules

- 각 하위 에이전트에는 **역할, 읽을 문서, 허용된 변경 범위, 기대 출력**만 전달한다.
- 호출마다 `/orchestrator` `모델 라우팅` 절의 작업 등급으로 모델 · 추론을 정해 넘긴다. 이 플레이북을 쓰는 작업은 대부분 핵심 등급이고
  (T3 구현은 `xhigh`~`max`), Leader 가 설계를 고정하지 못하면 `architect`(설계 등급)를 먼저 부른다.
- 하위 에이전트는 다시 에이전트를 만들지 않는다. 커밋·푸시·이슈·PR 도 만들지 않는다.
- 외부 유료 호출·공유 인프라 변경·실제 업로드는 어떤 역할에도 맡기지 않는다. 사용자 승인이 먼저다.
- 최종 판단과 통합은 항상 메인 세션이 맡는다.

## Output Format

```text
BACKEND MULTI-AGENT PLAN
========================

Task:      ...
Issue:     #N   Phase: P?   Acceptance: P?-??
Role Set:  Leader + Executor + ...

Leader Decisions:
- scope / out-of-scope / contracts / boundaries

Execution Order:
1. Executor 구현
2. Reviewers 병렬 검토
3. 통합 패스
4. 검증

Review Decisions:
- accepted: ...
- rejected: ... (사유)

Verification:
- 실제로 돌린 명령과 결과

Remaining Risks:
- ...
```
