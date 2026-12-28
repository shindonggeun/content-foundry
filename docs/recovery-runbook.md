# 장애 복구 절차 설계

P1부터 로컬 회복 훈련에 사용한다. 공유 환경에서 실행하는 중단·재처리·오프셋 변경과 복원은 각 환경의 운영 승인 절차에 따른다.

## 초기 대응

1. 장애 환경과 채널, trace ID, 이벤트 위치, 현재 generation, 마지막 성공 시각을 기록한다. Kafka lag, outbox pending age, `RUNNING` oldest age, lease 만료율을 함께 확인한다.
2. 신규 상태 변경을 제한한다. 결과가 불명확할 수 있는 외부 공급사·게시 worker를 먼저 끄고, 공유 자원 문제가 있으면 해당 환경의 Content Foundry 역할을 일시 중지한다.
3. 현재 job·attempt·lease와 DB의 승인·revision, Kafka offset, immutable object의 checksum 및 외부 ID를 대조한다. 증거 사본에는 비밀값과 원문 전체를 넣지 않는다.

## 유형별 복구

| 증상 | 확인 및 조치 | 재개 조건 |
| --- | --- | --- |
| 화면이나 API가 모든 요청에 400 | 접속한 이름이 `WEB_ALLOWED_HOSTS`에, 화면 서버의 `API_ORIGIN`에 쓴 이름이 `API_ALLOWED_HOSTS`에 있는지 확인 후 이름을 더하고 재기동. 컨테이너 배포는 Compose가 두 값을 정하므로 env 파일의 `WEB_PUBLIC_HOST`를 고침 | 허용한 이름으로 로그인 화면 표시, 다른 이름은 계속 400 |
| 화면이 모든 요청에 500 | 화면 서버 로그에서 `WEB_ALLOWED_HOSTS`, `API_ORIGIN` 형식 오류 확인. 이름은 포트와 스킴 없이, 주소는 origin만 적고 재기동 | 로그인 화면 표시 |
| outbox 지연 증가 | broker health, relay 오류, oldest age와 만료 claim 확인. 장애 해소 뒤 relay가 원래 eventId로 재발행 | 중복 전달이 inbox no-op, outbox backlog 감소 |
| DB 장애 또는 worker 포화 | 해당 consumer만 pause. DB pool과 오류, 슬롯·on-hold offset 확인 후 제한 재개 | 미커밋 레코드 복귀, poison DLT 증가 없음 |
| `RUNNING` 정체 | lease가 만료된 작업은 `orchestrator`가 5초마다 회수한다. `SELECT id, type, worker_id, lease_until FROM jobs WHERE status = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP - INTERVAL '1 minute'`에 행이 있으면 회수가 멈춘 것이다. `orchestrator`가 떠 있는지, 로그에 `job-recovery` 스레드의 WARN이나 묶음을 막는 작업 ID를 적은 ERROR가 있는지, 그 버전이 아는 작업 종류인지 본다. 손으로 상태를 바꾸지 않는다. 만료되지 않은 채 오래 도는 작업은 돌아오지 않는 handler일 수 있으므로 worker를 재시작한다 | 새 작업 시도가 하나로 수렴하고 오래된 token으로 결과를 쓸 수 없음 |
| `READY` 정체, 마지막 시도가 `LEASE_EXPIRED` | lease를 잃은 handler가 돌아오지 않아 새 명령이 그 worker의 멈춘 구독 뒤에 갇혔을 수 있다. `SELECT j.id, j.type, a.worker_id, a.ended_at FROM jobs j JOIN job_attempts a ON a.job_id = j.id AND a.attempt_no = j.attempt WHERE j.status = 'READY' AND a.outcome = 'LEASE_EXPIRED' AND j.updated_at < CURRENT_TIMESTAMP - INTERVAL '5 minutes'`로 찾아, 그 `worker_id`의 worker가 아직 떠 있으면 재시작한다. 떠 있지 않으면 outbox 지연과 lag를 본다 | 다른 worker가 다음 시도로 실행 |
| poison DLT | 원본 topic/partition/offset, schema, 오류 및 DLT 발행 상태 확인. 계약 또는 데이터 오류 수정. DLT는 다음 PR(#21)에서 들어온다. 그전에는 worker가 그 토픽의 소비를 멈추고 ERROR 로그에 위치를 남긴다 | 현재 주체·채널·revision·generation 검증 및 승인된 재처리 |
| 업무 실패(`FAILED`) | DLT에는 없다. `jobs.last_error_code`와 `job_attempts`의 `outcome`, `error_code`로 원인과 현재 승인 상태 확인. 조치 후 재시도는 새 event ID/generation으로 기록하며, 그 API는 다음 PR(#21)에서 들어온다 | retry가 합법적인 상태이고 중복 외부 효과 없음 |
| `WAITING_DEPENDENCY` 정체 | `job_dependencies`에서 필요한 작업의 상태 확인. 모두 `SUCCEEDED`면 마지막 성공에서 5~6분 뒤 `orchestrator`가 연다. 실패한 작업이 있으면 그 작업의 원인부터 해결 | 후속 작업의 명령이 한 번만 나감 |
| 외부 효과 불명(`NEEDS_RECONCILIATION`) | 상태 유지. 자동으로 풀리지 않고, 대조 결과를 적는 API는 다음 PR(#21)에서 들어온다. 요청 키, remote ID, 공급사·업로드 상태 확인 | 이미 반영된 효과를 연결하거나 미반영 증거와 승인으로 재실행 |
| object 저장과 DB 반영 불일치 | object hash·attempt·최종 참조 대조. 검증된 object만 연결. 정리 전 유예·역참조 검사 | 승인 hash와 실제 파일 일치 |
| 파일은 `EXPIRED`인데 최종 object가 있음 | 확정 도중 멈춘 뒤 다시 요청하지 않은 파일. 후보는 `assets`에서 `status = 'EXPIRED' AND temp_key IS NOT NULL`인 행이고, 그 `object_key`가 저장소에 있는지 확인. 자동으로 지우지 않으므로 `assets.object_key`와 해시를 기록하고 필요하면 새로 접수 | 새 파일이 `READY`. 남은 object는 참조가 없음을 확인한 뒤 수동 삭제 |
| 파일은 `READY`인데 object가 없거나 해시가 다름 | 버킷 복원 시점과 `assets`의 해시·크기를 대조. 같은 해시의 백업만 같은 키로 복원 | 조회가 200이고 해시 일치. 복원할 수 없으면 새 파일로 접수하고 이전 승인 무효화 |
| 주장·권리 문제 | 예약 게시 보류, 영향 revision과 publication 기록, 새 근거 검수 | 새 승인 이후 해당 채널의 허용된 공개 전이 |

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
| 알림함에도 없음 | 요청이 `outbox_events`에서 `SENT`인지, `notification-v1` 그룹의 lag가 줄어드는지, `orchestrator`가 떠 있는지 확인한다. 토픽이나 그룹 권한이 없으면 Infra 레포에서 더한다. relay를 작업 명령과 함께 쓰므로 이 상태로 요청이 쌓이면 작업 명령까지 멈출 수 있다 |
| lag는 없는데 알림이 없음 | `SELECT reason, count(*) FROM inbox_events WHERE consumer_role = 'notification-v1' AND outcome = 'IGNORED' GROUP BY reason`으로 이유를 본다. 뜻은 [알림 요청](workflow-design.md#알림-요청)에 있다. 넘긴 요청은 다시 처리하지 않으므로 원인을 고친 뒤 새 `eventId`로 요청한다 |
| lag가 줄지 않음 | `알림 요청을 처리하지 못해 다시 시도합니다` 로그의 원인을 고친다. 보통 DB 연결이다. offset은 옮기지 않는다 |
| 알림함에는 있는데 푸시가 없음 | `SELECT status, last_error, count(*) FROM push_deliveries GROUP BY status, last_error`로 본다. 행이 없으면 등록된 기기가 없거나 알림 뒤에 등록한 것이다 |
| `PENDING`이 줄지 않음 | `orchestrator` 로그에 `PUSH_VAPID_* 가 비어 있어`가 있으면 키를 넣고 재시작한다. 조용한 시간이면 끝난 뒤 나간다 |
| `FAILED`이고 `HTTP_401`이나 `HTTP_403`으로 시작 | 서버 키나 `PUSH_VAPID_SUBJECT`가 잘못됐다. 고치고 재시작한다. 지난 푸시는 다시 보내지 않는다 |
| `FAILED` `CONNECT_FAILED`, `NO_RESPONSE` | 홈서버에서 푸시 서비스의 443 포트로 나갈 수 있는지 확인한다 |
| `SKIPPED` `VAPID_KEY_MISMATCH` | 키를 바꾼 뒤 다시 등록하지 않은 기기다. 그 기기에서 화면을 연다 |
| `SENT`인데 기기에 보이지 않음 | 기기의 알림 권한과 방해 금지를 확인한다. iOS는 홈 화면에 설치한 앱인지 본다 |

`push_subscriptions`의 `endpoint`, `p256dh`, `auth`는 그 기기로 푸시를 보낼 수 있는 값이라 기록이나 이슈에 붙이지 않는다. 기기는 구독 ID로 가리킨다.

알림을 보내는 기능은 Infra 레포에서 토픽 `workflow.notifications.v1`과 그룹 `notification-v1`의 권한을 만든 뒤에 배포한다.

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

## 백업 후 복원 리허설

1. 복원 시각, PostgreSQL 백업 식별자, 대응 object 버전·해시, Kafka topic·partition별 offset 참고값을 함께 기록한다.
2. 새로운 DB 및 bucket에 복원하고 호환 앱 버전으로 schema와 참조 무결성을 확인한다. publisher와 유료 공급사는 비활성 상태로 시작한다. `PUSH_VAPID_*`도 비운다. 넣고 시작하면 남은 `PENDING` 푸시가 실제 기기로 나간다.
3. 백업 시점 이후 outbox/inbox·lease 및 Kafka committed offset 차이를 대조한다. DB보다 offset이 앞서 있으면 replay 가능 범위와 중복 효과를 검토한다. 공유 group 오프셋 변경 없이 격리된 복구 그룹 또는 기존 기록 기반 재배정으로 먼저 검증한다.
4. 결과 파일과 승인 해시, 외부 요청 및 업로드 상태를 대조한다. sample job의 유실, 중복 결과, scope 누출 여부를 확인한다.
5. 읽기 경로 → relay/로컬 worker → 승인된 외부 역할 순으로 재개한다. 재개 뒤 backlog, 오류율, 기존 서비스 영향과 대조 결과를 기록한다.

RPO/RTO 목표는 DB·스토리지 운영 위치, 백업 주기 및 리허설 결과를 바탕으로 확정한다. 실제 목표, 복원 시간과 손실된 구간, 재처리 범위를 운영 변경 기록에 남긴다.
