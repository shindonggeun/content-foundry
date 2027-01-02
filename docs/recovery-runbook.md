# 장애 복구 절차 설계

P1부터 로컬 회복 훈련에 사용한다. 공유 환경에서 실행하는 중단·재처리·오프셋 변경과 복원은 각 환경의 운영 승인 절차에 따른다.

## 초기 대응

1. 장애 환경과 채널, trace ID, 이벤트 위치, 현재 generation, 마지막 성공 시각을 기록한다. Kafka lag, outbox pending age, `RUNNING` oldest age, lease 만료율을 함께 확인한다. `traceId`로 로그를 찾는 순서와 지표 이름은 [운영 지표](observability.md)에 있다.
2. 신규 상태 변경을 제한한다. 결과가 불명확할 수 있는 외부 공급사·게시 worker를 먼저 끄고, 공유 자원 문제가 있으면 해당 환경의 Content Foundry 역할을 일시 중지한다.
3. 현재 job·attempt·lease와 DB의 승인·revision, Kafka offset, immutable object의 checksum 및 외부 ID를 대조한다. 증거 사본에는 비밀값과 원문 전체를 넣지 않는다.

## 유형별 복구

| 증상 | 확인 및 조치 | 재개 조건 |
| --- | --- | --- |
| 화면이나 API가 모든 요청에 400 | 접속한 이름이 `WEB_ALLOWED_HOSTS`에, 화면 서버의 `API_ORIGIN`에 쓴 이름이 `API_ALLOWED_HOSTS`에 있는지 확인 후 이름을 더하고 재기동. 컨테이너 배포는 Compose가 두 값을 정하므로 env 파일의 `WEB_PUBLIC_HOST`를 고침 | 허용한 이름으로 로그인 화면 표시, 다른 이름은 계속 400 |
| 화면이 모든 요청에 500 | 화면 서버 로그에서 `WEB_ALLOWED_HOSTS`, `API_ORIGIN` 형식 오류 확인. 이름은 포트와 스킴 없이, 주소는 origin만 적고 재기동 | 로그인 화면 표시 |
| API가 migration에 실패해 뜨지 않음 | 앱 로그의 제약 이름을 본다. 거절된 행의 값은 앱 로그에 남기지 않으므로 PostgreSQL 서버 로그의 `DETAIL`에서 확인 | 같은 migration이 임시 DB에서 통과하고 API가 기동 |
| outbox 지연 증가 | broker health, relay 오류, oldest age와 만료 claim 확인. 장애 해소 뒤 relay가 원래 eventId로 재발행 | 중복 전달이 inbox no-op, outbox backlog 감소 |
| DB 장애 또는 worker 포화 | 해당 consumer만 pause. DB pool과 오류, 슬롯·on-hold offset 확인 후 제한 재개 | 미커밋 레코드 복귀, DLT 증가 없음 |
| `RUNNING` 정체 | lease가 만료된 작업은 `orchestrator`가 5초마다 회수한다. `SELECT id, type, worker_id, lease_until FROM jobs WHERE status = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP - INTERVAL '1 minute'`에 행이 있으면 회수가 멈춘 것이다. `orchestrator`가 떠 있는지, 로그에 `job-recovery` 스레드의 WARN이나 묶음을 막는 작업 ID를 적은 ERROR가 있는지, 그 버전이 아는 작업 종류인지 본다. 손으로 상태를 바꾸지 않는다. 만료되지 않은 채 오래 도는 작업은 돌아오지 않는 handler일 수 있으므로 worker를 재시작한다 | 새 작업 시도가 하나로 수렴하고 오래된 token으로 결과를 쓸 수 없음 |
| `READY` 정체(먼저 볼 것). 마지막 시도가 `LEASE_EXPIRED`나 `CANCELLED` | lease를 잃었거나 취소된 handler가 돌아오지 않아 새 명령이 그 worker의 멈춘 구독 뒤에 갇혔을 수 있다. `SELECT j.id, j.type, a.worker_id, a.ended_at FROM jobs j JOIN job_attempts a ON a.job_id = j.id AND a.attempt_no = j.attempt WHERE j.status = 'READY' AND a.outcome IN ('LEASE_EXPIRED', 'CANCELLED') AND j.updated_at < CURRENT_TIMESTAMP - INTERVAL '5 minutes'`로 찾아, 그 `worker_id`의 worker가 아직 떠 있으면 재시작한다. 떠 있지 않으면 아래 행을 따른다 | 다른 worker가 다음 시도로 실행 |
| `READY` 정체(그다음). 위 행에 해당하지 않음 | 관리자 화면에서 그 채널이나 전체가 정지됐는지 먼저 본다. 정지한 채널의 작업은 명령을 받으면 `RETRY_WAIT`과 `PRODUCTION_HELD`로 보류되고 재개하면 이어지므로, 정지했는데도 `READY`로 남으면 이전 버전의 worker이거나 명령을 받지 못한 것이다. 위 행의 worker가 떠 있으면 새 명령을 내도 같은 파티션에 갇히므로 위 행부터 본다. 아니면 `SELECT id, type, dispatch_generation, updated_at FROM jobs WHERE status = 'READY' AND updated_at < CURRENT_TIMESTAMP - INTERVAL '10 minutes'`로 찾는다. 그 명령의 `outbox_events`가 `PENDING`이면 relay를, `SENT`이고 그룹의 lag가 있으면 worker를 본다. `NARRATION_LINE`과 `SCENE_ASSET`은 저장소를 설정한 worker만 받으므로, 그룹 `speech-v1`이나 `asset-v1`에 멤버가 없으면 worker의 `STORAGE_*`부터 본다. `SENT`인데 lag가 없으면 명령이 사라진 것이다(DLT, 보존 기간 만료, 다른 `KAFKA_ENV`). 원인을 고친 뒤 OWNER가 `GET /jobs/{jobId}`의 `status`와 `dispatchGeneration`을 넣어 `reconcile`의 `REDISPATCH`를 보낸다. 409면 그 사이 작업이 움직인 것이므로 다시 조회하고 확인부터 다시 한다 | 새 명령 하나로 `RUNNING`이 됨 |
| DLT에 레코드가 생김 | ERROR 로그나 [헤더](workflow-design.md#봉투-결함과-dlt)의 원본 위치와 필드로 원인을 찾는다. `dlt-reason`이 `UNSUPPORTED_VERSION`이고 본문의 `schemaVersion`이 2 이상이면 새 봉투를 보내는 쪽이 읽는 쪽보다 먼저 배포된 것이다. `schemaVersion`이 빠졌거나 형식이 틀려도 같은 값이 나온다. `dlt-body`가 `OMITTED`면 원본 토픽의 그 위치에서 7일 안에 읽는다. 본문은 이슈나 로그에 붙이지 않고, 믿을 수 없으므로 원본 토픽에 다시 넣지도 않는다. 원인을 고친 뒤 작업 명령이면 OWNER가 `reconcile`의 `REDISPATCH`로 새 명령을 낸다. 본문의 `jobId`는 그 작업이 `READY`이고 채널과 generation이 본문과 맞을 때만 쓴다. 아니면 위 `READY` 정체의 조회로 찾는다. 결과 이벤트면 5~6분 뒤 `orchestrator`가 후속 작업을 연다 | 작업이 `READY`에서 나가고 DLT가 더 늘지 않음 |
| 한 파티션만 진행하지 않고 `DeadLetterNotConfirmedException`이 5초마다 남음 | 결함 레코드를 DLT로 옮기지 못하고 있다. `<원본 토픽>.dlt`가 있는지, 그 역할의 계정에 쓰기 권한이 있는지, `.dlt`의 `max.message.bytes`를 기본(1MiB)보다 줄이지 않았는지 확인한다. 900KiB를 넘는 key와 본문은 앱이 비우고 보내므로 상한을 늘리지 않아도 된다. 고치면 저절로 이어진다. offset을 옮기지 않는다 | DLT에 그 레코드가 있고 lag 감소 |
| 업무 실패(`FAILED`) | DLT에는 없다. `jobs.last_error_code`와 `job_attempts`의 `outcome`, `error_code`로 원인과 현재 승인 상태 확인. 조치 후 EDITOR 이상이 `retry`를 보내면 새 event ID/generation으로 다시 실행한다. 시도를 다 썼으면 한 번만 더 실행한다. 외부 효과가 있는 작업은 409이므로 아래 "외부 효과 불명"처럼 공급사 기록을 확인한 뒤 OWNER가 `reconcile`의 `REDISPATCH`를 보낸다. 새 요청이라 비용이 또 든다. `TOPIC_RESEARCH`의 코드는 [조사 실행의 단계](workflow-design.md#조사-실행의-단계)에 있다. `RESEARCH_STAGE_UNSUPPORTED`는 그 단계를 모르는 버전의 worker가 받은 것이다. 같은 버전에서 다시 열면 그대로 끝나므로, 새 버전의 worker만 남긴 뒤 다시 연다. `research_runs.stage`가 `DRAFT`면 저장한 회차부터 이어 가 초안만 새로 묻는다 | retry가 합법적인 상태이고 중복 외부 효과 없음 |
| 채널이 스스로 정지됨 | `orchestrator` 로그의 "자동 제작을 정지했습니다"나 `SELECT created_at, channel_id, safe_details FROM audit_log WHERE action = 'PRODUCTION_PAUSED' AND actor_id IS NULL ORDER BY created_at DESC LIMIT 20`에서 사유를 본다. `REPEATED_ERROR`면 `errorCode`의 원인을 고치고, `UNRESOLVED_RESULTS`면 아래 "외부 효과 불명"대로 공급사 기록을 확인하고, 결과가 필요 없는 작업은 `ABANDON`으로 닫는다. `REDISPATCH`와 `retry`는 정지 중에도 보낼 수 있고, 작업은 재개할 때까지 [보류된다](workflow-design.md#정지한-채널의-명령). 그 뒤 관리자가 제작 설정 화면에서 채널을 재개한다. 원인이 남아 있으면 세 번 더 실패한 뒤 다시 정지된다 | 재개한 뒤 새 작업이 `SUCCEEDED` |
| `BLOCKED`이고 `last_error_code`가 `APPROVAL_STALE` | 작업을 만든 뒤 새 revision이나 주장 연결을 저장했거나 반려했거나 다시 승인했거나, 연결한 근거의 승인이 끝나 실행하지 않고 막은 것이다. 장애가 아니다. `retry`는 409다. `GET /revisions/{revisionId}/script-approvals`로 지금 유효한 승인을 보고, 막힌 작업은 EDITOR 이상이 `cancel`로 끝낸다. 결과가 필요하면 현재 revision을 검수하고 승인해 새 작업을 만든다. 주장 연결이 있는 대본은 먼저 [근거 승인이 끝난 이유](claim-evidence-store.md#근거-승인이-끝난-뒤)에 맞게 근거를 다시 승인한다. 근거만 다시 승인해서는 풀리지 않는다. 외부 효과가 있는 종류면 앞의 시도가 보낸 요청이 남았을 수 있으므로 취소하기 전에 아래 "닫히지 않은 공급사 요청"처럼 `provider_requests`를 확인한다. 상태나 승인 ID를 SQL로 고치지 않는다 | 막힌 작업은 `CANCELLED`, 새 작업은 새 승인 ID로 실행 |
| `WAITING_DEPENDENCY` 정체 | `job_dependencies`에서 필요한 작업의 상태 확인. 모두 `SUCCEEDED`면 마지막 성공에서 5~6분 뒤 `orchestrator`가 연다. 실패한 작업이 있으면 그 작업의 원인부터 해결. `CANCELLED`나 `BLOCKED`인 작업이 있으면 열리지 않으므로 후속 작업도 `cancel`로 끝낸다 | 후속 작업의 명령이 한 번만 나감 |
| 외부 효과 불명(`NEEDS_RECONCILIATION`) | 상태 유지. 자동으로 풀리지 않는다. `provider_requests`에서 `job_id`로 요청을 찾고, 거기 적힌 `request_key`와 `external_id`로 공급사 기록을 확인한다. 지금 generation으로 키를 만들어 찾지 않는다. 업로드 작업이면 remote ID와 업로드 상태도 본다. `last_error_code`가 `CANCEL_REQUESTED`면 실행 중에 취소한 작업이다. worker 로그에서 그 `jobId`의 실행이 끝났는지도 본다. 접수됐고 결과가 필요하면 OWNER가 `reconcile`의 `REDISPATCH`를 보낸다. 새로 사지 않고 이어 받는다. 그 사이 대본을 고쳤거나 다시 승인했으면 이어 받지 못하고 `BLOCKED`가 되므로, 다시 내지 말고 아래 행처럼 요청을 닫은 뒤 `ABANDON`을 보낸다. 접수되지 않은 것이 확실하면 아래 행처럼 요청을 닫은 뒤 `REDISPATCH`, 그만두려면 `ABANDON`을 보낸다. 취소한 뒤 최대 60초 동안 `REDISPATCH`는 409다. 그 사이 접수될 수 있으므로 60초 뒤에 공급사 기록부터 다시 확인하고 보낸다. 확실하지 않으면 그대로 둔다. `TOPIC_RESEARCH`는 `provider_requests`에 행이 없고 공급사에 물을 방법도 없다. worker 로그에서 실행이 끝난 것을 확인하고, `research_runs`의 `stage`, `open_message_id`와 그 답변의 상태로 어디서 멈췄는지 본다. 답변이 `COMPLETED`면 다시 열어도 새로 보내지 않는다. 이어서 조사하려면 `REDISPATCH`(끝낸 단계는 건너뛰고 멈춘 단계의 요청만 새로 보낸다), 그만두려면 `ABANDON`을 보낸다 | 결과를 이어 받거나, 새 요청 키로 한 번만 제출되거나, `CANCELLED` |
| 한도 사용률 또는 관측 경고 | `GET /api/v1/budgets`로 같은 공급사·한도 종류·단위의 계정을 모두 확인한다. 최대 사용률이 높은 계정의 예약과 정산을 구분한다. 관측이 필요하면 공급사에서 확인한 시각과 잔액만 기록한다. 지표가 NaN이면 표본 실패와 기간 종료부터 확인한다 | 필수 관측이 최신이고 예약 가능량을 확인함 |
| 닫히지 않은 공급사 요청 | `provider_requests`에서 `state IN ('RESERVED', 'SUBMITTED', 'UNKNOWN')`이고 실행 중인 작업의 것이 아닌 행. 작업이 `SUCCEEDED`나 `CANCELLED`여도 남을 수 있고, 닫힐 때까지 한도를 잡는다. `GET /api/v1/budgets`의 `unresolvedRequests`에도 오래된 것부터 100개가 나온다. 관리자가 `POST /api/v1/provider-requests/{id}/reconcile`로 닫는다. `RESERVED`는 보낸 적이 없으므로 `RELEASED`로 닫는다. `SUBMITTED`와 `UNKNOWN`은 공급사 기록을 확인해, 접수됐으면 실제 사용량으로 `SETTLED`, 접수되지 않은 것이 확실하면 `confirmedNotAccepted`와 함께 `RELEASED`로 닫는다. 공급사 참조(`external_id`)는 API에 없고 DB에서만 볼 수 있다. 참조가 있으면 접수된 것이므로 `RELEASED`는 거절된다. 쓴 것이 없으면 `SETTLED`와 0으로 닫는다. `SETTLED`로 닫은 작업을 다시 내면 공급사에 결과가 있는지 먼저 묻고, 없으면 새로 산다. `RELEASED`로 닫았으면 묻지 않고 새로 산다. 공급사 기록이 늦게 나타날 수 있으니 바로 해제하지 말고 다시 확인한다. 해제한 뒤에 접수된 것이 드러나면 알림이 오고, `해제한 요청이 접수됐습니다` 로그에 참조가 있다. 이때는 작업을 다시 내지 않는다. 그 작업이 `RUNNING`이거나 취소한 지 60초가 안 됐으면 닫히지 않는다. 원장을 SQL로 고치지 않는다 | 요청이 `SETTLED`나 `RELEASED`, 한도의 예약 합이 줄어듦 |
| object 저장과 DB 반영 불일치 | object hash·attempt·최종 참조 대조. 검증된 object만 연결. 정리 전 유예·역참조 검사 | 승인 hash와 실제 파일 일치 |
| 최종 위치에 WAV가 있는데 `assets` 행이 없음 | 산 줄 음성일 수 있다. 파일을 저장하고 행을 커밋하기 전에 멈추면 이렇게 남고, 지우면 같은 음성을 다시 산다. 키의 파일 ID는 채널과 `line_key`에서 정해져 요청에서 바로 찾을 수 없으므로, 그 채널에서 끝나지 않은 줄 음성 작업을 먼저 다시 내 [채택](speech-narration.md#멈춘-지점)시킨다 | 줄과 `assets` 행이 생김. 다시 내기 전에는 지우지 않음 |
| 파일은 `EXPIRED`인데 최종 object가 있음 | 확정 도중 멈춘 뒤 다시 요청하지 않은 파일. 후보는 `assets`에서 `status = 'EXPIRED' AND temp_key IS NOT NULL`인 행이고, 그 `object_key`가 저장소에 있는지 확인. 자동으로 지우지 않으므로 `assets.object_key`와 해시를 기록하고 필요하면 새로 접수 | 새 파일이 `READY`. 남은 object는 참조가 없음을 확인한 뒤 수동 삭제 |
| 파일은 `READY`인데 object가 없거나 해시가 다름 | 버킷 복원 시점과 `assets`의 해시·크기를 대조. 같은 해시의 백업만 같은 키로 복원 | 조회가 200이고 해시 일치. 복원할 수 없으면 새 파일로 접수하고 이전 승인 무효화 |
| 주장·권리 문제 | 예약 게시 보류, 영향 revision과 publication 기록, 새 근거 검수 | 새 승인 이후 해당 채널의 허용된 공개 전이 |

### 스스로 정지할 채널 미리 보기

`orchestrator`에 스스로 정지하는 기능을 처음 배포하기 전에 실행한다. 읽기만 한다. 나온 채널은 배포한 뒤 몇 초 안에 정지할 수 있다. 원인을 이미 고쳤으면 관리자가 그 채널을 한 번 정지했다가 재개한다. 재개한 시각부터 새로 센다.

```sql
SELECT channel_id, type, status, last_error_code, count(*), max(updated_at)
FROM jobs
WHERE status IN ('FAILED', 'NEEDS_RECONCILIATION') AND created_at > CURRENT_TIMESTAMP - INTERVAL '7 days'
  AND COALESCE(last_error_code, '') NOT IN
      ('PRODUCTION_PAUSED', 'APPROVAL_STALE', 'PRODUCTION_SUPERSEDED', 'NARRATION_PLAN_OUTDATED', 'CANCEL_REQUESTED',
       'TEXT_LIMIT_REACHED', 'RESEARCH_ANSWER_STOPPED', 'RESEARCH_CONVERSATION_ARCHIVED', 'RESEARCH_CONVERSATION_BUSY',
       'RESEARCH_REQUESTER_NOT_ALLOWED', 'TEXT_NOT_CONNECTED', 'TEXT_RELOGIN_REQUIRED', 'TEXT_NOT_OWNER',
       'TEXT_OWNER_INACTIVE', 'TEXT_CONSENT_REQUIRED')
  AND COALESCE(last_error_code, '') NOT LIKE 'BUDGET%'
GROUP BY channel_id, type, status, last_error_code
ORDER BY channel_id, count(*) DESC;
```

한 채널의 `NEEDS_RECONCILIATION`이 모두 더해 3개 이상이거나, 같은 종류와 코드의 `FAILED`가 3개 이상이면 [기준](production-pause-policy.md#스스로-정지하는-기준)과 대조한다. 사이에 성공이 있거나 이미 재개한 뒤라면 정지하지 않는다.

## 로그인과 2단계 인증

DB에서 직접 고치는 작업이다. 본인인지 다른 방법으로 확인한 뒤 실행하고, 시각과 사유를 운영 변경 기록에 남긴다.

| 증상 | 확인 및 조치 |
| --- | --- |
| 시도 제한으로 소유자가 로그인하지 못함 | 최대 15분 기다린다. 급하면 `DELETE FROM auth_throttles WHERE scope = 'ACCOUNT'`. 코드 확인이 막혔으면 `scope = 'MFA'`. 반복되면 접속 주소를 프록시에서 막는다 |
| 모든 사용자가 한꺼번에 429를 받음 | `AUTH_TRUSTED_PROXIES`가 비어 프록시 주소 하나로 세는지 확인한다. 고친 뒤 `scope = 'ADDRESS'` 행을 지운다 |
| 인증 앱을 잃어버림 | 복구 코드로 확인하고 해제한 뒤 다시 등록한다. 복구 코드도 없으면 한 트랜잭션에서 `DELETE FROM user_mfa WHERE user_id = …`와 `UPDATE user_sessions SET revoked_at = now() WHERE user_id = … AND revoked_at IS NULL`을 실행한다. 다음 로그인은 비밀번호만으로 등록 화면까지 들어가므로 비밀번호가 새지 않았는지 먼저 확인한다 |
| 암호화 키를 잃어버리거나 바뀜 | 이전 키로 되돌린다. 되돌릴 수 없으면 복구 코드로 확인하고, 모든 사용자의 TOTP를 위와 같이 지운 뒤 다시 등록한다 |
| 백업에서 복원함 | 백업 뒤에 쓴 복구 코드와 끝낸 세션이 되살아난다. `user_sessions`를 모두 폐기하고 복구 코드를 다시 발급한다 |
| 앱을 2단계 인증 이전 버전으로 되돌림 | 이전 버전은 2단계 인증을 검사하지 않는다. 외부 노출을 먼저 닫는다 |

## 알림과 푸시

알림이 오지 않으면 위에서부터 확인한다. 알림함에 있으면 푸시 문제이고, 없으면 요청이 처리되지 않은 것이다.

| 증상 | 확인 및 조치 |
| --- | --- |
| 알림함에도 없음 | [멈춘 제작](#멈춘-제작의-알림-미리-보기)의 알림이면 따로 본다. 아니면 요청이 `outbox_events`에서 `SENT`인지, `notification-v1` 그룹의 lag가 줄어드는지, `orchestrator`가 떠 있는지 확인한다. 토픽이나 그룹 권한이 없으면 Infra 레포에서 더한다. relay를 작업 명령과 함께 쓰므로 이 상태로 요청이 쌓이면 작업 명령까지 멈출 수 있다 |
| lag는 없는데 알림이 없음 | `SELECT reason, count(*) FROM inbox_events WHERE consumer_role = 'notification-v1' AND outcome = 'IGNORED' GROUP BY reason`으로 이유를 본다. 뜻은 [알림 요청](workflow-design.md#알림-요청)에 있다. 넘긴 요청은 다시 처리하지 않으므로 원인을 고친 뒤 새 `eventId`로 요청한다 |
| lag가 줄지 않음 | `알림 요청을 처리하지 못해 다시 시도합니다` 로그의 원인을 고친다. 보통 DB 연결이다. offset은 옮기지 않는다 |
| 알림함에는 있는데 푸시가 없음 | `SELECT status, last_error, count(*) FROM push_deliveries GROUP BY status, last_error`로 본다. 행이 없으면 등록된 기기가 없거나 알림 뒤에 등록한 것이다 |
| `PENDING`이 줄지 않음 | `orchestrator` 로그에 `PUSH_VAPID_* 가 비어 있어`가 있으면 키를 넣고 재시작한다. 조용한 시간이면 끝난 뒤 나간다 |
| `FAILED`이고 `HTTP_401`이나 `HTTP_403`으로 시작 | 서버 키나 `PUSH_VAPID_SUBJECT`가 잘못됐다. 고치고 재시작한다. 지난 푸시는 다시 보내지 않는다 |
| `FAILED` `CONNECT_FAILED`, `NO_RESPONSE` | 홈서버에서 푸시 서비스의 443 포트로 나갈 수 있는지 확인한다 |
| `SKIPPED` `VAPID_KEY_MISMATCH` | 키를 바꾼 뒤 다시 등록하지 않은 기기다. 그 기기에서 화면을 연다 |
| `SENT`인데 기기에 보이지 않음 | 기기의 알림 권한과 방해 금지를 확인한다. iOS는 홈 화면에 설치한 앱인지 본다 |

`push_subscriptions`의 `endpoint`, `p256dh`, `auth`는 그 기기로 푸시를 보낼 수 있는 값이라 기록이나 이슈에 붙이지 않는다. 기기는 구독 ID로 가리킨다.

알림을 보내는 기능은 Infra 레포에서 토픽 `workflow.notifications.v1`과 그룹 `notification-v1`의 권한을 만든 뒤에 배포한다. 완성본을 합성하는 worker가 `SECOND_REVIEW_READY`를 이 토픽으로 보낸다. 토픽이나 orchestrator의 `Write`가 없으면 알림이 `outbox_events`에 `PENDING`으로 남는다. 토픽이 없으면 다른 명령의 발행도 묶음마다 5초 늦어지고, 그런 행이 240개쯤 쌓이면 [멈춘다](workflow-design.md#relay).

### 멈춘 제작의 알림 미리 보기

`PRODUCTION_STOPPED`는 Kafka를 거치지 않으므로 위 표의 outbox와 lag에는 나타나지 않는다. 오지 않으면 `orchestrator`가 떠 있는지, `push` 스레드의 WARN이 있는지, [기준](workflow-design.md#알림-요청)에 드는 멈춤인지 본다.

이 기능을 넣은 `orchestrator`를 처음 띄우면 지난 24시간에 멈춘 콘텐츠마다, 그 사이 스스로 정지해 아직 정지 중인 채널마다 알림이 한 건씩 나간다. 배포하기 전에 아래로 본다. 읽기만 한다. 줄 수가 콘텐츠의 알림 수다. 앞서 보낸 알림은 보지 않으므로, 이전 버전으로 되돌렸다가 다시 올릴 때는 실제보다 많이 나온다.

```sql
SELECT j.channel_id, r.content_id, count(*), min(j.updated_at), max(j.updated_at),
       array_agg(DISTINCT j.type || ' ' || j.status || ' ' || COALESCE(j.last_error_code, '-')) AS stops
FROM jobs j JOIN content_revisions r ON r.id = j.revision_id
     JOIN contents t ON t.id = r.content_id JOIN channels c ON c.id = j.channel_id
WHERE c.archived_at IS NULL AND t.archived_at IS NULL AND j.status IN ('FAILED', 'NEEDS_RECONCILIATION')
  AND j.updated_at > CURRENT_TIMESTAMP - INTERVAL '24 hours'
  AND COALESCE(j.last_error_code, '') NOT IN
      ('APPROVAL_STALE', 'PRODUCTION_SUPERSEDED', 'NARRATION_PLAN_OUTDATED', 'CANCEL_REQUESTED')
  AND NOT EXISTS (SELECT 1 FROM renders f WHERE f.job_id = j.id)
  AND NOT EXISTS (SELECT 1 FROM content_revisions o JOIN jobs later ON later.revision_id = o.id
                  WHERE o.content_id = r.content_id AND later.created_at > j.updated_at)
GROUP BY j.channel_id, r.content_id ORDER BY max(j.updated_at) DESC;
```

### VAPID 키 만들기와 교체

```bash
umask 077
openssl ecparam -genkey -name prime256v1 -noout -out vapid.pem
# PUSH_VAPID_PUBLIC_KEY, 87자
openssl ec -in vapid.pem -pubout -outform DER | tail -c 65 | base64 -w0 | tr '+/' '-_' | tr -d '='
# PUSH_VAPID_PRIVATE_KEY, 43자
openssl ec -in vapid.pem -outform DER | tail -c +8 | head -c 32 | base64 -w0 | tr '+/' '-_' | tr -d '='
```

비밀값 저장소에 옮긴 뒤 `vapid.pem`을 지운다. `api`에는 공개 키만, `orchestrator`에는 `PUSH_VAPID_SUBJECT`까지 셋을 넣는다. 환경마다 다른 키를 쓴다. 키를 바꾸면 등록된 기기가 모두 다시 구독해야 하므로 개인 키가 샜을 때만 바꾼다.

1. 새 키를 위와 같이 나눠 넣고 `api`와 `orchestrator`를 함께 재시작한다. 두 역할의 공개 키가 다르면 새로 등록한 기기도 `VAPID_KEY_MISMATCH`가 된다.
2. 기기마다 화면을 열어 다시 등록한다.
3. 기기 목록에 `stale`로 남은 옛 구독을 지운다.

## GPT 대화

| 증상 | 확인 및 조치 |
| --- | --- |
| 새 메시지가 계속 429 | `SELECT provider, reason, paused_until FROM text_provider_pauses`로 언제까지 멈췄는지 본다. 계정을 바꿔 바로 써야 하면 그 행을 지운다. 같은 계정이면 다시 한도에 닿는다 |
| 답변이 `RELOGIN_REQUIRED`로 끝남 | [ChatGPT 연결](chatgpt-connection.md)의 상태를 보고 다시 로그인한다 |
| `STREAMING`에서 멈춘 답변 | 서버가 갑자기 죽은 것이다. 2분 뒤 대화를 열면 `INTERRUPTED`로 끝난다. 행을 직접 고치지 않는다 |
| 답변에 `가짜 공급사의 답변입니다`가 나옴 | `TEXT_PROVIDER`가 비어 있거나 `fake`다. `chatgpt`와 `CHATGPT_MODEL`을 적고 다시 띄운다 |
| 검색이 계속 실패함 | `SELECT created_at, reason, http_status, unresponsive FROM web_searches ORDER BY created_at DESC LIMIT 20`으로 원인을 본다. `SEARCH_REJECTED`의 403은 SearXNG의 `search.formats`에 `json`이 없는 것이고, 429는 limiter다. `SEARCH_UNAVAILABLE`은 SearXNG에 닿지 못했거나 응답을 읽지 못한 것이다. `ENGINES_FAILED`는 쓸 수 있는 결과가 없고 답하지 않은 엔진이 있는 것이라 `unresponsive`의 이유를 보고 기다리거나 엔진을 바꾼다 |
| 원문을 읽지 못함 | `SELECT url, reason, http_status FROM web_page_reads ORDER BY created_at DESC LIMIT 20`. `UNREACHABLE`이 모든 사이트에서 나면 API 컨테이너의 DNS와 바깥 접속을 본다. `NO_TEXT`는 JavaScript로 그리는 페이지일 때가 많다. `BLOCKED_ADDRESS`는 내부 주소로 풀리는 이름이거나, `https`에서 `http`, 다른 포트, 한글 도메인으로 옮겨 간 것이다. 풀어 주지 않는다 |
| 도구를 급히 꺼야 함 | `SEARCH_PROVIDER=off`로 다시 띄운다. 대화는 도구 없이 계속된다 |

## 백업 후 복원 리허설

1. 복원 시각, PostgreSQL 백업 식별자, 대응 object 버전·해시, Kafka topic·partition별 offset 참고값을 함께 기록한다.
2. 새로운 DB 및 bucket에 복원하고 호환 앱 버전으로 schema와 참조 무결성을 확인한다. publisher와 유료 공급사는 비활성 상태로 시작한다. `PUSH_VAPID_*`도 비운다. 넣고 시작하면 남은 `PENDING` 푸시가 실제 기기로 나간다.
3. 백업 시점 이후 outbox/inbox·lease 및 Kafka committed offset 차이를 대조한다. DB보다 offset이 앞서 있으면 replay 가능 범위와 중복 효과를 검토한다. 공유 group 오프셋 변경 없이 격리된 복구 그룹 또는 기존 기록 기반 재배정으로 먼저 검증한다.
4. 결과 파일과 승인 해시, 외부 요청 및 업로드 상태를 대조한다. sample job의 유실, 중복 결과, scope 누출 여부를 확인한다.
5. 읽기 경로 → relay/로컬 worker → 승인된 외부 역할 순으로 재개한다. 재개 뒤 backlog, 오류율, 기존 서비스 영향과 대조 결과를 기록한다.

RPO/RTO 목표는 DB·스토리지 운영 위치, 백업 주기 및 리허설 결과를 바탕으로 확정한다. 실제 목표, 복원 시간과 손실된 구간, 재처리 범위를 운영 변경 기록에 남긴다.
