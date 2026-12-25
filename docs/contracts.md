# 인터페이스와 데이터 계약

이 문서는 P0 · P1에서 고정할 계약과 후속 연결점을 정리한다. 전체 필드와 REST 경로는 [v4.0 기준 명세](architecture.md)의 데이터 모델, Kafka, REST 절을 따른다. [`contracts/openapi.yaml`](../contracts/openapi.yaml)에 있는 경로와 오류 코드는 그 파일이 정본이다. 아직 없는 경로(SSE와 `PATCH /contents`는 #22, 예산과 reconcile은 #23)는 이 문서를 따르다가 구현할 때 옮긴다. SSE cursor 형식은 구현 전 검증할 설계안이다.

## PostgreSQL과 일관성

| 범위 | 테이블과 규칙 |
| --- | --- |
| 채널과 인증 | `channels`, `channel_connections`, 채널 멤버십. 읽기·쓰기·승인에서 동일한 범위 검사. 외부 토큰은 secret 참조로 저장 |
| 주제와 근거 | `topic_candidates`, `discovery_runs`, `discovery_signals`, `topics`, `research_sources`, `source_versions`, `claims`, `claim_versions`, `claim_sources`, `verification_runs`, `evidence_bundles`. 출처·주장·근거 묶음 버전은 불변 |
| 콘텐츠와 파일 | `contents`, `content_revisions`, `revision_claims`, `scenes`, `assets`, `scene_assets`, `renders`. 채널 FK와 `revision_no` 유일성, immutable object와 해시 |
| 업무 실행 | `jobs`, `job_dependencies`, `job_attempts`, `outbox_events`, `inbox_events`. 업무 idem key, consumer role + event ID, job + attempt 번호 유일성 |
| 승인과 운영 | `approvals`, `audit_log`, `publications`, `analytics_daily`, `feedback_recommendations`, `correction_requests`. 승인 종류·범위·해시·행위자 기록 |
| 공급사와 예산 (P1) | `provider_accounts`, `provider_price_versions`, `quota_pools`, `quota_observations`, `provider_requests`, `budget_reservations`, `budget_ledger`. 계정·한도 종류·단위·기간별 한도 유일성, 요청 키와 원장 `event_key` 유일성, 원장은 추가만 허용 |
| 음성·자막·렌더 검수 (P3) | `voice_profiles`, `pronunciation_entries`, `narration_tracks`, `caption_tracks`, `render_recipes`, `visual_qa_runs`, `mcp_import_receipts`. 트랙과 recipe는 불변이며 입력 해시로 연결 |

- API 멱등 요청의 범위는 채널·요청 종류·호출자와 키다. 채널이 아직 없는 `POST /api/v1/channels`는 호출자·요청 종류와 키로 센다. 요청 해시는 메서드, 자원 ID를 포함한 실제 경로, 정규화한 본문을 묶어 만든다. 경로를 빼면 다른 작업에 보낸 재시도가 같은 요청으로 보인다. 인증 후 키와 요청 해시를 비교한다. 동일 해시의 재요청은 기존 응답을 반환하고 다른 해시는 충돌 처리한다. 업무 멱등 키는 채널·subject 종류와 ID·subject 버전·step·parameter hash로 별도 관리한다.
- UUID PK와 UTC `timestamptz`를 사용한다. 복합 FK로 채널 경계를 강제한다. `subject_type`별 필수 FK를 CHECK/복합 FK 조합으로 검증한다. 주제·콘텐츠가 생기기 전에는 채널 단위 discovery가 가능하다.
- `RETRY_WAIT` due 시각, `RUNNING` lease, 미전송 outbox를 인덱싱한다. Inbox와 이벤트 tombstone은 허용 재생 기간과 복구 여유를 기준으로 보존한다.
- 예산은 필요한 한도 행을 정해진 순서로 잠그고 예약·원장·공급사 요청을 한 트랜잭션에 커밋한 뒤, 트랜잭션 밖에서 제출한다. 제출하지 않은 것이 확인된 예약만 해제하고, 결과를 모르는 요청은 `NEEDS_RECONCILIATION`으로 두고 예약을 유지한다. 서로 다른 단위의 한도는 합산하지 않는다.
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
| 예산 조회와 정산 (P1) | `GET /api/v1/budgets`, `GET /api/v1/provider-accounts`, `POST /api/v1/provider-accounts/{id}/quota-observations`, `PUT /api/v1/quota-pools/{id}/policy`, `POST /api/v1/provider-requests/{id}/reconcile` | 예약·실사용·추정·불명을 구분하고 비밀 값은 제외. 정책 변경은 `If-Match`와 감사 기록, 정산은 영수증 기준으로 멱등 처리 |

SSE는 콘텐츠 상태를 보여 주는 신호다. P1에서는 동일 스트림에서 재전송 가능한 애플리케이션 cursor를 설계하고 `Last-Event-ID`를 해석한다. 재생 구간을 벗어난 경우 클라이언트가 권한을 다시 검증받고 최신 snapshot과 새 cursor를 얻는다. snapshot과 cursor를 같은 일관된 읽기 경계에서 확보해 그 사이 변경을 놓치지 않게 한다. 인증 만료와 멤버십 변경 후 재접속 차단을 검증한다.

오류 본문은 `{code,message,traceId,details}`를 따른다. 409는 상태·버전·요청 키 충돌, 422는 형식상 유효하지만 도메인에서 처리할 수 없는 입력이다. `details`는 항상 배열이고 항목은 `{path,reason}`이다. `traceId`는 서버가 만든다. 코드 문자열과 HTTP 상태는 `contracts/openapi.yaml`과 `ErrorCode`에 고정했고, 테스트가 둘이 같은지 확인한다. 모든 `POST`는 `Idempotency-Key`(8~128자)가 필요하다.

| 코드 | HTTP | 조건 |
| --- | --- | --- |
| `AUTHENTICATION_REQUIRED` | 401 | 유효 인증 없음 |
| `CHANNEL_ACCESS_DENIED` | 403 | 채널 멤버지만 그 행동의 권한이 없음. 채널 등록은 관리자가 아님 |
| `RESOURCE_NOT_FOUND` | 404 | 자원이 없거나, 호출자가 그 채널의 멤버가 아님 |
| `VALIDATION_FAILED` | 400 | 요청 형식 불일치 |
| `UNPROCESSABLE_REQUEST` | 422 | 형식은 맞지만 업무 규칙상 처리할 수 없는 입력. 이미 쓰는 채널 `slug` 포함 |
| `VERSION_CONFLICT` / `APPROVAL_STALE` | 409 | 편집 버전 또는 승인 해시 불일치 |
| `IDEMPOTENCY_CONFLICT` | 409 | 같은 키와 다른 요청 해시 |
| `JOB_STATE_CONFLICT` | 409 | 현재 상태에서 허용되지 않는 retry/cancel |
| `INTERNAL_ERROR` | 500 | 서버 오류. 원인은 본문에 적지 않음 |

멤버가 아닌 채널의 자원은 있든 없든 같은 본문의 404로 답한다. 목록에서는 빼고, 객체 URL과 SSE 재접속에도 같은 규칙을 적용한다([ADR-020](decisions.md)).

승인 요청의 `subjectHash`는 [검수 문서](editorial-review.md)의 "결합하는 대상" 전체를 묶은 해시다. 최종 영상은 revision·근거 묶음·recipe·출력 파일·권리·AI 공개 표시·공개 정보를, 공개는 최종 영상 승인·대상 채널·공개 정보·AI 공개 표시·일정을 묶는다. 출력 파일 해시만으로는 승인할 수 없다.

인증 방식은 #18에서 정한다. 기준 명세 13절은 HttpOnly 세션과 CSRF 방어를 요구한다. bearer 토큰을 쓰면 CSRF 방어는 필요 없지만 브라우저의 기본 `EventSource`가 `Authorization` 헤더를 보내지 못해 SSE 연결 방법을 따로 정해야 한다. 지금 `openapi.yaml`의 bearer 표기와 CSRF를 끈 설정은 임시다.

## Kafka envelope

| 필드 | 규칙 |
| --- | --- |
| `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `traceId` | 전달 식별자·형식 버전·로그 추적. relay 재발송 시 식별자 유지 |
| `channelId`, `aggregateType`, `aggregateId`, `subjectVersion` | 소유권과 적용 버전 검증. `subjectVersion`은 `jobs.subject_version`으로, 그 작업이나 승인이 대상으로 삼은 버전 |
| `topicId`, `contentId`, `revisionId` | 초기 채널 단위 작업에서는 null 허용, 미디어·발행은 revision 필수 |
| `jobId`, `dispatchGeneration`, `causationId` | 작업 이벤트에서 식별과 stale 거절. 최초 사건의 causation 표현은 스키마로 고정 |
| `payload` | 이벤트 유형별 JSON Schema. 파일은 object reference와 무결성 값으로 참조 |

기존 consumer가 읽을 수 있는 선택 필드 추가로 v1을 확장한다. 기존 필드의 의미, 키, 필수 여부 또는 데이터 형태가 바뀌는 경우 별도 버전 및 생산자·소비자 전환 계획을 작성한다. 대표 v1 fixture는 `contracts/fixtures/`에 두고 계약 테스트가 읽는다.

## 스키마 파일

`contracts/`의 스키마는 JSON Schema 2020-12이고 `schemaVersion`은 1이다. UUID는 소문자, 시각은 `Z`로 끝나는 UTC만 받는다. `format`은 검증기마다 동작이 달라 쓰지 않고 `pattern`으로 검사한다. `contracts/fixtures/`의 `<스키마>.valid.json`은 통과하고 `<스키마>.invalid.json`은 `expectedPath` 위치에서만 거절돼야 한다.

| 파일 | 스키마가 막는 것 | P1 이후 코드가 검사 |
| --- | --- | --- |
| `kafka/event-envelope-v1.schema.json` | 16개 키 누락, `jobId`와 `dispatchGeneration` 중 하나만 있음, `CONTENT`·`TOPIC`인데 해당 ID 없음, `revisionId`만 있고 `contentId` 없음 | `aggregateId`가 채널·주제·콘텐츠 ID와 같은지, 이벤트별 `payload`와 필수 ID, 세대와 버전이 현재 값인지 |
| `claim-pack.schema.json` | 정의하지 않은 필드, 개수와 길이 초과, 사용자 정보나 공백이 든 URL, 지지 근거 없는 `SUPPORTED`·`PARTIAL`, 반박 근거 없는 `CONTRADICTED` | 출처 버전이 실제로 있고 같은 채널인지, 주장 ID 중복, 근거가 주장을 뒷받침하는지(사람 검수), URL 접근 제한 |
| `asset-ref.schema.json` | 정해진 모양이 아닌 `objectKey`, `kind`에 맞지 않는 `mediaType`, 길이 없는 영상·음성, 공개 가능으로 표시한 모의 결과 | `objectKey`의 채널·에셋 ID가 본문과 같은지, 실제 파일의 해시·크기·유형이 적힌 값과 같은지 |
| `usage-receipt.schema.json` | 숫자형·음수·지수·뒤 0이 붙은 금액, 모르는 단위, 사용량 없는 `SETTLED`, 사용량이나 현금을 적은 `UNKNOWN`(모의 요청의 현금 0은 예외), 사용량이나 현금이 있는 `RELEASED`, 현금이 나간 모의 요청 | 같은 요청의 중복 정산, 예약한 단위·한도와의 대조, 예상 최대치 초과 |
| `timeline.schema.json` | 렌더 입력의 형식. 자막 프리셋은 선택 필드 `captionPresetId`로 고르고, 없으면 `default` | `workers/render`가 이미 검사: 시간 순서와 NFC(`validateTimeline`), 등록된 프리셋과 폰트인지, 폰트 해시, 자막 글자의 글리프, 안전 영역 |

봉투만 모르는 필드를 허용한다. 나머지는 닫힌 스키마라 필드를 더할 때 읽는 쪽을 먼저 배포한다. 달력에 없는 날짜(2월 31일 등)는 패턴으로 막지 못하므로 코드가 시각으로 바꿀 때 거절한다.

`captionPresetId`는 v1에 더한 선택 필드라 이 필드가 없는 기존 입력도 그대로 읽고, 글자가 폰트에 있고 안전 영역에 들어가면 전과 같은 모양으로 렌더한다. 이모지나 폭 없는 문자처럼 폰트에 없는 글자, 상자보다 긴 영문 단어는 전에는 대체 폰트나 넘친 글자로 렌더됐지만 이제 거절한다. 줄당 22자는 형식의 상한이고, 실제로 들어가는지는 고른 폰트와 크기로 배치를 재서 정한다. 폭을 넘는 줄은 띄어쓰기나 글자 사이에서 줄바꿈하며, 그래도 상자나 안전 영역을 벗어나면 렌더 전에 거절한다. 입력에는 프리셋 ID만 있으므로 렌더 결과에 프리셋 버전과 폰트 SHA-256을 남긴다.

영수증의 정산 중복 키는 #23에서 정한다. `requestKey`만으로 중복을 막으면 `UNKNOWN` 뒤에 온 `SETTLED`가 이미 처리한 영수증으로 버려져 예약이 풀리지 않는다.
