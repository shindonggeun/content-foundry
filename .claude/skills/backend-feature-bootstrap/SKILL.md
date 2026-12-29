---
name: backend-feature-bootstrap
description: content-foundry 백엔드에 새 모듈·컨텍스트(채널·리서치·승인·작업·예산·렌더·발행 등)나 새 역할 worker 를 시작할 때 사용한다. 단계·책임·API·이벤트·상태·영속성·외부 연동·검증 계획을 구현 전에 묶어 제시한다.
---

# Backend Feature Bootstrap

프로젝트 계약을 건너뛰지 않고 새 백엔드 컨텍스트를 시작한다. 계획을 내는 스킬이며, 구현은 `/orchestrator` 의 구현 단계에서 한다.

## When to Use

- 새 모듈·컨텍스트 또는 새 역할 worker 를 시작할 때
- 기능의 1차 구조와 구현 체크리스트가 필요할 때
- `/issue-start` 로 [BE] 기능 이슈를 시작한 직후

## Read First

1. [docs/implementation-plan.md](../../../docs/implementation-plan.md) — 현재 단계와 선행 조건
2. [docs/system-design.md](../../../docs/system-design.md)
3. [docs/contracts.md](../../../docs/contracts.md)
4. [docs/architecture.md](../../../docs/architecture.md) 의 관련 절 (해당 절만)
5. 작업·이벤트면 [workflow-design.md](../../../docs/workflow-design.md), 근거·승인이면 [editorial-review.md](../../../docs/editorial-review.md), 에셋·렌더·발행이면 [media-and-publication.md](../../../docs/media-and-publication.md)

## Procedure

1. **단계 확인** — P0~P6 중 어디인가, 앞 단계 종료 조건이 남아 있는가. 남아 있으면 먼저 알린다.

2. **책임 정의**
   - 이 컨텍스트가 소유할 테이블·상태 / 경계 밖에 둘 것
   - 다른 도메인은 [백엔드 패키지](../../../docs/system-design.md#백엔드-패키지) 의 표에 있는 것만 서비스와 모델로 부른다. 새 도메인이나 새 참조는 표와 `ArchitectureTest` 를 함께 고친다
   - 다른 도메인의 테이블에 쓰지 않는다. 조회 · 조인은 영속성 어댑터의 SQL 안에서만 하고 이유를 적는다

3. **공개 인터페이스**
   - REST: `architecture.md` §10 의 경로, 채널 권한과 필요한 역할, 202 여부, `Idempotency-Key`·`If-Match`
   - 이벤트: 토픽 suffix, partition key, consumer group, payload 스키마 버전

4. **구조** — `backend/apps/api` 안에서 시작하고, 실제 코드가 들어갈 패키지만 만든다. 프로세스를 나눌 때만 모듈을 더한다

   ```text
   foundry/
     |- domainlayer/<도메인>/
     |    |- domain/model/          순수 Kotlin — 모델, 상태 전이 규칙
     |    |- application/service/   유스케이스, 트랜잭션 경계
     |    |- application/port/out/  어댑터가 구현하는 인터페이스
     |    \- adapter/{in,out}/     web · kafka · cli / persistence · storage · provider
     \- global/                    둘 이상의 도메인이 쓰는 기술 규약. 도메인을 참조하지 않는다
   ```

5. **도메인 · 영속성**
   - 상태 enum 과 **허용 전이 표**, 종료 상태
   - Flyway migration(다음 버전 번호), 유일 제약·복합 FK·인덱스, 불변 행
   - 동시 갱신 지점의 CAS 조건

6. **비동기 · 외부 연동** (필요 시)
   - 트랜잭션 경계: 상태 + outbox / inbox + lease + attempt / 결과 + outbox
   - 실패 분류: 재시도 / DLT / `AWAITING_INPUT` / `NEEDS_RECONCILIATION`
   - 외부 공급사: mock 기본, timeout, capability, 비용 예약, 승인 필요 여부

7. **검증 계획**
   - 단위: 상태 전이 허용·거절 / 통합: 실제 PostgreSQL·Kafka / 계약: 정상·거절 fixture
   - 해당 인수 ID(`docs/verification-plan.md`)와 장애 재현 시점

## Output Format

```text
BACKEND FEATURE BOOTSTRAP
=========================

Target: [module/context]   Phase: P?   Issue: #N

Responsibility:
- In:  ...
- Out: ...

Public Interface:
- POST /api/v1/...            role: ...   202: yes   idempotent: yes
- topic job.x.v1              key: jobId  group: x-v1

State:
- 상태와 허용 전이 표

Structure:
- 도메인과 만들 파일, 새로 참조하는 도메인

Persistence:
- migration / constraints / indexes / CAS

Integration:
- Transaction boundary: ...
- External: ... (or 없음)
- Failure classes: ...

Verification Plan:
- 인수 ID → 테스트

Docs to Update:
- contracts.md · decisions.md · project-log.md ...
```
