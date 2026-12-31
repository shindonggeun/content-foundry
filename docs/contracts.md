# 인터페이스와 데이터 계약

이 문서는 P0 · P1에서 고정할 계약과 후속 연결점을 정리한다. 전체 필드와 REST 경로는 [v4.0 기준 명세](architecture.md)의 데이터 모델, Kafka, REST 절을 따른다. [`contracts/openapi.yaml`](../contracts/openapi.yaml)에 있는 경로와 오류 코드는 그 파일이 정본이다.

## PostgreSQL과 일관성

| 범위 | 테이블과 규칙 |
| --- | --- |
| 채널과 인증 | `users`, `user_sessions`, `user_mfa`, `mfa_recovery_codes`, `auth_throttles`, `channels`, `channel_members`. 읽기·쓰기·승인에서 동일한 범위 검사. 세션 토큰과 복구 코드는 해시만, TOTP 비밀값은 암호화해서 저장 |
| YouTube 연결 | `channel_connections`. 콘텐츠 채널마다 한 행. refresh token은 암호문과 키의 지문만, 키는 설정에 둔다. `youtube_oauth_attempts`는 진행 중인 승인으로, `state`는 해시만 둔다. 같은 YouTube 채널은 토큰이 있는 연결 하나에만 붙는다 |
| 공급사 연결 | `provider_connections`. 공급사마다 한 행. 상태, 연결한 사용자, 마지막 갱신, 예약 작업 동의 시각만 둔다. 토큰은 DB가 아니라 [저장소 밖 파일](#chatgpt-연결)에 있다 |
| 소재 후보 | `topic_sources`, `topic_candidates`, `discovery_signals`, `discovery_runs`, `discovery_source_results`. (채널, 질문 해시), (채널, 실행 날짜), (채널, 출처, 항목 해시)의 유일성. 신호는 추가만 한다. 규칙은 [소재 후보와 오늘의 소재](#소재-후보와-오늘의-소재)에 있다 |
| 주제와 근거 | `topics`, `claim_packs`, `claim_pack_claims`, `claim_pack_evidence`, `claim_pack_sources`, `claim_source_origins`, `claim_evidence_reviews`, `claim_evidence_assets`, `claim_pack_seals`, `research_runs`(V42, [ADR-092](decisions.md)). 조사 회차 하나가 근거 묶음이고 봉인한 뒤 불변. 조사 실행은 끝난 뒤 불변. 원문의 버전은 아래 검색과 원문 읽기의 `web_page_versions`. 규칙은 [주장·근거 조사 회차 저장](claim-evidence-store.md)에 있다 |
| 콘텐츠와 파일 | `contents`, `content_revisions`, `content_revision_sources`, `revision_claim_sets`, `revision_claims`, `scenes`, `assets`, `scene_assets`, `scene_regenerations`(V40, [ADR-088](decisions.md)), `renders`. 채널 FK와 `revision_no` 유일성, immutable object와 해시. 출처는 revision마다 하나이고 추가만 허용 |
| 음악과 효과음 | `audio_tracks`, `audio_track_rights`, `sound_plans`, `sound_plan_items`. 네 테이블 모두 추가만 허용하고 커밋된 계획에는 항목을 더할 수 없음. 파일 하나에 등록 하나, 복합 FK로 다른 채널의 파일·증빙·등록을 막음 |
| 대화 | `conversations`, `conversation_messages`, `text_provider_pauses`. 대화마다 진행 중인 답변은 하나이고, 보낸 글과 끝난 답변은 바꾸거나 지울 수 없다. 규칙은 [GPT 대화](#gpt-대화)에 있다 |
| 검색과 원문 읽기 | `web_searches`, `web_search_results`, `web_page_versions`, `web_page_reads`. 네 테이블 모두 추가만 허용. 답변에 묶이고 복합 FK로 다른 채널의 답변과 원문을 막음. 규칙은 [검색과 원문 읽기](#검색과-원문-읽기)에 있다 |
| 업무 실행 | `idempotent_requests`, `jobs`, `job_dependencies`, `job_attempts`, `outbox_events`, `inbox_events`. 요청 멱등 범위, 업무 키, consumer role + event ID, job + attempt 번호 유일성 |
| 승인과 운영 | `approvals`, `audit_log`, `publications`, `analytics_daily`, `feedback_recommendations`, `correction_requests`. 승인 종류·범위·해시·행위자 기록. 승인은 대상마다 순번이 있고, 대본 승인과 revision을 다루는 작업은 복합 FK로 같은 채널의 revision을, 근거 승인은 같은 채널의 주제와 봉인한 조사 회차를, 최종 영상 승인은 같은 채널의 완성본을 가리킴 |
| 공급사와 예산 (P1) | `provider_accounts`, `provider_price_versions`, `quota_pools`, `quota_observations`, `provider_requests`, `budget_reservations`, `budget_ledger`. 계정·한도 종류·단위·기간별 한도 유일성, 요청 키와 원장 `event_key` 유일성, 작업 하나에 열린 요청 하나, 원장은 추가만 허용. 명세와 다른 열은 [ADR-059](decisions.md) |
| 알림 (P3) | `notifications`, `notification_reads`, `notification_mutes`, `notification_quiet_hours`, `push_subscriptions`, `push_deliveries`. `event_id`와 구독 주소의 유일성, 알림·구독마다 전송 하나. 알림은 90일 뒤 읽음, 전송 행과 함께 삭제 |
| 음성·자막·렌더 검수 (P3) | `pronunciation_dictionaries`, `narration_lines`, `narration_tracks`, `narration_track_lines`(V32, [ADR-073](decisions.md)). 네 테이블 모두 추가만 허용하고 트랙은 입력 해시로 하나. 음색은 테이블이 아니라 코드의 음색 표에 있고, 자막 시각은 저장하지 않고 줄 음성의 길이로 계산한다. `render_recipes`, `visual_qa_runs`, `mcp_import_receipts`는 뒤의 단계에서 만들고 recipe는 불변이며 입력 해시로 연결 |
| 자동 제작 정지 관리 | `GET/POST /api/v1/admin/production-pauses` | 관리자만. 활성 범위 조회와 범위별 정지·재개. 변경은 사유·CSRF·멱등 키가 필요함. 규칙은 아래 [자동 제작 정지 관리자 API](#자동-제작-정지-관리자-api) |
| 채널 제작 설정 | `channel_production_settings`. (채널, version) PK의 추가 전용 행. 가장 큰 version이 현재 값이고 모든 채널이 version 1을 기본값으로 가짐. 제작 기록은 복합 FK로 그때의 버전을 가리킴 |

- API 멱등 요청의 범위는 채널·요청 종류·호출자와 키이고 `idempotent_requests`에 저장한다. 요청 종류는 `openapi.yaml`의 `operationId`다. 채널이 아직 없는 `POST /api/v1/channels`는 호출자·요청 종류와 키로 센다. 해시 규칙과 처리 순서는 아래 [요청 멱등 처리](#요청-멱등-처리)를 따른다.
- 업무 멱등 키는 `jobs`의 (채널, subject 종류, subject ID, subject 버전, step, parameter hash) 유일 제약이다. `subject_type`은 작업이 다루는 대상(`CHANNEL`, `TOPIC`, `REVISION`. 소재 수집은 `CHANNEL`, 조사는 `TOPIC`, 줄 음성은 `REVISION`)이고 이벤트 봉투의 `aggregateType`은 전달 순서를 묶는 단위라 서로 다른 값이다. parameter hash는 `jobs.input`의 (이름, 값) 쌍을 이름순으로 이어 요청 해시와 같은 `길이:값` 모양으로 만든 SHA-256이다.
- `REVISION` 작업의 `subject_version`은 `revision_no`이고 `jobs.input`에는 대본 승인의 ID(`scriptApprovalId`)가 들어간다. 같은 revision을 다시 승인하면 업무 키가 달라져, 승인이 무효가 돼 막힌 작업과 겹치지 않고 새로 만들 수 있다.
- `TOPIC` 작업의 `subject_version`은 접수할 때 가장 최근 조사 회차이고 조사한 적이 없으면 0이다. `jobs.topic_id`는 복합 FK로 같은 채널의 주제를 가리킨다. 0 회차가 있을 수 있어 봉인한 회차를 가리키지는 않는다. 조사 작업(`TOPIC_RESEARCH`)은 `jobs.input`에 멱등 기록의 ID(`requestId`)를 넣어 같은 회차에서 다시 접수할 수 있고, 주제마다 끝나지 않은 작업을 하나로 막는 것은 부분 유일 인덱스(`jobs_open_topic_research_key`)다.
- 사람이 접수한 발굴 실행은 겹치는지 판단할 값이 없어 요청 하나를 실행 하나로 센다. 그래서 `jobs.input`에 멱등 기록의 ID(`requestId`)를 넣는다. 다른 멱등 키로 보내면 다른 실행이고, 동시에 진행하는 수는 제한하지 않는다. 같은 항목을 여러 번 읽어도 신호는 하나다. 예약 실행은 `scheduledDate`(채널 시간대의 날짜)를 넣어 하루에 하나만 생긴다.
- `outbox_events`는 환경 이름이 빠진 `topic_suffix`를 저장하고 실제 토픽 이름은 relay가 붙인다. 복원한 DB가 다른 환경의 토픽으로 발행하지 않게 하기 위해서다.
- UUID PK와 UTC `timestamptz`를 사용한다. 복합 FK로 채널 경계를 강제한다. `subject_type`별 필수 FK를 CHECK/복합 FK 조합으로 검증한다. 주제·콘텐츠가 생기기 전에는 채널 단위 discovery가 가능하다.
- `contents.version`은 콘텐츠 행을 바꿀 때마다 1씩 오르고 `If-Match`와 `VERSION_CONFLICT`가 비교하는 값이다. `revision_no`는 내용의 순번이고 승인과 작업의 `subject_version`이 된다. 승인처럼 내용을 바꾸지 않는 변경은 `version`만 올린다([ADR-036](decisions.md)).
- `content_revisions`와 `scenes`는 추가만 한다. revision을 만든 트랜잭션이 장면을 1부터 `scene_count`까지 모두 넣어야 커밋된다. 두 테이블에 컬럼을 더하는 migration은 기존 행을 `DEFAULT`로만 채울 수 있다. `UPDATE`는 트리거가 막는다.
- `RETRY_WAIT` due 시각, `RUNNING` lease, 미전송 outbox를 인덱싱한다. Inbox와 이벤트 tombstone은 허용 재생 기간과 복구 여유를 기준으로 보존한다.
- 예산은 공급사 계정 행을 잠그고 필요한 한도를 모두 확인한 뒤, 예약·원장·공급사 요청을 한 트랜잭션에 커밋한다. 제출 직전에 제출 표시를 따로 커밋하고 트랜잭션 밖에서 보낸다. 제출하지 않은 것이 확인된 예약만 해제하고, 결과를 모르는 요청은 `NEEDS_RECONCILIATION`으로 두고 예약을 유지한다. 서로 다른 단위의 한도는 합산하지 않는다.
- Flyway가 스키마를 소유한다. P0에서 빈 DB 마이그레이션과 재시작을 검사한다. 기존 데이터가 생기면 이전 버전 DB의 복제본을 대상으로 마이그레이션과 구버전 호환을 검증한다.

### 요청 멱등 처리

- 요청 해시 v1은 `idem-v1`, 메서드, 경로, 본문 필드의 (이름, 값) 쌍을 순서대로 넣고 값마다 길이를 붙인 SHA-256이다. 각 값은 `길이:값` 모양으로 구분자 없이 잇는다. 길이는 UTF-16 코드 단위이고, 이어 붙인 문자열을 UTF-8 바이트로 바꿔 해시한다. 경로는 받은 URI가 아니라 검증한 ID로 다시 만들고 쿼리는 넣지 않는다. 경로를 빼면 다른 작업에 보낸 재시도가 같은 요청으로 보인다.
- 필드는 JSON Pointer 이름순으로 넣는다. 값은 다듬지 않고 받은 그대로, 정수는 10진 문자열로 넣는다. 값이 없는 선택 필드는 보내지 않은 것과 같다. [대본 승인](#대본-승인)의 `lastDecisionId`와 [1차 확인의 접수](#1차-확인의-접수)의 `lastScriptDecisionId`만 `null`이 생략과 다르고, 해시에는 글자 `null`로 넣는다. 모르는 필드와 중복 키는 해시를 만들기 전에 400이다. 키 이름이 1,000바이트를 넘거나 값, 키, 괄호를 합쳐 10,000개를 넘는 본문도 같다. 그래서 키 순서와 공백, escape만 다른 본문은 같은 요청이다.
- `If-Match`를 함께 받는 `POST`([답변을 초안으로 저장](#답변을-초안으로-저장), [제작 계획 미리보기](#제작-계획-미리보기))는 기대 버전을 `If-Match`라는 이름의 필드로 해시에 넣는다. `draft`가 있을 때만 검증한 대본의 내용 해시를 `contentHash` 필드로 추가한다. 필드 순서가 달라도 같은 요청이고, 같은 키로 편집 내용을 바꾸면 409다. 같은 키를 다른 버전에 다시 쓰면 지난 응답이 아니라 409 `IDEMPOTENCY_CONFLICT`를 받는다.
- 쓰기가 없는 `POST`(템플릿 미리보기)는 `Idempotency-Key`를 받지 않는다. 값이 URL과 접근 로그에 남지 않게 본문으로 받을 뿐이다. ChatGPT 로그인의 시작과 마치기, YouTube 연결의 시작도 받지 않는다. 이유는 [ChatGPT 연결](#chatgpt-연결)과 [YouTube 연결](#youtube-연결)에 있다.
- 검사 순서는 401, 403(CSRF), 400(형식), 404·403(멤버십·역할·관리자), 멱등 기록, 422(업무 규칙), 쓰기다. 권한을 먼저 보므로 권한이 회수된 뒤의 재요청은 저장된 응답을 받지 못한다.
- 파일 본문 올리기, 답변 가져오기, 콘텐츠 편집, 대본 초안 저장(`/drafts`)은 예외로 404·403을 본문의 400보다 먼저 확인한다. 본문을 받는 동안 동시 처리 자리를 잡으므로, 권한이 없는 요청이 자리를 차지하지 못하게 한다. 경로의 ID와 헤더가 틀린 400은 그대로 먼저다.
- [자동 제작 정지 변경](#자동-제작-정지-관리자-api)은 인증과 CSRF 확인 뒤 관리자 여부를 헤더·본문 검증보다 먼저 확인한다. 트랜잭션에서 세션과 관리자 권한을 다시 읽은 뒤 조회와 쓰기를 진행한다.
- 멱등 기록은 업무 쓰기보다 먼저 같은 트랜잭션에 넣는다. 같은 키의 요청은 앞의 트랜잭션이 끝날 때까지 기다렸다가 저장된 응답이나 409를 받고, 앞의 트랜잭션이 롤백되면 첫 요청이 된다. 10초 안에 끝나지 않으면 롤백하고 500이며, 같은 키로 다시 보낼 수 있다.
- 성공한 응답의 상태, `Location`, 본문만 저장하고 재요청에 그대로 돌려준다. 오류는 저장하지 않으므로 고쳐서 같은 키로 다시 보낼 수 있다. 응답을 받지 못한 요청은 같은 키로 다시 보내 결과를 확인한다.

### 콘텐츠 내용 해시

`content_revisions.content_hash`는 저장한 글자 그대로 만든 `content-v1` 해시다. 요청 해시와 같은 `길이:값` 모양의 SHA-256이고, 아래 값을 이 순서로 넣는다.

1. `content-v1`, `title`, 제목, `scenes`, 장면 수
2. 장면마다 순서대로 `durationMs`, 목표 길이, `narration`, 내레이션, `caption`, 자막
3. 값이 있을 때만 `imagePrompt`와 그 값, `videoPrompt`와 그 값

- ID, `revision_no`, 시각, 작성자, 출처는 넣지 않는다. 다른 콘텐츠라도 내용이 같으면 해시가 같고, 장면 하나나 장면 순서만 바뀌어도 달라진다.
- 값을 정규화하지 않는다. 대신 NFC가 아니거나 공백만 있는 값, 제어 문자(줄바꿈 제외, 제목은 줄바꿈도), 보이지 않는 태그 문자와 방향 제어 문자를 거절한다.
- 선택 필드를 더할 때는 값이 있을 때만 뒤에 넣어 기존 해시를 유지한다. 필수 필드를 더하거나 순서를 바꾸면 `content-v2`로 올린다.
- 승인의 `subjectHash`는 이 해시를 묶은 다른 값이다. 아래 [대본 승인](#대본-승인)에 있다.

### 콘텐츠 편집

`PATCH /api/v1/contents/{id}`는 제목과 장면 전체를 받아 새 revision으로 저장한다. 바꾼 필드만 보내지 않는다. 대화나 프롬프트 없이 일반 글이나 Markdown을 붙여넣을 때도 화면에서 제목과 장면 전체를 확인한 뒤 이 경로를 쓴다. 서버는 제목이나 길이를 추정하지 않는다. 기존 장면을 유지하려면 함께 보내야 한다. 새 revision의 `source`는 null이다.

- `If-Match`는 필수다. 조회가 준 강한 `ETag` 하나만 받고, 없거나 형식이 다르면 400, 버전이 지났으면 409 `VERSION_CONFLICT`다. 응답은 저장한 뒤의 콘텐츠와 새 `ETag`다.
- `Idempotency-Key`는 받지 않는다. 응답을 잃고 같은 `If-Match`로 다시 보내면 이미 저장됐을 때 `VERSION_CONFLICT`를 받는다. 이때 콘텐츠를 다시 읽어 확인한다.
- 글자와 길이의 규칙은 저장할 때와 같고 400으로 답한다. 보이지 않는 유니코드 태그 문자와 방향 제어 문자도 거절한다. 검수하는 사람이 보지 못한 글자가 승인되어 공급사와 자막으로 나가지 않게 하기 위해서다. 승인 메모도 같다. `details`의 `path`는 `/scenes/0/caption`처럼 틀린 장면을 가리킨다. 필드의 종류가 틀리면 그것만 먼저 답하고, 장면 수가 틀리면 장면마다의 이유는 적지 않는다. 모르는 필드의 이름이 100자를 넘거나 제어 문자, 보이지 않는 글자, 짝 없는 surrogate가 있으면 이름 대신 그 필드가 든 객체의 위치를 적는다. 본문 자체의 위치는 빈 문자열이다.
- 본문은 1MiB까지이고 60초 안에 모두 와야 한다. 한글로 가득 채운 60장면이 약 1,000,000바이트다. 한 서버에서 답변 가져오기와 대본 초안 저장(`/drafts`)을 합쳐 동시에 네 요청까지 받는다. 넘으면 409 `CONTENT_STATE_CONFLICT`이고 `message`로 구분한다.

### 답변을 초안으로 저장

사람이 고른 답변을 출처로 콘텐츠의 새 revision을 저장한다. #215에서 [ADR-067](decisions.md)의 JSON 추출 방식에 편집한 대본을 제출하는 방식을 추가했다. 편집한 경우에는 ADR-067의 원문 일치 규칙을 적용하지 않는다. 출처는 편집의 바탕이 된 답변을 가리킨다. 원본 메시지는 고치지 않는다.

| 진입점 | 초안 입력 | 저장하는 것 |
| --- | --- | --- |
| `POST /api/v1/conversations/{id}/drafts` | `draft`에 편집한 `ContentEdit` 객체 | 확인한 제목과 장면 전체 |
| `POST /api/v1/conversations/{id}/drafts` | `draft` 생략 시 답변에서 찾은 `script-draft.schema.json`의 객체 하나. `PATCH`의 본문과 같은 모양 | 제목과 장면 전체 |
| `POST /api/v1/conversations/{id}/scene-drafts` | 같은 스키마의 `$defs/scene` 객체 하나 | 현재 revision에서 `sceneId` 장면만 통째로 바꾼 전체. 제목과 다른 장면은 저장된 글자 그대로 |

- 일반 글·Markdown 답변은 `draft`에 화면에서 확인한 제목과 장면 전체를 보낸다. 원문에서 객체를 찾거나 생략한 장면을 합치지 않는다. 출처로 쓸 원문이 비었으면 422(`/answer`)다. `draft`가 null이거나 필수 값·길이 등이 틀리면 400이고 `/draft`, `/draft/title`, `/draft/scenes/0/caption`처럼 고칠 위치를 알린다. 오류가 나도 원문의 JSON으로 대신 저장하지 않는다.
- `/drafts`는 [콘텐츠 편집](#콘텐츠-편집)과 같은 본문 크기·시간·동시 요청 제한을 쓴다. `/scene-drafts`는 64KiB까지이고 `draft`를 받지 않는다.
- 두 경로 모두 `messageId`와 `contentId`가 필수이고, 장면 하나면 `sceneId`가 더 있다. `If-Match`에는 저장할 콘텐츠의 `ETag`를 보낸다. 대화가 콘텐츠에 연결돼 있으면 그 콘텐츠에만, 연결되지 않은 대화는 같은 채널의 어느 콘텐츠에나 저장한다. 그 밖의 콘텐츠는 422(`/contentId`)이고, 다른 채널의 콘텐츠는 없는 콘텐츠와 구분하지 않는다. 버전과 상태의 409보다 먼저 본다. 저장해도 대화의 연결은 바꾸지 않는다.
- 새 revision이면 201, 현재 revision과 내용이 같으면 200이다. 같은 내용이면 출처와 승인도 유지한다. 본문의 `version`을 큰따옴표로 감싸면 다음 `If-Match`다. 응답을 잃으면 같은 키와 같은 `If-Match`로 본문을 그대로 다시 보내 처음의 응답을 받는다.
- `draft`를 생략할 때 답변 글에서 객체를 찾는 규칙은 가져오기의 `JSON`과 같다. 찾지 못했거나 모양이나 글자가 틀리면 422다. `path`는 찾지 못했으면 `/answer`, 찾은 객체 안이면 `/answer/scenes/2/caption`처럼 답변 속의 위치다. 요청 본문의 위치가 아니다. 객체의 맨 위에 이름을 옮길 수 없는 모르는 필드가 있을 때도 `/answer`다. 이름의 규칙은 [콘텐츠 편집](#콘텐츠-편집)과 같다.
- 두 방식 모두 글자를 다듬거나 정규화하지 않고 편집과 같은 규칙을 적용한다.
- 답변을 아직 받는 중이면 409 `ANSWER_IN_PROGRESS`다. 120초 넘게 저장이 없는 답변은 멈춘 것으로 보고 먼저 `INTERRUPTED`로 끝낸 뒤 판단한다. 끊긴 답변도 온전한 객체가 있거나 남은 글을 바탕으로 편집한 대본을 보내면 저장한다. 사용자 메시지나 다른 대화의 메시지를 고르면 422(`/messageId`)다.
- `sceneId`는 revision마다 새로 만든다. 그래서 지난 revision을 보고 고른 장면은 자리가 같아도 저장하지 않는다. `If-Match`도 지났으면 409 `VERSION_CONFLICT`이고, `If-Match`만 새로 받고 지난 장면을 고르면 422(`/sceneId`)다. 장면의 필드는 합치지 않는다. 답변에 프롬프트가 없으면 새 장면에도 없다.
- 권한은 저장하기 직전에도 확인한다. 같은 키의 앞 요청이나 콘텐츠의 잠금을 기다리는 사이 역할이 내려갔거나 채널에서 빠졌으면 저장하지 않는다. 응답은 403이나 404이고, 그 사이 콘텐츠도 바뀌어 먼저 거절됐으면 그 409나 422다. 앞 요청이 이미 저장했으면 같은 키의 요청은 그 응답을 받는다.
- 공급사를 부르지 않고 작업과 승인을 만들지 않는다. 콘텐츠의 상태는 [콘텐츠 상태](#콘텐츠-상태)의 "새 revision이나 바뀐 주장 연결을 저장하면"을 따르므로 앞으로 가지 않는다.

**출처**: revision 조회의 `source`가 그 revision을 만든 답변이다. 대화, 메시지, 질문의 템플릿 버전, 공급사와 모델(가져온 답변이면 `importedFrom`), 장면 하나만 바꿨으면 그 `sceneSeq`가 있다. 저장할 때 `content_revision_sources`에 한 번 옮겨 적고 고치지 않는다. 메시지가 그 대화와 채널의 것인지는 복합 FK가 확인한다. 직접 편집한 revision은 `null`이다. 내용 해시와 승인 해시에는 넣지 않는다.

**차이**: `GET /api/v1/contents/{id}/revisions/{no}/diff?from={no}`는 같은 콘텐츠의 두 revision을 자리(`seq`)로 견준다. 자리마다 `UNCHANGED`, `CHANGED`, `ADDED`, `REMOVED`와 바뀐 필드, 양쪽의 `sceneId`를 준다. 글은 담지 않으므로 revision 조회로 읽는다. 장면을 끼워 넣으면 자리가 밀려 그 뒤의 장면도 바뀐 것으로 나온다. 한 콘텐츠의 revision은 갈라지지 않고 한 줄로 이어지므로, `sceneSeq`가 있는 revision은 그 자리만 앞 revision과 다르다. 장면에 붙는 정보는 `scenes`의 컬럼이 아니라 장면을 가리키는 테이블에 둔다.

### 주장 연결

`GET`·`PUT /api/v1/revisions/{id}/claim-links`는 대본의 문구를 [조사 회차](#조사-결과-조회)의 주장에 잇는다([ADR-077](decisions.md)). 조회는 채널의 모든 멤버, 저장은 `EDITOR`부터다. 문구는 제목과 장면마다의 내레이션, 자막이다.

```json
{"researchRevision": 3, "entries": [
  {"target": "TITLE", "noClaimReason": "QUESTION"},
  {"target": "NARRATION", "sceneSeq": 1, "claimId": "…", "claimVersion": 1}
]}
```

- 항목 하나는 문구에 주장 하나를 잇거나(`claimId`, `claimVersion`), 사실 주장이 아니라고 적는다(`noClaimReason`. `OPINION`, `QUESTION`, `ASSUMPTION`, `ANALOGY`, `DIRECTION`). 한 문구에 주장은 10개까지다.
- `PUT`은 전체를 바꾼다. 보내지 않은 문구는 미연결이 되고 빈 목록은 모두 지운다. 본문은 64KiB까지라 주장 600개쯤이 한도다.
- **한 번 연결한 대본은 연결을 모두 지워도 근거 승인이 계속 필요하고, 연결하기 전으로 되돌릴 수 없다.** 묶음은 지워지지 않고 0건으로 남으며 편집한 새 revision에도 이어진다. 연결한 적이 없는 revision에 빈 목록을 보내면 아무것도 쓰지 않고 `setNo`가 null인 200이다.
- `If-Match`에는 화면이 보여 준 연결과 함께 받은 `contentVersion`을 `"5"`처럼 보낸다. 묶음보다 먼저 읽은 콘텐츠의 버전이다. **콘텐츠만 다시 읽어 얻은 버전을 보내지 않는다.** 그 사이 다른 사람이 저장한 연결을 모르고 덮어쓴다. 409 `VERSION_CONFLICT`를 받으면 연결을 다시 읽는다.
- 나머지 규칙은 [콘텐츠 편집](#콘텐츠-편집)과 같고 `Idempotency-Key`는 받지 않는다. 현재 revision이 아니면 버전이 맞아도 409 `VERSION_CONFLICT`다. 응답은 저장한 뒤의 조회와 같은 본문이고 `ETag`는 그 `contentVersion`이다.
- 조사한 적 없는 주제의 대본에는 저장할 수 없다. 저장할 수 없는 연결은 422이고 버전보다 먼저 본다. 이 주제에 없는 회차는 `/researchRevision`, 그 회차에 없는 주장이나 다른 `version`, 없는 장면, 겹친 표시는 `/entries/{index}`다. 앞의 100개까지 답한다.
- 바뀐 연결을 저장하면 revision은 그대로지만 승인 해시가 바뀌어 [대본 승인](#대본-승인)이 무효가 된다. 상태는 새 revision을 저장할 때와 같은 [표](#콘텐츠-상태)를 따르고 `contents.version`이 1 오른다. 지금 연결과 같으면 순서가 달라도 아무것도 쓰지 않아 버전과 승인이 그대로다.
- 권한은 콘텐츠를 잠근 뒤 다시 확인한다. 보관한 콘텐츠나 채널에서 연결을 바꾸면 409 `CONTENT_STATE_CONFLICT`이고, 지금 연결과 같으면 쓰는 것이 없어 200이다. 작업, 이벤트, 승인을 만들지 않는다. 감사와 제작 기록은 `REVISION_CLAIMS_SAVED`다.
- **저장은 운영자가 `CLAIM_LINKS_SAVE_ENABLED`를 켠 환경에서만 받는다.** 기본값은 꺼짐이고, 꺼져 있으면 404와 403 다음에 409 `CONTENT_STATE_CONFLICT`를 답한다. 상태 때문에 난 409와는 `message`로 구분한다. 조회와, 편집할 때 앞 revision의 연결을 잇는 것은 그대로 된다. 켜는 조건은 [연결 저장 켜기와 끄기](claim-evidence-store.md#연결-저장-켜기와-끄기)에 있다.

조회는 문구마다 `UNLINKED`(미연결), `NO_CLAIM`(사유), `LINKED`(주장들)를 답한다. 지난 revision도 읽고, 저장한 적이 없는 revision은 200이고 모두 `UNLINKED`다.

- 문구에는 `claimIds`만 있다. `claims`에 이은 주장이 한 번씩, 고정한 회차에 저장된 순서로 있고 문장, 범위, 유형과 `checkedAt`에 계산한 `verificationStatus`를 담는다. 근거를 승인할 때와 같은 판정이라, 회차를 저장한 뒤 원문이 교체되면 조사 결과 조회에서 `SUPPORTED`인 주장도 `STALE`이다. 같은 묶음도 만료나 교체로 다음 조회부터 달라진다.
- 그래서 조회에는 `ETag`가 없고 버전은 본문의 `contentVersion`으로 받는다.
- 묶음은 회차 하나를 고정하고 최근 회차인지는 보지 않는다. `researchRevision`보다 `latestResearchRevision`이 크면 이 연결로는 근거를 승인할 수 없다. 서버는 연결을 새 회차로 옮기지 않는다. 화면이 같은 `entries`를 새 `researchRevision`으로 다시 보낸다. 새 회차에 없거나 `version`이 바뀐 주장은 422로 알 수 있다.
- revision 조회의 `claimLinks`는 묶음이 없으면 null, 있으면 `{setNo, researchRevision, evidenceApprovalId}`다. `evidenceApprovalId`는 `scriptSubjectHash`에 넣은 값이고, null이면 [근거 승인](#근거-승인)이 먼저 필요하므로 화면은 대본을 승인하게 하지 않는다. 고정한 회차가 최근이 아니면 새 회차로 다시 이은 뒤에 승인한다.
- 화면은 `claimLinks`가 null이 아니면 연결과 미연결 문구를 읽어 보여 주기 전에는 승인 버튼을 열지 않는다. 보여 준 연결의 `setNo`가 `claimLinks.setNo`와 다르면 둘 다 다시 읽는다. 제목과 장면은 바뀌지 않지만 `scriptSubjectHash`와 `claimLinks`는 바뀌므로 revision을 번호로 캐시하지 말고 승인하기 직전에 다시 읽는다. 응답에 `claimLinks` 필드가 없으면 이전 API의 응답이므로 연결이 없다고 보지 않는다.

### 대본 검수 요청

대본을 다 쓴 사람이 현재 revision의 검수를 요청하면 콘텐츠가 `AWAITING_SCRIPT_REVIEW`로 간다. 이 상태가 되어야 [대본을 승인](#대본-승인)하거나 반려하고 [1차 확인](#1차-확인의-접수)을 할 수 있다. 승인이 아니므로 `approvals`에 아무것도 넣지 않는다.

`POST /api/v1/revisions/{revisionId}/script-review-requests`는 `Idempotency-Key`와 본문 `{subjectVersion, subjectHash}`를 받는다. 대본 결정과 같이 revision 조회가 준 `revisionNo`와 `scriptSubjectHash`다. 답은 200 `{contentId, revisionId, state, version}`이다. 거절은 아래 순서로 본다.

1. 형식이 틀리면 400, 없는 revision과 비회원은 404, `EDITOR` 미만은 403이다.
2. 같은 `Idempotency-Key`를 다른 요청에 썼으면 409 `IDEMPOTENCY_CONFLICT`다. 같은 요청이면 처음의 200을 그대로 답한다. 그 뒤 상태가 바뀌었을 수 있어 화면은 콘텐츠를 다시 읽는다.
3. 콘텐츠를 잠그고 권한을 다시 확인한 뒤 현재 revision, 버전, 해시를 비교한다. 하나라도 다르면 409 `APPROVAL_STALE`이다. 주장 연결이 있는 대본은 읽은 뒤 근거 승인이 바뀌어도 해시가 달라진다.
4. 검수를 지났거나 끝난 콘텐츠면 409 `CONTENT_STATE_CONFLICT`다. 검수를 지난 대본은 요청하지 않고 [다시 결정](#고치지-않은-대본의-재승인)한다.
5. 콘텐츠나 채널을 보관했으면 409 `CONTENT_STATE_CONFLICT`다. 이미 검수를 기다리는 콘텐츠도 같다.

- `DRAFT`, `RESEARCH_READY`, `CLAIMS_VERIFIED`, `SCRIPT_READY` 어디서든 한 번에 옮긴다. `contents.version`이 1 오르고 감사와 제작 기록에 `SCRIPT_REVIEW_REQUESTED`가 남는다. 손으로 쓴 대본은 `DRAFT`에, 고치거나 반려한 대본은 `SCRIPT_READY`에 있다. 중간 상태를 거쳐 적지 않는 것은 하지 않은 근거 조사를 했다고 남기지 않기 위해서다.
- 이미 `AWAITING_SCRIPT_REVIEW`면 새 키로 보내도 아무것도 쓰지 않고 지금 값을 답한다. 동시에 온 두 요청도 상태와 기록을 한 번만 바꾼다.
- 근거 승인이나 음성 설정이 갖춰졌는지는 보지 않는다. `AWAITING_SCRIPT_REVIEW`는 근거를 확인했다는 뜻이 아니다. 주장 연결이 있는 대본은 승인할 때 근거 승인이 유효해야 한다. 연결이 없는 대본은 승인할 때도 근거를 보지 않으므로 검수하는 사람이 사실 여부를 확인한다. 1차 확인은 연결과 관계없이 주제의 근거 승인을 요구하지만, 대본의 문장이 그 근거에 있는지는 보지 않는다([ADR-091](decisions.md)).
- 반려해도 revision과 해시는 그대로라, 고치지 않고 다시 요청하면 해시로는 반려하기 전에 화면을 연 검수자를 가려내지 못한다. 승인할 때 검수하며 본 마지막 결정(`lastDecisionId`)을 함께 보내면, 그 뒤에 새 결정이 있을 때 409 `APPROVAL_STALE`로 막는다. 이 값을 보내지 않는 화면의 승인과 1차 확인에서 함께 하는 대본 승인은 아직 막지 못한다. 화면은 결정하기 전에 [승인 이력](#대본-승인)을 다시 읽어 마지막 반려와 메모를 보여 준다.
- 거절하거나 실패한 요청은 상태, 감사, 멱등 기록을 남기지 않으므로 같은 키로 다시 보낼 수 있다.

### 대본 승인

대본 승인은 revision 하나에 내린 결정이다([ADR-058](decisions.md)). 결정은 고치지 않고 쌓이며, revision마다 순번(`decision_no`)이 1부터 오른다.

승인 해시는 revision에 [주장 연결 묶음](claim-evidence-store.md#대본-문구와의-연결)이 있는지에 따라 다르다. revision 조회의 `scriptSubjectHash`가 지금의 값이다. 아래 이름과 값을 이 순서로 넣은 SHA-256이고 값마다 `길이:값` 모양으로 잇는다. 연결은 [주장 연결](#주장-연결)로 저장한다. 해시가 바뀌면 저장된 승인은 무효가 되고, 이미 검수를 지난 콘텐츠는 상태를 되돌리지 않고 [고치지 않은 대본의 재승인](#고치지-않은-대본의-재승인)으로 결정한다.

| 연결 묶음 | 해시에 넣는 값 |
| --- | --- |
| 없음 | `approval-script-v1`, `revisionId`, revision ID, `contentHash`, 내용 해시 |
| 있음 | `approval-script-v3`, `revisionId`, revision ID, `contentHash`, 내용 해시, `claimSetNo`, 묶음 번호, `claimLinksHash`, 연결의 해시, `evidenceApprovalId`, 유효한 [근거 승인](#근거-승인)의 ID. 유효한 근거 승인이 없으면 마지막 이름과 값을 함께 뺀다 |

지금 유효한 승인은 아래를 모두 만족하는 것 하나다. 콘텐츠의 상태는 보지 않는다.

1. 콘텐츠의 현재 revision에 내린 마지막 결정이다. 순번으로 정하고 시각은 쓰지 않는다.
2. 그 결정이 `APPROVE`다.
3. 저장된 해시가 지금 계산한 해시와 같다.
4. 연결 묶음이 있으면 그 묶음이 고정한 조사 회차의 근거 승인이 지금 유효하다.

- 검수한 사람은 revision 조회가 준 `revisionNo`와 `scriptSubjectHash`를 `subjectVersion`과 `subjectHash`로 보낸다. 서버는 콘텐츠를 잠근 뒤 현재 revision, 버전, 해시를 비교하고 하나라도 다르면 409 `APPROVAL_STALE`이다. 연결 묶음이 있는데 유효한 근거 승인이 없으면 해시가 같아도 승인은 409 `APPROVAL_STALE`이고 반려는 받는다. 그다음 상태가 `AWAITING_SCRIPT_REVIEW`가 아니고 아래의 재승인도 할 수 없으면 409 `CONTENT_STATE_CONFLICT`다.
- 검수할 때 본 제작 설정의 `version`을 `productionSettingsVersion`으로 함께 보낼 수 있다. 보내면 승인과 반려, 콘텐츠 상태에 관계없이 해시와 근거 승인 다음에 비교하고, 지금 설정과 다르면 409 `APPROVAL_STALE`이다. 비교, 음성 조건, 승인에 고정하는 값은 한 번 읽은 설정을 쓴다. 보내지 않은 요청의 멱등 해시는 이 필드가 생기기 전과 같다.
- 검수하면서 본 그 revision의 마지막 결정을 `lastDecisionId`로 함께 보낸다. 조회의 `items` 첫 항목의 `approvalId`이고, 결정이 없었으면 `null`이다. 화면에 보인 값을 보내고, 보내기 직전에 새로 읽은 값으로 채우지 않는다. 그러면 못 본 반려를 본 것으로 보낸다. 근거 승인과 달리 생략은 `null`이 아니므로 언제나 보낸다. 제작 설정의 버전 다음, 콘텐츠 상태보다 먼저 비교한다([ADR-091](decisions.md)).

  | 보낸 값 | `APPROVE` |
  | --- | --- |
  | 보내지 않음 | 비교하지 않는다. 값을 모르는 화면을 위한 것이고, 멱등 해시가 이 필드가 생기기 전과 같다 |
  | `null` | 결정이 하나라도 있으면 409 `APPROVAL_STALE` |
  | ID | 지금의 마지막 결정과 다르면 409 `APPROVAL_STALE`. 다른 revision의 결정이나 없는 ID도 같다 |

  `null`과 생략은 다른 요청이라 멱등 해시도 다르다. `REJECT`는 비교하지 않고 받는다.
- 승인은 그때의 제작 설정과 채널 시간대를 함께 고정한다. `APPROVE`인데 지금 설정의 [음성 방식](#채널-제작-설정)이 `APP_SPEECH`이고 등록된 음색이 없으면 422이고 `path`는 `revisionId`다([ADR-080](decisions.md)). 위의 409를 모두 본 뒤에 본다. 결정, 상태, 감사, 멱등 기록이 모두 남지 않으므로 설정을 고친 뒤 같은 `Idempotency-Key`로 다시 보낼 수 있다. `SCENE_VIDEO`면 음색 없이 승인하고, 반려는 음성 방식을 보지 않는다.
- 음성 방식이 생기기 전(V36 전)의 승인도 그대로 유효하다. 적힌 방식이 없으면 그 승인에 적힌 음색으로 읽으며, 음색이 있으면 `APP_SPEECH`, 없으면 `SCENE_VIDEO`다. 승인한 뒤 설정을 바꿔도 승인의 방식은 바뀌지 않는다.
- 승인은 `ASSETS_PENDING`, 반려는 `SCRIPT_READY`로 옮기고 `contents.version`을 1 올린다. 결정, 상태, 감사 기록은 한 트랜잭션이다. 메모는 결정에만 남고 감사와 제작 기록에는 넣지 않는다.
- 새 revision을 저장하면 이전 승인은 무효다. 승인받은 내용으로 되돌려도 새 revision이라 다시 검수한다. 같은 내용을 다시 저장하면 revision이 생기지 않아 승인이 유지된다.
- 승인이 필요한 첫 작업은 줄 음성 작업이다([줄 음성 작업 접수](#줄-음성-작업-접수)). 승인이 필요한 작업을 만드는 쪽은 같은 트랜잭션에서 콘텐츠를 잠그고 유효한 승인과 콘텐츠의 상태를 확인한 뒤 그 승인 ID를 작업에 적는다. DB는 승인 ID가 같은 revision의 결정인지만 보고 반려인지는 보지 않는다.
- 작업을 만든 뒤에도 승인은 무효가 될 수 있다. worker는 명령을 수락할 때 같은 판정을 다시 하고, 작업에 적힌 승인이 지금 유효한 승인이 아니면 실행하지 않고 `BLOCKED`로 둔다([수락 판정](workflow-design.md#수락-판정)). 수락한 뒤의 변경은 막지 않으므로, 외부에 요청을 보내는 작업은 보내기 직전에 한 번 더 확인해야 한다.
- 유효한 승인을 거두는 요청은 없다. 승인한 뒤에는 새 revision을 저장하거나, 연결이 바뀌거나, 연결한 회차의 근거 승인이 무효가 되어야 무효가 된다. 근거 때문에 무효가 돼도 콘텐츠의 상태는 그대로이고, 연결한 회차의 근거가 다시 승인되기 전에는 대본을 승인할 수 없다. 이유별로 할 일은 [근거 승인이 끝난 뒤](claim-evidence-store.md#근거-승인이-끝난-뒤)에 있다. 승인을 다른 승인으로 바꾸는 것은 음성이 달라졌을 때만 된다.
- 같은 `Idempotency-Key`로 다시 보낸 승인은 처음의 201을 그대로 답한다. 지금도 유효한지는 조회의 `effectiveApprovalId`로 본다.
- `GET /api/v1/revisions/{id}/script-approvals`는 마지막 결정부터 100개, 지금 유효한 승인의 ID, 지금 다시 검수할 수 있는지(`reapproval`)를 한 시점의 값으로 준다. 결정한 사람은 응답에 없다.

#### 고치지 않은 대본의 재승인

검수를 지난 대본을 글자를 고치지 않고 같은 revision으로 다시 결정한다([ADR-080](decisions.md)). 첫 검수와 같은 경로, 권한, 검사를 쓰고 새 상태를 만들지 않는다. 음성을 바꾼 때만이 아니라, 근거 승인이 무효가 되는 것처럼 유효한 대본 승인이 없어진 콘텐츠도 이 길로 다시 승인한다. 근거 승인이 끝난 대본은 [연결한 회차의 근거](claim-evidence-store.md#근거-승인이-끝난-뒤)를 다시 승인한 뒤에 받는다.

| 콘텐츠 상태 | 유효한 승인 | `APPROVE` | `REJECT` | `reapproval.reason` |
| --- | --- | --- | --- | --- |
| `ASSETS_PENDING`, `RENDER_READY`, `RENDERING`, `REVIEW_REQUIRED`, `APPROVED` | 없음 | `ASSETS_PENDING` | `SCRIPT_READY` | `NO_EFFECTIVE_APPROVAL` |
| 위와 같음 | 있고 음성이 다름 | `ASSETS_PENDING` | 409 | `VOICE_CHANGED` |
| 위와 같음 | 있고 음성도 같음 | 409 | 409 | `reapproval`이 `null` |
| 그 밖의 상태(`AWAITING_SCRIPT_REVIEW` 제외) | 관계없음 | 409 | 409 | `reapproval`이 `null` |

- 음성은 승인에 고정한 [음성 방식](#채널-제작-설정)과 지금 설정의 방식을 견준다. 음색은 둘 다 `APP_SPEECH`일 때만 견준다. 제작 설정을 적지 않던 때의 승인은 다른 것으로 본다. 자막 프리셋처럼 목소리와 관계없는 설정은 바뀌어도 다시 승인하지 않는다.
- 이때의 `APPROVE`에는 `productionSettingsVersion`이 반드시 있어야 한다. 없으면 409 `CONTENT_STATE_CONFLICT`다. 재승인을 모르는 화면이나 두 번 누른 승인이 앞의 승인을 바꾸지 않게 한다. `REJECT`에는 없어도 되고, 보냈으면 똑같이 비교한다.
- `reapproval`은 지금 다시 결정할 수 있을 때만 있고 결정과 같은 함수로 판정한다. `voiceSource`와 `voiceId`는 다시 승인하면 고정될 음성이고 `productionSettingsVersion`은 그 설정의 버전이다. 화면은 이 음성을 보여 준 뒤 그 버전을 그대로 보낸다. `problem`은 지금 `APPROVE`를 받지 못하는 이유다. 주장 연결이 있는데 유효한 근거 승인이 없으면 409 `APPROVAL_STALE`이고, 그 설정으로 음성을 얻을 수 없으면 422다. 근거를 먼저 본다. 지난 revision과 보관한 콘텐츠는 `null`이다. 호출자의 역할은 보지 않으므로 화면이 권한을 따로 확인한다. 보관한 채널은 결정할 때 409로 막는다.
- 결정은 `decision_no`를 하나 올려 쌓는다. 해시는 앞의 승인과 같을 수 있고 제작 설정은 새로 고정한다. 콘텐츠의 `version`이 1 오르고, 감사와 제작 기록의 종류는 승인이면 `SCRIPT_REAPPROVED`, 반려면 `SCRIPT_REJECTED`다. 감사에는 까닭(`reapprovalReason`)도 남는다.
- 새 승인은 ID가 달라 앞의 승인으로 만든 작업은 이어지지 않는다. 아직 시작하지 않은 작업은 [수락할 때](workflow-design.md#수락-판정) `BLOCKED`가 되고 시도를 쓰지 않는다. 유효한 승인이 없어지면 다시 승인하기 전에도 같다. 앞 작업을 기다리는 작업은 `WAITING_DEPENDENCY`로 남는다. 실행 중인 줄 음성은 외부에 보내기 직전에 멈춘다. `NEEDS_RECONCILIATION`인 작업과 비용 예약은 그대로 두고 `OWNER`가 대조한다. 끝나지 않은 앞의 작업은 취소할 때까지 이 revision의 작업 수([콘텐츠 진행 스트림](#콘텐츠-진행-스트림))에 들어가고 보관도 막는다.
- 동시에 온 재승인은 하나만 받는다. 늦은 쪽은 콘텐츠를 잠근 뒤 앞의 승인과 음성이 같은 것을 보고 409가 된다. 승인이 설정을 읽은 뒤에 저장된 설정은 그 승인에 섞이지 않고, 음성이 다르면 `reapproval`이 다시 나타난다.

### 제작 계획 미리보기

`POST /api/v1/revisions/{revisionId}/generation-plans`는 대본 승인 뒤에 두 안의 예상 사용량을 비교한다(#46). 세션과 CSRF 토큰, 승인 후 다시 조회한 **콘텐츠**의 강한 ETag 하나를 `If-Match`로, 새 `Idempotency-Key`를 보낸다. 본문은 보내지 않는다.

1. revision에서 채널을 찾는다. 없는 revision과 비회원은 404, EDITOR 미만은 403이다. 콘텐츠를 잠근 뒤 역할과 버전을 다시 확인한다. 승인 전의 버전이면 409 `VERSION_CONFLICT`다.
2. 현재 revision과 [유효한 대본 승인](#대본-승인)을 대조한다. 이전 revision이거나 승인 또는 승인 시점의 제작 설정 스냅샷이 없으면 409 `APPROVAL_STALE`이다. 보관한 콘텐츠나 `ASSETS_PENDING` 이외의 상태는 409 `CONTENT_STATE_CONFLICT`다.
3. 채널·호출자·`previewGenerationPlans` 범위로 멱등 응답만 기록한다. 위 검사를 통과한 재요청은 같은 키로 처음 결과를 받는다. 다른 요청에 같은 키를 쓰면 409 `IDEMPOTENCY_CONFLICT`다. 잔액이나 가격을 새로 확인할 때는 새 키를 쓴다. 재조회가 기존 만료를 연장하지 않는다.

200 응답의 `plans`는 [기존 계산 규칙](generation-plan-preview.md)에 따라 AI 영상 포함안과 이미지 중심안 순이다. 영상 프롬프트가 있는 장면은 3~15초 범위에서 밀리초를 정수 초로 올림한다. 범위를 벗어나거나 영상 후보가 없으면 영상 포함안을 거절한다. 이미지 중심안은 장면마다 한 장이다. 내레이션의 유니코드 코드 포인트 수를 음성 글자 수로 쓴다. 줄 음성의 예약은 읽는 문구가 서로 다른 줄마다 따로 하고 발음 사전을 적용한 글자 수를 쓰므로, 이 값은 상한이 아니라 어림값이다. 영상과 이미지의 예상 차감량은 서로 다른 계정의 USD 크레딧이며 더하지 않는다. 계정·한도 ID, 원래 잔액, 대본 원문은 응답에 넣지 않는다.

- `selectedMode`는 승인 시점의 `productionModePriority`에 있는 첫 충족안이다. 두 안 중 하나가 가능해도 목록 밖이면 선택하지 않는다. 선택할 안이 없으면 null이다.
- 충족안만 [기존 해시](generation-plan-identity.md)인 `planHash`와 `expiresAt`을 받는다. 만료는 관련 한도 종료와 잔액 관측 후 24시간 중 가장 이른 순간이다. 거절한 안은 둘 다 null이며 `refusal`로 사유를 보낸다. 예를 들어 관측 누락은 `OBSERVATION_MISSING`, 잔액 부족은 `EXHAUSTED`다.
- 서버의 `foundry.generation-preview` 아래에 `video-pool-id`, `image-pool-id`, `speech-pool-id`와 각 용도의 `video-price-id`, `image-price-id`, `speech-price-id`를 지정한다. `usd-per-video-second`와 `usd-per-image`는 해당 가격 버전에 대응하는 예상 최대 차감량이다. 실제 현금 단가를 크레딧으로 변환하지 않는다. 사용하는 한도나 최대 차감량이 없으면 `CONFIGURATION_MISSING`이다. 지정한 가격 행이 현재 유효한 현금 무료 행과 일치하지 않으면 `PRICE_UNAVAILABLE`이다. 영상은 GOOGLE·VIDEO·USD, 이미지는 OPENAI·IMAGE·USD, 음성은 GOOGLE·SPEECH·CHARACTERS를 확인한다.
- 미리보기 해시는 제작 승인이나 예약 증명이 아니다. 장면별 도구와 선택 버전은 제작 승인 단계에서 추가로 고정해야 한다. 실행 시점의 승인·단가·잔액 재검사와 일괄 예약, 실제 제작은 이 요청에서 하지 않는다. 유료 호출과 다른 공급사로의 전환도 없다.

### 1차 확인의 접수

`GET /api/v1/contents/{contentId}/first-review`가 주제, 근거, 대본, 제작의 버전과 해시, 지금 유효한 승인, 제작 설정, 완성본을 만들 수 없는 이유(`problems`)를 준다. `topic`의 `title`과 `brief`는 주제의 해시가 묶은 글이다. `scenes`는 해시에 든 장면 영상이다. `willGenerate`만 해시에 없다. 화면이 재생해 준 영상과 `assetId`가 다르거나 들려준 줄 계획과 `narrationTrackId`가 다르면 다시 보여 준다. 화면은 이 값을 사람에게 보여 준 뒤 그대로 `POST /api/v1/contents/{contentId}/first-approvals`에 보낸다. 접수하기 직전에 다시 읽어 채우면 보지 않은 내용을 승인하게 된다. 설계는 [1차 확인의 접수](first-approval-production-plan.md#1차-확인의-접수)에 있다.

- 조회는 채널의 멤버면 할 수 있다. 접수는 근거와 대본을 모두 승인할 수 있는 역할만 할 수 있다.
- `currentProduction`은 가장 새 제작이다. `valid`는 접수한 네 승인이 지금도 유효한지이고 합성이 보는 판정과 같다. 접수한 뒤 근거의 승인이 새 것으로 바뀌면 `false`다. 주장을 연결하지 않은 대본이면 이때 네 대상의 `approvalId`가 모두 있을 수 있다. 근거의 유효한 승인이 없으면 조회가 409라 지금 제작도 주지 않는다. `valid`여도 콘텐츠가 `ASSETS_PENDING`으로 돌아갔으면 다시 접수할 때 앞의 완성본을 쓰지 않고 새로 만든다. `APP_SPEECH`에서 새 음성을 확인하면 앞 제작이 `valid`여도 새로 만들고, 이때 `production.approvalId`는 null이다.
- `currentProduction.scenes`는 그 제작에서 앱이 만드는 장면의 진행이다. 영상을 연결해 만들지 않는 장면은 없다. 단계(`IMAGE`, `VIDEO`)마다 마지막 작업의 `jobId`, `status`, `lastErrorCode`가 있고, 다시 접수해 새 작업이 생기면 `jobId`가 바뀐다. `regenerated`는 공급사가 실패로 끝내 그 장면을 스스로 한 번 다시 만들었다는 뜻이다. 이 진행은 `FIRST_REVIEW_GENERATE`를 끈 환경에서도, `valid`가 `false`여도 보인다. 이유 코드는 [장면 작업](first-approval-production-plan.md#장면-작업)에 있다.
- `acceptanceEnabled`가 `false`면 접수를 켜지 않은 환경이고, 새 합성 작업이 필요한 접수는 받지 않는다. `true`인데 접수가 409 `JOB_STATE_CONFLICT`면 제작을 정지한 것이다.
- `productionHash`는 음성 방식, 자막 모양, 장면마다 연결한 영상과 목소리 확인을 묶는다. 음성 방식이 `APP_SPEECH`면 줄 계획(트랙)도 묶는다. 음성이 빠진 줄이 있는 동안에는 묶지 않아, 그때 본 해시로 나중에 생긴 음성을 승인할 수 없다. 하나라도 바뀌면 409 `APPROVAL_STALE`이고 다시 조회한다.
- 유효한 승인은 새로 적지 않는다. 대본이 검수를 기다리거나 승인이 무효가 됐으면 `productionSettingsVersion`의 설정으로 함께 승인한다. 근거는 `approveEvidence`로 먼저 승인한다.
- `lastScriptDecisionId`는 현재 대본의 마지막 결정이고, 접수의 선택 필드로 그대로 보낸다. 대본을 함께 승인할 때 지금의 마지막 결정과 다르면 409 `APPROVAL_STALE`이다. 반려한 대본을 고치지 않고 다시 요청하면 해시가 같아, 못 본 반려는 이 값으로만 막는다. 화면은 `null`도 빼지 않고 보낸다. 보내지 않으면 비교하지 않는다. 승인할 때 비교하므로 아래의 `problems`와 접수 꺼짐보다 뒤에 본다. 조회의 `script.approvalId`가 없는데 이 값이 있으면 반려했거나 무효가 된 승인이다. 화면은 `listScriptApprovals`의 첫 항목을 함께 보여 주고, 그 ID가 이 값과 다르면 다시 읽는다. 유효한 대본 승인을 그대로 묶거나 이미 접수한 제작을 답할 때도 비교하지 않는다. 이 필드를 보내는 화면은 이 API보다 나중에 배포한다.
- `APP_SPEECH`면 대본도 먼저 승인하고 줄 음성을 만들어야 한다. 유효한 대본 승인이 없거나, 그 승인과 지금 발음 사전으로 계획한 트랙이 없으면 제작 전체의 문제(`sceneNo`가 null)다. 줄 음성이 없거나, 사전 때문에 읽을 수 없는 줄이 있거나, 연결한 영상이 음성보다 짧으면 그 장면의 문제다. 조회는 트랙을 저장하지 않는다. 장면 영상의 목소리는 쓰지 않으므로 `voiceChecked`를 보지 않는다.
- 접수한 뒤에 발음 사전을 고쳐도 그 제작은 확인한 음성으로 완성된다. 새 음성을 확인해 다시 접수하면 새 제작이다.
- `scenes[].willGenerate`가 `true`인 장면은 연결한 영상이 없어, 접수하면 [앱이 그림과 영상을 만든다](first-approval-production-plan.md#장면-작업의-접수). `FIRST_REVIEW_GENERATE`를 [켠 환경](infra-integration.md#장면-작업-켜기와-끄기)의 `APP_SPEECH` 제작만이고, 화면은 접수하기 전에 이것을 알린다. 만들 문구가 비었거나 음성이 정한 길이가 15초를 넘으면 `problems`에 그 장면의 이유가 있다. 켜지 않은 환경에서는 연결한 영상이 없는 장면이 지금처럼 `problems`에 든다. 시험용 공급사만 쓴다.
- 만들 장면이 있는 접수의 `jobStatus`는 `WAITING_DEPENDENCY`다. 새로 만들 장면이 있는데 쓸 수 있는 계정, 가격, 한도가 없으면 422이고 `path`는 `/providerAccount`다. 그 공급사를 정지했으면 409 `JOB_STATE_CONFLICT`다.
- 합성이 기다리는 장면 작업이 취소되거나 실패해 멈췄으면 다시 접수한다. 같은 제작을 답하고, 만들지 못한 장면만 새로 만든다. 다음 둘은 새로 만들지 않는다.
  - 결과를 모르는 작업(`NEEDS_RECONCILIATION`)과 결과를 아직 받을 수 있는 실패는 지금 상태를 202로 답한다. `OWNER`가 요청을 확인하고 그 작업을 [다시 내야](workflow-design.md#사람이-하는-재처리) 이어진다. 받을 수 있는 실패인지는 답에 없으므로, 다시 접수해도 영상을 만들지 못한 장면의 `jobId`가 그대로면 이 경우다.
  - 취소한 작업이 보낸 요청의 결과를 모르거나, 만든 파일을 쓸 수 없거나, 실행 중에 취소한 작업의 앞 lease가 끝나지 않은(최대 60초) 장면은 422의 `/scenes/{장면 번호}`로 답한다. 마지막 것은 잠시 뒤 다시 보내면 된다. 그 장면에 영상을 연결하면 새 제작으로 접수할 수 있다.
- 거절은 멱등 충돌, 보관, 콘텐츠 상태, 대상 비교, `problems`, 접수를 켜지 않은 환경, 새로 만들 수 없는 장면, 제작 정지, 만들 장면의 계정 순서로 본다. 합성할 worker를 [켜지 않은 환경](infra-integration.md#합성-작업-켜기와-끄기)의 접수도 제작 정지처럼 409 `JOB_STATE_CONFLICT`다. 보관한 채널이나 콘텐츠는 409 `CONTENT_STATE_CONFLICT`다. 거절하면 승인, 제작, 작업, 멱등 기록이 모두 남지 않아 고친 뒤 같은 `Idempotency-Key`로 다시 보낼 수 있다.
- 답은 202이고 `productionId`, `productionNo`, `finished`, `jobId`, `jobStatus`다. `finished`면 완성본이 있으므로 `jobStatus`로 진행을 판단하지 않는다. 새 키로 다시 보내도 유효한 제작이 합성 중이거나 완성됐으면 그 제작을 답한다.

### 2차 확인의 조회

`GET /api/v1/contents/{contentId}/final-review`가 지금 제작의 완성본(`video`), 최종 영상 승인이 묶을 해시, 승인할 수 없는 이유(`problems`)를 준다. 채널의 멤버면 보관한 콘텐츠도 볼 수 있다. `lastDecision`은 그 완성본에 마지막으로 내린 결정이고 없으면 null이다. 아무것도 쓰지 않는다. 승인과 반려는 [2차 확인의 접수](#2차-확인의-접수)가 받는다. 묶는 값과 막는 조건을 이렇게 정한 까닭은 [ADR-095](decisions.md)에 있다.

- `video`는 가장 최근 제작의 완성본이다. 아직 완성하지 않았거나 그 뒤에 대본을 고쳤으면 null이다. 이때 `lastDecision`도 null이고 `problems`도 비어 있다.
- `state`가 `REVIEW_REQUIRED`가 아니면 `problems`가 비어 있어도 승인할 수 없다. 완성한 뒤 장면 영상을 바꾸거나 대본을 다시 결정하면 앞 상태로 돌아가 있다.
- 화면은 `/api/v1/assets/{assetId}/content`로 재생한다. 재생해 준 파일이 `video.assetId`와 다르면 다시 보여 준다.
- 제작이 묶은 네 승인이 지금도 유효한지 함께 본다. 하나라도 끝났으면 `problems`에 이유가 있고, 이때 승인은 422가 아니라 409 `APPROVAL_STALE`이다.
- `reason`에는 사람이 할 일이 있고, 같은 문제라도 할 일은 `state`에 따라 다르다. 화면은 문장을 바꾸지 않고 보인다.

`subjectHash`는 요청 해시와 같은 `길이:값` 모양의 SHA-256이고, 아래 값을 이 순서로 넣는다. 값이 있을 때만 뒤에 더하는 것 말고 규칙을 바꾸면 `approval-final-video-v2`로 올린다.

1. `approval-final-video-v1`, `renderId`, 완성본 ID, `productionId`, 제작 ID, `revisionId`, revision ID, `contentHash`, 내용 해시
2. `outputSha256`, 완성본 파일의 SHA-256, `timelineSha256`, 렌더에 넣은 타임라인의 SHA-256
3. 합성에 소리 계획을 썼을 때만 `soundPlanId`와 렌더 기록에 적힌 그 값
4. 그 계획을 지금 공개해도 될 때만 `rightsRecordIds`, 기록의 수, 권리 기록의 ID. 음원마다 마지막 기록 하나이고, 음악 다음에 효과음을 시작하는 순서로 넣으며 같은 음원은 처음 것만 넣는다. 계획에 든 음원이 없으면 수가 0이다

그래서 소리의 권리를 다시 확인하면 해시가 바뀌고 앞의 승인은 끝난다. 계획을 공개할 수 없는 동안의 해시는 3번까지다. 그 화면을 보고 보낸 결정은 권리가 풀린 뒤에는 해시가 달라 받지 않으므로 다시 조회한다. 장면 영상과 앱 음성의 권리는 해시에 없다. 앱 음성의 줄 계획은 제작의 승인이, 음성 파일은 타임라인의 SHA-256이 묶는다.

`problems`의 `reason`은 화면에 그대로 보이는 문장이다. 지금 장면에 쓸 영상이 아니라 렌더 기록의 `inputs`에 적힌 파일, 곧 완성본에 실제로 든 파일을 본다. 읽을 때마다 그 파일의 지금 값으로 다시 판정하므로 저장해 두고 쓰지 않는다.

| 막는 것 | `sceneNo` |
| --- | --- |
| 완성본에 든 파일을 읽을 수 없거나, 모의 파일이거나, `rightsStatus`가 `CLEARED`가 아님 | 그 파일을 쓰는 장면마다 하나. 지금 어느 장면에도 없으면 null |
| 완성본에 든 영상과 지금 장면에 쓸 영상이 다름. 영상이 없는 장면이 있어도 같다 | null |
| 렌더 기록의 `inputs`가 없거나 비었거나, 파일의 ID로 읽을 수 없는 것이 하나라도 있음 | null |
| 모의 파일이 들어간 완성본 | null |
| 소리 계획에 든 음악이나 효과음의 권리를 확인하지 않았거나, 기한이 지났거나, 공개할 수 없다고 적혀 있음. 음원마다 하나이고 문장에 음원의 이름이 있다 | null |
| 렌더 기록의 `soundPlanId`로 이 revision의 소리 계획을 찾을 수 없음. 값이 null이거나 ID의 모양이 아니거나 다른 채널, 다른 콘텐츠의 계획이어도 같다. 확인한 앱 음성도 그 계획의 음원도 아닌 소리 파일이 든 것도 같다 | null |
| 제작이 묶은 대본 승인이 지금 유효하지 않아 어떤 음성을 썼는지 확인할 수 없음 | null |
| `APP_SPEECH` 제작의 줄 음성이 [상업 이용 판정](speech-caption-timing.md#상업-이용-판정)을 통과하지 못함. 가짜 음성, 상업 이용이 안 되는 요금제, 권리 미확인 가운데 하나다 | 그 줄의 장면. 장면마다 같은 까닭은 한 번 |
| 1차 확인에서 확인한 줄 음성이 완성본에 빠져 있음 | null |
| 대본 승인은 유효한데 제작이 묶은 주제, 근거, 제작의 승인이 유효하지 않음. 주제를 보류하거나 반려한 것도 같다 | null |

장면에 쓸 영상은 합성과 똑같이 정한다. 연결한 영상이 먼저고, 앱 음성을 쓰는 제작의 연결하지 않은 장면은 [앱이 만든 영상](first-approval-production-plan.md#앱이-만든-장면-영상)이다. 만든 영상도 모의와 권리를 똑같이 본다. 지금은 모의 영상만 만들 수 있어 그 장면에 실제 영상을 연결하라고 알린다. 영상이 바뀌었다는 이유가 나오면 지금 어느 장면에도 없는 파일의 이유는 따로 나오지 않는다. 어차피 다시 만들어야 하기 때문이다. 앱 음성은 제작을 확인할 때의 줄 계획으로 본다. 완성한 뒤 발음 사전을 고쳐도 바뀌지 않는다([ADR-094](decisions.md)). 앞의 표에서 이유가 나온 음성과 소리는 파일의 권리로 한 번 더 알리지 않는다. 음악과 효과음의 권리는 `assets.rights_status`가 아니라 소리의 권리 기록이 정본이다. 소리의 기한은 지금을 기준으로 본다. 예약한 공개 시각까지 유효한지는 공개하는 단계가 그 시각으로 다시 본다.

가져온 장면 영상은 `REVIEW_REQUIRED`로 시작하고 `CLEARED`로 적는 기능이 아직 없다. 그래서 지금은 실제 영상으로 만든 완성본에 언제나 `problems`가 있고 승인할 수 없다. 반려는 할 수 있다. 앱 음성도 고를 수 있는 음색이 가짜뿐이고 권리를 확인하는 기능이 없다. 그래서 이유는 장면 영상의 목소리로 바꾸라고만 안내한다.

### 2차 확인의 접수

`POST /api/v1/renders/{renderId}/approvals`가 완성본 하나의 승인이나 반려를 받는다. `REVIEWER` 이상만 할 수 있다. 화면은 조회가 준 `video.renderId`를 경로에, `video.productionNo`를 `subjectVersion`에, `video.subjectHash`와 `lastDecision.approvalId`(결정이 없으면 null)를 그대로 본문에 넣는다. 보내기 직전에 다시 읽어 채우면 보지 않은 내용을 승인하게 된다. `lastDecisionId`는 언제나 보낸다. 대본 승인과 달리 빠뜨리면 400이고, 승인과 반려를 모두 비교한다. `Idempotency-Key`가 필요하고 답은 201과 저장한 결정이다.

| 결정 | 콘텐츠의 상태 | 다음에 할 일 |
| --- | --- | --- |
| `APPROVE` | `REVIEW_REQUIRED` → `APPROVED` | 비공개 업로드(아직 없음) |
| `REJECT` | `REVIEW_REQUIRED` → `ASSETS_PENDING` | 장면 영상이나 대본을 고치고 1차 확인부터 다시 한다 |

1. 완성본의 채널에서 역할을 본다. 없는 완성본과 비회원은 404, `REVIEWER` 미만은 403이다. 멱등 기록은 채널과 호출자마다 따로다.
2. 멱등 기록, 콘텐츠, 주제 순서로 잠근 뒤 역할을 다시 보고 아래를 모두 다시 읽어 판정한다. 같은 키의 재전송은 역할만 다시 보고 처음 답을 준다.
3. 보관했거나 `REVIEW_REQUIRED`가 아니면 409 `CONTENT_STATE_CONFLICT`다.
4. 지금 제작의 완성본이 아니거나, `subjectVersion`, `subjectHash`, `lastDecisionId`가 지금과 다르면 409 `APPROVAL_STALE`이다.
5. 승인일 때만, 제작이 묶은 네 승인 가운데 하나라도 유효하지 않으면 409 `APPROVAL_STALE`이다. 다시 조회하면 `problems`에 이유가 있다.
6. 승인일 때만, 조회의 `problems`가 하나라도 있으면 422다. 조회와 같은 함수로 판정하고 `details`의 `reason`이 같은 문장이다. `path`는 `/scenes/{번호}`이고 장면을 알 수 없으면 `renderId`다. 같은 자리의 이유는 ` · `로 잇고 20개까지 준다.

결정, 콘텐츠의 상태와 `version`, 감사(`FINAL_VIDEO_APPROVED`, `FINAL_VIDEO_REJECTED`), 멱등 기록은 한 트랜잭션이다. 거절하면 아무것도 남지 않아 고친 뒤 같은 키로 다시 보낼 수 있다. 작업과 이벤트를 만들지 않고 밖으로 보내는 것도 없다. 메모(`notes`)는 결정에만 남고 감사에는 넣지 않는다.

- **반려는 5와 6을 보지 않는다.** 승인할 수 없는 완성본도 돌려보내야 다시 만들 수 있다. 완성본이 유효한 동안 1차 확인을 다시 접수하면 새로 만들지 않고 그 완성본을 답하므로, 소리를 바꾸려면 반려가 먼저다. 반려한 뒤 1차 확인을 접수하면 새 제작이 생기고 앞의 완성본은 다시 승인할 수 없다. 영상을 연결하지 않은 장면은 새 제작이 처음부터 다시 만들므로 한도도 다시 쓴다. 새로 합성할 때는 지금 쓸 수 있는 소리만 고른다.
- **유효한 승인**은 지금 제작의 완성본에 내린 마지막 결정이 승인이고, 콘텐츠가 `APPROVED`나 업로드 이후의 상태이고, 해시가 지금과 같고, 제작이 묶은 승인이 모두 유효하고, `problems`가 없을 때다(`FinalVideos.findEffective`). 업로드와 공개는 접수할 때와 밖으로 보내기 직전에 `READ COMMITTED` 트랜잭션에서 이것을 부른다. 장면 영상을 풀었다가 같은 파일을 다시 연결하면 해시와 제작은 승인할 때와 같아지지만, 상태가 `ASSETS_PENDING`이라 앞의 승인은 살아나지 않는다. 판정한 뒤 커밋하기 전에 소리의 권리를 거두면 승인이 저장될 수 있다. 그 승인에는 앞의 권리 기록이 묶여 있어 쓸 때 무효가 된다.
- **승인이 끝나도 상태는 그대로다.** 새 revision이나 주장 연결을 저장하면 `SCRIPT_READY`로, 장면 영상을 바꾸면 `ASSETS_PENDING`으로 돌아간다. 근거의 만료나 권리의 철회는 콘텐츠를 옮기지 않아 `APPROVED`인데 유효한 승인이 없는 콘텐츠가 생긴다. 이 상태에서는 반려도 1차 확인도 409이고 바로 다시 결정하는 길은 없다. 아래처럼 `ASSETS_PENDING`으로 돌린 뒤 1차 확인부터 한다.

| 끝난 것 | `ASSETS_PENDING`으로 돌리는 길 |
| --- | --- |
| 주장을 연결한 대본의 근거 승인. 대본 승인도 함께 끝난다 | 같은 회차를 다시 승인했으면 대본도 [다시 승인](#고치지-않은-대본의-재승인). 검토의 만료나 새 회차처럼 다른 회차로 다시 연결해야 하면 `SCRIPT_READY`로 가서 [대본 검수부터](claim-evidence-store.md#근거-승인이-끝난-뒤) 한다 |
| 주장을 연결하지 않은 대본의 근거 승인이나 주제의 승인. 대본 승인은 유효해 다시 승인하면 409다 | 필요한 승인을 다시 한 뒤, 장면 영상을 풀었다가 다시 연결 |
| 소리의 권리. 다시 확인해도 해시가 달라 앞의 승인은 살아나지 않는다 | 장면 영상을 풀었다가 다시 연결 |
| 장면 영상의 권리. 다시 확인하면 앞의 승인을 그대로 쓴다 | 그 장면에 다른 영상을 연결 |
| 앱 음성의 권리. 다시 확인하면 앞의 승인을 그대로 쓴다 | 제작 설정에서 음성 방식을 바꾸고 대본을 다시 승인 |

화면이 할 일은 아직 하지 않았다.

- `state`가 `REVIEW_REQUIRED`일 때만 승인과 반려를 보인다. 승인이 409 `APPROVAL_STALE`이면 다시 조회해 `problems`를 보인다.
- `APPROVED`인데 `problems`가 있거나 `lastDecision.subjectHash`가 `video.subjectHash`와 다르면 승인이 끝났다고 보인다. 뒤의 것은 소리의 권리를 다시 확인했을 때라 이유가 없으므로 위 표의 길을 안내한다.
- 제작 기록의 종류 `FINAL_VIDEO_APPROVED`와 `FINAL_VIDEO_REJECTED`의 이름을 더한다.

### 줄 음성 작업 접수

`POST /api/v1/revisions/{revisionId}/narration-jobs`는 승인한 대본의 음성을 줄마다 만드는 작업(`NARRATION_LINE`)을 접수한다(#51, [ADR-078](decisions.md)). 이 절은 규칙이고, 이 경로가 동작하는 빌드인지는 [줄 계획과 줄 음성](speech-narration.md)의 첫 문단에 적는다. 헤더와 권한, 버전, 승인, 상태의 판정은 [제작 계획 미리보기](#제작-계획-미리보기)의 1~2와 같다. 멱등 응답은 이 판정을 통과한 뒤에 찾고 범위는 채널·호출자·`startNarrationJobs`다. 본문은 보내지 않는다.

1. 승인한 음성 방식이 `APP_SPEECH`면 승인에 적힌 음색과 가장 새 발음 사전으로 대본을 줄로 나눠 트랙으로 저장한다. `SCENE_VIDEO`면 음색이 적혀 있어도 거절한다. 계획이 같으면 저장된 트랙을 쓴다.
2. 읽는 문구와 음색이 같은 줄은 음성 하나를 함께 쓴다. 채널에 그 음성이 이미 있으면 작업을 만들지 않는다.
3. 같은 승인과 문구로 만든 작업이 모두 `CANCELLED`이거나, `FAILED`이고 해제되지 않은 공급사 요청이 없을 때만 새 작업을 만든다. 아닌 것이 있으면 그 가운데 마지막 것을 돌려준다. 새 작업으로 대신한 뒤에도 `OWNER`가 앞의 실패한 작업을 다시 열 수 있어 모두 본다. 뒤의 조건은 아무것도 사지 않고 실패한 작업이라 설정이나 한도를 고친 뒤 다시 접수하면 된다. 그 밖의 `FAILED`와 `NEEDS_RECONCILIATION`은 공급사가 접수했을 수 있어 `OWNER`가 그 작업을 [대조](workflow-design.md#사람이-하는-재처리)한다.
4. 나머지 문구마다 작업, 실행 명령, 감사 기록 `JOB_REQUESTED`를 하나씩 만든다. 1부터 여기까지가 한 트랜잭션이라 하나라도 거절하면 트랙도 남지 않는다.

- 새로 만들 작업이 있을 때만 접수 설정, 자동 제작 정지, 계정을 이 순서로 확인한다. 서버가 [접수를 켜지 않았거나](speech-narration.md#접수-켜기와-끄기)(기본값은 꺼짐) 전체, 이 채널, 음색의 공급사 중 하나라도 정지했으면 409 `JOB_STATE_CONFLICT`다. 접수가 꺼진 것은 `message`가 알린다. 음성 방식과 음색, 대본을 줄로 나누는 것은 항상 확인한다.
- 위의 판정을 통과하면 같은 키로 다시 보낸 요청에 처음의 202를 그대로 답한다. 작업의 지금 상태는 `statusUrl`로 본다.
- 작업은 공급사 계정을 접수할 때 하나로 정해 고정한다. 음색의 공급사에 맞고 켜진 계정이 정확히 하나이고, 현금이 들지 않는 지금의 가격과 이번 기간으로 이어지는 글자 수 한도가 있어야 한다. 아니면 고르거나 다른 계정으로 넘기지 않고 422다. 남은 한도는 접수할 때 보지 않고 실행할 때 줄마다 예약한다.
- 가짜 공급사(`MOCK`)의 음색만 받는다. 대본 승인은 유료 호출의 승인이 아니다. 실제 공급사의 음색은 그 연결을 승인하는 작업에서 연다.
- 422의 `path`는 대본 전체의 문제(음성 방식이 `SCENE_VIDEO`인 승인, 받지 않는 음색)면 `revisionId`, 장면은 `/scenes/{index}`, 줄은 `/scenes/{index}/lines/{index}`, 계정·가격·한도는 `/providerAccount`다. 번호는 0부터 세고, 줄로 나눌 수 없는 까닭은 찾은 것을 모두 담는다.
- 승인을 새로 하면 작업도 새로 만든다. 저장된 음성이나 파일이 있는 문구는 접수나 실행에서 다시 쓰므로 사지 않는다.
- 앞 승인의 작업이나 취소한 작업이 음성을 사고 저장하지 못했으면 새 작업은 다시 산다. 가짜 공급사라 허용한다. 실제 음색은 이 경우를 `OWNER`가 확인하게 만든 뒤에만 연다.
- 발음 사전을 바꾸고 다시 접수해도 앞 문구의 작업은 취소하지 않는다. 실행되면 한도를 쓰므로 필요 없으면 취소한다.

### 줄 계획 조회

`GET /api/v1/revisions/{revisionId}/narration-plan`은 현재 대본을 앱 음성으로 만들면 어떤 줄이 되고 어떻게 읽는지 보여 준다(#51). 채널 멤버가 조회한다. 없는 revision, 비회원, 현재가 아닌 revision은 같은 404다. 아무것도 저장하지 않으므로 대본을 승인하기 전에 만들 수 없는 대본인지 확인할 수 있다.

- 유효한 [대본 승인](#대본-승인)이 있으면 `approved`가 true이고 승인에 고정한 음성 방식과 음색으로 계산한다. 없으면 다음 승인이 고정할 채널의 지금 설정을 쓴다. 제작 설정을 적지 않던 때의 승인도 없는 것과 같다. 발음 사전은 두 경우 모두 가장 새 버전이다.
- `problems`는 음성을 만들 수 없는 까닭이고, 있으면 `lines`는 비어 있다. 앞에서부터 100개까지 답한다. 음성 방식이나 음색이 문제면 그것 하나만 답하고 대본은 보지 않으므로, 고친 뒤 다시 조회한다. 장면(`sceneSeq`)과 장면 안의 줄(`lineNo`)은 1부터 센다. 대본 전체의 문제는 둘 다 null이다. 승인한 대본을 [접수](#줄-음성-작업-접수)하면 같은 까닭으로 422이고, 그 `path`의 번호는 0부터다. 음성 방식이 `SCENE_VIDEO`인 것도 여기에 적는다. 이때는 장면 영상의 목소리를 쓰므로 고칠 것이 없다.
- `problems`가 비어도 접수가 거절될 수 있다. 유효한 승인이 있는지는 `approved`로만 알리고, 실제 공급사의 음색인지, 접수 설정, 정지, 계정, 콘텐츠 상태와 보관은 보지 않는다.
- API를 거치지 않고 넣은 사전이 규칙에 어긋나면 줄 계획이 실패해 500이다. 사전을 새로 저장하면 풀린다.
- `lines[].audio`는 채널에 이미 있는 음성이다. 없으면 null이고, 만드는 중인지는 [작업 조회](#작업-조회)로 본다.
- `trackId`는 지금 승인으로 저장한 같은 계획이다. 접수한 적이 없거나, 접수한 뒤 사전이 바뀌어 읽는 문구가 달라졌으면 null이다.

### 콘텐츠 상태

| 현재 | 다음 | 새 revision이나 바뀐 주장 연결을 저장하면 | 대본을 고치지 않고 다시 결정하면 |
| --- | --- | --- | --- |
| `DRAFT` | `RESEARCH_READY`, `AWAITING_SCRIPT_REVIEW`(검수 요청) | 그대로 | 할 수 없음 |
| `RESEARCH_READY` | `CLAIMS_VERIFIED`, `AWAITING_SCRIPT_REVIEW`(검수 요청) | 그대로 | 할 수 없음 |
| `CLAIMS_VERIFIED` | `SCRIPT_READY`, `AWAITING_SCRIPT_REVIEW`(검수 요청) | 그대로 | 할 수 없음 |
| `SCRIPT_READY` | `AWAITING_SCRIPT_REVIEW`(검수 요청) | 그대로 | 할 수 없음 |
| `AWAITING_SCRIPT_REVIEW` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) | `SCRIPT_READY` | 첫 검수 |
| `ASSETS_PENDING` | `RENDER_READY` | `SCRIPT_READY` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) |
| `RENDER_READY` | `RENDERING` | `SCRIPT_READY` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) |
| `RENDERING` | `REVIEW_REQUIRED`, `RENDER_READY`(다시 접수) | `SCRIPT_READY` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) |
| `REVIEW_REQUIRED` | `APPROVED`(최종 영상 승인), `ASSETS_PENDING`(최종 영상 반려), `RENDER_READY`(새 제작) | `SCRIPT_READY` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) |
| `APPROVED` | `UPLOAD_PRIVATE_PENDING` | `SCRIPT_READY` | `ASSETS_PENDING`(승인), `SCRIPT_READY`(반려) |
| `UPLOAD_PRIVATE_PENDING` | `PRIVATE_UPLOADED` | 저장할 수 없음 | 할 수 없음 |
| `PRIVATE_UPLOADED` | `PUBLISH_APPROVAL_REQUIRED` | 저장할 수 없음 | 할 수 없음 |
| `PUBLISH_APPROVAL_REQUIRED` | `SCHEDULED`, `PUBLISHED` | 저장할 수 없음 | 할 수 없음 |
| `SCHEDULED` | `PUBLISHED` | 저장할 수 없음 | 할 수 없음 |
| `PUBLISHED`, `BLOCKED`, `CANCELLED`, `CORRECTION_REQUIRED` | 없음 | 저장할 수 없음 | 할 수 없음 |

표에 없는 전이는 허용하지 않는다. 마지막 열은 [재승인](#고치지-않은-대본의-재승인)의 조건을 만족할 때만이다. 취소, 정정처럼 필요한 전이는 그 기능을 만드는 이슈가 표와 `ContentState`에 함께 더한다. DB는 상태 이름만 검사한다. 지금 실행하는 것은 콘텐츠 생성(`DRAFT`), 새 revision 저장, [주장 연결](#주장-연결) 저장, [대본 검수의 요청](#대본-검수-요청)(`AWAITING_SCRIPT_REVIEW`), 대본의 승인과 반려, 재승인, [1차 확인의 접수](#1차-확인의-접수)(`RENDER_READY`), 완성본 합성(`RENDERING`, `REVIEW_REQUIRED`), [2차 확인의 접수](#2차-확인의-접수)(`APPROVED`, `ASSETS_PENDING`)다. `RESEARCH_READY`와 `CLAIMS_VERIFIED`로 옮기는 경로는 아직 없다. [근거 승인](#근거-승인)은 콘텐츠의 상태를 옮기지 않는다. 현재 revision의 주장 연결을 바꾸면 표의 "새 revision을 저장하면"과 같은 상태가 되지만, 바꾸는 API는 아직 없다.

저장하려는 내용이 현재 revision과 같으면 상태와 관계없이 아무것도 쓰지 않고 현재 콘텐츠를 돌려준다. 다시 저장했다고 이전 승인이 무효가 되지 않게 하기 위해서다. 기대 버전은 그보다 먼저 비교한다. 그래서 내용이 같고 근거 묶음이나 출처 대화만 다른 경우는 새 revision이 되지 않는다. 이런 정보는 revision 컬럼이 아니라 revision을 가리키는 추가 전용 테이블에 둔다. 출처는 revision을 만든 저장의 것 하나만 남긴다. 같은 내용을 다른 답변에서 다시 저장해도 revision과 출처는 그대로다.

콘텐츠에 속한 것을 바꾸는 트랜잭션은 `contents` 행을 먼저 잠근다. 작업 행도 함께 바꾸면 `contents`, `jobs` 순서로 잠근다. worker가 결과를 저장할 때도 같다. 검수 요청 뒤에 내용이 바뀌면 상태가 되돌아가지만, 이전 승인의 무효 여부는 상태가 아니라 승인에 묶인 버전과 해시, 연결한 회차의 근거 승인으로 판단한다.

직접 등록한 주제는 `TRIAGED`로 시작한다. 주제 승인은 1차 확인에서 따로 기록한다(ADR-027). `HOLD`와 `REJECTED`인 주제에는 콘텐츠를 만들 수 없다(422).

## REST / SSE

| 작업 | v1 진입점 | 확인할 응답과 효과 |
| --- | --- | --- |
| 로그인과 세션 | `POST /api/v1/auth/login`, `POST /api/v1/auth/logout`, `GET /api/v1/auth/session` | 세션 쿠키 생성과 폐기, CSRF 토큰 재조회. 실패 이유를 구분하지 않는 401, 시도가 많으면 429 |
| 2단계 인증 | `POST /api/v1/auth/mfa/verify`, `/mfa/totp`, `/mfa/totp/confirm`, `/mfa/totp/disable`, `/mfa/recovery-codes` | TOTP 등록·확인·해제, 복구 코드 발급. 같은 코드는 한 번만 받음 |
| 비밀번호 변경 | `PUT /api/v1/auth/password` | 현재 비밀번호를 확인해 본인의 비밀번호를 바꾸고 현재 기기의 세션을 교체. 다른 기기는 모두 로그아웃 |
| 로그인된 기기 | `GET /api/v1/auth/sessions`, `DELETE /api/v1/auth/sessions/{sessionId}` | 본인의 유효한 세션 목록과 개별 로그아웃. 남의 세션은 404 |
| 채널 관리 | `POST/GET /api/v1/channels`, `PATCH /api/v1/channels/{id}` | 관리자가 만들고 `OWNER`가 됨. 목록은 멤버인 채널만. `PATCH`는 이름만 바꾸고 `OWNER`만. 규칙은 아래 [채널 이름](#채널-이름) |
| 주제와 콘텐츠 | `POST /api/v1/channels/{id}/topics`, `POST /api/v1/topics/{id}/contents`, `GET /api/v1/channels/{id}/contents`, `GET /api/v1/contents/{id}`, `GET /api/v1/contents/{id}/revisions/{no}` | 같은 키는 하나만 만든다. 콘텐츠는 revision 없이 `DRAFT`로 시작. 목록은 최근에 만든 순서이고 `state`로 거른다. 상세의 `ETag`는 `version`. revision의 제목과 장면은 저장한 뒤 바뀌지 않음 |
| 1차 확인 | `GET /api/v1/contents/{id}/first-review`, `POST /api/v1/contents/{id}/first-approvals` | 승인할 대상의 조회와 202 접수. [1차 확인의 접수](#1차-확인의-접수) |
| 2차 확인 | `GET /api/v1/contents/{id}/final-review`, `POST /api/v1/renders/{renderId}/approvals` | 완성본, 승인이 묶을 해시, 마지막 결정, 승인할 수 없는 이유의 [조회](#2차-확인의-조회)와 승인·반려의 [접수](#2차-확인의-접수). 접수는 201이고 작업을 만들지 않음 |
| 콘텐츠의 제작 기록 | `GET /api/v1/contents/{id}/history` | 만든 때부터 일어난 일을 오래된 순서로 조회. 채널 멤버면 볼 수 있음. 지금은 콘텐츠와 revision을 만든 기록, 주장 연결의 저장, 대본의 검수 요청, 승인, 반려, 최종 영상의 승인과 반려가 있고, 모르는 `type`이 와도 받아야 함. 대본, 프롬프트, 행위자는 응답에 없음. 상태가 바뀌는 신호인 `events`나 렌더 입력인 timeline과 다름 |
| 답변을 초안으로 저장, revision 차이 | `POST /api/v1/conversations/{id}/drafts`, `POST /api/v1/conversations/{id}/scene-drafts`, `GET /api/v1/contents/{id}/revisions/{no}/diff` | `If-Match` 필수. 같은 키는 revision 하나. 상태와 승인을 앞으로 옮기지 않음. 규칙은 위 [답변을 초안으로 저장](#답변을-초안으로-저장) |
| ChatGPT 연결 | `GET/DELETE /api/v1/provider-connections/chatgpt`, `POST .../chatgpt/sign-in`, `POST .../chatgpt/sign-in/complete`, `PUT/DELETE .../chatgpt/scheduled-use-consent` | 관리자만. 상태 조회, 로그인, 연결 해제, 예약 작업 동의. 토큰과 계정 정보는 응답에 없음 |
| YouTube 연결 | `GET/POST/DELETE /api/v1/channels/{id}/connections/youtube`, `PUT .../connections/youtube/confirmation`, `GET /api/v1/oauth/google/callback` | 콘텐츠 채널마다 YouTube 채널 하나. 조회는 멤버, 시작·확인·해제는 `OWNER`와 최근 2단계 인증. 규칙은 아래 [YouTube 연결](#youtube-연결) |
| 프롬프트 내보내기와 답변 가져오기 | `GET /api/v1/conversations/{id}/prompt-export`, `POST /api/v1/conversations/{id}/imports` | 공급사를 쓸 수 없을 때 다른 서비스에서 받은 답변으로 대화를 이음. 공급사를 부르지 않음. 규칙은 아래 [GPT 대화](#gpt-대화) |
| GPT 대화 | `POST/GET /api/v1/channels/{id}/conversations`, `GET /api/v1/conversations/{id}`, `POST /api/v1/conversations/{id}/messages`, `PUT /api/v1/conversations/{id}/messages/{messageId}/stop`, `GET /api/v1/conversations/{id}/messages/{messageId}/web-activity` | 대화는 채널에 속하고 콘텐츠에 연결하거나 자유 메모로 둠. 메시지의 응답은 SSE. 같은 키는 메시지와 답변이 한 번. 중지는 여러 번 보내도 같음. 검색과 읽기의 기록은 대화를 읽을 수 있는 사람이 봄 |
| GPT 대화 관리 | `PATCH /api/v1/conversations/{id}`, `PUT/DELETE /api/v1/conversations/{id}/archive` | 편집 권한이 있는 생성자가 제목을 바꾸고 보관하거나 복원함. 목록은 보관 여부와 제목으로 검색. 규칙은 아래 [GPT 대화](#gpt-대화) |
| 프롬프트 템플릿 | `POST/GET /api/v1/channels/{id}/prompt-templates`, `GET/PUT /api/v1/prompt-templates/{id}`, `GET .../versions/{version}`, `POST .../versions/{version}/preview`, `PUT/DELETE .../archive` | 고칠 때마다 새 버전. 변경은 `If-Match` 필수, 버전이 다르면 409. 미리보기는 아무것도 저장하지 않음. 규칙은 아래 [프롬프트 템플릿과 채널 말투](#프롬프트-템플릿과-채널-말투) |
| 채널 말투 | `GET/PUT /api/v1/channels/{id}/writing-style` | 말투, 대상 시청자, 피할 표현. 변경은 `OWNER`만, `If-Match` 필수 |
| 채널 발음 사전 | `GET/PUT /api/v1/channels/{id}/pronunciation-dictionary` | 표기와 읽기의 목록 전체를 버전으로 저장. 변경은 `OWNER`만, `If-Match` 필수. 규칙은 아래 [채널 발음 사전](#채널-발음-사전) |
| 소재 출처 | `POST/GET /api/v1/channels/{id}/topic-sources`, `PUT /api/v1/topic-sources/{id}/archive` | 등록한 RSS만 읽는다. 등록과 보관은 `OWNER`만 |
| 소재 후보 | `POST/GET /api/v1/channels/{id}/topic-candidates`, `POST .../topic-candidates/import`, `GET /api/v1/topic-candidates/{id}`, `POST .../{id}/select`, `/hold`, `/reject` | 직접 입력, 아이디어 메모, CSV. 같은 질문은 기존 후보에 묶음. 선택하면 주제가 생김. 규칙은 아래 [소재 후보와 오늘의 소재](#소재-후보와-오늘의-소재) |
| 최근 수집 결과 | `GET /api/v1/channels/{id}/discovery-runs` | 작업 상태, 출처별 성공과 실패 코드, 예약 실행이 고른 결과 |
| 줄 음성 작업 | `POST /api/v1/revisions/{id}/narration-jobs` | 승인한 대본의 서로 다른 읽는 문구마다 작업 하나. DB 커밋 후 202와 작업 목록. 규칙은 위 [줄 음성 작업 접수](#줄-음성-작업-접수) |
| 줄 계획 | `GET /api/v1/revisions/{id}/narration-plan` | 현재 대본의 자막 줄과 읽는 문구, 이미 있는 음성, 만들 수 없는 까닭. 저장하지 않음. 규칙은 위 [줄 계획 조회](#줄-계획-조회) |
| 소재 수집 작업 | `POST /api/v1/channels/{id}/discovery-runs` | DB 커밋 후 202, job ID 및 상태 조회 경로 |
| 조사 작업 | `POST /api/v1/topics/{id}/research-jobs` | 본문은 요청할 때 본 조사 회차. 주제마다 끝나지 않은 작업은 하나. 기본으로 꺼져 있고 실행은 조사 회차를 저장하는 데까지만 있음. 규칙은 아래 [조사 작업의 접수](#조사-작업의-접수) |
| 조사 실행 | `GET /api/v1/topics/{id}/research-runs` | 조사 작업마다 단계와 결과, 보류한 이유와 남은 주장. 최근에 접수한 순서. 규칙은 아래 [조사 실행의 조회](#조사-실행의-조회) |
| 답변의 주장을 조사 회차로 저장 | `POST /api/v1/conversations/{id}/research-drafts` | 이 대화에서 읽은 원문에 인용이 있어야 저장. 같은 키는 회차 하나. 직전 회차의 같은 근거에 있던 검토와 빠뜨린 반박 근거를 이어 감. 새 검토, 작업, 승인을 만들지 않음. 규칙은 아래 [답변의 주장을 조사 회차로 저장](#답변의-주장을-조사-회차로-저장) |
| 조사 결과 | `GET /api/v1/topics/{id}/research` | 최근 회차나 `researchRevision`으로 고른 회차의 주장, 근거, 조회한 때의 검증 상태. 근거를 승인할 때 보낼 값과 승인할 수 없는 이유. 승인이 아님. 규칙은 아래 [조사 결과 조회](#조사-결과-조회) |
| 원문 검토 | `POST /api/v1/topics/{id}/research-reviews` | 최근 회차의 근거를 검토한 결과로 다음 회차를 만듦. 최근 회차가 아니면 409. 승인이 아님. 규칙은 아래 [원문 검토 저장](#원문-검토-저장) |
| 근거 승인 | `POST /api/v1/topics/{id}/evidence-approvals` | 최근 회차의 해시와 마지막으로 본 결정으로 승인하거나 반려. 작업과 이벤트를 만들지 않음. 규칙은 아래 [근거 승인](#근거-승인) |
| 작업 목록 | `GET /api/v1/channels/{id}/jobs` | 최근에 만든 순서이고 `status`, `contentId`, `topicId`로 거른다. 항목은 상세와 같은 모양이고 대상과 시도별 오류 코드가 있다. 규칙은 아래 [작업 조회](#작업-조회) |
| 작업 제어 | `GET /api/v1/jobs/{id}`, `POST /api/v1/jobs/{id}/retry`, `/cancel`, `/reconcile` | 현재 상태, 시도 이력, 오류 코드, `dispatchGeneration`. 변경은 202와 바뀐 상태. 받는 상태는 [사람이 하는 재처리](workflow-design.md#사람이-하는-재처리). `reconcile`만 본문 `{resolution, status, dispatchGeneration}`을 받고, 뒤의 둘은 확인할 때 본 값이다 |
| 채널 제작 설정 | `GET/PUT /api/v1/channels/{id}/production-settings` | 조회는 `ETag`로 버전을 줌. 변경은 `OWNER`만, `If-Match` 필수, 버전이 다르면 409. 감사 기록 |
| 진행 조회 | `GET /api/v1/contents/{id}/events` | 콘텐츠와 현재 revision의 작업이 바뀔 때마다 지금 상태 전체를 SSE로 보냄. 규칙은 아래 [콘텐츠 진행 스트림](#콘텐츠-진행-스트림) |
| 콘텐츠 편집 | `PATCH /api/v1/contents/{id}` | 제목과 장면 전체를 새 revision으로 저장. `If-Match` 필수, 버전이 다르면 409. 규칙은 위 [콘텐츠 편집](#콘텐츠-편집) |
| 주장 연결 | `GET/PUT /api/v1/revisions/{id}/claim-links` | 문구마다 이은 주장과 지금의 검증 상태. 저장은 전체 교체이고 `If-Match` 필수. 바뀌면 대본 승인이 무효가 됨. 운영자가 켜기 전에는 저장이 409. 규칙은 위 [주장 연결](#주장-연결) |
| 대본 검수 요청 | `POST /api/v1/revisions/{id}/script-review-requests` | 현재 revision의 검수를 요청해 콘텐츠를 `AWAITING_SCRIPT_REVIEW`로 옮김. 200. 이미 기다리면 바꾸지 않음. 승인이 아님. 규칙은 위 [대본 검수 요청](#대본-검수-요청) |
| 대본 승인 | `POST/GET /api/v1/revisions/{id}/script-approvals` | 검수한 revision의 버전과 해시로 승인하거나 반려. 조회는 결정 이력, 지금 유효한 승인, 고치지 않고 다시 결정할 수 있는지. 규칙은 위 [대본 승인](#대본-승인) |
| 공개 승인 | publish-approval 경로 | 제출 해시로 현재 대상 대조, 승인 범위 기록 |
| 파일 가져오기와 미리보기 | `POST /api/v1/assets/uploads`, `PUT /api/v1/assets/{id}/content`, `POST /api/v1/assets/{id}/complete`, `GET /api/v1/assets/{id}`, `GET /api/v1/assets/{id}/content` | 채널 권한, 형식, 크기, 해시 확인 뒤 확정. 구간 재생 지원. 규칙은 아래 [파일 저장](#파일-저장) |
| 미사용 파일 삭제 | `DELETE /api/v1/assets/{assetId}` | 채널 OWNER의 미사용 확정 수동 업로드. DB 삭제 기록부터 처리 |
| 파일 목록과 저장 용량 | `GET /api/v1/channels/{id}/assets`, `GET /api/v1/channels/{id}/storage-usage` | 확정한 파일만. 목록은 최근에 확정한 순서이고 `kind`와 `rightsStatus`로 거른다. 규칙은 아래 [파일 저장](#파일-저장) |
| 음악과 효과음 | `POST /api/v1/channels/{id}/audio-tracks`, `GET /api/v1/channels/{id}/audio-tracks`, `GET /api/v1/audio-tracks/{id}`, `POST /api/v1/audio-tracks/{id}/rights` | 확정한 음성 파일을 등록하고 권리 확인을 기록한다. 목록은 최근에 등록한 순서이고 `kind`로 거른다. 규칙은 아래 [음악과 효과음](#음악과-효과음) |
| 렌더 및 게시 | render jobs/private-uploads 경로 | 채널과 해시 검사, 길고 비싼 작업은 202로 접수, private 기본 |
| 알림함 | `GET /api/v1/notifications`, `PUT /api/v1/notifications/{id}/read` | 지금 볼 수 있는 알림만 최근 순서로. 읽음은 사용자마다 따로. 규칙은 아래 [알림과 푸시](#알림과-푸시) |
| 알림 설정 | `GET /api/v1/notification-settings`, `PUT/DELETE .../muted-kinds/{kind}`, `PUT/DELETE .../quiet-hours` | 푸시로 받지 않을 종류와 조용한 시간. 알림함에는 그대로 쌓임 |
| 푸시 구독 | `GET/PUT /api/v1/push-subscriptions`, `DELETE /api/v1/push-subscriptions/{id}` | 본인 기기의 등록, 목록, 삭제. 구독 주소와 키는 응답에 넣지 않음 |
| 예산 조회와 정산 (P1) | `GET /api/v1/budgets`, `GET /api/v1/provider-accounts`, `POST /api/v1/provider-accounts/{id}/quota-observations`, `PUT /api/v1/quota-pools/{id}/policy`, `POST /api/v1/provider-requests/{id}/reconcile` | 모두 관리자만. 예약(`reservedEstimate`), 결과 불명(`unknownEstimate`), 실사용(`settledActual`)을 겹치지 않게 나눠 보여 주고, 모르는 값은 null이다. 비밀 값과 공급사의 참조는 넣지 않는다. 한도 변경은 `If-Match`, 최근 2단계 인증, 감사 기록이 필요하다. 글자 수 한도를 500,000보다 크게 바꾸면 422 `/appLimit`다. 정산은 아래 규칙을 따른다 |

오류 본문은 `{code,message,traceId,details}`를 따른다. 409는 상태·버전·요청 키 충돌, 422는 형식상 유효하지만 도메인에서 처리할 수 없는 입력이다. `details`는 항상 배열이고 항목은 `{path,reason}`이다. `path`는 요청 본문의 JSON Pointer나 매개변수 이름이다. 초안을 저장하거나 답변을 가져올 때는 `/answer`로 시작하는 `path`가 답변 속의 위치다. 모르는 필드는 10개까지만 알린다. `traceId`는 서버가 만든다. 코드 문자열과 HTTP 상태는 `contracts/openapi.yaml`과 `ErrorCode`에 고정했고, 테스트가 둘이 같은지 확인한다. 인증 경로(`/api/v1/auth/*`)를 뺀 모든 `POST`는 `Idempotency-Key`(8~128자)가 필요하다. 본문을 받는 요청은 JSON을 64KiB까지(답변 가져오기, 콘텐츠 편집, 대본 초안 저장(`/drafts`)은 1MiB까지) 받고, `application/json`이 아닌 본문은 400이다. 로그인한 사용자가 없는 경로나 지원하지 않는 메서드를 부르면 404 `RESOURCE_NOT_FOUND`다.

| 코드 | HTTP | 조건 |
| --- | --- | --- |
| `AUTHENTICATION_REQUIRED` | 401 | 유효한 세션 없음. 로그인 실패 포함 |
| `MFA_REQUIRED` | 401 | 세션은 유효하지만 2단계 인증을 아직 확인하지 않음 |
| `CSRF_TOKEN_INVALID` | 403 | 세션은 유효하지만 변경 요청에 그 세션의 `X-CSRF-Token`이 없음 |
| `RECENT_MFA_REQUIRED` | 403 | 최근 10분 안에 2단계 인증을 확인하지 않고 민감한 작업을 요청함. TOTP를 켜지 않은 사용자 포함 |
| `CHANNEL_ACCESS_DENIED` | 403 | 채널 멤버지만 그 행동의 권한이 없음. 채널 등록과 ChatGPT 연결은 관리자가 아님. 예약 작업 동의는 연결한 본인이 아님 |
| `RESOURCE_NOT_FOUND` | 404 | 자원이 없거나, 호출자가 그 채널의 멤버가 아님 |
| `VALIDATION_FAILED` | 400 | 요청 형식 불일치 |
| `UNPROCESSABLE_REQUEST` | 422 | 형식은 맞지만 업무 규칙상 처리할 수 없는 입력. 이미 쓰는 채널 `slug` 포함 |
| `VERSION_CONFLICT` | 409 | `If-Match`나 조사 작업의 본문(`subjectVersion`)으로 보낸 버전이 지금과 다름. 주장을 이으려는 revision이 현재 revision이 아님 |
| `APPROVAL_STALE` | 409 | 승인하거나 검수를 요청하려는 대상이 현재 revision, 최근 조사 회차, 지금 제작의 완성본이 아니거나 버전, 해시, 함께 보낸 제작 설정의 버전이 지금과 다름. 그사이 내린 다른 근거 결정이나, 보낸 `lastDecisionId`나 `lastScriptDecisionId` 뒤에 내린 대본이나 최종 영상의 결정을 보지 못함. 유효한 승인이 없어 다음 단계로 갈 수 없음 |
| `IDEMPOTENCY_CONFLICT` | 409 | 같은 키와 다른 요청 해시 |
| `JOB_STATE_CONFLICT` | 409 | 자동 제작을 정지한 동안의 작업 접수. 이 환경이 받지 않는 작업의 접수([줄 음성 작업](#줄-음성-작업-접수)의 접수를 켜지 않은 서버 포함). 끝나지 않은 조사 작업이 있는 주제의 접수와 `REDISPATCH`. 현재 상태에서 허용되지 않는 retry/cancel/reconcile. 외부 효과가 있는 작업의 retry. `reconcile`의 `status`나 `dispatchGeneration`이 현재 값과 다름. 취소한 외부 작업의 앞 lease가 끝나기 전(최대 60초)의 `REDISPATCH` |
| `ASSET_STATE_CONFLICT` | 409 | 업로드 전이거나, 만료됐거나, 이미 확정한 파일에 할 수 없는 요청. 최종 위치에 다른 내용이 있음 |
| `CONTENT_STATE_CONFLICT` | 409 | 콘텐츠의 지금 상태에서 할 수 없는 편집, 주장 연결, 초안 저장, 대본 검수 요청, 대본 승인, 최종 영상 승인과 반려. 주장 연결의 저장을 켜지 않음. 보관한 대화에 새 메시지 전송 또는 답변 가져오기. 한 서버에서 받는 큰 본문(콘텐츠 편집과 답변 가져오기)이 이미 4개임. 아무것도 저장하지 않음 |
| `ANSWER_IN_PROGRESS` | 409 | 이 대화의 앞 답변이 아직 끝나지 않았거나, 초안으로 고른 답변을 아직 받는 중이거나, 한 서버에서 동시에 만드는 답변이 8개이거나 받는 큰 본문(콘텐츠 편집과 답변 가져오기)이 4개임. 아무것도 저장하지 않음 |
| `RANGE_NOT_SATISFIABLE` | 416 | 요청한 구간이 파일 크기를 벗어남 |
| `MFA_STATE_CONFLICT` | 409 | TOTP가 이미 켜져 있거나, 켜져 있지 않거나, 등록을 시작한 지 10분이 지났거나, 서버에 암호화 키가 없어 등록할 수 없음 |
| `TOO_MANY_ATTEMPTS` | 429 | 로그인이나 코드 확인 시도가 많음. `Retry-After` 초 뒤에 다시 시도 |
| `PROVIDER_LIMIT_REACHED` | 429 | 공급사 한도에 닿아 새 메시지를 멈춘 동안 보냄. 아무것도 저장하지 않으며 `Retry-After` 초 뒤에 다시 보낼 수 있음 |
| `INTERNAL_ERROR` | 500 | 서버 오류. 원인은 본문에 적지 않음 |
| `STORAGE_UNAVAILABLE` | 503 | 저장소가 설정되지 않았거나, 응답하지 않거나, 동시 전송 한도에 도달. `Retry-After`를 함께 보냄 |

멤버가 아닌 채널의 자원은 있든 없든 같은 본문의 404로 답한다. 목록에서는 빼고, 객체 URL과 SSE 재접속에도 같은 규칙을 적용한다([ADR-020](decisions.md)).

승인 요청의 `subjectHash`는 [검수 문서](editorial-review.md)의 "결합하는 대상" 전체를 묶은 해시다. 대본은 revision과 내용 해시를 묶고, 주장 연결 묶음이 있으면 연결과 근거 승인도 묶는다. 근거는 조사 회차의 주장, 근거, 검토, 빠진 반박을 묶는다. 최종 영상은 완성본·제작·revision과 내용 해시·출력 파일·타임라인·소리 계획과 그 권리 기록을([2차 확인의 조회](#2차-확인의-조회)), 공개는 최종 영상 승인·대상 채널·제목과 설명·AI 공개 표시·공개 범위·일정을 묶는다. 출력 파일 해시만으로는 승인할 수 없다.

### 파일 저장

외부에서 만든 파일을 가져와 확정하고 보여 주는 규칙이다. 바이트는 API가 중계하고 서명 URL은 만들지 않는다([ADR-033](decisions.md)).

| 상태 | 뜻 | 다음 상태 |
| --- | --- | --- |
| `PENDING` | 접수함. 24시간 안에 올리고 확정해야 함 | `READY`, `EXPIRED` |
| `READY` | 확정함. 채널, 종류, 형식, 위치, 해시, 크기가 바뀌지 않음 | 없음 |
| `EXPIRED` | 확정하지 않은 채 만료됨 | 없음. 새로 접수 |

1. **접수** `POST /assets/uploads`는 종류, 형식, 크기, SHA-256, 출처 메모를 받는다. 영상과 음성은 길이도 받는다. 크기 한도는 영상 512MiB, 음성 64MiB, 이미지 20MiB, 자막 1MiB다.
2. **올리기** `PUT /assets/{id}/content`는 파일 바이트를 그대로 받는다. JSON 본문 규칙과 64KiB 한도, `Idempotency-Key`는 적용하지 않는다. `Content-Length`가 있어야 하고 신고한 크기와 같아야 한다. 형식, 크기, 해시가 하나라도 다르면 저장하지 않는다. 다시 올리면 새 임시 키에 쓴다. 본문이 끊기거나 제한 시간을 넘기면 400 `VALIDATION_FAILED`(`details.path`는 `Content-Length`)다. 서버가 응답을 먼저 닫았으면 `details`가 비어 있다. 연결이 먼저 끊겨 응답을 받지 못할 수도 있다.
3. **확정** `POST /assets/{id}/complete`는 임시 파일을 다시 읽어 확인하면서 최종 키로 옮긴다. 이미 확정한 파일이면 같은 결과를 돌려준다. 응답을 받지 못했으면 다시 부른다.
4. **조회** `GET /assets/{id}/content`는 `READY`만 돌려준다. 단일 `Range`를 지원하고 여러 구간은 무시한다. 형식이 이미지, 영상, 음성이 아니거나 `?download`가 있으면 첨부로 보낸다. `ETag`는 큰따옴표로 묶은 SHA-256이고, 범위를 벗어난 구간은 `Content-Range: bytes */크기`와 416이다. 캐시하지 않게 하고(`private, no-store`), 브라우저가 내용을 실행하거나 다른 origin이 불러 쓰지 못하게 `nosniff`, `Content-Security-Policy: sandbox`, `Cross-Origin-Resource-Policy: same-origin`을 붙인다.
5. **목록** `GET /channels/{id}/assets`는 채널의 `READY` 파일을 최근에 확정한 것부터 준다. 접수만 했거나 만료된 파일은 ID로만 조회한다. 읽는 도중 파일을 확정해도 이미 읽은 파일이 다시 나오거나 있던 파일이 빠지지 않는다. 새로 확정한 파일은 맨 앞에 붙으므로 처음부터 다시 읽어야 보인다. 거의 동시에 확정한 파일은 이어 읽는 쪽에 나올 수 있다. `rightsStatus`로 거르는 동안 권리 판정이 바뀐 파일은 바뀐 값을 따른다.
6. **삭제** `DELETE /assets/{id}`는 확정한 수동 업로드의 사용처를 재검사한 뒤 204를 돌려준다. 참조되거나 과거 제작에서 사용 여부를 확인할 수 없으면 409 `ASSET_STATE_CONFLICT`다. `details.path`는 `/references/<종류>`, `details.reason`은 관련 ID다. 다른 채널의 파일과 이미 지운 파일은 404다. 운영 기능을 끈 상태에서는 503이다.
7. **저장 용량** `GET /channels/{id}/storage-usage`는 `READY` 파일의 개수와 `sizeBytes` 합계를 전체와 종류별로 준다. 종류는 파일이 없어도 네 가지를 모두 준다. DB에 적힌 값의 합이라 임시 파일과 저장소의 부가 용량은 들어 있지 않다.

- 임시 키는 `uploads/<channelId>/<assetId>/<uuid>`, 최종 키는 `contracts/asset-ref.schema.json`의 모양이다. 최종 키는 이미 있으면 쓰지 않는다. REST 응답에는 저장소 키를 넣지 않는다.
- 확정은 [요청 멱등 처리](#요청-멱등-처리)의 순서에서 하나만 다르다. 긴 파일 전송을 트랜잭션 밖에 두려고 최종 object를 멱등 기록보다 먼저 쓴다. 내용이 접수한 해시로 정해져 있어 여러 번 해도 결과가 같고, `READY` 전환, 감사, 멱등 기록은 함께 커밋한다.
- 임시 object는 확정하거나 만료된 뒤 1시간이 지나면 지운다. 10분마다 최대 50건을 처리하고, 삭제에 실패하면 그 파일을 뒤로 미루고 다음 주기에 이어 한다. 확정 파일은 삭제가 접수된 건에 대해서만 [별도 정리 작업](asset-retention-preflight.md#삭제-접수와-저장소-정리)으로 지운다.
- API 프로세스 하나가 동시에 옮기는 파일은 올리기 2개, 확정 1개, 내려받기 16개다. 넘으면 503이고 내려받기만 2초까지 기다린다. 한 번의 올리기와 내려받기는 30분, 확정은 10분까지다. 내려받다가 넘으면 연결이 끊기므로 받지 못한 구간을 `Range`로 다시 요청한다.
- 저장소 연결은 3초, 응답은 30초까지 기다리고 저장소 요청을 스스로 재시도하지 않는다. `STORAGE_*`를 비워 두면 파일을 옮기는 요청만 503이고 나머지 API는 동작한다.
- `durationMs`는 올린 쪽이 적은 값이다. 렌더 전에 실제 길이와 대조한다.

### 음악과 효과음

영상에 넣을 음악과 효과음을 이용 권리와 함께 등록하고, 콘텐츠마다 쓸 소리를 고르는 규칙이다([ADR-044](decisions.md)).

1. **등록** 파일을 먼저 `AUDIO`로 가져와 확정한 뒤 등록한다. 음악(`MUSIC`)은 분위기(`mood`)와 통합 음량(`loudnessLufs`)이 필요하고 빠르기(`bpm`)는 선택이다. 음량은 `npm --prefix workers/render run measure-audio -- <파일>`로 잰다. 효과음(`EFFECT`)은 쓰는 자리(`effectPurpose`: `TRANSITION`, `EMPHASIS`)가 필요하고 5초까지다. 길이는 파일의 `durationMs`를 쓴다. 앱이 만든 줄 음성의 파일은 등록하지 못한다(422). 등록한 값은 고칠 수 없다. 틀렸으면 파일을 새로 가져와 다시 등록하고, 옛 등록에는 `NOT_PUBLISHABLE`을 기록해야 계획이 더 고르지 않는다. 그러면 옛 등록을 쓴 영상도 공개할 수 없다.
2. **권리 확인** `REVIEWER` 이상이 기록한다. `CLEARED`에는 라이선스 이름, 출처, 증빙 이미지가 필요하고(시험용 `MOCK` 이미지는 받지 않는다) 만료 시각과 표시 문구는 선택이다. 기록은 추가만 하며 마지막 기록이 유효하다. 되돌리려면 `NOT_PUBLISHABLE`을 기록한다.
3. **유효한 권리** 마지막 기록이 `CLEARED`이고 만료 시각이 없거나 아직 오지 않은 것이다. 만료 시각과 같아지는 순간부터 만료다. 응답의 `rightsStatus`는 이 기준이라 만료되면 `REVIEW_REQUIRED`로 보인다.
4. **소리 계획** 분위기, 영상 길이, 내레이션 음량, 전환과 강조 시각을 받아 음악 하나와 효과음을 고르고 revision에 기록한다(`SoundPlanService.plan`). REST는 없고 [합성 작업](first-approval-production-plan.md#합성-작업)이 부른다. 분위기를 비우면 가리지 않고, 내레이션 음량을 비우거나 고를 음악이 없으면 음악 없는 계획을 남긴다.
5. **공개 전 검사** `SoundPlanService.checkPublishable`에 영상을 만들 때 쓴 계획 ID와 공개할 시각을 넘긴다. 바로 공개하면 시각을 비운다. 이미 지난 시각이면 지금을 기준으로 본다. 막는 이유가 하나라도 있으면 공개하지 않는다. 설명란에 넣을 출처 문구와 최종 영상 승인 해시에 넣을 권리 기록 ID도 여기서 받는다. [최종 영상 승인](#2차-확인의-접수)도 완성본의 계획과 지금 시각으로 이 검사를 부른다.

- `assets.rights_status`에는 마지막 판정만 옮겨 적고 만료는 반영하지 않는다. 음악과 효과음은 이 컬럼이나 파일 API의 `rightsStatus`만 보고 공개해도 된다고 판단하지 않는다. 파일 목록의 `rightsStatus=CLEARED`에도 기한이 지난 소리가 나올 수 있다.
- 음악은 분위기가 같고(받았을 때만) 영상보다 짧지 않은 것 중에서 고른다. 그 콘텐츠가 마지막으로 쓴 음악이 아직 유효하면 유지하고, 아니면 채널의 다른 콘텐츠가 쓴 적 없는 것, 쓴 지 오래된 것, 등록 ID 순서로 고른다. 사용 이력은 콘텐츠마다 마지막 계획만 센다.
- 같은 revision에 같은 입력을 다시 넣으면 저장한 계획을 그대로 돌려준다. 들어간 소리의 권리가 그 사이 무효가 됐거나 비어 있던 자리에 쓸 소리가 생겼으면, 나머지 소리는 유지하고 새 계획을 만든다.
- 음악의 `gainDb`는 내레이션보다 15 LU 작게 정한다. 효과음은 자리마다 가장 먼저 등록한 것을 쓰고 -12dB다. 앞 효과음과 겹치거나 영상 끝까지 100ms가 남지 않는 자리의 효과음은 넣지 않고, 같은 시각이면 강조를 먼저 넣는다.

### 인증

인증은 HttpOnly 세션 쿠키와 CSRF 토큰으로 한다([ADR-022](decisions.md)).

- 로그인하면 `cf_session` 쿠키(`HttpOnly`, `Secure`, `SameSite=Lax`, `Path=/`)와 본문의 `csrfToken`을 받는다. 쿠키 값은 본문에 없고 DB에는 해시만 있다. 세션은 로그인한 때부터 12시간 뒤 만료되고 늘어나지 않는다.
- 조회는 쿠키만 있으면 된다. `POST`·`PUT`·`PATCH`·`DELETE`는 `X-CSRF-Token`도 보낸다. 토큰은 세션마다 다르고 2단계 인증이나 비밀번호 변경으로 쿠키가 바뀌면 함께 바뀌며, 새로 고침 뒤에는 `GET /api/v1/auth/session`으로 다시 얻는다.
- 세션, 사용자의 활성 여부, 관리자 여부는 요청마다 DB에서 읽는다. 로그아웃, 만료, 비활성화는 다음 요청부터 적용된다.
- 2단계 인증이 필수(`AUTH_MFA_REQUIRED`)이거나 사용자가 TOTP를 켰으면, 로그인 직후의 세션은 대기 상태다(`SessionInfo.mfa.pending`). 대기 세션은 세션 조회, 로그아웃, `mfa/verify`, `mfa/totp`, `mfa/totp/confirm`만 부를 수 있고 나머지는 401 `MFA_REQUIRED`다([ADR-037](decisions.md)).
- `mfa/verify`와 `mfa/totp/confirm`에 성공하면 쿠키와 `csrfToken`이 바뀌고 이전 쿠키는 쓸 수 없다. 다른 탭이 `CSRF_TOKEN_INVALID`를 받으면 `GET /api/v1/auth/session`으로 토큰을 다시 얻는다.
- `mfa/verify`에는 TOTP 6자리나 복구 코드를 보낸다. 둘 다 한 번만 쓸 수 있다. 틀린 코드와 비밀번호 재확인 실패는 세션 만료와 구분되게 422다. TOTP 비밀값은 등록을 시작할 때, 복구 코드 10개는 등록을 확인하거나 재발급할 때 한 번만 보여 준다.
- TOTP를 켜거나 해제하면 그 사용자의 다른 세션은 끝난다. 이미 켜진 TOTP를 바꾸려면 코드로 해제한 뒤 다시 등록한다.
- 시도는 로그인 ID, 접속 주소(IPv6는 /64), 코드 확인은 사용자별로 24시간 동안 센다. 로그인 ID와 사용자는 5번, 주소는 20번째 시도부터 5초에서 두 배씩 늘려 최대 15분을 기다리게 한다. 막힌 동안의 요청은 세지 않는다. 없는 로그인 ID도 똑같이 세므로 응답으로 계정이 있는지 알 수 없다.
- 접속 주소는 직접 연결한 주소다. 그 주소가 `AUTH_TRUSTED_PROXIES`(CIDR 목록)에 있을 때만 `X-Forwarded-For`를 오른쪽부터 읽어 목록에 없는 첫 주소를 쓴다. 화면 서버(Next.js)는 브라우저가 보낸 `X-Forwarded-For`를 덮어쓰지 않고 그대로 넘긴다. 그래서 화면 서버 주소는, 그 앞에 접속 주소를 이 헤더에 덧붙이거나 덮어쓰는 프록시가 있을 때만 목록에 넣는다. 목록에 넣지 않으면 화면으로 온 모든 로그인을 한 주소로 센다. 이 설정은 Host 검사(`API_ALLOWED_HOSTS`)와 따로 동작하고 `X-Forwarded-Host`는 읽지 않는다.
- YouTube 연결의 시작·확인·해제, ChatGPT 연결의 해제, 유튜브 공개, 한도 변경, 공급사 요청의 정산은 요청을 접수하는 API에서 `RecentMfa`로 10분 안의 2단계 인증을 확인한다. worker에는 세션이 없으므로 나중에 실행할 때는 저장된 승인만 확인하고, 세션 ID를 작업이나 메시지에 넣지 않는다. 없으면 403 `RECENT_MFA_REQUIRED`이고, 화면은 `mfa/verify`로 다시 확인한 뒤 요청을 다시 보낸다. ChatGPT 로그인에는 요구하지 않는다. 예약 작업 동의 켜기는 TOTP를 등록한 관리자에게만 최근 인증을 요구한다([ADR-065](decisions.md)).
- 인증 요청은 세션 없음(401), `MFA_REQUIRED`(401), CSRF(403), 형식(400), 시도 제한(429), 상태(409), 틀린 값(422) 순서로 검사한다.
- SSE는 브라우저의 `EventSource`가 쿠키를 그대로 보내므로 별도 토큰이 없다. CORS는 열지 않는다. 브라우저는 관리 화면의 origin만 쓰고 Next.js 서버가 `/api/v1/*`를 API로 넘긴다([ADR-030](decisions.md)).
- 화면 서버와 API는 허용한 Host 이름으로 온 요청만 받는다. API는 다른 이름이면 경로와 관계없이, 인증보다 먼저 400 `VALIDATION_FAILED`(`details`의 `path`는 `Host`)로 답한다. 이름은 `API_ALLOWED_HOSTS`와 `WEB_ALLOWED_HOSTS`에 적고 기본값은 `127.0.0.1,localhost`다. 포트는 비교하지 않는다.
- 이 프록시를 지나는 SSE는 30초보다 짧은 간격으로 heartbeat를 보낸다.

### 비밀번호 변경

- 유효한 세션 쿠키와 `X-CSRF-Token`을 보내고, JSON 본문에 `currentPassword`와 `newPassword`를 적는다. 호출자의 비밀번호만 바꿀 수 있다. 새 비밀번호는 초기 관리자와 같은 규칙을 쓴다. UTF-16 코드 단위로 12 이상이고 bcrypt의 UTF-8 한도인 72바이트 이하여야 한다.
- TOTP를 켠 사용자는 이 세션에서 10분 안에 2단계 인증을 마쳐야 한다. 확인 시각이 오래됐으면 403 `RECENT_MFA_REQUIRED`를 받고 `mfa/verify`로 확인한 뒤 다시 요청한다. TOTP를 켜지 않았고 로그인에 2단계 인증이 필수 설정이 아니면 현재 비밀번호로 확인한다.
- 틀린 현재 비밀번호는 422 `UNPROCESSABLE_REQUEST`이고 오류 경로는 `/currentPassword`다. 새 비밀번호가 현재와 같아도 422이고 오류 경로는 `/newPassword`다. 로그인과 같은 계정·접속 주소 시도 제한을 공유한다. 제한 중에는 429 `TOO_MANY_ATTEMPTS`와 `Retry-After`를 받는다.
- 성공하면 200 `SessionInfo`와 새 `cf_session` 쿠키를 받는다. 이 기기의 세션 ID와 CSRF 토큰이 바뀌고, 기존 만료 시각과 2단계 인증 확인 시각은 유지된다. 다른 세션과 이전 쿠키는 바로 쓸 수 없고 이전 비밀번호로 다시 로그인할 수 없다.
- 감사 기록에는 본인 계정의 `PASSWORD_CHANGED` 이벤트와 기록 시각을 남긴다. 비밀번호 값은 응답, 로그, 감사 기록에 남기지 않는다.

### 작업 조회

- 채널 멤버면 볼 수 있다. 목록의 순서는 만든 시각과 작업 ID의 역순이다. 쪽을 넘기는 사이 상태가 바뀐 작업은 `status`로 거른 다음 쪽에서 빠지거나 새로 나올 수 있다.
- `subjectType`은 `CHANNEL`, `TOPIC`, `REVISION` 가운데 하나다. `REVISION`이면 `contentId`와 `revisionId`만, `TOPIC`이면 `topicId`만 있다. `contentId`로 거르면 지난 revision의 작업도 나온다. `topicId`로 거르면 그 주제가 대상인 작업만 나오고 그 주제로 만든 콘텐츠의 작업은 나오지 않는다. 그래서 둘을 함께 보내면 빈 목록이다. 이 채널의 콘텐츠나 주제가 아니면 없는 것과 같게 빈 목록이다.
- 실패한 이유는 `lastErrorCode`와 시도의 `errorCode`에 코드로만 준다. 예외 메시지와 공급사의 응답은 저장하지 않으므로 응답에도 없다.
- 서버가 모르는 종류의 작업은 목록에서 뺀다. 새 버전을 배포하는 동안 이전 버전이 답할 때 생긴다.
- `BLOCKED`와 `APPROVAL_STALE`인 작업은 승인이 무효가 돼 다음 실행을 막은 것이다. `retry`는 409이고 `cancel`만 받는다. 다시 승인하면 새 작업을 만든다.

### 자동 제작 정지 관리자 API

`GET /api/v1/admin/production-pauses`는 관리자가 현재 활성 범위를 읽는 경로다. `200`의 `active`에는 전체(`GLOBAL`), 채널(`CHANNEL`), 공급사(`PROVIDER`), 공개(`PUBLICATION`) 순으로 나온다. 같은 종류에서는 채널 UUID 또는 공급사 코드로 정렬한다. `CHANNEL`에는 `channelId`, `PROVIDER`에는 `provider`가 있다. 적용 중인 범위가 없으면 `active`는 빈 배열이다.

`POST /api/v1/admin/production-pauses`는 관리자 세션, 해당 세션의 `X-CSRF-Token`, `Idempotency-Key`를 요구한다. 본문의 필수 값은 `scope`, `paused`(정지 `true`, 재개 `false`), `reason`이다. `CHANNEL`은 소문자 UUID `channelId`, `PROVIDER`는 영문 대문자로 시작하는 대문자·숫자·밑줄 1~40자의 `provider`만 추가로 받는다. `GLOBAL`과 `PUBLICATION`은 추가 식별자가 없다. 사유는 `MAINTENANCE`, `INCIDENT`, `COST_REVIEW`, `RIGHTS_REVIEW`, `RESOLVED` 중 하나다.

- 인증과 CSRF 확인 뒤 관리자 여부를 먼저 확인한다. 다른 필드, null, 중복 키와 범위·식별자 조합 오류는 400이다. 채널이 없으면 404이고 같은 멱등 범위에서 다른 명령에 키를 쓰면 409다.
- `200`의 `changed`는 최초 명령이 실제 전환을 했는지 여부다. 동일 명령을 다시 보내면 최초 결과를 돌려주며, 그 뒤의 정지나 재개를 되돌리지 않는다. 현재 값은 GET으로 새로 읽는다.
- 실제 전환과 감사 기록은 한 트랜잭션에서 저장한다. 범위, 사유 코드, 행위자, 채널 또는 공급사, 전환 번호와 서버 추적 ID의 저장 규칙은 [정지 상태와 감사 기록](production-pause-persistence.md#트랜잭션과-이력)을 따른다.

전체와 채널의 정지는 작업의 접수를 거절하고, 이미 접수한 작업은 시작하지 않고 `RETRY_WAIT`과 `PRODUCTION_HELD`로 [보류했다가](workflow-design.md#정지한-채널의-명령) 재개하면 잇는다. 공급사까지 세 범위는 공급사 요청의 제출을 막는다. 시작할 때 공급사를 아는 작업은 접수에서도 공급사 정지를 본다. 같은 오류가 이어지거나 결과 불명이 쌓인 채널은 서버가 [스스로 정지](production-pause-policy.md#스스로-정지하는-기준)하고, 응답에는 관리자가 정지한 채널과 똑같이 나온다. 재개도 같은 경로로 한다. 공개에 적용하는 단계와 원격 예약 취소 확인은 후속 범위다.

### 콘텐츠 진행 스트림

`GET /api/v1/contents/{id}/events`는 화면이 다시 읽을 때를 알리는 신호다. 바뀔 때마다 지금 상태 전체를 한 사건으로 보내고 지난 변경은 재생하지 않는다. 받은 사건은 앞의 것을 통째로 대신한다([ADR-058](decisions.md)).

| 줄 | 때와 값 |
| --- | --- |
| `retry:` | 항상 첫 줄. 다시 연결할 때까지의 밀리초. 보통 3000, 자리가 없으면 10000 |
| `event: snapshot` | 처음 한 번, 그 뒤로는 바뀐 뒤 약 1초 안에. `data`는 `{contentId, version, state, revisionNo, jobs}`이고 `jobs`는 현재 revision을 대상으로 하는 작업의 상태별 개수 |
| `id:` | snapshot마다 하나. 콘텐츠의 버전과, 모든 revision을 대상으로 하는 작업의 ID, 상태, generation을 묶은 값으로 만든다. 형식에 기대지 않는다 |
| `:` | 10초 동안 보낸 것이 없을 때의 heartbeat |

- 작업의 상태가 바뀌어도 `version`은 그대로다. 지난 revision의 작업이 바뀌면 `jobs`도 그대로인 사건이 온다. 새 revision 때문에 막힌 작업이 그렇다. 화면은 사건이 올 때마다 콘텐츠와 작업 목록을 다시 읽는다. 한 스트림 안에서 `version`은 줄지 않는다.
- 브라우저가 보낸 `Last-Event-ID`가 지금의 `id`와 같으면 바뀔 때까지 heartbeat만 보낸다. 다르거나 없거나 형식이 틀리면 지금 상태를 보낸다. 400으로 거절하면 `EventSource`가 멈춘다.
- 형식 오류 400, 세션 401, 권한 404는 스트림을 열기 전에 보통의 오류 본문으로 답한다.
- 서버는 1초마다 세션과 멤버십을 다시 확인한다. 로그아웃, 세션 만료, 사용자 비활성, 2단계 인증 대기, 멤버십 상실이면 그 뒤의 변경을 보내지 않고 닫는다. 이유는 알리지 않는다. 다시 연결하면 401이나 404를 받는다. 스트림을 열어 두어도 세션의 만료는 늘지 않는다.
- 스트림은 10분이 지나거나 서버가 멈출 때도 닫힌다. DB를 읽지 못하는 동안에는 heartbeat만 보내고 20초 동안 이어지면 닫는다. DB 연결을 기다리는 동안(최대 30초)에는 heartbeat도 나가지 않는다.
- 서버마다 50개까지 연다. 넘으면 snapshot 하나를 보내고 닫는다. `Last-Event-ID`가 같아도 보낸다. 화면은 10초마다 다시 받는 것과 같다.
- `EventSource`는 연결이 끊기면 스스로 다시 연결하지만 200이 아닌 응답을 받으면 영구히 멈춘다. API나 화면 서버를 다시 띄우는 동안의 500과 502도 그렇다. 그래서 화면은 `readyState`가 `CLOSED`가 되면 `GET /auth/session`으로 세션을 확인하고, 유효하면 간격을 두고 `EventSource`를 새로 연다. 콘텐츠를 조회해 404면 다시 열지 않는다. 새로 연 것은 `Last-Event-ID`를 보내지 않으므로 지금 상태부터 받는다.

### 채널 이름

채널에는 주소에 쓰는 `slug`와 화면에 보이는 `name`이 있다. `slug`는 겹치지 않고 바꿀 수 없다. `name`은 다른 채널과 같아도 되고 `OWNER`가 `PATCH /api/v1/channels/{id}`로 바꾼다.

- `name`은 한 줄 1~100자다. 길이는 코드 포인트로 센다. NFC가 아니거나 공백만 있는 값, 제어 문자, 보이지 않는 태그 문자와 방향 제어 문자는 400이다. 그래서 태그 문자를 쓰는 일부 깃발 이모지(잉글랜드 등)도 받지 않는다. 앞뒤 공백을 포함해 받은 글자를 그대로 저장한다. 폭 없는 글자는 이모지가 쓰므로 막지 않는다. 그래서 눈에 보이지 않는 이름도 저장될 수 있다.
- 채널을 만들 때 `name`을 보내지 않거나 `null`로 보내면 `slug`를 쓴다. 이때 요청 해시는 `name`이 없던 때와 같다.
- 변경은 `name` 하나만 받는다. 지금 이름과 같으면 아무것도 쓰지 않는다. `If-Match`와 `Idempotency-Key`는 받지 않으므로 동시에 바꾸면 나중에 저장한 이름이 남는다. 바꾸기 전과 후의 이름은 감사 기록 `CHANNEL_RENAMED`에 남는다.
- V21은 이미 있는 채널의 이름을 `slug`로 채운다. 이름을 모르는 이전 버전의 API가 채널을 만들어도 트리거가 `slug`를 넣는다. 이전 버전이 저장한 멱등 응답에는 `name`이 없으므로, 응답에 없으면 `slug`를 이름으로 본다.

### 채널과 콘텐츠 보관 (#176)

- `PUT /api/v1/channels/{channelId}/archive`는 OWNER가 채널을 보관한다. `PUT /api/v1/contents/{contentId}/archive`는 EDITOR 이상이 콘텐츠를 보관한다. 같은 주소의 DELETE로 복원한다. 세션과 CSRF 토큰이 필요하다. 비멤버는 404, 역할이 부족하면 403이다.
- 본문과 멱등 키가 필요 없다. 이미 요청한 상태여도 204다. 상태가 바뀔 때만 보관 시각과 감사 기록을 쓰고 콘텐츠라면 version과 ETag가 함께 오른다. 제작 상태, 대본, 승인, 비용, 파일은 유지한다. 채널을 복원해도 개별 보관한 콘텐츠는 보관 상태로 남는다.
- 채널 목록과 채널별 콘텐츠 목록에서 `archived`는 기본 false이고 true이면 보관한 항목만 반환한다. 각 목록은 해당 자원의 `archivedAt`을 기준으로 한다. 미보관은 null이며 이전에 저장한 응답에는 필드가 없을 수 있다. 보관한 채널에서도 목록과 상세, 이력을 읽을 수 있다.
- 콘텐츠 목록의 `q`는 양끝 공백을 뺀 한 줄 1~200자다. 주제 제목과 현재 대본 제목 중 하나에 포함되면 대소문자 구분 없이 찾는다. %와 _도 문자 그대로 찾는다. 상태와 보관 필터를 함께 적용하고 기존 커서 순서를 유지한다.
- 대상의 작업이 종료되지 않았거나 작업에 연결된 외부 요청이 RESERVED, SUBMITTED, UNKNOWN이면 보관할 수 없다. 이전 대본에 연결된 작업도 확인한다. 답변 수신 중이거나 채널에 유효한 업로드 접수가 남아 있어도 보관을 거절한다. 409 `CONTENT_STATE_CONFLICT` 메시지에 이유를 담는다.
- 채널 또는 해당 콘텐츠가 보관 상태면 새 작업과 재시도, 대화와 메시지, 콘텐츠와 대본 추가, 대본 검수 요청, 승인, 채널 파일 접수를 409로 거절한다. 이미 저장한 멱등 응답은 다시 받을 수 있다. 이미 유효한 근거 승인을 다시 승인하거나 지금과 같은 주장 연결을 다시 저장하는 요청은 쓰는 것이 없어 409가 아니라 그 승인이나 연결을 답한다. 주장 연결을 바꾸면 409다. 보관한 채널은 예약 소재 수집에서도 빠진다.

### 장면 영상 도구

- 로그인한 사용자는 `GET /api/v1/video-tools`로 도구 목록을 읽는다. 앱에서 지원하는 세로 9:16 수동 클립은 Muse 4~30초, Google Flow 4~8초다. 이 범위는 앱의 초기 정책이다. 실제 주소와 출력은 #153에서 확인한다. 공식 API와 자체 서버는 연결 전이라 비활성이며 주소와 길이는 null이다. 잔여 크레딧이나 생성 가능 편수를 추정하지 않는다.
- 채널 멤버는 `GET /api/v1/revisions/{revisionId}/scenes/{sceneId}/video-prompt`로 현재 장면의 선택, 복사할 글, 길이(ms), 비율, 목소리를 넣는지(`audio`)와 ETag를 받는다. 비멤버, 지난 revision, 다른 revision의 장면은 404다. `selection.version` 0은 채널 기본값을 따른다. 길이가 맞지 않거나 설명이 없거나 안전하게 옮길 수 없으면 `text`는 null이며 `problem`에 이유가 있다.
- EDITOR 이상은 같은 장면의 `PUT /api/v1/revisions/{revisionId}/scenes/{sceneId}/video-tool`에 `{"tool":"GOOGLE_FLOW"}`와 조회한 `If-Match`를 보낸다. 응답은 조회와 같다. ETag는 `"설정버전-선택버전"`이다. 누락·형식 오류는 400, 비편집자는 403, 버전 충돌은 409, 꺼진 도구나 지원 범위 밖의 길이는 422다. 콘텐츠 행 잠금 안에서 선택을 저장한다. 처음 명시하면 기본값과 같아도 선택을 고정하고 이후 같은 값으로 다시 저장하면 버전을 유지한다.
- 글은 이 대본의 음성 방식([아래](#장면-영상-연결)의 `voiceSource`)을 따른다. ETag에는 들어가지 않으므로 승인이나 반려로 방식이 바뀌어도 ETag가 같을 수 있다.

  | 방식과 도구 | `audio` | 글 |
  | --- | --- | --- |
  | `APP_SPEECH` | false | 소리 없는 영상을 요청한다. 내레이션은 넣지 않는다 |
  | `SCENE_VIDEO`, Muse | true | 한국어 화자 한 명이 글자 그대로 한 번 읽게 한다. 저장한 내레이션을 줄바꿈까지 그대로 `---` 두 줄 사이에 넣는다 |
  | `SCENE_VIDEO`, Google Flow | false | `text`는 null이고 `problem`이 Muse로 바꾸라고 알린다. 도구 선택과 Flow로 만든 영상의 연결은 막지 않는다 |

- 내레이션을 넣을 때는 공백을 뺀 글자 수가 `durationMs / 100`을 넘거나(초당 10자. 권장 속도가 아니라 이보다 빠르면 읽을 수 없다고 보는 상한이다), 주소나 인증 키의 모양이 있거나, 내레이션이나 설명에 `---`가 있으면 `text`가 null이고 `problem`에 이유가 있다. 공개할 문장이라 "토큰" 같은 낱말은 막지 않는다. `Node.js`나 `U.S.`처럼 점 뒤에 영문이 붙는 말은 주소로 보므로 읽는 대로 한글로 적는다. 발음 사전은 적용하지 않는다.
- 영상 설명이 없으면 이미지 설명을 쓴다. 자막, 연결 정보와 다른 장면은 포함하지 않는다. 설명에서 주소 구분자와 인증 표식 등을 거르며, 복사 전 운영자가 민감한 내용이 없는지 확인한다. 직접 만들기와 다운로드는 사용자가 한다. 로그인·생성 요청이나 권리 확인 처리는 하지 않는다.
- 대본 승인과 다른 장면은 유지된다. #46에서 제작 계획을 승인할 때 revision과 각 장면의 `selection`을 고정한다. 실행 전에 달라졌으면 재승인을 받는다([ADR-069](decisions.md)). 현재 API는 계획을 만들거나 승인하지 않는다.

### 장면 영상 연결

채널 멤버는 `GET /api/v1/revisions/{revisionId}/scene-videos`로 현재 대본의 장면을 순서대로 읽는다. 각 장면의 `durationMs`는 목표 길이이고 `video.durationMs`는 운영자가 확인한 영상 길이다. 연결이 없으면 `video`는 null이고 `ready`는 false다. `remainingScenes`는 연결이 없는 장면 수다. `remake`는 운영자가 연결을 푼 뒤 새 영상을 연결하지 않은 장면이면 true다. 감사 기록 `SCENE_VIDEO_UNLINKED`로 판단하며, 새 revision의 장면은 앞 revision의 값을 잇지 않고 false에서 시작한다. 모두 연결해도 권리 확인, 합성, 최종 승인은 따로 필요하다.

`voiceSource`는 이 대본이 따르는 음성 방식이다. [유효한 대본 승인](#대본-승인)이 있으면 승인에 고정한 방식, 없거나 승인에 제작 설정이 없으면 지금 [제작 설정](#채널-제작-설정)의 방식이다. 설정만 바뀌거나, 근거 승인이 끝나 대본 승인이 무효가 되면 콘텐츠 버전이 오르지 않아 `voiceSource`와 `includeSourceAudio`가 달라져도 ETag는 그대로다. 합성은 승인에 고정한 방식만 쓴다.

- EDITOR 이상은 `/api/v1/revisions/{revisionId}/scenes/{sceneId}/video`에 PUT으로 연결·교체하고 DELETE로 연결만 푼다. 두 요청은 CSRF 토큰과 위 조회가 반환한 콘텐츠 ETag를 `If-Match`로 보낸다. 도구 선택용 ETag와 구별한다. 성공하면 조회와 같은 본문과 최신 ETag를 받는다. 원본 파일은 보존한다.
- 비멤버, 지난 revision, 다른 revision의 장면, 다른 채널의 파일은 404다. 두 채널 모두의 멤버여도 같다. 읽기 전용 멤버의 변경은 403, 버전 누락·형식 오류는 400, 오래된 버전이나 보관 상태는 409다.
- PUT에는 같은 채널의 확정된 영상(`READY`, `VIDEO`)의 `assetId`, 실제 사용한 `tool`(`MUSE` 또는 `GOOGLE_FLOW`), 눈에 보이는 워터마크 유무(`visibleWatermark`), 회전을 반영한 표시 크기(`width`, `height`)와 길이(`durationMs`)를 보낸다. 도구 선택과 독립적으로 저장한다. 최종 확인 화면은 응답의 워터마크 표시를 사용한다. 워터마크는 제거하지 않는다.
- 운영자가 파일을 확인해 입력한다. API는 파일을 분석하지 않는다. 종류·확정 상태가 맞지 않거나 입력한 비율이 정확히 세로 9:16이 아니거나 파일 등록 길이와 확인한 길이 중 하나라도 장면보다 짧으면 해당 필드에 이유를 담아 422로 거절한다. 합성 단계(#53)는 실제 파일을 다시 검사하고 전환에 필요한 길이도 확인한다.
- 소리는 선택 필드 둘로 적는다. `hasAudio`는 파일에 소리가 있다는 것, `voiceChecked`는 운영자가 그 목소리를 듣고 장면의 내레이션과 같다고 확인했다는 것이다. 응답에는 항상 있고 적은 적이 없으면 false다.
  - 기록은 파일에 묶인다. 생략하면 같은 파일은 저장된 값을 유지하고 다른 파일은 false가 된다. `hasAudio`를 false로 고치면서 `voiceChecked`를 생략하면 확인도 거둔다. null은 400이다.
  - 소리가 없는데 `voiceChecked`를 true로 보내면 422 `/voiceChecked`다.
  - 파일이 새로 확인되면 감사 기록 `SCENE_VIDEO_VOICE_CHECKED`를 함께 남긴다. 연결 기록과 함께 파일 ID를 적어, 뒤에 파일을 바꿔도 무엇을 확인했는지 안다.
- `includeSourceAudio`는 완성본이 이 영상의 소리를 쓴다는 뜻이다. `voiceSource`가 `SCENE_VIDEO`이고 `hasAudio`와 `voiceChecked`가 모두 true일 때만 true이며 보내면 400이다. 합성은 true인 장면에만 [`sourceAudio`](#렌더-타임라인의-장면--음성--음악)를 넣는다(#53). false면 음소거한다.
- 장면 하나만 교체하는 편집은 같은 자리의 변경 없는 장면에만 연결 정보를 복사한다([ADR-067](decisions.md)). 글과 파일이 그대로이므로 소리의 기록도 함께 복사한다. 전체 대본을 새 revision으로 저장하면 모두 다시 연결한다. 어느 경우에도 #150의 도구 선택 설정은 복사하지 않는다.

콘텐츠 행을 잠근 뒤 연결 변경, 버전 증가, 상태 변경과 감사 기록을 함께 커밋한다. 같은 값의 재저장과 빈 장면 해제는 버전을 유지한다. 실제 변경은 워터마크 표시나 소리의 기록만 고쳐도 합성 준비·합성 중·최종 검수·승인 상태를 `ASSETS_PENDING`으로 되돌린다. 그 이전 상태와 대본 승인은 유지한다. 비공개 업로드 대기 이후, 차단·취소·정정 상태에서는 409로 거절한다.

승인을 저장하는 API는 대본, 근거, 1차 확인, 최종 영상에 있고 공개 승인은 아직 없다. 합성 결과를 받을 때와 최종 영상을 승인할 때 콘텐츠를 잠그고 현재 revision과 장면별 연결 입력이 제작에 고정한 값과 일치하는지 다시 확인한다. 공개 직전에도 같은 확인을 해야 한다. 변경 후 예전 작업이 완료돼도 그 결과로 승인을 복구하거나 공개할 수 없다.

### 채널 제작 설정

채널마다 다른 제작 값을 버전으로 저장한다([ADR-039](decisions.md)). 저장할 때마다 `version`이 1 오르고 이전 버전은 바뀌지 않는다. 모든 채널은 `version` 1을 기본값으로 가지며, 운영자가 저장한 적이 없으면 응답의 `usingDefaults`가 `true`다.

| 필드 | 값 | 기본값 | 읽는 곳 |
| --- | --- | --- | --- |
| `voiceId` | 등록된 음색의 ID 또는 `null`. 설정이 받는 것은 가짜 음성 공급사의 `fake-ko` 하나다. Google 음색은 코드의 음색 표에 있지만 연결을 승인하기 전이라 받지 않는다 | `null` | 음성(#51) |
| `voiceSource` | 완성본에 넣을 목소리가 어디서 오는지. `SCENE_VIDEO`는 가져온 장면 영상에 든 목소리, `APP_SPEECH`는 앱이 대본을 읽어 만드는 음성 | 고르지 않음. `voiceId`가 있으면 `APP_SPEECH`, 없으면 `SCENE_VIDEO`로 읽는다 | 대본 승인, 음성(#51), 완성본의 소리(#320) |
| `captionPresetId` | `workers/render/src/caption-presets.json`의 `id` | `default` | 렌더 타임라인 |
| `targetDurationSeconds` | 30~60. 대본의 목표 길이(초) | 45 | 대본과 장면 |
| `targetSceneCount` | 2~20. 장면 하나의 평균이 3~15초여야 한다 | 8 | 대본과 장면 |
| `defaultVideoTool` | `MUSE` 또는 `GOOGLE_FLOW`. 꺼진 도구는 422 | `MUSE` | 장면 영상 |
| `productionModePriority` | `IMAGE_CENTRIC`(이미지 중심), `AI_VIDEO_INCLUDED`(AI 영상 포함)를 1~2개, 중복 없이 | `["IMAGE_CENTRIC"]` | 제작 계획(#46) |
| `discoveryTime` | 소재를 찾는 시각 `HH:mm` 또는 `null` | `null` | 소재 수집(#47) |
| `dailyTopicCount` | 1~3. 하루에 고르는 소재 수 | 1 | 소재 수집(#47) |
| `defaultPublishTime` | 공개 시각의 기본값 `HH:mm` 또는 `null` | `null` | 예약 공개(#54) |

- 조회는 멤버면 할 수 있고 `ETag`로 `"<version>"`을 준다. 변경은 `OWNER`만 하며 `If-Match`에 그 값을 그대로 보낸다. 없거나 약한 ETag(`W/`), `*`, 여러 값이면 400이고, 현재 버전과 다르면 아무것도 쓰지 않고 409 `VERSION_CONFLICT`다.
- 변경은 모든 필드를 보낸다. 이전 클라이언트가 `defaultVideoTool`이나 `voiceSource`를 생략하면 기존 값을 유지한다. 현재 값과 같으면 새 버전을 만들지 않는다. `Idempotency-Key`는 받지 않는다. 응답을 받지 못했으면 다시 조회해 보낸 값과 비교한다. `voiceSource`를 보냈으면 `voiceSourceChosen`이 `true`인지도 본다.
- 응답의 `voiceSource`는 고른 적이 없어도 지금 쓰는 방식을 답한다([ADR-080](decisions.md)). 고른 적이 없으면 `voiceId`를 바꿀 때 방식도 따라 바뀌고, 요청에 적으면 그 방식을 고른 것이 되어 더는 따라 바뀌지 않는다. 고르지 않은 상태로 되돌리는 요청은 없다. 고른 적 없는 채널에 지금 쓰는 방식을 보내도 고른 것으로 적으므로 버전이 한 번 오른다. 골랐는지는 응답의 `voiceSourceChosen`이 알려 준다. `false`인데 다른 값만 바꿀 때는 조회한 `voiceSource`를 되보내지 말고 생략한다.
- 형식과 범위가 틀리면 400이다. 형식은 맞지만 등록되지 않은 `captionPresetId`와 `voiceId`, 평균 장면 길이를 벗어난 `targetSceneCount`는 422이고 `details`의 `path`로 구분한다.
- 목표 길이와 장면 수는 대본을 만들 때 쓰는 목표다. 실제 길이와 장면은 승인한 대본·장면과 음성 길이가 정한다.
- `productionModePriority`는 제작 계획이 앞에서부터 시도하는 순서다. 한도에 맞는 첫 방식을 고르고, 목록에 없는 방식이나 다른 공급사로 넘어가지 않는다. 맞는 방식이 없으면 멈춘다.
- 시각은 `channels.zone_id`의 벽시계 시각이고 응답의 `zoneId`로 함께 준다. 시간대는 설정에서 바꾸지 않는다. 그날 없는 시각은 건너뛴 만큼 뒤로, 두 번 있는 시각은 앞의 것으로 읽는다(`ZonedDateTime.of`와 같다). 하루 실행은 그 시간대의 날짜로 한 번만 센다.
- `discoveryTime`이 `null`이면 예약 수집을 하지 않는다. 값이 있어도 예약 작업에 동의하지 않았으면 실행하지 않는다(ADR-028). `voiceId`가 `null`이어도 다른 음색으로 대신하지 않는다. `voiceSource`가 `APP_SPEECH`인데 `voiceId`가 `null`인 설정도 저장하며, 음색을 고를 때까지 [대본 승인](#대본-승인)이 422로 막는다.
- 상업 이용 가능 여부는 음색이 아니라 음성을 만든 요금제가 정한다. 설정에서는 막지 않고 음성 파일의 `rightsStatus`와 줄 음성의 상업 이용 판정으로 최종 영상 승인에서 막는다. 최종 영상 승인은 `NarrationCommercialUse`도 함께 부르고, 막힌 줄이 하나라도 있으면 받지 않는다.
- 제작을 기록하는 테이블은 `(channel_id, version)` 복합 FK로 승인할 때의 설정을 가리키고, 그 제작의 작업은 현재 값이 아니라 그 버전을 읽는다. 이 기록은 제작을 시작하는 기능(#53)이 더한다.
- 기본값은 V8의 컬럼 `DEFAULT`에만 있다. 바꿀 때는 migration으로 `DEFAULT`를 바꾸며, 이미 있는 채널은 그대로다.

### 채널 발음 사전

앱이 음성을 만들 때 대본의 표기를 어떻게 읽을지 채널마다 정한다. 바꾸는 규칙은 [발음 사전](speech-pronunciation.md)에 있다.

- 응답은 `channelId`, `version`, `updatedAt`, `entries`(`[{written, spoken}]`, 저장한 순서)다. 저장한 적이 없으면 `version`이 0, `updatedAt`이 `null`, `entries`가 빈 배열이고, 처음 저장할 때 `If-Match: "0"`을 보낸다.
- 변경은 `entries` 전체를 보내고 빈 배열이면 비운다. `If-Match`와 409, `Idempotency-Key`를 받지 않는 것은 [채널 제작 설정](#채널-제작-설정)과 같다. 순서까지 현재 값과 같으면 새 버전을 만들지 않는다.
- `written`과 `spoken`은 한 줄 1~1,000자(코드 포인트)의 NFC 글자다. 제어 문자, 유니코드 태그 문자, 방향 제어 문자는 받지 않는다. 서버가 NFC로 고쳐 저장하지 않는다. 폭 없는 글자와 방향 표시(U+200E, U+200F)는 막지 않아, 붙여 넣은 표기에 섞이면 같아 보여도 대본에서 찾지 못한다. 항목은 500개까지이고 같은 `written`은 한 번만 적는다. 대소문자가 다르면 다른 표기다.
- 어기면 모두 400이고 `details`의 `path`가 `/entries/3/written`처럼 항목을 가리킨다. 개수가 넘으면 `/entries`다. 앞에서부터 100개까지 답하고, 모르는 필드가 많으면 더 적을 수 있다.
- 요청 본문은 64KiB까지라, 항목마다의 한도 안이어도 400일 수 있다. 500개를 채우면 항목 하나가 JSON 문법까지 평균 131바이트쯤이다. 나눠 보내는 길은 없다.
- 이미 저장한 줄 계획과 음성, 작업은 바뀌지 않고 다음 줄 계획부터 쓴다. 새 버전을 만들 때마다 `PRONUNCIATION_DICTIONARY_CHANGED`를 감사에 남기고 항목은 적지 않는다.
- API를 거치지 않고 넣은 사전이 규칙에 어긋나면 줄 계획은 실패한다. 조회는 저장된 `written`과 `spoken`을 그대로 답하고(문자열이 아니면 빈 문자열), 새 버전을 저장하면 풀린다.

### 채널 역할

역할은 `VIEWER` ⊂ `EDITOR` ⊂ `REVIEWER` ⊂ `OWNER` 순서로 앞의 권한을 포함한다. 관리자(`users.is_admin`)는 채널을 만들 수 있을 뿐이고, 멤버가 아닌 채널은 볼 수 없다.

| 행동 | 비멤버 | VIEWER | EDITOR | REVIEWER | OWNER |
| --- | --- | --- | --- | --- | --- |
| 채널 목록(멤버인 채널만) | 빈 목록 | 가능 | 가능 | 가능 | 가능 |
| 작업 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 콘텐츠, revision과 그 차이, 주장 연결, 대본 승인 이력 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 1차 확인 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 1차 확인 접수 | 404 | 403 | 403 | 가능 | 가능 |
| 2차 확인 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 최종 영상 승인과 반려 | 404 | 403 | 403 | 가능 | 가능 |
| 대본 검수 요청 | 404 | 403 | 가능 | 가능 | 가능 |
| 주제 등록, 콘텐츠 생성 | 404 | 403 | 가능 | 가능 | 가능 |
| 작업 접수 | 404 | 403 | 가능 | 가능 | 가능 |
| 소재 후보, 출처, 수집 결과 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 소재 후보 입력과 CSV 가져오기, 선택·보류·제외 | 404 | 403 | 가능 | 가능 | 가능 |
| 소재 출처 등록과 보관 | 404 | 403 | 403 | 403 | 가능 |
| 파일 조회·목록·저장 용량·미리보기·내려받기 | 404 | 가능 | 가능 | 가능 | 가능 |
| 채널 알림 조회와 읽음 표시 | 404 | 가능 | 가능 | 가능 | 가능 |
| 파일 가져오기(접수·올리기·확정) | 404 | 403 | 가능 | 가능 | 가능 |
| 확정한 미사용 수동 업로드 삭제 | 404 | 403 | 403 | 403 | 가능 |
| 음악·효과음 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 음악·효과음 등록 | 404 | 403 | 가능 | 가능 | 가능 |
| 음악·효과음의 권리 확인 | 404 | 403 | 403 | 가능 | 가능 |
| 대화 조회, 프롬프트 내보내기 | 404 | 가능 | 가능 | 가능 | 가능 |
| 본인이 만든 대화에 답변 가져오기 | 404 | 403 | 가능 | 가능 | 가능 |
| 대화 만들기, 답변 중지, 본인이 만든 대화에 메시지 보내기 | 404 | 403 | 가능 | 가능 | 가능 |
| 답변을 초안이나 조사 회차로 저장(대화를 만든 사람이 아니어도) | 404 | 403 | 가능 | 가능 | 가능 |
| 외부 효과가 없는 작업의 재시도, 작업 취소, 콘텐츠 편집과 주장 연결 | 404 | 403 | 가능 | 가능 | 가능 |
| 프롬프트 템플릿과 채널 말투 조회, 미리보기 | 404 | 가능 | 가능 | 가능 | 가능 |
| 프롬프트 템플릿 만들기·고치기·보관 | 404 | 403 | 가능 | 가능 | 가능 |
| 채널 말투 변경 | 404 | 403 | 403 | 403 | 가능 |
| 채널 발음 사전 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 채널 발음 사전 변경 | 404 | 403 | 403 | 403 | 가능 |
| 줄 계획 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 조사 결과와 근거 결정 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 조사 회차의 원문 검토 | 404 | 403 | 403 | 가능 | 가능 |
| 조사 회차의 근거 승인과 반려 | 404 | 403 | 403 | 가능 | 가능 |
| 대본·장면 승인과 반려 | 404 | 403 | 403 | 가능 | 가능 |
| 작업 대조(결과 불명, 외부 효과가 있는 작업의 실패, 사라졌거나 DLT로 간 명령), 공개 승인(P4) | 404 | 403 | 403 | 403 | 가능 |
| 제작 설정 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| 제작 설정 변경 | 404 | 403 | 403 | 403 | 가능 |
| 채널 이름 변경 | 404 | 403 | 403 | 403 | 가능 |
| YouTube 연결 조회 | 404 | 가능 | 가능 | 가능 | 가능 |
| YouTube 연결의 시작, 확인, 해제 | 404 | 403 | 403 | 403 | 가능 |

편집한 사람이 검수자이면 자기 편집을 승인할 수 있다. 한 사람이 운영하는 것을 전제로 하며, 여러 명이 쓰기 전에 다시 정한다.

### ChatGPT 연결

운영자의 ChatGPT 구독을 쓰기 위한 연결이다([ADR-038](decisions.md), [ADR-065](decisions.md)). 앱과 명령의 로그인 절차는 [ChatGPT 연결](chatgpt-connection.md)에 있다.

| 상태 | 뜻 | 다음 |
| --- | --- | --- |
| `DISCONNECTED` | 연결한 적이 없거나 해제함 | 로그인하면 `CONNECTED` |
| `CONNECTED` | 저장한 토큰을 쓸 수 있음 | 갱신 결과를 모르거나 토큰이 폐기되면 `RELOGIN_REQUIRED`, 해제하면 `DISCONNECTED` |
| `RELOGIN_REQUIRED` | 다시 로그인해야 함. 인증 서버에 더 요청하지 않음 | 로그인하면 `CONNECTED`, 해제하면 `DISCONNECTED` |

- 여섯 경로 모두 관리자만 쓰고 아니면 403이다. 로그인은 앱이나 서버의 명령으로 하며 토큰을 올리는 경로는 없다. 응답, 로그, 감사 기록, DB에 토큰, `client_id`, 계정 정보를 넣지 않는다. 로그인 시작의 응답만 예외다. OAuth 규격에 따라 로그인 주소에 `client_id`, 서버 식별자, `state`가 들어 있다. 화면은 이 주소를 여는 데만 쓰고 적거나 저장하지 않는다.
- **로그인 시작**(`POST .../sign-in`)은 새 탭에서 열 `signInUrl`과 5분 뒤인 `expiresAt`을 준다. 로그인이 끝나면 브라우저가 `http://127.0.0.1:1455/auth/callback`으로 이동하고, 운영자의 기기에서는 열리지 않는 것이 정상이다. 시도는 API의 메모리에만 두고 로그인 세션마다 하나다. 다시 시작하면 앞 시도는 쓸 수 없고, API가 다시 시작되면 처음부터 한다.
- **로그인 마치기**(`POST .../sign-in/complete`)는 그 주소 전체를 `callbackUrl`로 받는다. 시작한 로그인 세션에서만 된다. 주소는 값을 읽는 데만 쓰고 서버가 그 주소로 요청하지 않는다. 맞는 주소를 받으면 시도를 먼저 끝낸 뒤 토큰 교환을 한 번만 보내므로, 동시에 보내거나 다시 보내도 교환은 하나다. 성공하면 조회와 같은 본문을 준다. 연결의 주인은 마치기를 보낸 관리자다.
- 로그인하지 못하면 422이고 `details`의 `path`로 다음에 할 일을 구분한다. 여러 개가 함께 올 수 있다. 붙여넣은 주소와 그 안의 값은 되돌려주지 않는다. 400에서도 모르는 필드의 이름을 적지 않는다. 실패한 원인은 API 로그에 정해진 문장과 코드로만 남는다.

| `path` | 뜻 | 다음에 할 일 |
| --- | --- | --- |
| `/callbackUrl` | 이 로그인의 주소가 아님. 주소의 앞부분이나 `state`가 다름 | 시도가 남아 있으므로 맞는 주소를 다시 붙여넣음 |
| `/signIn` | 이 로그인은 끝났음. 시작한 적이 없거나, 5분이 지났거나, 이미 썼거나, 거부했거나, 인증 서버가 거절했거나 닿지 않았거나, 받은 토큰을 확인하거나 저장하지 못함 | 상태를 다시 읽음. 연결되지 않았는데 ChatGPT 설정에 이 앱이 남아 있으면 끊고, 처음부터 다시 로그인. 앞 요청의 응답을 잃고 다시 보냈을 때도 이 답이 옴 |
| `/connection` | 이미 연결됐거나, 토큰 폴더에 이 DB의 연결이 아닌 토큰이 있음. 쓸 수 있는 연결은 덮어쓰지 않음 | 바꾸려면 먼저 해제. 지금 연결의 것이 아닌 토큰은 다른 환경의 것이거나 앞 로그인이 저장 도중 멈춘 것이므로 서버에서 확인 |
| `/remoteConnection` | 교환의 응답을 잃었거나 받은 토큰의 해지를 확인하지 못해 OpenAI 쪽에 연결이 남았을 수 있음 | ChatGPT 설정에서 이 앱의 연결을 확인 |

- 두 경로는 `Idempotency-Key`를 받지 않는다. 받으면 로그인 주소와 붙여넣은 본문의 해시가 DB에 남는다. 마치기의 응답을 받지 못했거나 5xx를 받았으면 다시 보내지 않고 상태를 조회한다. 인증 서버가 느리면 30초를 넘겨 화면 서버가 먼저 끊을 수 있고, 그래도 API는 끝까지 처리한다.
- 로그인은 관리자 로그인으로 된다. 연결 해제는 10분 안의 2단계 인증이 필요하며 인증 서버를 부르기 전에 확인한다. TOTP 미등록이나 확인 만료는 403 `RECENT_MFA_REQUIRED`다. 동의 켜기는 저장하는 트랜잭션에서 현재 세션을 확인한다. TOTP를 등록한 관리자가 10분 안에 확인하지 않았으면 같은 403을 받고, 미등록 관리자는 서버 설정상 2단계 인증 대기가 아닐 때 유효한 세션 쿠키와 CSRF 토큰으로 동의할 수 있다. 동의 끄기와 조회에는 최근 인증을 요구하지 않는다. 명령에는 세션이 없어 확인하지 않는다.
- 조회는 DB의 상태와 토큰 파일을 함께 본다. DB가 `CONNECTED`여도 파일에 같은 연결의 토큰이 없거나, 갱신을 시작했다는 표시가 1분 넘게 남아 있으면 `RELOGIN_REQUIRED`로 답한다. 인증 서버는 부르지 않는다.
- 해제는 인증 서버에 해지를 요청하고, 결과와 상관없이 토큰을 지운다. 토큰 파일을 지우지 못하면 연결은 해제로 바꾸고 500으로 답한다. 다시 해제하면 남은 토큰을 지운다. 갱신 중이던 토큰은 서버에서 이미 바뀌었을 수 있어 해지에 성공해도 `UNCONFIRMED`로 적는다. `remoteRevocation`이 `UNCONFIRMED`이면 ChatGPT 설정에서 앱 연결을 직접 끊어야 한다. 이미 해제됐고 남은 토큰이 없으면 같은 상태를 돌려준다. 감사 기록의 `safe_details`에는 `remoteRevocation`만 넣는다.
- 예약 작업 동의(`scheduledUseConsentedAt`)는 기본이 꺼짐이고 유효한 연결의 소유자인 관리자만 켠다. 처음 켤 때 동의 시각과 `SCHEDULED_USE_CONSENTED` 감사 이벤트를 한 번 기록한다. 켜진 상태에서 반복해서 요청하면 시각을 유지한다. 관리자가 동의를 끄면 이후 예약 작업에서 구독을 쓸 수 없다. 연결 해제, 재로그인 필요, 새 로그인에서도 동의는 꺼진다. 연결되지 않은 상태에서 켜면 422다.
- 구독을 쓰는 코드는 `ChatGptAccess`에서만 access token을 받는다. 요청한 사용자와 예약 작업 여부를 넘기며, 연결한 본인이 아니거나 동의가 없으면 받지 못한다. DB 트랜잭션 안에서는 부르지 않는다. 받은 토큰은 저장하거나 이벤트에 넣지 않는다.
- `PUT`과 `DELETE`는 여러 번 보내도 결과가 같아 `Idempotency-Key`를 받지 않는다.

### YouTube 연결

콘텐츠 채널에 YouTube 채널 하나를 잇는다([ADR-102](decisions.md)). 업로드는 아직 없다. 실제 Google로는 확인하지 않았으므로 P4 전에는 [서버 설정](infra-integration.md#환경-변수)을 비워 둔다.

| 상태 | 뜻 | 다음 |
| --- | --- | --- |
| `DISCONNECTED` | 연결한 적이 없거나 해제함 | 승인을 받으면 `PENDING` |
| `PENDING` | 승인을 받았지만 맞는 채널인지 확인하지 않음. 업로드에 쓰지 못함 | 확인하면 `CONNECTED`, 다시 승인하면 새 `PENDING`, 해제하면 `DISCONNECTED` |
| `CONNECTED` | 확인한 채널에 쓸 수 있음 | Google이 갱신을 거절하면 `RECONNECT_REQUIRED`, 해제하면 `DISCONNECTED`. 연결한 채로 다시 승인할 수 없음 |
| `RECONNECT_REQUIRED` | 승인이 취소되거나 만료되어 토큰을 지움 | 승인을 받으면 `PENDING`, 해제하면 `DISCONNECTED` |

- 채널 멤버는 조회만 하고, 시작·확인·해제는 `OWNER`가 10분 안에 2단계 인증을 확인한 뒤에 한다. 로그인에 2단계 인증을 요구하지 않는 예외는 ChatGPT 연결만의 것이다.
- **시작**은 지금 탭에서 열 `authorizeUrl`을 준다. 일회용 `state`가 들어 있어 저장하지 않으므로 `Idempotency-Key`를 받지 않는다. 다시 시작하면 같은 사용자가 이 채널에서 시작한 앞의 승인은 쓸 수 없다. 시작하지 못하면 422이고 `path`가 `/youtube`면 서버에 설정이 없음, `/connection`이면 이미 연결되어 있어 먼저 해제해야 함이다.
- **콜백**은 시작한 로그인 세션에서 10분 안에 한 번만 된다. 토큰은 한 번만 요청하고, 결과와 관계없이 303으로 `/channels/settings?id=<콘텐츠 채널 ID>&youtube=<결과>`로 보낸다. 시작한 승인을 찾지 못하면 어느 채널인지 몰라 `/channels?youtube=failed`로 보낸다. 주소에는 콘텐츠 채널의 ID와 아래 코드만 넣는다. Google이 준 값과 채널의 이름은 옮기지 않는다. 화면은 이 값을 안내에만 쓰고 상태는 조회로 읽는다. 누구나 만들 수 있는 주소이기 때문이다.

| `youtube` | 뜻 | 화면이 안내할 다음 일 |
| --- | --- | --- |
| `pending` | 승인을 받아 저장함 | 조회한 채널의 이름과 ID를 보여 주고 맞는지 확인받는다. `previousYoutubeChannelId`가 있으면 채널이 바뀐다고 알린다 |
| `denied` | 동의 화면에서 거부함 | 연결하려면 다시 시작한다 |
| `scope` | 필요한 권한 일부를 허락하지 않음 | 다시 시작해 두 권한을 모두 허락한다 |
| `no_refresh_token` | Google이 오래 쓸 수 있는 토큰을 주지 않음 | Google 계정의 연결된 앱에서 이 앱을 지운 뒤 다시 시작한다. 같은 계정으로 이은 다른 콘텐츠 채널도 끊길 수 있다고 알린다 |
| `no_channel` | 승인한 계정에 YouTube 채널이 없음 | YouTube에서 채널을 만들거나 다른 계정으로 다시 시작한다 |
| `many_channels` | 채널이 여럿이라 하나로 정할 수 없음 | 동의 화면에서 채널 하나를 골라 다시 시작한다 |
| `channel_in_use` | 다른 콘텐츠 채널이 이미 연결한 YouTube 채널임 | 그 콘텐츠 채널에서 먼저 해제하거나 다른 채널로 다시 시작한다 |
| `already_connected` | 승인하는 동안 이 콘텐츠 채널이 연결됨 | 지금 연결을 보여 준다. 바꾸려면 먼저 해제한다 |
| `unknown` | 토큰을 요청했지만 Google의 답을 확인하지 못함 | 상태를 조회하고 연결되지 않았으면 다시 시작한다. 안 쓰는 승인이 Google 계정에 남을 수 있다 |
| `failed` | 그 밖의 실패. 만료했거나 이미 쓴 승인, 다른 세션, 보관한 채널, 바뀐 역할, Google의 거절 | 상태를 조회하고 다시 시작한다. 되풀이되면 서버 로그를 확인한다 |

- **확인**은 조회가 준 `connectionId`와 `youtubeChannelId`를 그대로 보낸다. 본 것과 지금이 다르면 409 `VERSION_CONFLICT`이고 다시 조회한다. 같은 값을 다시 보내면 같은 200이다. 저장한 토큰을 서버의 키로 열 수 없으면 422 `/youtube`다.
- **해제**는 토큰을 먼저 지우고 커밋한 뒤 Google에 취소를 요청한다. 200을 받은 것만 `CONFIRMED`이고, 거절·장애·유실·열 수 없는 토큰은 `UNCONFIRMED`다. `UNCONFIRMED`면 Google 계정의 연결된 앱에서 직접 확인하라고 알린다. 다시 해제해도 취소를 다시 보내지 않는다. 취소는 이 앱에 준 승인 전체를 지울 수 있다. 같은 Google 계정으로 이은 다른 콘텐츠 채널이 있으면 그 연결도 끊길 수 있다고 해제하기 전에 알린다.
- **토큰**은 서버 안의 `YouTubeAccess`만 내주고 API로는 주지 않는다. `CONNECTED`가 아니면 `NOT_CONNECTED`, `NOT_CONFIRMED`, `RECONNECT_REQUIRED`로 거절한다. Google의 장애나 유실은 `TEMPORARY`, 서버의 설정이나 키가 틀리면 `UNAVAILABLE`이고 연결은 바꾸지 않는다. Google이 승인이 끝났다고 답하면 토큰을 지우고 감사 기록에 `YOUTUBE_RECONNECT_REQUIRED`를 적는다.
- 보관한 콘텐츠 채널은 시작과 확인이 409 `CONTENT_STATE_CONFLICT`이고 콜백은 `failed`다. 조회와 해제는 보관했거나 서버에 설정이 없어도 된다.
- 토큰, code, `state`, client secret은 응답, 로그, 감사 기록, 오류 문구에 넣지 않는다. 시작의 응답에 있는 `state`만 예외다. 감사 기록의 `safe_details`에는 YouTube 채널 ID와 결과 코드만 넣는다. 실패했는데 승인이 Google에 남았을 수 있으면 `YOUTUBE_AUTHORIZATION_UNUSED`에 `remoteGrant=MAY_REMAIN`을 적는다.

### 알림과 푸시

알림은 알림함에 먼저 저장하고 푸시는 그 사실만 알린다. 푸시가 실패하거나 꺼져 있어도 알림함은 쌓인다([ADR-043](decisions.md)).

| 종류 | 문구 | 대상 |
| --- | --- | --- |
| `FIRST_REVIEW_READY` | 1차 확인을 기다리는 콘텐츠가 있습니다 | `CONTENT` |
| `SECOND_REVIEW_READY` | 2차 확인을 기다리는 콘텐츠가 있습니다 | `CONTENT` |
| `PRODUCTION_STOPPED` | 제작이 멈췄습니다. 확인이 필요합니다 | `NONE`, `CONTENT`, `JOB` |
| `RELOGIN_REQUIRED` | 외부 서비스에 다시 로그인해야 합니다 | `NONE` |
| `QUOTA_OR_CREDIT` | 한도나 크레딧을 확인해야 합니다 | `NONE` |
| `PUBLISHED` | 공개가 끝났습니다 | `CONTENT` |

- 채널 알림은 그 채널의 멤버만 받고 본다. `RELOGIN_REQUIRED`와 `QUOTA_OR_CREDIT`은 채널 없이 만들 수 있고, 그런 알림은 관리자(`users.is_admin`)만 받고 본다. 권한은 알림을 만들 때, 보내기 직전, 조회할 때마다 다시 확인한다.
- 다른 기능은 알릴 일을 저장하는 트랜잭션에서 `NotificationRequests`를 부른다. 채널 알림은 `request`, 채널이 없는 알림은 `requestAccountWide`다. `requestAccountWide`에는 같은 일이면 같은 `eventId`를 넘긴다. 다르면 알림이 또 생긴다.
- 알림의 `subjectId`는 화면이 링크를 만들 때 쓰는 참조다. 대상이 실제로 있는지, 그 채널 것인지는 확인하지 않는다. 화면이 대상을 열 때 권한을 다시 검사한다.
- 끈 종류와 조용한 시간은 푸시에만 적용한다. 조용한 시간은 사용자마다 하나이고 `HH:mm` 두 개와 시간대로 정하며 자정을 넘길 수 있다. 그동안의 푸시는 끝나는 시각으로 미룬다. 조용한 시간을 바꾸거나 없애도 이미 미룬 푸시는 전에 정한 끝 시각에 나간다. 그때도 조용한 시간이면 다시 미룬다.
- 등록은 브라우저의 `PushSubscription` 값(`endpoint`, `p256dh`, `auth`)과 구독할 때 쓴 `applicationServerKey`를 보낸다. 같은 주소를 다시 보내면 갱신이고 `subscriptionId`가 유지된다. 다른 사용자가 같은 기기를 등록하면 이전 구독을 지우고 새 ID를 준다. 한 사용자는 10대까지 등록한다.
- 등록과 삭제는 감사 기록에 남는다. 기기를 넘겨받으면 이전 구독의 삭제도 넘겨받은 사용자의 이름으로 남고, 이전 사용자는 같은 구독 ID의 등록 기록에서 찾는다. 푸시 서비스가 끝낸 구독(404·410)은 감사가 아니라 로그에만 남는다.
- 허용하지 않는 푸시 서비스, 10대 초과, 곡선 위에 없는 키, 서버와 다른 `applicationServerKey`, 꺼진 푸시는 422다.

푸시 본문은 `contracts/push-message-v1.schema.json`이고 기기의 키로 암호화한다. 콘텐츠 제목, 대본, 토큰, 파일 주소를 넣지 않는다. 화면(#55)은 아래를 지킨다.

1. 푸시를 받으면 바로 `showNotification(title, { body, tag, data: { url } })`을 부른다. 모르는 `kind`여도 띄운다. iOS는 받고도 띄우지 않으면 권한을 거둔다. 같은 알림이 두 번 올 수 있으므로 `tag`를 꼭 넣고 `renotify`는 쓰지 않는다.
2. `GET /api/v1/push-subscriptions`의 `applicationServerKey`가 null이면 서버의 푸시가 꺼진 것이므로 등록 버튼을 보이지 않는다.
3. 등록하고 받은 `subscriptionId`를 기기에 보관하고, 로그아웃하기 전에 그 ID로 `DELETE`를 부른다. 로그아웃만으로는 구독이 지워지지 않는다.
4. 화면을 열 때 `applicationServerKey`를 브라우저 구독의 키와 비교해, 다르면 다시 구독해 등록하고 옛 ID를 지운다. 목록에서 `stale`이 `true`인 기기는 다시 등록할 때까지 받지 못한다.
5. iOS는 16.4 이상에서 홈 화면에 설치한 앱만 받는다. manifest의 `display`는 `standalone`이나 `fullscreen`이어야 하고, 권한 요청은 사용자가 버튼을 누른 직후에만 한다.

### GPT 대화

대화의 원본은 우리 DB다. 공급사에는 저장을 요청하지 않는다(`store: false`). 근거와 고른 이유는 [ADR-045](decisions.md)에 있다. 대화의 답변은 사실 근거로 인정하지 않는다.

- 읽기는 채널의 모든 멤버, 만들기와 중지는 `EDITOR`부터 할 수 있다. 메시지는 대화를 만든 사람만 보낸다. 다른 사람의 글이 연결한 사람의 구독 계정으로 나가지 않게 하기 위해서다.
- 메시지 요청에는 `text`와 `template` 중 정확히 하나를 보낸다. `template`이면 서버가 변수를 채운 글이 메시지의 `text`가 된다([프롬프트 템플릿과 채널 말투](#프롬프트-템플릿과-채널-말투)).
- 메시지는 줄바꿈과 탭을 포함해 1~10,000자, 답변은 100,000자까지다. 요청 본문 전체는 다른 요청처럼 64KiB까지다.
- 공급사에는 새 메시지를 포함해 40,000자, 앞 메시지 40개까지 보낸다. 최근 것부터 질문과 답변을 묶어 넣고 넘치는 묶음에서 멈춘다. 답변 글이 없는 묶음은 넣지 않는다. 보내지 않은 앞 메시지 수를 답변의 `omittedMessages`에 남긴다.
- 메시지와 진행 중인 답변을 커밋한 뒤 공급사를 부른다. 도구를 쓰지 않으면 한 번이고, 도구를 쓰면 앞 응답이 온전히 끝났을 때만 결과를 붙인 새 요청이 이어진다. 그 요청을 보내기 직전에 중지, 서버 종료, 공급사의 멈춤을 다시 확인하고, 확인하지 못하면 보내지 않는다. 실패했거나 결과를 모르는 요청은 다시 보내지 않는다. 같은 `Idempotency-Key`로 다시 보내면 공급사를 부르지 않고 저장된 상태를 돌려준다.
- 대화 조회의 한 쪽은 `limit`보다 적을 수 있다. 최근 메시지부터 고르다가 고른 글의 합이 400,000자에 닿으면 멈추고, 적어도 한 건은 준다. 끝은 메시지 수가 아니라 `nextCursor`가 `null`인 것으로 안다.
- 화면은 답변 글 속의 외부 이미지를 불러오지 않는다. 읽은 원문의 지시문에 속은 모델이 대화 내용을 이미지 주소에 실으면, 불러오는 것만으로 밖에 나간다.

#### 제목 변경과 보관 (#177)

- `PATCH /api/v1/conversations/{id}`는 `title` 하나를 필수로 받고 제목을 바꾼 뒤 대화를 200으로 돌려준다. 보관한 대화도 바꿀 수 있다. 제목은 한 줄 1~100자다. 제어 문자, 짝 없는 surrogate, 공백만 있는 값은 400이다. 제목이 같으면 현재 대화를 돌려준다.
- 같은 대화의 `PUT /archive`는 보관, `DELETE /archive`는 복원이다. 두 요청의 응답은 본문 없이 204이며 이미 요청한 상태여도 같다. 보관 시 `archivedAt`에 시각을 기록하고 반복 보관 시 그대로 둔다. 복원하면 `null`이다. 예전에 저장한 대화 생성 응답에는 이 필드가 빠질 수 있다.
- 제목 변경·보관·복원은 `EDIT_CONTENT` 권한이 있는 대화 생성자만 할 수 있다. 세션과 CSRF 토큰이 필요하다. 채널 멤버가 아니면 404, 채널 멤버지만 편집 권한이 없거나 생성자가 아니면 403이다. 세 요청에 `If-Match`와 `Idempotency-Key`는 필요 없다. 실제 변경은 각각 `CONVERSATION_RENAMED`, `CONVERSATION_ARCHIVED`, `CONVERSATION_RESTORED`로 감사 기록에 남는다.
- 채널의 대화 목록에서 `archived=true`는 보관한 대화만, `archived=false` 또는 생략은 미보관 대화만 반환한다. `q`는 양끝 공백을 뺀 한 줄 1~200자다. 대화 제목에 대소문자 구분 없이 포함되는 글을 찾으며 `%`와 `_`도 문자 그대로 비교한다. `contentId`와 함께 거를 수 있고 기존 커서 순서를 유지한다.
- 답변이 진행 중이면 보관은 409 `ANSWER_IN_PROGRESS`다. 120초 넘게 저장이 없는 답변은 `INTERRUPTED`로 끝낸 뒤 판단한다. 보관한 대화에 새 메시지를 보내거나 새 답변을 가져오면 409 `CONTENT_STATE_CONFLICT`다. 이미 저장한 요청은 보관한 뒤에도 같은 키와 요청으로 다시 받을 수 있다. 채널의 기존 권한으로 상세 조회, 프롬프트 내보내기, 답변을 초안으로 저장하는 기능을 계속 쓸 수 있다.

**응답 스트림**: `text/event-stream`이고 `data`는 JSON 한 줄이다. `POST`의 응답이라 `EventSource`가 아니라 `fetch`로 읽는다.

| 사건 | 내용 |
| --- | --- |
| `accepted` | 항상 처음에 한 번. 저장한 사용자 메시지와 답변. 다시 보낸 요청이면 답변의 지금 상태 |
| `delta` | 새로 받은 글 조각 |
| `tool` | 답변이 쓰는 도구의 시작이나 끝. 이름, 상태, 검색어나 주소, 실패 이유, 찾은 결과의 수. 답변에 저장하지 않으므로 다시 보낸 요청에는 오지 않는다 |
| `finished` | 저장까지 끝난 답변 전체 |
| `:` 주석 | 10초 동안 보낸 것이 없을 때의 heartbeat. 화면 서버가 30초 침묵에서 끊는다 |

모르는 이름의 사건은 무시한다. `finished` 없이 끝났으면 결과를 모르는 것이다. `GET /api/v1/conversations/{id}`로 확인하고 자동으로 다시 보내지 않는다. 이 스트림에는 `Last-Event-ID`로 이어 받기가 없다.

**답변 상태**: 끝난 상태는 다시 바뀌지 않는다.

| 상태 | 뜻 |
| --- | --- |
| `STREAMING` | 받는 중. 2초마다 받은 글을 저장하고, 120초 동안 저장이 없으면 서버가 멈춘 것으로 보고 `INTERRUPTED`로 끝낸다. 공급사가 3분 동안 조용하거나 전체가 10분을 넘어도 `INTERRUPTED`다 |
| `COMPLETED` | 공급사가 완료 신호를 보냈거나 사람이 답변을 가져옴 |
| `STOPPED` | 사용자가 중지함. 받은 글은 남는다 |
| `INTERRUPTED` | 도중에 끊겼거나 결과를 모름. 받은 글이 있으면 남는다 |
| `FAILED` | 글을 받지 못하고 끝남 |

`INTERRUPTED`와 `FAILED`에는 `reason`이 있다. 값의 목록은 `openapi.yaml`이 정본이다. 도구를 쓴 뒤 새 글 없이 완료 신호가 오면 `COMPLETED`가 아니라 이유가 `PROVIDER_ERROR`다. 중지를 요청해도 완료가 먼저 처리되면 `COMPLETED`다.

**내보내기와 가져오기**: 연결이 끊기거나 한도에 닿았을 때 사람이 글을 옮겨 대화를 잇는다. 둘 다 공급사를 부르지 않고 연결과 한도를 보지 않는다. 답변을 받는 중이면 409 `ANSWER_IN_PROGRESS`다. 근거와 고른 이유는 [ADR-054](decisions.md)에 있다.

- 내보낸 `text`는 지침, 앞 대화, 출력 형식, 이번 요청의 순서다. 앞 대화는 메시지를 보낼 때와 같은 범위(이번 질문을 포함해 40,000자, 앞 메시지 40개)이고, 넣지 않은 앞 메시지 수가 `omittedMessages`다. ID, 채널, 공급사, 모델은 넣지 않는다. 대화에 적은 비밀값은 찾아 지우지 않으므로 복사하는 사람이 확인한다.
- 마지막 질문에 답변 글이 없으면 그 질문이 `question`이고 `text`도 그 글로 끝난다. 화면은 `text`를 그대로 복사하고, 가져올 때 `question`을 그대로 돌려보낸다. 한도에 닿아 거절된 요청은 저장되지 않아 서버에 없다. 이때는 `question`이 `null`이고, 화면이 입력창의 글을 `text` 뒤에 그대로 붙인다.
- 구분선에는 내보낼 때마다 새로 뽑은 문자열을 넣어, 대화 속의 글이 구분선을 흉내 내지 못하게 한다.
- 가져오기는 질문과 답변을 한 쌍으로 잇는다. 같은 질문이 실패로 남아 있어도 그 쌍은 그대로 두고 새 쌍을 더한다. 가져온 답변은 `COMPLETED`이고 `importedFrom`에 사용자가 고른 서비스가 남는다. `provider`, `model`, `omittedMessages`는 모르는 값이라 0이나 지어낸 이름이 아니라 `null`이다. 템플릿으로 보낸 질문은 변수를 채운 글로 내보내고, 가져온 질문은 사람이 고쳤을 수 있어 `template`도 `null`이다.
- 본문은 1MiB까지이고 60초 안에 모두 와야 하며, 아니면 400이다. 한 서버가 콘텐츠 편집과 대본 초안 저장(`/drafts`)을 합쳐 동시에 4건까지 받고 넘치면 409다.
- 답변은 맨 앞의 BOM 하나를 빼고 줄바꿈을 LF로 맞춘 뒤 1~100,000자다. 줄바꿈과 탭이 아닌 제어 문자, 짝 없는 surrogate, 화면에 보이지 않는 태그 문자(U+E0000~E007F)와 방향 제어 문자(U+202A~202E, U+2066~2069)는 고치지 않고 줄 번호와 함께 400으로 거절한다. 폭 없는 글자는 이모지가 쓰므로 받는다. 태그 문자로 만드는 잉글랜드·스코틀랜드·웨일스 깃발은 거절된다. 질문은 메시지와 같은 규칙이다. 요청 해시는 맞추기 전의 값으로 만들어, 줄바꿈만 달라도 다른 요청이다.
- `format`이 `JSON`이면 내보낸 글이 JSON 객체 하나를 부탁하고, 가져올 때 객체 하나를 찾지 못하면 422(`/answer`)다. `{`로 시작하는 코드 블록이 하나면 그 안에서, 없으면 글의 첫 `{`에서 읽는다. 그런 블록이 둘 이상이거나, 객체 뒤에 쉼표나 세미콜론만 두고 다른 객체가 이어지거나, 배열이거나, 같은 키가 두 번 있으면 고르지 않고 거절한다. `{`로 시작하는 블록 없이 배열인 블록이 있어도 거절한다. 코드 블록 밖의 배열은 첫 객체 바로 앞이나 뒤에 대괄호가 있을 때만 알아본다. 저장하는 것은 찾은 객체가 아니라 받은 글 전체다.
- `SCRIPT_DRAFT`와 `SCENE_DRAFT`는 `JSON`과 같고, 부탁하는 모양이 `script-draft.schema.json`의 객체와 그 장면 하나다. 가져올 때 [초안으로 저장](#답변을-초안으로-저장)할 수 있는지까지 보고, 아니면 같은 위치(`/answer/scenes/2/caption`)의 422다. 저장한 답변은 고칠 수 없으므로 고칠 수 있을 때 알리기 위해서다. 초안을 저장하지는 않는다.
- `RESEARCH_DRAFT`가 부탁하는 모양은 `research-draft.schema.json`의 객체다. 가져올 때는 모양과 글자, 중복만 보고, 원문을 읽었는지와 인용이 맞는지는 [조사 회차로 저장](#답변의-주장을-조사-회차로-저장)할 때 본다. 다른 서비스가 스스로 찾은 원문은 이 대화에서 먼저 읽어 둬야 저장된다.
- `outputRule`은 `text`의 "출력 형식"에 적은 글이다. 앱에서 바로 물을 때는 화면이 직접 쓴 메시지(`text`)의 끝에 이 글을 붙인다. 템플릿 메시지는 서버가 글을 만들어 붙일 수 없다. 템플릿으로 물으려면 템플릿 본문에 이 글을 적는다. 미리보기 글에 붙여 `text`로 보내면 출처에 템플릿 버전이 남지 않는다. 모델이 지킨다는 보장은 없어 저장할 때 다시 확인한다.
- 가져온 글은 믿지 않는 글이다. 서버는 그 안의 지시를 따르지 않고 공급사에는 답변 역할로만 보낸다. 가져오기는 작업, 초안, 승인을 만들지 않는다. 초안은 사람이 답변을 골라 [따로 저장한다](#답변을-초안으로-저장). 공급사의 모델이 그 안의 지시를 따르지 않는다는 보장은 없다.

**한도**: 공급사가 한도에 닿았다고 답하면 답변을 끝내고 `text_provider_pauses`에 멈출 기간을 적는다. 기간은 `Retry-After`를 1분~24시간으로 자른 값이고, 없으면 사용 한도는 1시간, 짧은 요청 제한은 1분이다. 기간이 지나도 자동으로 부르지 않고 사용자가 보낸 다음 메시지가 다시 시도한다. 유료 API나 다른 공급사로 넘어가지 않는다.

### 검색과 원문 읽기

GPT 대화의 모델이 쓰는 도구다. 고른 이유와 한계는 [ADR-055](decisions.md)에 있다. 한도는 코드의 상수다. 답변 하나의 공급사 요청은 8번까지이고, 마지막 요청에는 도구를 주지 않아 모은 자료로 답하게 한다.

| 도구 | 하는 일 | 한도 |
| --- | --- | --- |
| `search_web(query)` | 검색해서 제목, 주소, 요약을 준다 | 답변당 3번. 검색어 200자, 결과 8개, 10초 |
| `read_page(url)` | 웹 문서 하나의 본문을 읽어 저장하고 앞 8,000자를 준다 | 답변당 4번. 압축을 푼 2MiB, 이동 3번, 20초. 저장은 100,000자까지 |

- `read_page`는 사용자가 이번에 함께 보낸 메시지에 적은 주소와, 그 대화의 검색 결과에 있던 주소만 읽는다. 다른 주소는 접속하지 않고 `URL_NOT_ALLOWED`다. 템플릿으로 보낸 메시지는 변수를 채운 글에서 찾으므로 템플릿과 말투에 적힌 주소도 읽는다. 답변에 적힌 주소는 가져온 답변이라도 허용하는 근거가 되지 않는다.
- 80과 443 포트의 `http`, `https`만 읽는다. 이름을 풀어 나온 IPv4 주소 중 하나라도 공인 주소가 아니면 접속하지 않고, 옮겨 갈 때마다 다시 검사한다. IPv6로는 접속하지 않는다. 내부 주소로 풀리거나, `https`에서 `http`, 다른 포트, 한글 도메인으로 옮겨 가면 `BLOCKED_ADDRESS`다. HTML과 일반 텍스트만 받는다.
- 실패하면 모델에 이유만 주고 답변은 이어진다. 검색 실패와 결과 0건은 다르게 알린다. 이유의 목록은 `openapi.yaml`의 `ToolFailure`가 정본이다.
- 부른 결과는 성공과 실패를 한 행씩 남긴다. 인자가 틀렸거나 한도를 넘은 호출은 부르지 않았으므로 남기지 않는다. 도중에 끝난 답변은 마지막 호출의 기록이 없거나 답변이 끝난 뒤에 붙을 수 있다.
- 검색 결과는 근거가 아니다. 근거 후보는 읽어서 저장한 `web_page_versions`뿐이고, `FAKE`는 후보도 되지 않는다. 같은 주소의 본문이 바뀌면 새 버전이고, 같으면 있던 버전을 가리킨다. 이동한 주소, 제목, 게시일은 읽은 기록마다 남는다.
- 저장한 본문은 API로 내보내지 않는다. 화면은 원래 주소를 연다.
- 공급사에 보내는 지침 뒤에 도구의 규칙이 붙는다. 프롬프트 내보내기에는 넣지 않는다. 다른 서비스에는 이 도구가 없다.

### 프롬프트 템플릿과 채널 말투

근거와 고른 이유는 [ADR-053](decisions.md)에 있다.

**템플릿**: 이름(한 줄 1~100자)과 본문(1~6,000자)을 고칠 때마다 다음 `version`이 생기고 이전 버전은 바뀌지 않는다. 채널을 만들면 기본 템플릿 다섯 개(소재 뽑기, 도입부, 45초 대본, 장면 나누기, 글자 없는 이미지·영상 프롬프트)가 들어 있고, 채널이 만든 템플릿과 똑같이 고치고 보관한다.

- 변경은 이름과 본문을 모두 보내고 `If-Match`에 조회한 `ETag`를 넣는다. 규칙은 [채널 제작 설정](#채널-제작-설정)과 같다. 현재 값과 같으면 새 버전을 만들지 않고, `Idempotency-Key`는 받지 않는다. 만들기는 `Idempotency-Key`를 받는다.
- 보관(`PUT .../archive`)하면 목록에서 빠지고, 고치거나 보내거나 미리 볼 수 없다(422). 조회는 된다. `DELETE .../archive`로 되살린다. 둘 다 여러 번 보내도 결과가 같다. 보관과 동시에 보낸 메시지는 접수될 수 있다.
- 다른 채널의 템플릿은 없는 템플릿과 같다. 조회와 변경은 404, 메시지에 쓰면 422다.

**말투**: `tone`(1~1,000자), `audience`(1~500자), `avoid`(한 줄 1~100자를 중복 없이 0~20개). 저장한 적이 없으면 `version`이 0이고 `style`이 `null`이며, 처음 저장할 때 `If-Match: "0"`을 보낸다. 목표 길이와 장면 수는 여기 두지 않고 제작 설정의 값을 읽는다.

템플릿과 말투는 다른 멤버가 쓴 글을 보내게 되므로, 미리보기에서 보이지 않는 유니코드 태그 문자(U+E0000~E007F)와 방향 제어 문자(U+202A~202E, U+2066~2069)가 있으면 저장할 때 400이다.

**변수**: 본문에 `{{이름}}`으로 적는다. 이름은 완성형 한글, 영문자, 숫자, `_`로 1~30자이고, 서로 다른 변수는 20개까지다. 변수로 읽히지 않는 `{{`가 있으면 저장할 때 422다. `채널_`로 시작하는 이름은 채널이 채우고, 아래 밖의 이름은 저장할 수 없다.

| 변수 | 채우는 값 |
| --- | --- |
| `채널_말투`, `채널_시청자` | 말투의 `tone`, `audience` |
| `채널_피할표현` | `avoid`를 한 줄에 하나씩 `- `를 붙여 적음. 비었으면 `없음` |
| `채널_목표길이`, `채널_장면수` | 제작 설정의 `targetDurationSeconds`, `targetSceneCount`. 단위 없는 숫자 |

- 나머지 변수는 요청의 `variables`로 받는다. 값 하나는 1~5,000자이고 요청 본문 전체는 64KiB까지다. 변수를 채운 글이 10,000자를 넘으면 422다.
- 빠진 변수, 템플릿에 없는 변수, 채널이 채우는 변수를 보낸 것, 말투를 저장하지 않은 채널에서 말투 변수를 쓴 것은 모두 422다. 이유를 한꺼번에 주고 `path`에 변수 이름을 적는다(메시지는 `/template/variables/<이름>`, 미리보기는 `/variables/<이름>`). 공급사는 부르지 않는다.
- 변수는 한 번만 채운다. 값 안의 `{{…}}`는 글자 그대로 남는다.

**보내기**: `template`에는 `templateId`, `version`, `variables`를 보낸다. 최신이 아닌 버전도 쓸 수 있다. 미리보기가 준 `textHash`를 함께 보내면, 그 사이 말투나 제작 설정이 바뀌어 글이 달라졌을 때 아무것도 저장하지 않고 409 `VERSION_CONFLICT`다. 보내지 않으면 지금 값으로 채운다. 화면은 미리 본 글을 보낼 때 항상 함께 보낸다. `textHash`의 형식에 기대지 말고 받은 그대로 보낸다. 제목이 없는 대화는 템플릿의 이름이 제목이 된다.

메시지에는 채운 글과 `template: {templateId, version}`이 남는다. 직접 쓴 메시지는 `template`이 `null`이다. 말투는 템플릿의 변수로만 들어가고, 직접 쓴 메시지나 공급사에 보내는 지시문에 따로 붙이지 않는다. 같은 `Idempotency-Key`로 다시 보내면 템플릿을 보관했거나 말투를 바꿨어도 저장된 상태를 받는다.

### 소재 후보와 오늘의 소재

수집한 질문을 후보로 묶고, 하루에 정한 수만큼 골라 주제로 만든다(#47, [ADR-060](decisions.md)). 화면은 #73, 고른 주제의 조사는 #48이다.

**출처**

- `OWNER`가 등록한 RSS 2.0·Atom 주소만 읽는다. RSS 1.0(RDF)은 `FEED_UNSUPPORTED`다. 채널마다 20개까지이고, 보관하면 다음 수집부터 읽지 않는다. 주소는 평문으로 저장하고 모든 멤버에게 보이므로, 토큰이 든 비공개 피드 주소는 등록하지 않는다.
- 접속 규칙은 `read_page`와 같은 코드가 지킨다. 이름을 풀어 나온 IPv4 주소 중 하나라도 공인 주소가 아니면 접속하지 않고, 옮겨 갈 때마다 다시 검사한다. 피드는 `https`의 같은 호스트로만 옮겨 간다. 다른 호스트는 등록하지 않은 주소이므로 `FEED_BLOCKED_ADDRESS`로 끝나고, 옮겨 간 주소를 새로 등록해야 한다. 출처 하나를 읽는 데 20초, 크기는 2MiB까지다.
- 실패 코드는 `FEED_BLOCKED_ADDRESS`, `FEED_UNREACHABLE`, `FEED_TIMEOUT`, `FEED_TOO_MANY_REDIRECTS`, `FEED_HTTP_STATUS`, `FEED_TOO_LARGE`, `FEED_UNSUPPORTED_TYPE`(모르는 압축), `FEED_UNSUPPORTED`(피드가 아님), `FEED_MALFORMED`, `FEED_TOOL_ERROR`와 `FEED_READ_FAILED`(서버 안의 오류)다. 더해질 수 있으므로 화면은 모르는 코드도 실패로 보인다. 주소는 코드와 로그에 넣지 않는다.
- 항목에서 제목, 링크, 발행 시각만 저장하고 요약과 본문은 저장하지 않는다. 링크는 보여 주기만 하고 접속하지 않는다.
- 출처 하나가 실패해도 나머지를 계속 읽고 작업은 성공한다. 실패한 출처와 코드는 최근 수집 결과에 남는다. 같은 작업을 다시 실행하면 성공한 출처는 건너뛴다.
- 피드의 제목과 등장 횟수는 관심 신호다. 사실의 근거로 쓰지 않는다. 다른 채널의 제목이나 대본을 베끼지 않는다.

**묶기** — `(채널, 질문 해시)`가 같으면 한 후보다. 해시는 `question-v1`이고 아래 차이만 무시한다.

| 묶는다 | 묶지 않는다 |
| --- | --- |
| 대소문자, 전각과 반각, 문장부호, 띄어쓰기 | 낱말이나 어순이 다름(`AI가 사람을`, `사람이 AI를`) |
| `은 는 이 가`를 바꾸거나 생략함. 주제나 주어가 따로 없으면 `을 를`도 같다. 의문 어미 | 주어가 있는 문장의 목적어(`중국이 미국을`, `중국을 미국이`)와 그 밖의 조사가 다르거나 생략됨 |
| `왜`, `어떻게`의 위치, `정말`, `과연`, `도대체` | 기호로 구별되는 이름(`C++`, `C#`, `C`), `~한 이유`처럼 질문이 아닌 표현 |

조사는 앞 글자의 받침과 맞을 때만 뗀다. `소설가는`은 `소설가`이고 `소설`이 아니다. `고양이 왜`와 `고양은 왜`처럼 받침까지 맞으면 구별하지 못한다. 애매하면 묶지 않는다. 잘못 묶인 질문은 이미 제외한 후보에 들어가 보이지 않게 되기 때문이다. 묶이면 신호만 더하고 상태는 그대로 둔다. 메모는 기존 후보의 것이 비어 있을 때만 채우고, 있으면 새 메모를 저장하지 않는다. 응답의 `merged`와 기존 후보의 상태로 알린다.

**점수** — `score-v1`. 만점은 관심 25, 일반인 관련성 25, 교육적 가치 15, 시각화 가능성 15, 근거 접근성 20이다.

- 사람이 매긴 0~5점을 먼저 쓴다. 없으면 관심만 자동으로 매긴다. 서로 다른 등록 출처 한 곳에서 나오면 10점, 두 곳 20점, 세 곳 이상 25점이다. 보관했다가 다시 등록한 같은 주소는 한 곳으로 센다.
- 확인하지 못한 항목은 `null`이고 0점이 아니다. 응답은 확인한 점수의 합(`points`)과 그 항목들의 만점(`knownMaximum`)을 함께 준다.
- 순서를 정할 때만 미확인 항목을 만점의 40%로 본다. 출처 한 곳에서 나온 관심 점수와 같은 비율이라, 신호가 하나 붙었다고 순위가 내려가지 않는다. 가중치와 비율은 가설이고 조회수를 예측하지 않는다.

**상태**

| 지금 | `select` | `hold` | `reject` |
| --- | --- | --- | --- |
| `OPEN` | `SELECTED` | `HOLD` | `REJECTED` |
| `HOLD` | `SELECTED` | 409 | `REJECTED` |
| `REJECTED` | 409 | `HOLD`. 주제가 있던 후보는 409 | 409 |
| `SELECTED` | 409 | 409 | `REJECTED`. 주제에 콘텐츠가 없을 때만이고 주제도 `REJECTED` |

선택은 같은 트랜잭션에서 `TRIAGED` 주제를 만든다. 주제 승인은 아니다(ADR-027). 허용하지 않는 전이는 `TOPIC_CANDIDATE_STATE_CONFLICT`다.

**예약 실행**

- `discoveryTime`이 있고 예약 작업에 동의한 연결이 살아 있으면 채널 시간대의 날짜마다 한 번 실행한다. 시각이 지난 뒤 6시간 안에 시작하지 못하면 그날은 건너뛴다. 오늘 시각이 지난 뒤에 처음 설정해도 6시간 안이면 바로 실행한다. 실행한 뒤에 시각을 바꾸거나 작업을 취소해도 그 날짜는 다시 실행하지 않는다.
- 수집이 끝나면 `dailyTopicCount`만큼 고른다. 확인을 기다리는 것이 3건이면 고르지 않고 `WAITING_LIMIT`, 고를 후보가 없으면 `NO_CANDIDATE`, 더 늦은 날짜의 실행이 이미 있으면 `SUPERSEDED`다.
- 확인을 기다리는 것은 `AWAITING_SCRIPT_REVIEW`, `REVIEW_REQUIRED`, `PUBLISH_APPROVAL_REQUIRED`인 콘텐츠와, 선택했지만 아직 콘텐츠가 없는 후보를 더한 수다. 뒤의 것을 세지 않으면 조사(#48)가 생기기 전까지 주제가 날마다 쌓인다. 보관한 콘텐츠는 세지 않고, 되돌리면 다시 센다. 콘텐츠를 보관한 소재는 아직 콘텐츠가 없는 후보로 돌아가지 않는다. 사람의 선택은 이 수로 막지 않는다.
- 사람이 접수한 실행은 모으기만 하고 고르지 않는다.

### 조사 결과 조회

`GET /api/v1/topics/{id}/research`는 저장된 조사 회차 하나를 읽는다(#48). 조사를 시작하거나 근거를 승인하지 않는다. 채널의 모든 멤버가 볼 수 있고, 주제가 없거나 멤버가 아니면 같은 404다.

- `researchRevision`이 없으면 가장 최근 회차다. 없는 회차는 404, 1 이상의 정수가 아니면 400이다. 조사한 적이 없는 주제를 회차 없이 읽으면 200이고 `latestRevision`, `lastDecision`, `research`가 null이다.
- `verificationStatus`는 저장하지 않는다. 조회한 시각(`checkedAt`)에 [판정 순서](claim-evidence-validation.md#판정-순서)로 계산하므로, 근거가 만료되면 같은 회차도 다음 조회부터 달라진다. 모델이 제안한 상태는 쓰지 않는다.
- `relation`은 제출한 관계이고 `review.finding`은 검토한 결과다. 둘은 다를 수 있다. 검토한 기록이 없으면 `review`가 null이다.
- `url`, `provider`, `versionNo`, `fetchedAt`은 저장된 원문 버전의 값이다. 가짜 원문은 `provider`가 `FAKE`다. 원문의 본문은 응답에 없다.
- `omittedRefutations`는 마지막으로 있던 회차에 반박 근거가 있었고 이 회차에 같은 `claimId`가 없는 주장이다. 반박 근거는 검토한 `finding`이 `REFUTES`이거나, `relation`이 `REFUTES`인데 사람이 위치를 확인하고 다른 `finding`으로 검토하지 않은 것이다. 항목은 `{researchRevision, claimId, version, statement, scope, refutingEvidenceCount, confirmed}`다. `researchRevision`은 그 주장이 마지막으로 있던 회차다. 사람이 반증으로 검토한 것(`confirmed`)이 먼저이고 그 안에서 최근 회차부터 200개까지 준다. 전체 수는 `omittedRefutationCount`다. 뺐던 주장을 다시 넣으면 새 `claimId`가 되고 앞의 반박은 붙지 않으므로 이 목록에 계속 나온다. 문장을 고치거나 주장을 빼면 `claimId`가 이어지지 않아 반박이 함께 빠지므로 사람에게 보여 주는 목록이다. 검증 상태를 바꾸지 않는다. 이 목록과 전체 수는 근거 승인의 해시에 들어가고, 200개를 넘으면 그 회차를 승인할 수 없다. 조회는 그대로 된다.
- [근거 승인](#근거-승인)에 쓰는 값도 준다. `lastDecision`은 주제에 마지막으로 내린 결정의 `{approvalId, researchRevision, decision, decidedAt}`이고 결정한 사람과 메모는 없다. 나머지는 `research` 안에 있다.
  - `evidenceSubjectHash`는 그 회차의 승인 해시다.
  - `approvalProblems`는 최근 회차를 지금 승인할 수 없는 이유 전부이고, 비어 있으면 승인할 수 있다. 저장한 뒤에 교체된 원문은 `verificationStatus`에 드러나지 않아 `SUPPORTED`인 주장도 여기에 나올 수 있다. 채널의 보관은 보지 않는다. 지난 회차는 승인할 수 없으므로 판정하지 않고 null이다.
  - `effectiveApprovalId`는 그 회차의 지금 유효한 근거 승인이다. 지난 회차는 항상 null이다. 승인한 뒤 주제를 보류하거나 반려해도 그대로이고 그때는 `approvalProblems`에 `topicId`가 나오므로 둘을 함께 본다.
  - 네 필드 모두 이 API와 함께 생겼다. 배포하는 동안 앞의 버전이 답한 응답에는 없을 수 있고, 없으면 승인할 수 있다고 보지 않는다.

### 원문 검토 저장

`POST /api/v1/topics/{id}/research-reviews`는 사람이 원문을 보고 검토한 결과를 다음 조사 회차로 저장한다([ADR-074](decisions.md)). `REVIEWER`부터 할 수 있고 `Idempotency-Key`가 필요하다. 응답은 201 `{topicId, researchRevision}`이고 `Location`은 새 회차의 조회 경로다.

```json
{
  "researchRevision": 3,
  "sources": [{"sourceVersionId": "…", "sameOriginAs": null}],
  "reviews": [{"claimId": "…", "evidenceIndex": 0, "finding": "DIRECT", "locatorConfirmed": true, "rightsConfirmed": true, "expiresAt": null}]
}
```

- `researchRevision`은 지금 가장 최근 회차여야 한다. 그 사이 새 회차가 생겼거나 조사한 적이 없으면 409 `VERSION_CONFLICT`다. 검토한 회차는 고치지 않는다. 주장과 근거가 같은 다음 회차에 앞의 검토와 파일 연결을 잇고, 이번에 적은 근거의 검토만 바꾼다.
- `evidenceIndex`는 조회 응답의 `evidence` 배열에서 0부터 센 순서다. 없는 주장이나 순번, 가짜 원문, 같은 근거를 두 번 적은 것은 위치를 알리는 422다. 한 주장이 같은 원문의 같은 위치를 여러 번 인용했으면 검토는 하나다. `expiresAt`은 null이거나 지금보다 뒤의 UTC 시각이다.
- 모든 필드가 필수이고 `sameOriginAs`와 `expiresAt`은 null도 적어야 한다. 본문은 64KiB까지라 근거 300개쯤이 한도다. 더 많으면 나눠 보낸다. 앞에서 저장한 검토는 다음 회차로 이어진다.
- 반증(`REFUTES`)으로 검토한 근거는 위치를 확인하고 다른 결과를 적어야 바꿀 수 있다. `UNCHECKED`나 `locatorConfirmed: false`로 바꾸면 422(`/reviews/0/finding`)다. 원문이 고쳐져 반박이 없어진 경우를 따로 적는 방법은 아직 없다.
- `sources`는 원천이 없는 원문이나, 이 회차에 `DIRECT` 검토가 없던 원문을 `DIRECT`로 검토할 때 그 원천을 적는 곳이다. 빠뜨리면 422(`/sources`)이고 이유에 그 버전의 ID가 있다. 독립 원천으로 세는 것은 `DIRECT`뿐이라, 다른 주제에서 원천을 정했거나 주소가 같은 버전에서 이어받은 원문도 이때는 적는다. 이 회차의 다른 원문과 견준 적이 없을 수 있어서다. 원천이 정해진 원문의 다른 결과(`REFUTES` 등)는 적지 않아도 저장된다. 원천은 채널 안에서 원문 버전마다 한 번 정하면 바뀌지 않는다.
- `sameOriginAs`가 null이면 이 회차의 다른 원문과 따로 된 원자료임을 사람이 확인했다는 뜻이다. 원천이 없던 원문이면 채널에서 따로 된 원천으로 고정된다. 재인용이나 옮긴 글이면 같은 원자료인 원문 버전 하나를 적어 묶는다. 이 채널에서 원천을 정한 원문이면 이 회차에 없어도 되고, 아니면 이 회차가 인용하고 같은 요청에 null로 적혀 있어야 한다. 이미 정한 원천과 다르거나, 자기 자신이나 다른 원문을 다시 가리키는 원문을 적으면 422다. 독립인지 확인하지 못했거나 재인용인데 원천이 이미 따로 정해져 있으면 `DIRECT`로 검토하지 않는다. 원천이 없는 원문은 독립인지 확인해야 반증도 적을 수 있다. 잘못 정한 원천을 고치는 방법은 아직 없다.
- 원문이 교체됐는지는 요청으로 받지 않는다. 채널이 그 주소를 가장 최근에 성공해 읽은 버전이 아니면 `superseded`가 true다. 이어진 검토도 회차를 만들 때마다 다시 정한다. 저장한 뒤에 원문이 바뀌면 다음 회차부터 반영된다.
- `HOLD`와 `REJECTED` 주제는 422(`topicId`), 보관한 채널은 409 `CONTENT_STATE_CONFLICT`다. 감사 기록 `RESEARCH_REVIEWED`에는 주제의 ID, 회차, 개수만 남는다.
- 작업, 이벤트, 승인을 만들지 않고 주제의 상태를 바꾸지 않는다. 모든 주장이 `SUPPORTED`여도 근거 묶음을 승인한 것이 아니다. 승인은 [근거 승인](#근거-승인)으로 따로 한다. 새 회차가 생기므로 앞 회차의 근거 승인은 무효가 된다.

### 근거 승인

`POST /api/v1/topics/{id}/evidence-approvals`는 주제의 가장 최근 조사 회차에 내린 결정을 기록한다([ADR-079](decisions.md)). `REVIEWER`부터 할 수 있고 `Idempotency-Key`가 필요하다. 본문은 [조사 결과 조회](#조사-결과-조회)가 준 값을 그대로 옮긴다.

```json
{"decision": "APPROVE", "subjectVersion": 4, "subjectHash": "…", "lastDecisionId": null, "notes": "표를 확인했다"}
```

| 필드 | 값 |
| --- | --- |
| `subjectVersion` | `research.researchRevision` |
| `subjectHash` | `research.evidenceSubjectHash`. 규칙은 [조사 회차의 승인 기록](claim-evidence-store.md#조사-회차의-승인-기록)에 있다 |
| `lastDecisionId` | 검수하면서 본 `lastDecision.approvalId`. 결정이 없던 주제면 null이거나 보내지 않는다 |
| `notes` | 1~2,000자. 없어도 된다 |

응답은 201 `{approvalId, subjectId, subjectVersion, subjectHash, decision, decidedAt}`이다. `subjectId`는 주제, `subjectVersion`은 회차다. 작업, 이벤트를 만들지 않고 주제와 콘텐츠의 상태를 바꾸지 않는다. 연결 묶음이 있는 [대본의 승인](#대본-승인)이 이 승인을 확인한다. 거절은 아래 순서로 본다.

1. 주제가 없거나 멤버가 아니면 404, 역할이 부족하면 403이다. 같은 키를 다른 요청에 쓰면 409 `IDEMPOTENCY_CONFLICT`다.
2. 가장 최근 회차가 아니거나, 해시가 지금과 다르거나, 조사한 적이 없으면 409 `APPROVAL_STALE`이다.
3. `APPROVE`인데 `HOLD`나 `REJECTED` 주제면 422(`topicId`)다. 그다음 승인할 수 없는 회차면 422다. `path`는 확인되지 않은 사실 주장이나 반증으로 검토한 근거가 있는 주장이면 `/claims/{index}`(조회의 `claims` 순서, 0부터), 빠진 반박을 다 보여 줄 수 없으면 `/omittedRefutations`다. 앞의 100개까지 답한다.
4. `APPROVE`인데 `lastDecisionId`가 지금의 마지막 결정이 아니면 409 `APPROVAL_STALE`이다. 그사이 내린 반려를 모르고 덮지 않게 한다.
5. 보관한 채널에 결정을 새로 쓰려 하면 409 `CONTENT_STATE_CONFLICT`다. 승인하는 사이 원문의 본문이 바뀌었으면 409 `APPROVAL_STALE`이다. 2부터 5까지의 거절은 저장하는 것이 없어 고친 뒤 같은 키로 다시 보낼 수 있다.

- **이미 유효한 승인을 다시 승인하면 새로 쓰지 않고 그 승인을 답한다.** 4와 5보다 먼저 보므로 `lastDecisionId`가 다르거나 채널을 보관했어도 201이다. 3은 앞서 보므로 보류하거나 반려한 주제면 유효한 승인이 있어도 422다. 이번에 보낸 메모와 보낸 사람은 남지 않는다.
- 반려는 승인을 거두는 길이라 3과 4를 보지 않는다. 승인할 수 없는 회차나 보류하거나 반려한 주제에도 기록한다.
- 승인은 새 회차가 생기거나, 반려하거나, 검토가 만료되거나, 검토한 원문의 본문이 바뀌면 무효가 된다. 본문이 돌아와도 되살아나지 않는다. 지금 유효한지는 조회의 `effectiveApprovalId`로 본다. 같은 키로 다시 보낸 요청은 무효가 된 뒤에도 처음의 201을 그대로 답한다.
- 결정한 사람과 메모는 응답에 없다. 감사 기록 `EVIDENCE_APPROVED`와 `EVIDENCE_REJECTED`에는 결정한 사람, 승인의 ID, 회차, 빠진 반박의 수가 남고, 메모는 결정에만 남는다.

### 답변의 주장을 조사 회차로 저장

`POST /api/v1/conversations/{id}/research-drafts`는 사람이 고른 답변의 주장과 인용을 주제의 새 조사 회차로 저장한다([ADR-072](decisions.md)). 본문은 `{messageId, topicId}`이고 `EDITOR`부터 할 수 있다. 응답은 201 `{topicId, researchRevision, claimCount, evidenceCount, carriedEvidenceCount}`이고 `Location`은 그 회차의 조회 경로다.

- 답변의 JSON은 `research-draft.schema.json`의 객체 하나다. 찾는 규칙과 글자 규칙, 끊긴 답변의 처리는 [답변을 초안으로 저장](#답변을-초안으로-저장)과 같다. `statement`와 `scope`는 한 줄이고 `quote`는 줄바꿈을 쓸 수 있다. 검증 상태나 검토 결과를 적은 답변은 모르는 필드로 거절한다.
- `url`은 이 대화에서 고른 답변까지 `read_page`로 읽은 주소여야 한다. 한글이 든 주소도 정규화해 찾고 가장 최근에 성공한 읽기의 원문 버전을 쓴다. 그 버전이 가짜 공급사의 것이면 앞의 버전으로 내려가지 않고 거절한다. 검색 결과에만 나온 주소, 다른 대화나 뒤의 답변에서 읽은 주소는 422(`/answer/claims/0/evidence/1/url`)다.
- `quote`는 그 버전의 저장된 본문에 있어야 한다. 이어진 공백과 줄바꿈은 한 칸으로 보고, 앞뒤 공백은 빼고, NFC로 맞춰 견준다. 대소문자와 문장부호까지 같아야 한다. 없으면 422(`.../quote`)다. 공백을 줄여 10자가 안 되는 인용도 거절한다.
- 문장, 범위, 유형이 같은 주장이 둘이거나 한 주장에 같은 원문의 같은 인용이 둘이면 뒤의 위치를 알리는 422다. 틀린 곳이 많으면 앞의 100개만 답한다. 이유와 로그에 원문, 인용, 주소를 적지 않는다.
- `topicId`는 대화와 같은 채널의 주제여야 하고, 대화가 콘텐츠에 연결돼 있으면 그 콘텐츠의 주제여야 한다. `HOLD`와 `REJECTED`에는 저장하지 않는다. 모두 422(`/topicId`)이고 다른 채널의 주제는 없는 주제와 구분하지 않는다. 보관한 채널은 409 `CONTENT_STATE_CONFLICT`다.
- 저장한 근거의 `locator`는 인용한 글, `url`은 저장된 원문의 주소, `relation`은 답변이 적은 값이다. 주소의 쿼리도 그대로 저장되고 멤버에게 보인다. 서버는 쿼리를 거르거나 막지 않으므로, 운영자는 토큰이나 서명이 든 주소를 읽게 하지 않는다. 새로 넣은 근거에는 검토 기록이 없어 그 근거가 있는 주장은 검토할 때까지 `SUPPORTED`가 아니다.
- 회차 번호는 최근 회차의 다음이다. 직전 회차에 문장, 범위, 유형이 같은 주장이 있으면 `claimId`와 `version`을 이어 쓴다. 같은 답변을 새 키로 다시 보내면 새 회차가 된다.
- 이어 쓰는 주장에서 원문 버전과 `locator`까지 같은 근거의 [검토](#원문-검토-저장)와 파일 연결은 새 회차로 이어진다. 다른 근거로 옮기지 않는다.
- 이어 쓰는 주장의 직전 회차에 [반박 근거](#조사-결과-조회)가 있는데 답변에 같은 원문 버전과 `locator`가 없으면, 그 근거를 검토와 파일 연결까지 함께 뒤에 붙인다. 이 대화에서 읽지 않은 원문이어도 같다. 붙인 수가 `carriedEvidenceCount`이고 `evidenceCount`에도 들어간다. 붙인 뒤 50개를 넘으면 422(`/answer/claims/0/evidence`)다. 반박으로 제출한 근거를 검토 없이 다른 `relation`으로 바꿔 적으면 `REFUTES`로 저장한다. 사람이 위치를 확인하고 반증이 아니라고 검토한 근거는 붙이지도 되돌리지도 않는다. 고치거나 뺀 주장의 반박은 붙이지 않고 조회 응답의 `omittedRefutations`에 나온다.
- 답변 속의 지시는 따르지 않는다. 공급사와 검색을 부르지 않고 작업, 이벤트, 승인을 만들지 않으며 주제의 상태를 바꾸지 않는다. 감사 기록 `RESEARCH_DRAFT_SAVED`에는 대화와 메시지의 ID, 회차, 개수만 남는다.

### 조사 작업의 접수

`POST /api/v1/topics/{id}/research-jobs`는 주제의 조사 작업(`TOPIC_RESEARCH`)을 접수한다([ADR-089](decisions.md)). `EDITOR`부터 할 수 있고 `Idempotency-Key`가 필요하다. 본문은 `{"subjectVersion": 0}`이고 요청할 때 본 가장 최근 조사 회차다. [조사 결과 조회](#조사-결과-조회)의 `latestRevision`이고 조사한 적이 없으면 0이다. 응답은 202 `{jobId, status, statusUrl}`이고 `Location`은 `statusUrl`과 같다.

**아직 켜지 않는다.** 실행은 조사 회차를 저장하는 데까지만 있고 그 뒤 작업은 `FAILED`(`RESEARCH_STAGE_UNSUPPORTED`)로 끝난다. 조사를 켠 worker가 없으면 `READY`로 남는다. 그래서 API는 [`RESEARCH_JOB_ACCEPT`](infra-integration.md#조사-작업을-켜기-전에)가 `true`인 환경에서만 받는다. 거절은 아래 순서로 본다.

1. 주제가 없거나 멤버가 아니면 404, 역할이 부족하면 403이다. 같은 키를 다른 요청에 쓰면 409 `IDEMPOTENCY_CONFLICT`다. 같은 키로 다시 보낸 요청은 접수를 끈 뒤에도 처음의 202를 받는다.
2. 이 환경이 조사를 접수하지 않으면 409 `JOB_STATE_CONFLICT`다.
3. 가장 최근 회차가 아니면 409 `VERSION_CONFLICT`다.
4. 이 주제에 끝나지 않은 조사 작업이 있으면 409 `JOB_STATE_CONFLICT`다. `NEEDS_RECONCILIATION`이나 `BLOCKED`처럼 사람을 기다리는 작업도 끝나지 않은 것이다. 실행 중에 취소한 작업은 `ABANDON`으로 닫아도 앞의 lease가 끝날 때까지(최대 60초) 끝나지 않은 것으로 본다. 그동안 앞의 실행이 요청을 보낼 수 있다.
5. `HOLD`나 `REJECTED` 주제이거나 가장 최근 회차의 근거 승인이 유효하면 422(`topicId`)다. 승인한 근거를 다시 조사하려면 먼저 [반려](#근거-승인)로 거둔다. 이미 무효가 된 승인은 막지 않는다.
6. 제작을 정지했으면 409 `JOB_STATE_CONFLICT`, 보관한 채널이면 409 `CONTENT_STATE_CONFLICT`다.

- 접수하면 작업과 같은 ID의 [실행](#조사-실행의-조회)이 같은 트랜잭션에 하나 생긴다. 거절하면 작업, 명령, 실행, 감사, 멱등 기록이 모두 남지 않는다. 고친 뒤 같은 키로 다시 보낼 수 있다.
- 접수는 주제의 상태를 바꾸지 않고 조사 회차도 만들지 않는다. 주제 승인도 요구하지 않는다([ADR-027](decisions.md)).
- `SUCCEEDED`, `FAILED`, `CANCELLED`로 끝났으면 다른 키로 다시 접수한다. 실패한 작업을 둔 채 새로 접수했으면, 새 작업이 끝날 때까지 앞 작업의 `REDISPATCH`는 409 `JOB_STATE_CONFLICT`다.
- 외부 효과가 있는 작업이라 `retry`는 받지 않는다. 실패한 작업은 OWNER가 [`reconcile`](workflow-design.md#사람이-하는-재처리)로 연다.
- 접수할 때 본 조건은 그 뒤에 바뀔 수 있다. 접수한 작업이 있어도 근거를 승인하거나 소재 후보를 제외해 주제가 `REJECTED`가 될 수 있고, `REDISPATCH`는 회차와 승인을 다시 보지 않는다. 결과를 저장하는 쪽이 다시 확인한다([워크플로 설계](workflow-design.md#지금-구현된-범위)).
- 작업의 상태는 [작업 조회](#작업-조회)의 `topicId`로, 단계와 결과는 [조사 실행의 조회](#조사-실행의-조회)로 본다.

### 조사 실행의 조회

`GET /api/v1/topics/{id}/research-runs`는 주제의 조사 실행을 최근에 접수한 것부터 준다([ADR-092](decisions.md)). 채널 멤버면 볼 수 있고 쪽을 넘기는 방법은 다른 목록과 같다. 주제가 없거나 멤버가 아니면 같은 본문의 404다.

**지금 실행은 `DRAFT`나 `REWRITE` 앞에서 멈춘다.** 그때 작업은 `FAILED`이고 결과는 null이며, 저장한 회차는 `researchRevision`에 남는다. 이어 갈 수 없거나 쓸 수 없는 답을 받으면 `HELD`로 끝난다. 단계의 뜻과 순서는 [워크플로 설계](workflow-design.md#조사-실행의-단계)에 있다.

| 필드 | 값 |
| --- | --- |
| `runId`, `status` | 조사 작업의 ID와 지금 상태 |
| `startedBy` | `USER`는 사람이, `SCHEDULE`은 예약이 시작함. 예약해 시작하는 기능은 아직 없다 |
| `baseResearchRevision` | 접수할 때 가장 최근 조사 회차. 조사한 적이 없으면 0 |
| `stage`, `rewriteCount` | 지금 하거나 멈춘 단계와 다시 쓴 횟수(0~2). 지금 하는 다시 쓰기도 센다 |
| `conversationId`, `draftMessageId` | 지시와 답변이 남는 대화와 초안이 든 답변. 아직 없으면 null |
| `researchRevision` | 이 실행이 저장한 조사 회차. 저장하기 전이면 null |
| `outcome`, `holdReason`, `endedAt` | `COMPLETED`나 `HELD`, 보류한 이유, 끝난 시각. 끝나지 않았으면 null |
| `heldClaims` | 보류한 실행에 남은 주장 `{claim, evidence, reason, statement}`. 앞에서부터 100개, 모두 합해 약 2만 자까지. 순서는 답변 속의 위치이고 0부터다. 주장 전체의 문제면 `evidence`가 null |
| `createdAt`, `updatedAt` | 접수한 시각과 실행을 마지막으로 고친 시각. 작업의 상태만 바뀌면 `updatedAt`은 그대로다 |

- `status`와 `outcome`은 따로 본다. 보류는 실행에만 있어 작업은 `SUCCEEDED`이고 주제의 상태는 그대로다. 실행을 끝내지 못한 작업은 `FAILED`나 `CANCELLED`로 끝나도 `outcome`이 null로 남는다. 반대로 실행을 끝낸 뒤 작업을 닫기 전에 멈추거나 취소하면 `outcome`이 있어도 `status`가 `SUCCEEDED`가 아닐 수 있다.
- 지금 도는 실행은 순서가 아니라 `status`로 찾는다. 앞서 실패한 작업을 다시 열면 아래쪽 실행이 돈다.
- `stage`, `holdReason`, `heldClaims`의 `reason`은 닫힌 목록이 아니다. 새 버전을 배포하는 동안 이전 서버가 모르는 값도 적힌 그대로 답한다.
- 원문, 인용, 주소는 `heldClaims`에 없다. 시작한 사람과 결과를 기다리는 답변은 응답에 넣지 않는다.
- 실행 행이 없는 작업은 빠진다. V42 전의 버전이 접수한 작업에만 생긴다.

## Kafka envelope

| 필드 | 규칙 |
| --- | --- |
| `eventId`, `eventType`, `schemaVersion`, `occurredAt`, `traceId` | 전달 식별자·형식 버전·로그 추적. relay 재발송 시 식별자 유지 |
| `channelId`, `aggregateType`, `aggregateId`, `subjectVersion` | 소유권과 적용 버전 검증. `subjectVersion`은 `jobs.subject_version`으로, 그 작업이나 승인이 대상으로 삼은 버전 |
| `topicId`, `contentId`, `revisionId` | 초기 채널 단위 작업에서는 null 허용, 미디어·발행은 revision 필수 |
| `jobId`, `dispatchGeneration`, `causationId` | 작업 이벤트에서 식별과 stale 거절. 최초 사건의 causation 표현은 스키마로 고정 |
| `payload` | 이벤트 유형별 JSON Schema. 파일은 object reference와 무결성 값으로 참조 |

작업 실행 명령은 작업과 같은 트랜잭션에서 `outbox_events`에 넣는다. 접수할 때의 `occurredAt`은 `jobs.created_at`이고 `dispatchGeneration`은 `jobs`의 값과 같다. 작업 입력은 `payload`에 복사하지 않고 worker가 `jobs.input`에서 읽는다. 의존이 풀려 나가는 명령의 `occurredAt`은 풀린 시각이고 `causationId`는 마지막으로 푼 결과 이벤트의 `eventId`다.

작업이 성공하면 worker가 완료와 같은 트랜잭션에서 `JOB_SUCCEEDED`를, 더 시도하지 않는 실패로 끝나면 `JOB_FAILED`를 넣는다. 작업 종류와 관계없이 이름이 같다. `occurredAt`은 끝난 시각, `causationId`는 그 실행을 시작한 명령의 `eventId`다. lease 회수가 끝낸 실패는 원인 이벤트가 없어 `causationId`가 null이다. 실패의 이유는 이벤트에 넣지 않고 `jobs.last_error_code`에 둔다. `RETRY_WAIT`, `NEEDS_RECONCILIATION`, `BLOCKED`는 끝난 것이 아니라 이벤트가 없다.

| 이벤트 | 토픽 | key | 대상 | `payload` |
| --- | --- | --- | --- | --- |
| `DISCOVERY_RUN_REQUESTED` | `job.discovery.v1` | `jobId` | `CHANNEL`, `subjectVersion` 0 | 빈 객체. 예약인지는 `jobs.input`에 있다 |
| `TOPIC_RESEARCH_REQUESTED` | `job.research.v1` | `jobId` | `TOPIC`, `subjectVersion`은 접수할 때 가장 최근 조사 회차(없으면 0) | 빈 객체. 접수한 요청의 ID는 `jobs.input`에 있다 |
| `NARRATION_LINE_REQUESTED` | `job.speech.v1` | `jobId` | `CONTENT`, `subjectVersion`은 `revision_no` | 빈 객체. 트랙과 줄 번호, 계정, 같은 문구로 앞서 만든 작업의 수는 `jobs.input`에 있다 |
| `RENDER_FINAL_REQUESTED` | `job.render.v1` | `jobId` | `CONTENT`, `subjectVersion`은 `revision_no` | 빈 객체. 제작 ID와 그 제작의 몇 번째 작업인지는 `jobs.input`에 있다 |
| `SCENE_ASSET_REQUESTED` | `job.asset.v1` | `jobId` | `CONTENT`, `subjectVersion`은 `revision_no` | 빈 객체. 제작과 장면의 ID, 그림인지 영상인지, 몇 번째 작업인지, 계정, 음성이 정한 장면의 길이는 `jobs.input`에 있다 |
| `JOB_SUCCEEDED`, `JOB_FAILED` | `workflow.events.v1` | `aggregateId` | 작업의 명령과 같음 | 빈 객체 |
| `NOTIFICATION_REQUESTED` | `workflow.notifications.v1` | `channelId` | `CHANNEL`, `subjectVersion` 0 | `kind`, `subjectType`, `subjectId`(`NONE`이면 null). 값은 [알림과 푸시](#알림과-푸시) |

대상이 revision인 작업(`REVISION`)의 명령과 결과 이벤트는 `aggregateType`이 `CONTENT`이고 `aggregateId`와 `contentId`가 콘텐츠, `revisionId`가 그 revision이다. `subjectVersion`은 `revision_no`다. 줄 음성 작업(`NARRATION_LINE`)이 여기에 든다. 주제가 대상인 작업(`TOPIC`)은 `aggregateType`이 `TOPIC`이고 `aggregateId`와 `topicId`가 그 주제다. `contentId`와 `revisionId`는 null이다. 채널이 대상인 작업은 `aggregateType`이 `CHANNEL`이고 세 ID가 모두 null이다.

알림 요청의 `jobId`, `topicId`, `contentId`, `revisionId`는 항상 null이다. 가리키는 콘텐츠나 작업은 `payload`에 넣는다. `jobId`를 채우면 outbox가 그 작업의 명령으로 보고 유일 제약과 FK를 적용한다. 종류를 늘릴 때는 DB의 CHECK, 읽는 쪽(`orchestrator`와 `api`), 보내는 쪽 순서로 배포한다. 먼저 보내면 알림 없이 버려진다. 종류를 더한 버전에서 되돌리면 그 종류는 목록과 설정에서 빠지고 푸시로 나가지 않는다.

`inbox_events.consumer_role`은 [토픽 표](workflow-design.md#토픽과-병렬-실행)의 group suffix와 같다. 실제 그룹 ID는 토픽처럼 `content-foundry.<env>.`를 앞에 붙인다. 환경 이름은 `KAFKA_ENV`로 받고 기본값이 없다. 무시한 이유(`reason`)의 목록은 worker는 [수락 판정](workflow-design.md#수락-판정), 결과 이벤트는 [완료 결합](workflow-design.md#완료-결합), 알림은 [알림 요청](workflow-design.md#알림-요청)에 있다. 결과 이벤트의 이유는 `UNKNOWN_EVENT_TYPE` 하나다.

[복구 스캔](workflow-design.md#복구-스캔)과 [사람이 하는 재처리](workflow-design.md#사람이-하는-재처리)가 내는 명령의 `occurredAt`은 작업을 `READY`로 바꾼 시각이고 `causationId`는 null이다. 접수 시각을 다시 쓰지 않는다. 취소는 이벤트를 만들지 않는다.

작업에 대한 사람의 변경은 `audit_log`에 `entity_type`이 `JOB`인 행으로 남는다. `safe_details`의 `generation`은 바꾼 뒤의 값이다.

| `action` | `safe_details` |
| --- | --- |
| `JOB_REQUESTED` | 없음 |
| `JOB_RETRIED` | `from`, `generation` |
| `JOB_CANCELLED` | `from`, `to`(`CANCELLED` 또는 `NEEDS_RECONCILIATION`), `generation` |
| `JOB_RECONCILED` | `resolution`, `from`, `generation`. 앞의 오류가 있었으면 `lastErrorCode` |

`job_attempts.outcome`은 실행 중이면 null이고, 끝나면 아래 중 하나다. `error_code`와 `jobs.last_error_code`는 `[A-Z][A-Z0-9_]{1,63}` 형식이고 화면에 보일 수 있으므로 받은 메시지를 넣지 않는다. 공통 코드는 `LEASE_EXPIRED`, `UNCLASSIFIED_ERROR`, `CANCEL_REQUESTED`, `APPROVAL_STALE`, `PRODUCTION_HELD`이고 뒤의 셋은 작업에만 있다. `PRODUCTION_HELD`는 실패가 아니라 전체나 채널을 정지해 [보류한 것](workflow-design.md#정지한-채널의-명령)이다. 나머지는 작업 종류가 정한다. 줄 음성 작업의 코드는 [줄 계획과 줄 음성](speech-narration.md#다시-하는-오류)에 있다.

| `outcome` | 뜻 |
| --- | --- |
| `SUCCEEDED` | 완료 |
| `RETRYABLE_ERROR` | 다시 시도할 수 있는 실패. 시도를 다 써서 `FAILED`로 끝난 때도 같다 |
| `PERMANENT_ERROR` | 다시 해도 같은 실패 |
| `OUTCOME_UNKNOWN` | 외부 효과가 있는 작업이 분류하지 않은 예외로 끝남 |
| `LEASE_EXPIRED` | worker가 결과를 적지 못해 회수함 |
| `CANCELLED` | 실행 중에 사람이 취소함. 외부 효과가 있는 작업은 결과를 모른다 |

기존 consumer가 읽을 수 있는 선택 필드 추가로 v1을 확장한다. 기존 필드의 의미, 키, 필수 여부 또는 데이터 형태가 바뀌는 경우 별도 버전 및 생산자·소비자 전환 계획을 작성한다. 대표 v1 fixture는 `contracts/fixtures/`에 두고 계약 테스트가 읽는다.

## 스키마 파일

`contracts/`의 스키마는 JSON Schema 2020-12이고 `schemaVersion`은 1이다. `script-draft`와 `research-draft`에는 이 필드가 없다. GPT나 사람이 쓰는 글이라 빠뜨리기 쉽기 때문이고, 호환되지 않게 바꿀 때 필수 필드로 더하면 닫힌 v1이 거절해 구분된다. UUID는 소문자, 시각은 `Z`로 끝나는 UTC만 받는다. `format`은 검증기마다 동작이 달라 쓰지 않고 `pattern`으로 검사한다. `contracts/fixtures/`의 `<스키마>.valid.json`은 통과하고 `<스키마>.invalid.json`은 `expectedPath` 위치에서만 거절돼야 한다.

| 파일 | 스키마가 막는 것 | P1 이후 코드가 검사 |
| --- | --- | --- |
| `kafka/event-envelope-v1.schema.json` | 16개 키 누락, `jobId`와 `dispatchGeneration` 중 하나만 있음, `CONTENT`·`TOPIC`인데 해당 ID 없음, `revisionId`만 있고 `contentId` 없음 | `aggregateId`가 채널·주제·콘텐츠 ID와 같은지, 이벤트별 `payload`와 필수 ID, 세대와 버전이 현재 값인지 |
| `claim-pack.schema.json` | 정의하지 않은 필드, 개수와 길이 초과, 사용자 정보나 공백이 든 URL, 지지 근거 없는 `SUPPORTED`·`PARTIAL`, 반박 근거 없는 `CONTRADICTED` | 출처 버전이 실제로 있고 같은 채널인지([검색과 원문 읽기](#검색과-원문-읽기)의 검색 결과는 출처 버전이 아니다), 주장 ID 중복, 근거가 주장을 뒷받침하는지(사람 검수), URL 접근 제한 |
| `asset-ref.schema.json` | 정해진 모양이 아닌 `objectKey`, `kind`에 맞지 않는 `mediaType`, 길이 없는 영상·음성, 공개 가능으로 표시한 모의 결과 | `objectKey`의 채널·에셋 ID가 본문과 같은지, 실제 파일의 해시·크기·유형이 적힌 값과 같은지 |
| `usage-receipt.schema.json` | 숫자형·음수·지수·뒤 0이 붙은 금액, 모르는 단위, 사용량 없는 `SETTLED`, 사용량이나 현금을 적은 `UNKNOWN`(모의 요청의 현금 0은 예외), 사용량이나 현금이 있는 `RELEASED`, 현금이 나간 모의 요청 | 같은 요청의 중복 정산, 예약한 단위·한도와의 대조, 예상 최대치 초과 |
| `push-message-v1.schema.json` | 정해진 필드 말고 다른 값, 고정한 제목이 아님, `/notifications/<uuid>`가 아닌 경로 | 서버만 만들고 테스트가 맞춤. `kind`는 형식만 검사하므로 종류가 늘어도 `v`는 1이다 |
| `script-draft.schema.json` | 정의하지 않은 필드, 빠진 필드, 장면 수와 길이 초과, 공백만 있는 값. 편집 본문(`ContentEdit`)과 같은 모양이고 테스트가 두 스키마와 코드의 판정을 맞춤 | 코드가 이미 검사: NFC, 제어 문자와 보이지 않는 글자, 한 줄 제목, 소수점이나 지수로 적은 `durationMs`. 초를 밀리초로 잘못 적은 값(`5`)은 막지 못함 |
| `research-draft.schema.json` | 정의하지 않은 필드(검증 상태, 검토 결과, 회차, ID 포함), 빠진 필드, 개수와 길이 초과, 모르는 유형과 관계, 사용자 정보나 공백이 든 URL | 코드가 이미 검사: 서버가 읽을 수 있는 주소인지, NFC, 제어 문자와 보이지 않는 글자, 한 줄 문장과 범위, 공백으로 채운 인용, 묶음 안의 중복, 읽은 원문인지와 인용이 본문에 있는지. 인용이 주장을 뒷받침하는지는 사람 검수 |
| `timeline.schema.json` | 렌더 입력의 형식. 자막 프리셋은 선택 필드 `captionPresetId`로 고르고, 없으면 `default`. 장면·음성·음악은 선택 필드이고 파일은 이름만 받아 경로와 URL을 막음 | `workers/render`가 이미 검사: 시간 순서와 NFC, 장면·음성·음악 규칙(`validateTimeline`), 등록된 프리셋과 폰트인지, 폰트 해시, 자막 글자의 글리프, 안전 영역, 입력 파일의 해시·종류·실제 길이 |

봉투만 모르는 필드를 허용한다. 나머지는 닫힌 스키마라 필드를 더할 때 읽는 쪽을 먼저 배포한다. 달력에 없는 날짜(2월 31일 등)는 패턴으로 막지 못하므로 코드가 시각으로 바꿀 때 거절한다.

`captionPresetId`는 v1에 더한 선택 필드라 이 필드가 없는 기존 입력도 그대로 읽고, 글자가 폰트에 있고 안전 영역에 들어가면 전과 같은 모양으로 렌더한다. 이모지나 폭 없는 문자처럼 폰트에 없는 글자, 상자보다 긴 영문 단어는 전에는 대체 폰트나 넘친 글자로 렌더됐지만 이제 거절한다. 줄당 22자는 형식의 상한이고, 실제로 들어가는지는 고른 폰트와 크기로 배치를 재서 정한다. 폭을 넘는 줄은 띄어쓰기나 글자 사이에서 줄바꿈하며, 그래도 상자나 안전 영역을 벗어나면 렌더 전에 거절한다. 입력에는 프리셋 ID만 있으므로 렌더 결과에 프리셋 버전과 폰트 SHA-256을 남긴다.

### 렌더 타임라인의 장면 · 음성 · 음악

모두 v1에 더한 선택 필드다. `tracks.scenes`가 없는 기존 입력은 전과 같이 자막 확인용 화면(`render-spike`)으로 렌더한다. 실제 제작에 쓰는 `renderTimeline`은 `scenes`를 요구한다. `assets`, `voiceAssetId`, `music`, `soundEffects`는 `scenes`와 함께만 쓴다. 음성이나 음악이 하나는 있어야 하고, 효과음만으로는 안 된다.

| 필드 | 의미 | 렌더 전에 거절하는 경우 |
| --- | --- | --- |
| `assets[]` | 입력 폴더 안의 파일. `id`는 이 타임라인에서만 쓰고, `sha256`과 `rightsStatus`는 `asset-ref`의 값을 옮긴다. `durationMs`는 파일에서 잰 실제 길이를 올림한 값 | 해시나 종류가 다름, 실제 길이와 2ms 넘게 차이, 한 변이 8192px 초과, 이미지 64MiB·영상 512MiB·소리 128MiB 초과, 움직이는 PNG, ID나 파일 이름 중복, 쓰지 않는 파일 |
| `tracks.scenes[]` | 화면. 0ms부터 영상 끝까지 빈틈과 겹침 없이 잇는다. 화면 비율이 다르면 잘라서 채우고, 영상 파일의 소리는 `sourceAudio`가 있을 때만 쓴다 | 빈틈·겹침, 영상 파일이 장면 길이와 다음 전환 길이의 합보다 짧음 |
| `scenes[].motion` | 이미지 움직임. `zoom-in`, `zoom-out`, `pan-left`, `pan-right`, `pan-up`, `pan-down`. `pan-right`는 시선이 오른쪽으로 가므로 그림은 왼쪽으로 흐른다. 없으면 멈춘 화면 | 영상 장면에 지정 |
| `scenes[].transition` | 앞 장면에서 넘어오는 효과. `crossfade`, `slide-left`. `startMs`부터 `durationMs` 동안 앞 장면 위에 나타난다. 없으면 바로 바뀐다 | 첫 장면에 지정, 장면보다 긴 전환 |
| `scenes[].sourceAudio` | 장면 영상에 든 목소리를 쓴다. `gainDb`는 음악과 같다. 파일 처음부터 장면의 `endMs`까지 재생하고, 다음 장면이 덮는 전환 동안에는 화면만 이어진다. 없으면 음소거한다 | 영상이 아닌 장면에 지정. 소리 트랙이 없거나 둘 이상임. `gainDb`를 더한 음량이 -50 LUFS 이하라 들리지 않음. 장면이 끝난 뒤에도 말이 이어짐(아래 참고). 같은 장면에서 시작하는 자막에 `voiceAssetId`가 있음. 한 장면이라도 썼는데 목소리도 음성도 없는 장면이 있음 |
| `captions[].voiceAssetId` | 그 자막을 읽은 음성. 자막의 `startMs`에 재생을 시작한다 | 음성이 자막, 그 장면, 영상보다 늦게 끝남. 음성이 있는 장면에 음성 없는 구간이 2초를 넘음. 음악이 없으면 영상 전체에서 2초를 넘음. `sourceAudio`를 쓰는 장면은 내내 말하는 것으로 센다 |
| `tracks.music` | 처음부터 끝까지 까는 음악 하나. `gainDb`는 원본 대비 음량으로 -40~0 | `rightsStatus`가 `CLEARED`가 아님, 영상보다 짧음, 음성보다 12 LU 이상 작지 않음(아래 참고) |
| `tracks.soundEffects[]` | 전환과 강조 지점에 한 번씩 재생하는 효과음. 시작 순서로 적는다. `gainDb`는 음악과 같다 | `rightsStatus`가 `CLEARED`가 아님, 앞 효과음이 끝나기 전에 시작, 영상보다 늦게 끝남 |

`asset-ref`가 허용하는 형식 중 SVG와 WebP 이미지는 렌더 입력으로 받지 않는다. SVG는 외부 파일을 부를 수 있고, Remotion에 든 FFmpeg는 WebP를 읽지 못해 내용을 확인할 수 없다. 저장할 때 PNG나 JPEG로 바꾼다.

음성을 만드는 #51은 이 필드를 이렇게 채운다.

1. 읽는 문구가 서로 다른 자막(`captions[]` 한 항목)마다 음성 파일을 하나 만들고 `assets[]`에 `AUDIO`로 넣는다. 읽는 문구가 같은 자막은 파일 하나를 함께 쓴다. 형식은 길이를 정확히 잴 수 있는 WAV를 쓴다. `durationMs`는 공급사가 알려 준 값이 아니라 파일에서 잰 길이를 올림해서 적는다.
2. 자막의 `startMs`는 음성을 시작할 시각이고, `endMs`는 `startMs + durationMs` 이상으로 잡는다. 자막을 음성보다 조금 더 보여 줄 수 있다. 음성에 맞춰 자막 시간을 정하며, 음성을 자르거나 빠르게 돌리지 않는다.
3. 장면의 `endMs`는 그 장면의 마지막 음성이 끝난 뒤로 잡는다. 음성 하나가 두 장면에 걸치면 자막을 나눈다. 음성은 프레임에 맞춰 최대 1프레임 늦게 시작하므로 영상 끝에는 한 프레임(30fps면 34ms) 이상 여유를 둔다.
4. 한 줄을 고치면 그 자막의 `voiceAssetId`와 파일만 바꾸고, 길이가 달라졌으면 뒤 자막과 장면의 시각을 다시 계산한다.
5. 음성 음량은 저장하기 전에 맞춘다. 음성과 음악을 더한 트루 피크가 -1dBTP를 넘으면 렌더한 뒤에 거절하므로 음성만으로는 -3dBTP 이하로 둔다. 렌더는 음량을 자동으로 맞추지 않으며, 모노 파일은 스테레오로 바뀌면서 음성과 음악 모두 3dB 작아진다.
6. `text`는 승인된 화면 문구다. 읽는 문구와 발음 사전, 음색, 요금제는 #51이 따로 저장하고 타임라인에 넣지 않는다. 상업 이용이 안 되는 음성은 `rightsStatus`를 `NOT_PUBLISHABLE`로 적는다.

장면 영상의 목소리(#320, [ADR-080](decisions.md))는 앱이 만든 음성과 다르게 확인한다.

- 렌더는 소리가 있는지와 장면 끝에서 잘리는지만 잰다. 장면이 끝난 뒤 34ms 넘게 남은 소리의 트루 피크가 재생하는 구간의 음량(LUFS)보다 6dB 이상 작아야 배경음으로 보고 통과시킨다. 그보다 크면 장면 번호와 이유를 적고 거절한다. 말을 빠르게 하거나 자르지 않으므로 장면을 늘리거나 제때 끝나는 영상으로 바꾼다. 배경음이 큰 영상은 말이 끝났어도 거절될 수 있다.
- 말과 배경음을 구별하지 못한다. 내레이션과 같은 말인지는 운영자가 듣고 확인한다. 확인하지 않은 장면이 하나라도 있으면 렌더를 부르기 전에 막는다. 1차 확인은 그런 장면의 번호와 이유를 모두 보이고 접수하지 않는다. 접수한 뒤에도 타임라인을 만드는 쪽이 같은 조건을 다시 보고, 만들지 않고 장면 번호와 이유를 돌려준다.
- 자막 시각은 목소리에서 재지 않는다. 장면 안에서 말이 2초 넘게 쉬는지도 보지 않으며, 완성본의 무음 검사(3초)만 적용한다.
- 목소리가 없거나 겹치거나 잘리는 장면은 검사마다 한 번에 모두 적는다. 음악을 함께 쓰면 장면마다 아래의 12 LU 기준을 적용한다.

음악과 음성이 함께 있으면 렌더하기 전에 음량(LUFS)을 잰다. 음성마다 그 음성이 나오는 동안의 음악에 `gainDb`를 더한 값보다 12 LU 이상 커야 한다. 모자라면 음성과 필요한 `gainDb`를 모두 적고 거절한다. 0.4초보다 짧은 음성은 잴 수 없어 건너뛰지만, 잴 수 있는 음성이 하나도 없으면 거절한다. 가장 작은 차이는 결과 기록의 `checks.voiceOverMusicLu`에 남는다. 음악이나 음성이 없거나 음성이 나오는 동안 음악이 무음이면 `null`이다.

음악과 효과음의 `assets[]`에는 [소리 계획](#음악과-효과음)이 고른 파일을 넣는다. 합성 작업은 0.4초 이상인 음성의 통합 음량 중 가장 작은 값을 내림해 계획의 `narrationLufs`로 넘긴다. 장면 영상의 목소리를 쓰면 재생하는 구간의 음량에 `sourceAudio.gainDb`를 더한 값도 함께 비교한다. 렌더가 음성마다 비교하므로 평균을 넘기면 작은 음성에서 거절될 수 있다.

`rightsStatus`가 `CLEARED`가 아닌 이미지·영상·음성도 시안 확인용으로 렌더한다. 렌더 결과의 `inputs`에 파일마다 ID와 그때의 `rightsStatus`, SHA-256이 남는다. 최종 영상 승인은 여기 적힌 파일을 찾아 남은 값이 아니라 지금 권리로 판정하고, `CLEARED`가 아닌 입력이 하나라도 있으면 막는다. [2차 확인의 조회](#2차-확인의-조회)가 그 이유를 보여 준다. 음악과 효과음은 소리의 권리 기록으로 판정한다. 줄 음성은 상업 이용 판정(`NarrationCommercialUse`)도 함께 통과해야 한다.

렌더가 끝나면 아래를 검사하고, 하나라도 어긋나면 이유를 모두 적고 결과를 내보내지 않는다.

| 검사 | 기준 |
| --- | --- |
| 해상도와 형식 | 타임라인의 크기와 fps, 프레임 수, H.264·yuv420p·AAC 48kHz |
| 길이 | 프레임 단위로 올림한 길이와 50ms 이내 |
| 무음 | -50dB 아래로 3초 넘게 이어지거나 영상 전체가 무음 |
| 음량 초과 | 트루 피크 -1dBTP 초과 |
| 검은 화면 | 자막 상자를 뺀 화면의 98% 이상이 검은 상태로 0.5초 이상 |
| 자막 범위 | 렌더 전에 Chromium으로 잰 자막 상자가 안전 영역 안, 자막 시간이 영상 길이 안. 완성된 영상에서 글자를 읽어 확인하지는 않음 |

영수증은 요청과 한도마다 한 번만 원장에 들어간다. 원장의 `event_key`는 예약이 `<요청>:<한도>:RESERVE`, 해제와 정산이 `<요청>:<한도>:CLOSE`다. `UNKNOWN`은 원장에 적지 않고 예약을 유지하므로 뒤에 온 `SETTLED`가 그대로 반영된다. 같은 내용의 정산이 다시 오면 무시하고, 내용이 다른 두 번째 정산은 원장을 바꾸지 않는다. 적힌 것보다 큰 사용량이나 현금이면 한도를 막고 알린다. 영수증의 요청 키, 공급사, 방식, 기능, 단위, 예상 최대치가 요청과 하나라도 다르면 받지 않는다.

사람이 `POST /provider-requests/{id}/reconcile`로 닫을 때의 규칙:

- `outcome`은 `SETTLED`나 `RELEASED`다. 접수됐으면 실제 사용량으로 `SETTLED`, 접수되지 않은 것이 확실할 때만 `RELEASED`다.
- 보냈을 수 있는 요청을 `RELEASED`로 닫으려면 `confirmedNotAccepted: true`가 있어야 한다. 공급사가 접수한 기록(`accepted: true`)이 있으면 그래도 거절한다. 쓴 것이 없으면 `SETTLED`와 사용량 0으로 닫는다.
- 요청을 낸 작업이 실행 중이거나, 취소한 뒤 앞의 lease가 끝나지 않았으면 닫지 않는다.
- 같은 값으로 이미 닫혔으면 200과 `applied: false`, 다른 값으로 닫혔으면 422다. 422여도 더 큰 사용량이나 현금에 따른 차단과 알림은 남는다.
- 사람이 `RELEASED`로 닫은 뒤에 공급사가 접수한 참조가 도착하면 요청은 그대로 두고 알린다. 참조는 로그에만 있다.

예산에 대한 사람의 변경은 `audit_log`에 채널 없이 남는다. 값이 없는 항목은 빠진다.

| `action` | `entity_type` | `safe_details` |
| --- | --- | --- |
| `QUOTA_OBSERVATION_RECORDED` | `QUOTA_OBSERVATION` | `poolId`, `providerRemaining`, `observedAt`. 새 기간을 열었으면 보낸 한도인 `requestedPoolId` |
| `QUOTA_POOL_POLICY_CHANGED` | `QUOTA_POOL` | `fromAppLimit`, `toAppLimit`, `fromBlockedReason`, `toBlockedReason` |
| `PROVIDER_REQUEST_RECONCILED` | `PROVIDER_REQUEST` | `settlement`, `from`, `outcome`, `actual`, `cashAmount`, `currency`, `observedAt`, `confirmedNotAccepted` |

`settlement`가 `CONFLICT`인 행은 다르게 닫힌 요청이라 422로 끝난 것이다. 요청은 바뀌지 않고, 다시 보낼 때마다 한 행씩 남는다.
