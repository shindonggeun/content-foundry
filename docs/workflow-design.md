# Kafka 기반 비동기 워크플로 설계

전달은 at-least-once다. 작업의 논리적 유일성은 PostgreSQL에 기록하고, 재전달·중복·완료 순서 변경을 정상 입력으로 처리한다. 일반 작업은 Kafka로 배정하며, DB 스케줄러의 범위는 outbox relay, due retry, 만료 lease 복구로 한정한다.

## 토픽과 병렬 실행

실제 이름은 `content-foundry.<env>.<suffix>`다. 그룹 ID도 환경별로 이름을 나눈다.

| suffix | partition key | group suffix |
| --- | --- | --- |
| `workflow.events.v1` | `aggregateId` | `orchestrator-v1` |
| `job.discovery.v1` / `job.research.v1` / `job.verify.v1` | `jobId` | `discovery-v1` / `research-v1` / `verify-v1` |
| `job.text.v1` / `job.asset.v1` / `job.speech.v1` / `job.render.v1` | `jobId` | `text-v1` / `asset-v1` / `speech-v1` / `render-v1` |
| `job.caption.v1` / `job.visual-qa.v1` | `jobId` | `caption-v1` / `visual-qa-v1` |
| `job.publish.v1` / `job.analytics.v1` | `channelId` | `publisher-v1` / `analytics-v1` |
| `<원본 suffix>.dlt` | 원본 key | 승인된 복구 운영 경로 |

토픽은 manifest로 명시하고 앱 자동 생성을 끈다. 로컬 단일 브로커는 RF 1/minISR 1이다. 통합 테스트에서 테스트 토픽의 파티션을 2개 이상 두고, 브로커 1대에서도 그룹 재분배와 작업 병렬화를 확인한다. 공유 환경 초기 가설은 dev 3/prod 6 파티션, RF 3/minISR 2, 토픽 7일/DLT 14일이다. 적용 조건은 [인프라 통합](infra-integration.md)에 따른다.

같은 역할의 consumer는 파티션을 나눠 수신한다. 장면별 `jobId`로 분산하고 worker 실행 슬롯과 provider 계정 한도를 함께 적용한다. 기록의 전달 순서와 실제 작업 완료 순서는 다를 수 있다. Publish의 채널별 실행 순서는 `channelId` key에 더해 DB 채널 lease와 활성 작업 제약으로 보장한다.

## 시작부터 결과까지

```mermaid
sequenceDiagram
    participant A as API 또는 Orchestrator
    participant D as PostgreSQL
    participant R as Outbox relay
    participant K as Kafka
    participant L as Worker listener
    participant E as Worker executor
    A->>D: 작업 상태 및 outbox 동일 TX commit
    R->>D: due row claim 및 relay token 기록
    R->>K: 동일 eventId로 publish
    K-->>R: broker ACK
    R->>D: relay token 검증 후 SENT
    K->>L: 명령 전달
    L->>D: inbox · job lease · attempt 동일 TX commit
    L->>K: commit 확인 뒤 consumer offset ACK
    L->>E: 예약한 slot으로 실행
    E->>D: fenced 결과 및 result outbox 동일 TX commit
```

1. API 또는 Orchestrator가 대상 버전·승인·권한을 확인하고 job과 outbox를 한 번에 커밋한다. API는 커밋 뒤 `202`와 job 식별자를 반환한다.
2. Relay는 `FOR UPDATE SKIP LOCKED`로 짧게 claim하고 트랜잭션을 종료한 뒤 전송한다. Broker ACK 후 현재 relay claim과 일치할 때 `SENT`로 갱신한다. 전송 전 중단은 다시 claim하고, ACK 이후 `SENT` 이전 중단은 같은 `eventId`를 다시 발행한다.
3. Listener는 envelope와 payload를 검증하고 executor slot을 확보한다. 하나의 트랜잭션에서 inbox 유일성, 채널, 현재 job 상태·generation·승인 버전을 검증하고 lease와 attempt를 기록한다. 중복 및 오래된 명령의 무효 처리도 커밋 결과로 확정한다. 재시도 가능한 DB 실패는 전체를 롤백한다.
4. Consumer thread에서 트랜잭션 반환 이후 offset ACK를 호출한다. 초기 설계값은 record listener, `enable.auto.commit=false`, `MANUAL_IMMEDIATE`, `asyncAcks=false`, `syncCommits=true`다. 이전의 미처리 레코드를 건너뛰도록 같은 partition의 후속 offset을 커밋하지 않게 테스트한다. 포화 시 pause/resume과 제한된 poll 배치로 소비를 조절한다.
5. 예약 슬롯에서 업무를 실행한다. lease heartbeat·완료는 `jobId + generation + leaseToken + RUNNING + 유효 임대` 조건을 검사한다. 처리 시간은 DB 서버 시각을 기준으로 판단한다. 결과 행과 outbox는 한 트랜잭션으로 반영하고 슬롯을 반환한다. ACK 또는 submit에서 스레드가 종료되더라도 기록된 lease가 복구 근거다.
6. Orchestrator는 결과의 전달 순서와 무관하게 DB에 있는 필수 dependency 성공, 현재 revision과 승인 상태를 읽는다. 병렬 결과 경쟁은 업무 유일 키와 상태 CAS로 해결하고, 후속 job과 outbox를 한 번만 생성한다.

## Lease · 실패 분류

| 상황 | 상태와 동작 |
| --- | --- |
| 배치 직후 포화 또는 일시 DB 불가 | durable acceptance 이전이면 해당 offset을 보존하고 제한 재시도·알림 |
| 명령 주소/스키마 손상, 지원하지 않는 버전 | 원인과 원본 위치를 안전한 메타데이터로 남기고 DLT 발행 확인 후 ACK |
| 업무의 일시 오류 | `RETRY_WAIT` + `next_run_at`. due scheduler가 `READY`와 새 generation/eventId를 같은 트랜잭션으로 발행 |
| 로컬 작업 lease 만료 | 만료 여부를 원자적으로 확인해 회수. 이전 token의 heartbeat/완료는 거절 |
| 사람 작업 대기 | `AWAITING_INPUT`. 슬롯과 lease 해제, 재개 시 변경된 입력과 승인을 다시 확인 |
| 외부 효과 또는 비용 결과 불명 | `NEEDS_RECONCILIATION`. 외부 식별자와 요청 기록을 대조한 후 승인된 조치 |
| 최대 시도 소진 | `FAILED` + terminal event 및 DLT. 관리자 re-drive는 현재 DB 상태로 재검증 후 새 generation |
| 취소 | 대기·수락 상태는 현재 lease/generation을 무효화. 외부 요청 진행 중이면 대조가 끝날 때까지 결과 확정 보류 |

업무 retry는 논리 job ID를 유지한다. 원본 relay 재전송은 이벤트 ID도 유지한다. 업무 재배정은 generation을 증가시키고 새 이벤트 ID를 사용한다. `attempt`는 되돌리지 않으며, 재처리와 실패가 아닌 중단 뒤의 재개는 `max_attempts`를 늘린다. 이벤트가 다른 partition이나 순서로 도착해도 상태의 단조 전이와 현재 승인 조건을 확인한다.

초기 heartbeat 15~20초, lease 60초는 조정 가능한 시작값이다. P1에서 DB 지연과 executor 포화를 재현해 허용 지연을 정한다. worker 또는 relay가 생긴 효과를 잃지 않도록 파일은 attempt별 임시 경로에 쓴 뒤 checksum을 검사하고, 유효 token이 확보한 결과만 참조한다.

## 관측

브로커 lag와 별도로 `READY` 지연, 이미 ACK한 `RUNNING` 수와 oldest age, outbox pending age, lease 만료, 시도 횟수, 포화 시간, DLT 증가량, 미해결 외부 요청을 확인한다. 로그의 `traceId`, `eventId`, `jobId`, generation으로 상관 분석한다. 외부 토큰, 원문 전체, presigned URL 및 발행 세션 URL은 로그에 포함하지 않는다.
