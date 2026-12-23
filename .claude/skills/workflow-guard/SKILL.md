---
name: workflow-guard
description: content-foundry 의 비동기 작업 코드를 workflow-design 기준으로 점검한다. 상태 전이, outbox/inbox 트랜잭션, 커밋 뒤 offset ACK, fenced lease, retry·DLT, 취소 경합, DAG join 유일성, executor 포화를 본다. job·Kafka listener·relay·복구 스케줄러·worker 변경이나 관련 PR 직전이 트리거다.
---

# Workflow Guard

작업이 **유실되거나 두 번 실행되거나 상태가 어긋나는** 결함을 찾는다. 코드를 고치지 않고 보고한다.
깊은 검토가 필요하면 `be-workflow-reviewer` 에이전트에 위임한다.

## Read First

1. [docs/workflow-design.md](../../../docs/workflow-design.md) — 전 절
2. [docs/contracts.md](../../../docs/contracts.md) "PostgreSQL과 일관성" · "Kafka envelope"
3. [docs/verification-plan.md](../../../docs/verification-plan.md) P1-01~17

## 대상 확보

```bash
git diff --name-only origin/main...HEAD -- backend contracts
git status --short -- backend contracts
```

상태 enum 이나 listener 가 바뀌었으면 **그 상태를 쓰는 모든 지점**(API, relay, listener, 완료 처리, 복구 스케줄러, 취소)을 함께 본다.

## What to Check

1. **offset ACK 순서** — CRITICAL
   - inbox·lease·attempt 커밋이 끝난 뒤에만 ACK 하는가. 롤백 시 ACK 하지 않는가
   - `enable.auto.commit=false`, 수동 즉시 ACK, 비동기 ACK 끔
   - 같은 partition 의 앞 레코드를 건너뛰는 커밋이 없는가

2. **Fenced lease** — CRITICAL
   - heartbeat·완료가 `jobId + generation + leaseToken + RUNNING + 유효 임대` 를 조건으로 갱신하고 영향 행 0 을 거절로 처리하는가
   - 만료 판정이 DB 서버 시각인가
   - stale worker 가 결과 행·outbox·파일 참조를 남길 수 없는가 (파일은 attempt 별 임시 경로 → checksum → 참조)

3. **Outbox / relay** — CRITICAL
   - 업무 상태와 outbox 가 같은 트랜잭션인가. 트랜잭션 안에서 Kafka 를 직접 부르지 않는가
   - claim 이 짧고, broker ACK 와 현재 relay token 을 확인한 뒤에만 `SENT` 인가
   - 재전송이 같은 `eventId` 를 쓰는가

4. **중복·역순** — HIGH
   - consumer role + eventId, 업무 멱등 키의 유일 제약이 DB 에 있는가
   - 이전 generation·오래된 버전의 명령을 무효로 커밋하는가
   - 결과 이벤트의 도착 순서에 기대지 않고 DB 상태로 판단하는가

5. **DAG join** — HIGH
   - 필수 dependency 전체 성공과 현재 revision·승인을 확인한 뒤 후속 job·outbox 를 **한 번만** 만드는가
   - sibling 둘이 동시에 끝나도 유일한가

6. **재시도 · DLT** — HIGH
   - 업무 retry 는 job ID 유지 + generation 증가 + 새 eventId 인가. due 이전에 실행되지 않는가
   - 최대 시도 소진이 terminal 상태와 감사 기록으로 남는가
   - poison 만 DLT 로 보내고, DLT broker ACK 전에 원본 offset 을 커밋하지 않는가
   - 포화·일시 DB 장애를 DLT 로 보내지 않는가

7. **실행** — HIGH
   - 긴 작업이 consumer thread·DB 트랜잭션 밖 bounded executor 에서 도는가
   - 포화 시 pause/resume 이 poll 을 유지하는가. slot 이 모든 종료 경로에서 반환되는가
   - 사람 입력 대기(`AWAITING_INPUT`)가 slot·lease 를 잡고 있지 않는가

8. **취소** — HIGH
   - 취소와 완료가 경합하면 하나만 확정되는가. 외부 요청 중이면 대조가 끝날 때까지 확정을 보류하는가

9. **토픽 · 관측** — MEDIUM
   - 이름이 `content-foundry.<env>.<suffix>` 이고 환경이 설정값인가. 앱 자동 생성이 꺼져 있는가
   - Publish 채널 순서가 key 만이 아니라 DB lease 로도 보장되는가
   - 로그에 `traceId`·`eventId`·`jobId`·generation 이 있고 토큰·서명 URL·원문이 없는가

```bash
# 빠른 탐지
git grep -nE --untracked "acknowledge\(|@KafkaListener|KafkaTemplate|@Transactional" -- 'backend/**/*.kt'
git grep -nEi --untracked "enable-auto-commit|enable\.auto\.commit|ack-mode|async-acks" -- backend
git grep -nE --untracked "Instant\.now\(|LocalDateTime\.now\(|System\.currentTimeMillis" -- 'backend/**/main/**/*.kt'
```

## Output Format

```text
WORKFLOW GUARD REPORT
=====================

Scope: [files / flows]

Findings:
1. [CRITICAL|HIGH|MEDIUM|LOW] [file:line]
   - 어떤 순서·중단·중복에서 유실이나 이중 실행이 생기는가 (구체적 시나리오)
   - expected rule (workflow-design 절)
   - recommended fix

Transition Coverage:
- [상태] → [상태]: 진입 지점 / 테스트 유무

Untested Paths:
- [인수 ID] ...
```
