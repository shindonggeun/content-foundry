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
| `RUNNING` 정체 | job generation과 heartbeat를 기록. 로컬 작업은 만료 복구, 외부 작업은 제출 여부 대조. 자동 회수는 #21에서 들어오며, 그전에는 `SELECT id, worker_id, lease_until FROM jobs WHERE status = 'RUNNING' AND lease_until < CURRENT_TIMESTAMP`로 찾기만 하고 손으로 상태를 바꾸지 않는다 | 새 작업 시도가 하나로 수렴하고 오래된 token으로 결과를 쓸 수 없음 |
| poison DLT | 원본 topic/partition/offset, schema, 오류 및 DLT 발행 상태 확인. 계약 또는 데이터 오류 수정. DLT가 들어오는 #21 전에는 worker가 그 토픽의 소비를 멈추고 ERROR 로그에 위치를 남긴다 | 현재 주체·채널·revision·generation 검증 및 승인된 재처리 |
| 업무 실패 DLT | retry 소진 원인과 현재 승인 상태 확인. 조치 후 re-drive는 새 event ID/generation으로 기록 | retry가 합법적인 상태이고 중복 외부 효과 없음 |
| 외부 효과 불명 | reconciliation 상태 유지. 요청 키, remote ID, 공급사·업로드 상태 확인 | 이미 반영된 효과를 연결하거나 미반영 증거와 승인으로 재실행 |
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

## 백업 후 복원 리허설

1. 복원 시각, PostgreSQL 백업 식별자, 대응 object 버전·해시, Kafka topic·partition별 offset 참고값을 함께 기록한다.
2. 새로운 DB 및 bucket에 복원하고 호환 앱 버전으로 schema와 참조 무결성을 확인한다. publisher와 유료 공급사는 비활성 상태로 시작한다.
3. 백업 시점 이후 outbox/inbox·lease 및 Kafka committed offset 차이를 대조한다. DB보다 offset이 앞서 있으면 replay 가능 범위와 중복 효과를 검토한다. 공유 group 오프셋 변경 없이 격리된 복구 그룹 또는 기존 기록 기반 재배정으로 먼저 검증한다.
4. 결과 파일과 승인 해시, 외부 요청 및 업로드 상태를 대조한다. sample job의 유실, 중복 결과, scope 누출 여부를 확인한다.
5. 읽기 경로 → relay/로컬 worker → 승인된 외부 역할 순으로 재개한다. 재개 뒤 backlog, 오류율, 기존 서비스 영향과 대조 결과를 기록한다.

RPO/RTO 목표는 DB·스토리지 운영 위치, 백업 주기 및 리허설 결과를 바탕으로 확정한다. 실제 목표, 복원 시간과 손실된 구간, 재처리 범위를 운영 변경 기록에 남긴다.
