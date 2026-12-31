# 운영 지표, 로그, 경고 기준

작업이 어디서 느려지고 실패했는지 찾는 방법이다. 결정의 근거는 [ADR-047](decisions.md)에 있다. 공유 Prometheus·Grafana·Loki 연결은 승인 뒤 Infra 레포에서 한다.

지표는 상황을 빨리 알아차리는 데 쓴다. 메시지는 다시 올 수 있어 counter는 실제보다 클 수 있다. 정확한 수와 상태는 PostgreSQL에서 확인한다.

## 지표 켜기

API, orchestrator, worker가 같은 방식으로 앱 포트와 다른 포트에서 `GET /metrics`를 낸다. 기본은 꺼져 있다. 꺼져 있으면 포트를 열지 않고 상태 표본도 읽지 않는다.

| 환경변수 | 기본 | 뜻 |
| --- | --- | --- |
| `METRICS_PORT` | 비어 있음(꺼짐) | 지표 포트. 같은 호스트에서는 역할마다 다르게 둔다. 켰는데 열지 못하면 기동하지 않는다 |
| `METRICS_BIND_ADDRESS` | `127.0.0.1` | 여는 주소. 컨테이너에서 다른 컨테이너가 읽게 할 때만 바꾸고, 호스트 포트로 내보내지 않는다 |
| `METRICS_ALLOWED_HOSTS` | `127.0.0.1,localhost` | 받을 Host 이름. 컨테이너 이름으로 읽으면 그 이름을 더한다 |

지표 포트에는 로그인이 없다. Host 검사는 DNS rebinding만 막으므로 접근은 네트워크에서 제한한다. 사설망 안에서만 읽게 하고 인그레스와 화면 프록시에 연결하지 않는다. 5초 안에 요청을 끝내지 않은 연결은 끊는다. API 포트는 지금처럼 `/actuator/health`만 연다.

## 라벨 규칙

- 키는 `job_type`, `consumer_role`, `status`, `result`, `reason`, `outcome`, `target`, `operation`, `provider`, `pool`, `unit`만 쓴다.
- 값은 코드의 enum이나 상수를 소문자로 바꾼 것만 쓴다. DB에서 읽은 모르는 값은 `other`로 묶는다.
- 콘텐츠·작업·채널·사용자 ID, 로그인 ID, slug, 제목, `traceId`, 요청 키, 예외 메시지는 쓰지 않는다. 하나를 찾을 때는 로그를 쓴다.
- 라벨의 키나 값을 더하면 이 문서와 `MetricLabelsTest`의 허용 목록을 함께 고친다.

## 지금 내는 지표

| 이름 | 종류 | 라벨 | 뜻 | 역할 |
| --- | --- | --- | --- | --- |
| `foundry_job_commands_total` | counter | `job_type`, `result`, `reason` | 받은 명령의 처리. `result`는 accepted·held·duplicate·ignored·error, held는 정지한 채널이라 보류한 것, `reason`은 무시한 이유(나머지는 none). `approval_stale`은 승인이 무효라 작업을 `BLOCKED`로 둔 것 | worker |
| `foundry_job_queue_wait_seconds` | timer | `job_type` | 명령을 만든 때부터 수락까지. 두 프로세스의 시계 차이가 들어간다 | worker |
| `foundry_job_run_seconds` | timer | `job_type`, `outcome` | 작업 코드가 돈 시간. returned·threw·lease_lost | worker |
| `foundry_job_heartbeats_total` | counter | `job_type`, `result` | lease 연장. extended·rejected·error | worker |
| `foundry_job_completions_total` | counter | `job_type`, `result` | 결과 커밋. succeeded, 실패를 적은 상태인 retry_wait·failed·needs_reconciliation, 적기 직전에 lease를 잃은 lease_lost, 적었는지 모르는 error | worker |
| `foundry_job_retries_total` | counter | `job_type` | 때가 된 재시도에 새 명령을 낸 수. 정지해서 보류했다가 재개한 작업은 세지 않는다. 사람이 낸 재시도와 대조는 `audit_log`에서 센다 | orchestrator |
| `foundry_job_lease_reclaimed_total` | counter | `job_type`, `result` | 만료된 lease를 회수한 수. `result`는 회수한 뒤의 상태인 ready·failed·needs_reconciliation | orchestrator |
| `foundry_dead_letters_total` | counter | `consumer_role`, `reason`, `result` | 봉투에 결함이 있는 레코드. `reason`은 `dlt-reason` 헤더의 unsupported_version·envelope_invalid, `result`는 published·unconfirmed(broker 확인을 받지 못해 다시 받음) | worker, orchestrator |
| `foundry_outbox_published_total` | counter | `result` | broker가 받은 수(acked)와 받지 못했거나 모르는 수(failed) | orchestrator |
| `foundry_jobs` | gauge | `job_type`, `status` | 끝나지 않은 상태별 작업 수 | orchestrator |
| `foundry_jobs_oldest_age_seconds` | gauge | `job_type`, `status` | 가장 오래된 작업의 나이. 그 상태가 된 때와 `next_run_at` 중 늦은 쪽부터 세고, 아직 때가 아니면 0 | orchestrator |
| `foundry_jobs_lease_expired` | gauge | `job_type` | lease가 만료된 `RUNNING` 수 | orchestrator |
| `foundry_outbox_pending` | gauge | 없음 | 보낼 때가 된 outbox 행 수 | orchestrator |
| `foundry_outbox_oldest_pending_age_seconds` | gauge | 없음 | 그중 가장 오래 기다린 시간 | orchestrator |
| `foundry_state_sample_timestamp_seconds` | gauge | 없음 | 위 gauge를 마지막으로 읽은 시각. 첫 성공 전은 0 | orchestrator |
| `foundry_state_sample_failures_total` | counter | 없음 | 읽지 못한 횟수 | orchestrator |
| `foundry_state_sample_seconds` | timer | 없음 | 읽는 데 걸린 시간 | orchestrator |
| `foundry_external_call_seconds` | timer | `target`, `operation`, `outcome` | 외부 호출. `target`은 provider_fake·storage·web_push, `outcome`은 ok·rejected·lost·unavailable·not_found·error | worker, API, orchestrator |

- orchestrator는 15초마다 DB를 읽는다. 읽지 못하면 gauge는 0이 아니라 `NaN`이 된다. orchestrator가 여럿이면 모두 같은 DB를 읽으므로 `sum`이 아니라 `max`로 묶는다.
- 열린 상태를 세는 쿼리에는 맞는 인덱스가 없다. 작업 100만 건에서 약 0.1초였다. `foundry_state_sample_seconds`가 1초를 넘기 시작하면 다음 migration에 부분 인덱스를 더한다. 이를 알리는 규칙은 P5에서 기준값과 함께 정한다.
- `threw`는 작업이 예외로 끝났다는 뜻이다. 종료 유예가 지나 중단된 작업도 여기에 들어간다. 그 작업의 결과는 적지 않으므로 `completions`에는 없고 lease가 만료된 뒤 `lease_reclaimed`에 들어간다.
- 실행 중에 취소되거나 lease를 잃으면 다음 heartbeat에서 실행을 멈추고 결과를 버린다. `foundry_job_run_seconds`의 lease_lost로 세고 `completions`에는 없다. heartbeat보다 먼저 끝난 작업만 `completions`의 lease_lost가 된다.
- 시도를 다 쓰거나 다시 해도 같은 업무 실패는 DLT로 가지 않는다. `completions`의 failed와 `lease_reclaimed`의 failed로 센다.
- 재시도와 회수는 스캔이 커밋된 뒤에 세므로 되돌아간 묶음은 들어가지 않는다. 커밋한 직후 프로세스가 죽거나 커밋 응답을 잃으면 빠질 수 있다.
- storage의 `put`에는 클라이언트가 올리는 시간이 들어가고 `open`은 응답을 받기 시작할 때까지다. 느린지 판단하지 말고 오류 비율만 본다.
- 클라이언트가 올리다 끊어도 storage의 `unavailable`로 센다. 외부 호출 오류 경고가 울리면 저장소 로그를 함께 본다.
- worker는 작업 코드(handler)가 있는 종류를 구독할 때 명령, 대기, 실행, DLT 지표를 만든다. 지금은 소재 수집과 줄 음성이고, 줄 음성은 저장소를 설정한 worker만 구독한다. 저장소 없는 worker만 떠 있으면 줄 음성 작업이 `READY`로 남아 `FoundryJobReadyTooLong`이 울린다. 저장소를 설정하지 않은 API는 `foundry_*`를 내지 않는다.
- 종료할 때 지표 포트는 구독을 멈춘 뒤 닫힌다. 그 뒤 종료 유예 동안 끝난 작업은 DB에는 있지만 지표에서 빠질 수 있다.
- 푸시를 켜면 `web_push`의 `send`에 전송 결과를 기록한다. 성공은 ok, 만료된 구독은 not_found, 영구 거부는 rejected, 재시도는 unavailable, 예외는 error다. 구독 주소와 응답 본문은 기록하지 않는다.
- JVM, DB 연결 풀, HTTP 요청 지표는 Spring Boot가 내는 이름을 그대로 쓴다. 디스크 지표는 라벨에 실행 폴더의 절대 경로가 들어가 끈다.

## 한도와 알림

orchestrator가 작업 표본을 읽은 뒤 같은 스레드에서 한도를 읽는다. DB 연결을 동시에 더 쓰지 않는다. 한도 조회가 실패하거나 표본이 세 주기보다 오래되면 한도와 미해결 요청 gauge는 `NaN`이다. 지난 기간의 한도는 집계하지 않는다. 여러 인스턴스는 `max without (instance)`로 묶는다.

| 이름 | 종류 | 라벨 | 뜻 |
| --- | --- | --- | --- |
| `foundry_quota_used`, `foundry_quota_limit` | gauge | `provider`, `pool`, `unit` | 같은 라벨의 현재 기간별 원장 예약 잔액과 정산량을 더한 값, 앱 상한의 합 |
| `foundry_quota_max_ratio` | gauge | 위와 같음 | 개별 한도 중 사용률이 가장 높은 값. 상한이 0이면 제외하며 분모가 모두 0이면 NaN |
| `foundry_quota_observation_age_seconds` | gauge | 위와 같음 | 관측이 필요한 한도마다 마지막 관측 이후 지난 시간 중 최댓값. 대상이 없거나 한 곳이라도 관측이 없으면 NaN |
| `foundry_quota_observation_stale` | gauge | 위와 같음 | 필요한 관측이 없거나 24시간을 넘은 한도 수. 활성 계정의 차단되지 않은 OFFICIAL_API와 MANUAL_IMPORT에만 적용 |
| `foundry_provider_requests_unresolved` | gauge | `provider` | 기간과 관계없이 RESERVED·SUBMITTED·UNKNOWN인 요청 수. 여러 한도에 예약한 요청도 한 번만 센다 |
| `foundry_budget_sample_failures_total` | counter | 없음 | 한도 표본을 읽지 못한 횟수 |
| `foundry_notification_records_total` | counter | `result` | 알림 소비 시도. processed는 처리 및 중복, ignored는 기록하고 무시, skipped는 기록 없이 넘김, error는 처리 실패로 offset 미확정 |

공급사는 fake·openai·google·elevenlabs·youtube, 한도 종류는 per_day·per_month·per_none만 구분한다. 나머지는 각각 other로 묶는다. 단위는 UsageUnit의 소문자 값이다. 계정별 잔액과 예약 가능 여부는 관리자 예산 조회로 확인한다. 관측한 공급사 잔액은 앱 사용률에 포함하지 않는다.

## 이름만 정한 지표

기능이 아직 없어 내지 않는다. 기능을 만드는 이슈가 이 이름으로 더하고 경고 규칙도 함께 넣는다.

| 이름 | 라벨 | 이슈 |
| --- | --- | --- |
| `foundry_render_seconds`, `foundry_render_realtime_factor` | `profile`, `outcome` | #53 |
| `foundry_external_call_seconds`의 `target` 값 chatgpt_oauth, provider_<실제 공급사> | 위와 같음 | 그 연결을 처음 쓰는 이슈 |

렌더 실행기와 출력 길이를 제공하는 #53에서 `profile`을 라벨 허용 목록에 더한다. `foundry_render_realtime_factor`는 처리 시간을 결과 영상 길이로 나눈 값이다. 사용량을 모르면 0으로 내지 않고 `NaN`으로 둔다.

## 로그

세 역할이 줄마다 `[traceId=… jobId=… contentId=…]`를 같은 이름으로 남긴다. 값은 MDC에 있어 JSON 로그로 바꿔도 이름이 같다.

| 이름 | 값이 있는 곳 |
| --- | --- |
| `traceId` | API 요청 전체, outbox 발행, 명령 수락, 실행, 결과 결합, 재시도와 회수. 작업은 접수한 요청의 값을 끝까지 쓴다. 뒤에 재시도·취소·대조한 요청의 값은 `audit_log`에 있다 |
| `jobId` | 작업 경로의 API 요청, 접수, 발행, 수락, 실행, 재시도, 회수, 사람이 바꾼 것. 실패와 heartbeat 포함 |
| `contentId` | 콘텐츠 경로의 API 요청과 revision 작업의 접수·발행·수락·실행·복구·결과 처리. 실행 시 DB의 revision에서 읽고 채널 작업은 비워 둔다 |

봉투에 결함이 있는 레코드는 `traceId`를 믿을 수 없어 붙이지 않는다. 토픽, 파티션, offset으로 찾는다. 알림 요청을 읽을 때는 UUID 형식의 `traceId`만 사용한다. 처리 완료 로그에는 대상에 따라 `jobId` 또는 `contentId`를 붙인다. 거절한 본문의 대상 ID는 남기지 않는다. 푸시는 저장된 알림 ID로 찾는다.

실패한 작업을 찾는 순서는 다음과 같다.

1. 오류 응답의 `traceId`를 쓴다. 작업 ID만 알면 `jobs.trace_id`를 읽는다.
2. 세 역할의 로그에서 그 `traceId`를 찾는다. 정상이면 접수, 발행, 수락, 시작, 완료 순서로 나온다. 실패하면 적은 상태(`RETRY_WAIT`, `FAILED`, `NEEDS_RECONCILIATION`)가 나오고, 다시 시도하면 발행부터 되풀이된다. 마지막에 나온 줄 다음 단계가 멈춘 곳이다.
3. `GET /api/v1/jobs/{jobId}`로 시도 이력을, `GET /api/v1/contents/{contentId}/history`로 콘텐츠의 기록을 본다.

토큰, 쿠키, 프롬프트, 대본, 수집 원문, 서명 주소, 메시지 본문은 로그와 지표에 남기지 않는다. 작업의 실패는 예외 종류만 적는다. API는 저장소 실패와 모르는 예외의 메시지와 스택을 남기므로, API에서 공급사를 부르는 기능을 더할 때는 요청 내용이 든 예외가 그대로 나가지 않게 한다. PostgreSQL 오류에 붙는 행 내용은 드라이버 설정(`logServerErrorDetail=false`)으로 뺀다.

## 경고 기준

규칙 초안은 [작업과 외부 호출](../contracts/prometheus/content-foundry.rules.yml) 및 [한도](../contracts/prometheus/content-foundry-budget.rules.yml) 두 파일이다. 연결할 때 둘 다 등록한다. 기준값은 모두 **잠정**이고, 실제 작업 시간을 잰 뒤 P5에서 다시 정한다. 알림을 보낼 곳은 아직 연결하지 않았다.

| 규칙 | 조건 | 심각도 | 먼저 볼 것 |
| --- | --- | --- | --- |
| `FoundryQuotaHalf`·`FoundryQuotaHigh`·`FoundryQuotaCritical` | 개별 최대 사용률이 각각 50% 이상 80% 미만, 80% 이상 95% 미만, 95% 이상으로 2분 지속 | warning·warning·critical | 예산 조회에서 계정별 상한, 예약, 정산, 미해결 요청 확인 |
| `FoundryQuotaObservationStale` | 필수 관측 누락이나 24시간 초과가 2분 지속 | warning | 관측 시각과 공급사 잔액 대조 |
| `FoundryStateSampleStale` | 상태를 120초 넘게 읽지 못함 | warning | orchestrator 로그, DB 연결. 이때 아래 상태 경고는 울리지 않는다 |
| `FoundryStateSampleMissing` | 상태 지표가 5분 동안 없음 | warning | orchestrator 실행 여부, scrape 설정 |
| `FoundryOutboxDelayed` | 가장 오래된 이벤트가 60초를 넘음 | warning | 발행 실패 로그, broker 상태 |
| `FoundryOutboxStuck` | 가장 오래된 이벤트가 300초를 넘음 | critical | 위와 같음. 새 작업이 시작되지 않는다. 막힌 행의 `topic_suffix`가 알림 토픽뿐이면 작업은 이어지고, 토픽과 `Write` 권한을 확인한다 |
| `FoundryJobReadyTooLong` | `READY`가 120초를 넘음 | warning | worker 실행 여부, 빈 자리, 두 역할의 `KAFKA_ENV`가 같은지 |
| `FoundryJobLeaseExpired` | 만료된 lease가 2분 넘게 회수되지 않음 | warning | orchestrator 로그의 "lease 가 만료된 작업을 처리하지 못했습니다" |
| `FoundryJobLeaseReclaimed` | 15분에 같은 종류의 lease를 3번 이상 회수함 | warning | worker 종료 여부와 메모리, 같은 `traceId`의 마지막 로그 |
| `FoundryJobRunningTooLong` | `RUNNING`이 30분을 넘음 | warning | 실행 중인 worker 로그 |
| `FoundryJobCommandErrors` | 명령 수락이 계속 실패함 | warning | DB 상태, 수락 실패 로그 |
| `FoundryJobRepeatedFailure` | 15분에 같은 종류의 작업이 3번 이상 예외로 끝남. 한 작업이 시도 3번을 다 써도 울린다 | warning | 작업 실패 로그의 예외 종류 |
| `FoundryJobRetriesSurge` | 15분에 같은 종류의 작업을 10번 이상 다시 시도함 | warning | `jobs.last_error_code`, 외부 호출 오류 |
| `FoundryDeadLetters` | 결함 레코드를 DLT로 옮김 | warning | [복구 절차](recovery-runbook.md)의 DLT 행. 작업은 `READY`로 남아 있을 수 있다. 15분 뒤 저절로 꺼지지만 레코드는 DLT에 남는다. 켜진 지 얼마 안 된 프로세스가 첫 수집 전에 옮긴 것은 울리지 않을 수 있어 ERROR 로그도 본다 |
| `FoundryDeadLetterUnconfirmed` | 결함 레코드를 계속 옮기지 못함 | warning | `.dlt` 토픽과 쓰기 권한. 그 파티션의 뒤 레코드가 모두 기다린다 |
| `FoundryExternalCallErrors` | 외부 호출의 오류가 `target`과 `operation`별로 20%를 넘음 | warning | `target`별 `outcome`, 저장소 상태 |

형식이 틀린 명령은 수락하기 전에 DLT로 옮기므로 `FoundryJobCommandErrors`에 잡히지 않는다. `READY`가 오래되면 DLT 경고와 worker 로그의 ERROR도 함께 본다. 결과 결합이 멈춘 것은 `WAITING_DEPENDENCY`의 나이로 드러나며, 규칙은 후속 작업을 만드는 이슈가 더한다.

상태 규칙은 최근 1분의 최댓값을 본다. 표본을 한 번 읽지 못했다고 대기 시간을 처음부터 다시 세지 않게 하기 위해서다.

한 Prometheus가 여러 환경을 읽으면 Infra가 규칙에 환경 selector를 더한다. 그러지 않으면 `FoundryStateSampleMissing`은 다른 환경의 지표가 있을 때 울리지 않고, 나머지 규칙은 어느 환경인지 알려 주지 않는다.

렌더 시간 규칙은 #53에서 실제 실행 시간을 잰 뒤 더한다. 프로세스가 죽은 것을 알리는 `up == 0`은 job 이름을 정하는 Infra 레포에 둔다.

작업과 외부 호출 규칙의 지표와 라벨은 `AlertRulesTest`가, 한도 지표의 출력은 `BudgetLedgerPostgresTest`가 확인한다. PromQL 문법과 울리는 조건은 `AlertRulesPromtoolTest`가 Docker에서 `promtool`로 확인한다. 입력은 [content-foundry.rules.test.yml](../contracts/prometheus/content-foundry.rules.test.yml)에 있다.
