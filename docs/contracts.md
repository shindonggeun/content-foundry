# 인터페이스와 데이터 계약

이 문서는 P0 · P1에서 고정할 계약과 후속 연결점을 정리한다. 전체 필드와 REST 경로는 [v3.0 기준 명세](architecture.md)의 데이터 모델, Kafka, REST 절을 따른다. 아래 신규 에러 코드와 SSE cursor 형식은 구현 전 검증할 설계안이다.

## PostgreSQL과 일관성

| 범위 | 테이블과 규칙 |
| --- | --- |
| 채널과 인증 | `channels`, `channel_connections`, 채널 멤버십. 읽기·쓰기·승인에서 동일한 범위 검사. 외부 토큰은 secret 참조로 저장 |
| 주제와 근거 | `topic_candidates`, `discovery_runs`, `discovery_signals`, `topics`, `research_sources`, `source_versions`, `claims`, `claim_versions`, `claim_sources`, `verification_runs`, `evidence_bundles`. 출처·주장·근거 묶음 버전은 불변 |
| 콘텐츠와 파일 | `contents`, `content_revisions`, `revision_claims`, `scenes`, `assets`, `scene_assets`, `renders`. 채널 FK와 `revision_no` 유일성, immutable object와 해시 |
| 업무 실행 | `jobs`, `job_dependencies`, `job_attempts`, `outbox_events`, `inbox_events`. 업무 idem key, consumer role + event ID, job + attempt 번호 유일성 |
| 승인과 운영 | `approvals`, `audit_log`, `provider_requests`, `budget_ledger`, `publications`, `analytics_daily`, `feedback_recommendations`, `correction_requests`. 승인 종류·범위·해시·행위자 기록 |

- API 멱등 요청의 범위는 채널·요청 종류·호출자와 키다. 인증 후 키와 정규화 요청 해시를 비교한다. 동일 해시의 재요청은 기존 응답을 반환하고 다른 해시는 충돌 처리한다. 업무 멱등 키는 채널·subject 종류와 ID·subject 버전·step·parameter hash로 별도 관리한다.
- UUID PK와 UTC `timestamptz`를 사용한다. 복합 FK로 채널 경계를 강제한다. `subject_type`별 필수 FK를 CHECK/복합 FK 조합으로 검증한다. 주제·콘텐츠가 생기기 전에는 채널 단위 discovery가 가능하다.
- `RETRY_WAIT` due 시각, `RUNNING` lease, 미전송 outbox를 인덱싱한다. Inbox와 이벤트 tombstone은 허용 재생 기간과 복구 여유를 기준으로 보존한다.
- Flyway가 스키마를 소유한다. P0에서 빈 DB 마이그레이션과 재시작을 검사한다. 기존 데이터가 생기면 이전 버전 DB의 복제본을 대상으로 마이그레이션과 구버전 호환을 검증한다.

## REST / SSE

| 작업 | v1 진입점 | 확인할 응답과 효과 |
| --- | --- | --- |
| 채널 관리 | `POST/GET /api/v1/channels` | 사용자 범위 내 생성·목록, 채널 ID 확정 |
| 작업 등록과 조사 진입 | `POST /api/v1/channels/{id}/discovery-runs`, `POST /api/v1/topics/{id}/research-jobs` | DB 커밋 후 202, job ID 및 상태 조회 경로. P1은 mock 경로 사용 |
| 작업 제어 | `GET /api/v1/jobs/{id}`, `POST /api/v1/jobs/{id}/retry`, `POST /api/v1/jobs/{id}/cancel` | 현재 상태, 시도 이력, 오류 코드. 권한과 전이 조건 충족 시 명령 접수 |
| 진행 조회 | `GET /api/v1/contents/{id}/events` | 승인된 채널에 이벤트 ID 및 revision을 스트리밍하고 최신 상태를 다시 읽을 수 있는 경로 제공 |
| 편집 및 승인 | `PATCH /api/v1/contents/{id}`, evidence/script/render/publish-approval 경로 | `If-Match` 또는 제출 해시로 현재 대상 대조, 새 revision과 승인 범위 기록 |
| 바이너리 및 게시 | assets upload/complete, render jobs/private-uploads 경로 | 채널과 해시 검사, 길고 비싼 작업은 202로 접수, private 기본 |

SSE는 콘텐츠 상태를 보여 주는 신호다. P1에서는 동일 스트림에서 재전송 가능한 애플리케이션 cursor를 설계하고 `Last-Event-ID`를 해석한다. 재생 구간을 벗어난 경우 클라이언트가 권한을 다시 검증받고 최신 snapshot과 새 cursor를 얻는다. snapshot과 cursor를 같은 일관된 읽기 경계에서 확보해 그 사이 변경을 놓치지 않게 한다. 인증 만료와 멤버십 변경 후 재접속 차단을 검증한다.

오류 본문은 `{code,message,traceId,details}`를 따른다. 409는 상태·버전·요청 키 충돌, 422는 형식상 유효하지만 도메인에서 처리할 수 없는 입력이다. 오류 코드 문자열과 세부 필드는 P0 OpenAPI에 고정한다.

| 제안 코드 | HTTP | 조건 |
| --- | --- | --- |
| `AUTHENTICATION_REQUIRED` | 401 | 유효 인증 없음 |
| `CHANNEL_ACCESS_DENIED` | 403 | 허용되지 않은 채널 작업 |
| `VALIDATION_FAILED` | 400/422 | 요청 형식 또는 업무 입력 불일치 |
| `VERSION_CONFLICT` / `APPROVAL_STALE` | 409 | 편집 버전 또는 승인 해시 불일치 |
| `IDEMPOTENCY_CONFLICT` | 409 | 같은 키와 다른 요청 해시 |
| `JOB_STATE_CONFLICT` | 409 | 현재 상태에서 허용되지 않는 retry/cancel |

채널 자원의 존재 자체가 노출되는 경로는 404로 통일할지 P0 계약 리뷰에서 결정한다. 응답과 목록, 객체 URL, SSE 재접속에서 같은 규칙을 적용한다.

## Kafka envelope

| 필드 | 규칙 |
| --- | --- |
| `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `traceId` | 전달 식별자·형식 버전·로그 추적. relay 재발송 시 식별자 유지 |
| `channelId`, `aggregateType`, `aggregateId`, `subjectVersion` | 소유권과 적용 버전 검증 |
| `topicId`, `contentId`, `revisionId` | 초기 채널 단위 작업에서는 null 허용, 미디어·발행은 revision 필수 |
| `jobId`, `dispatchGeneration`, `causationId` | 작업 이벤트에서 식별과 stale 거절. 최초 사건의 causation 표현은 스키마로 고정 |
| `payload` | 이벤트 유형별 JSON Schema. 파일은 object reference와 무결성 값으로 참조 |

기존 consumer가 읽을 수 있는 선택 필드 추가로 v1을 확장한다. 기존 필드의 의미, 키, 필수 여부 또는 데이터 형태가 바뀌는 경우 별도 버전 및 생산자·소비자 전환 계획을 작성한다. 계약 테스트에 대표 v1 fixture와 호환성 표를 둔다.
