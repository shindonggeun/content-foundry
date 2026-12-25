# 단계별 인수 검증

아래 표는 구현 착수 이후 실행할 테스트다. 현재 문서 검증은 [작업 기록](project-log.md)에 기록한다. 성공 판정에는 기대 결과를 만족했음을 보여 주는 실제 실행 증거가 필요하다.

## P0 · 실서비스 의존성 스모크

| ID | 실행 시나리오 | 통과 증거 |
| --- | --- | --- |
| P0-01 | clean checkout에서 JDK·Gradle·Boot·Kotlin 빌드, 의존성 잠금 검사 | 버전 표, lock 검사, 반복 빌드 결과 |
| P0-02 | 임시 PostgreSQL에 Flyway migration 적용 | 빈 DB 적용과 재실행 결과, DB 제약 동작 |
| P0-03 | 앱 토픽을 명시 생성하고 versioned envelope produce/consume | broker ACK와 소비한 event ID·partition·offset 일치 |
| P0-04 | P0에서 제외하고 #42에서 확인. private object put/get과 checksum 확인 | 읽기 권한 확인, SHA-256 일치, 익명 읽기 거절 |
| P0-05 | REST/OpenAPI·event/evidence JSON Schema 검증 및 mock 실행 | 정규 fixture 성공, 잘못된 형식 거절, 외부 공급사 fallback 차단 |
| P0-06 | 로컬 전체 명령과 CI clean start/stop | OS·CPU·컨테이너 버전 및 성공 명령, 재실행 후 heap·port 충돌 여부 |
| P0-07 | 고정된 한글 자막 타임라인으로 5초 영상을 렌더 | 1080×1920·30fps·H.264/AAC FFprobe 결과, 한글과 줄바꿈 육안 확인, 겹치는 자막·NFC가 아닌 입력 거절 |

P0에서 호환성 표에 단일 로컬 브로커와 Infra 문서에 적힌 버전을 함께 기록한다. ARM64/x86 빌드·실행 결과를 구분한다. 실제 공유 인프라 연결 및 배포 확인은 P4의 승인된 작업이다.

## P1 · 통합 및 장애 인수

Testcontainers PostgreSQL과 Kafka를 실제 실행한다. Docker가 없는 로컬에서는 건너뛰고, CI에서는 건너뛴 테스트가 있으면 실패로 처리한다. 인수 증거는 CI 실행 결과를 사용한다. 파일 효과가 있는 케이스는 MinIO 컨테이너를 추가한다. 외부 업로드·과금은 결과를 제어할 수 있는 fake로 대신한다. 테스트는 가능한 경우 barrier나 프로세스 중단 지점을 사용하고, 제한 시간 내 수렴 및 DB/Kafka 증거를 함께 검증한다.

| ID | 재현 시점 | 통과 증거 |
| --- | --- | --- |
| P1-01 | 승인 후 모의 DAG의 sibling 2개를 서로 다른 worker에서 겹쳐 실행 | 실행 시간 중첩, 실제 group 분배 증거, 완료 역순이어도 후속 job과 outbox 각각 1개 |
| P1-02 | API의 job+outbox commit 후 relay 전송 전에 프로세스 종료 | 재기동으로 원래 eventId 발행, 누락된 최초 명령 없음 |
| P1-03 | broker ACK 후 relay SENT 갱신 전에 프로세스 종료 | 같은 eventId 재전달을 관찰, 작업 상태와 효과 1개 |
| P1-04 | listener의 DB 트랜잭션 rollback | inbox/attempt 미기록, 대상 offset ACK 없음. 재처리 후에만 커밋 |
| P1-05 | inbox·lease 커밋 뒤 offset ACK 전에 종료 | duplicate no-op 또는 기존 lease 복구, 추가 logical job 없음 |
| P1-06 | offset ACK 뒤 executor submit 전에 종료 | lease 만료 후 새 generation으로 복구, 최대 시도 정책 적용 |
| P1-07 | 실행 도중 프로세스 종료·consumer rebalance | 소비 위치와 durable acceptance 대조, 작업 수렴 및 유실 없음 |
| P1-08 | 새 worker가 lease 획득한 뒤 이전 worker 완료 시도 | stale token의 heartbeat/완료 거절, 결과·outbox·파일 참조 오염 없음 |
| P1-09 | executor 포화 상태로 동일 partition에 연속 레코드 전송 | 일시 중지·재개 관찰, 앞 레코드를 넘기는 offset 커밋과 DLT 없음 |
| P1-10 | malformed envelope, 지원하지 않는 버전, DLT broker ACK 실패 | poison 레코드만 처리. DLT 미확인 중에는 원본 offset 유지, 확인 후 ACK |
| P1-11 | retry due 경합, 최대 시도 소진, 이전 generation re-drive | 시각 이전 실행 없음, terminal 오류/감사 기록, 현재 상태에서 승인된 재처리만 적용 |
| P1-12 | 같은 키·같은 입력, 같은 키·다른 입력을 동시 요청 | 첫 경우 기존 응답, 두 번째 경우 409, commit 건수 대조 |
| P1-13 | 동일 job에서 취소와 worker 완료 동시 요청 | 먼저 확정된 전이만 적용, 취소 뒤 stale 결과 반영 차단 |
| P1-14 | job 접수 후 승인 해시 또는 revision 변경 | 새 미디어/다음 작업 차단, 기존 승인·실패 이유 감사 가능 |
| P1-15 | 채널 A 자격으로 채널 B job·승인·SSE 접근 | 상태·이벤트·파일 참조 및 존재 정보의 누출 여부 검증 |
| P1-16 | SSE 재접속 및 허용 재생 구간 이탈 | 관찰한 version 단조 증가, 누락 구간은 snapshot으로 수렴, 인증 만료/권한 변경 차단 |
| P1-17 | fake provider가 요청 뒤 응답을 잃음 | `NEEDS_RECONCILIATION` 상태, 자동 추가 제출 없음, 관리자 대조만 재개 |
| P1-18 | 한도가 여러 개인 요청을 동시에 예약 | 한도 초과 예약 0건, 일부 한도만 예약된 요청 없음, 단위가 다른 요청 거절 |
| P1-19 | 같은 정산 이벤트 재전달, 추정보다 큰 실제 사용량 | 원장 반영 1건, 초과 기록 후 신규 호출 차단 |
| P1-20 | 제출 뒤 응답 유실, worker 종료, lease 만료 | 예약 유지와 `NEEDS_RECONCILIATION`, 자동 재제출과 다른 공급사 대체 없음. 미제출이 확인된 요청만 해제 |
| P1-21 | 기간이 바뀐 뒤 이전 요청의 정산 도착 | 원래 기간에 반영, 새 기간 한도와 기존 원장 불변 |
| P1-22 | 앱 밖 사용량 관측, 관측값 만료 또는 없음 | 이미 반영된 사용량의 이중 차감 없음, 불명확하면 신규 호출 차단 |
| P1-23 | 작업 접수 중 job, outbox, 감사 중 하나의 저장 실패 | 모두 롤백돼 행이 없음. 같은 키로 다시 보내면 job과 outbox 각각 1건 |
| P1-24 | 세션 없음, 만료, 로그아웃, 비활성 사용자의 요청과 CSRF 토큰이 없거나 다른 세션의 것인 변경 요청 | 앞의 경우 401, 뒤의 경우 403이고 상태 변경 없음. DB와 응답 본문에 세션 토큰 원문 없음 |
| P1-25 | 허용하지 않은 Host 이름으로 화면 서버와 API의 경로를 요청 | 모두 400이고 로그인과 세션 조회가 실행되지 않음. 허용한 이름은 포트, 대소문자와 관계없이 통과 |

그룹 분배 테스트는 서로 다른 파티션으로 매핑되는 키를 준비하고 두 consumer의 assignment를 확인한 뒤 시작한다. 각 장애 테스트에서 애플리케이션 응답뿐 아니라 inbox/attempt/outbox 행, commit offset, 결과 유일성과 외부 요청 수를 함께 대조한다.

## 후속 단계 인수

| 단계 | 실행 및 기록할 검증 |
| --- | --- |
| P2 | 6개 후보에서 하나 승인, 중복·채널 스코프, 원문 locator·독립 출처·버전, unsupported/contradicted/stale 차단, 대본 새 주장, 불신 데이터 처리 |
| P3 | Remotion으로 만든 30~60초 1080×1920 실 MP4, 한국어 음성 fixture 3종의 자막 정렬, 자막만 수정할 때 소재 재사용, FFprobe 출력과 자막·한글·음성·권리·해시 검수, 장면 병렬과 부분 retry, 비공개 fake 업로드 |
| P4 | 승인된 dev 환경에서 ARM64 실행, 정확한 채널 연결·비공개 업로드·resume, 별도 공개 승인, 전용 ACL과 기존 서비스 지표, 배포 롤백 |
| P5 | 10회 mock 연속 실행, 한도와 동시 예약, 원복과 DB/MinIO fresh restore, 30초 샘플 3회 이상의 CPU·GPU·디스크·지연 계측 |

### P3 · 파일 저장과 미리보기

| ID | 재현 시점 | 통과 증거 |
| --- | --- | --- |
| P3-01 | 같은 확정 요청을 반복하거나 동시에 보냄. 멱등 키는 같을 때와 다를 때 모두 | `READY` 1건, 감사 1건, 최종 object의 수정 시각 불변 |
| P3-02 | 신고한 값과 다른 해시, 크기, 형식의 파일을 올림 | 422, 임시와 최종 위치 모두 object 없음, 확정 거절 |
| P3-03 | 최종 object 저장 뒤 DB 커밋 전에 실패, 저장 응답 유실 | 다시 보내면 `READY`로 수렴하고 덮어쓰지 않음. 최종 위치의 내용이 다르면 409 |
| P3-04 | 비멤버와 VIEWER의 요청, 멤버십을 회수한 뒤의 재요청 | 비멤버는 없는 파일과 `traceId`만 다른 404, VIEWER는 조회만 가능 |
| P3-05 | 구간 재생, 전송 도중 저장소 실패, 큰 파일, 전송 중 DB 연결 | 206과 416, 잘린 응답에 오류 본문이 붙지 않고 연결 종료, 제한된 heap에서 왕복, 전송 중 DB 연결 0개 |
| P3-06 | 업로드 만료, 정리 도중 실패, 진행 중인 업로드와의 경합 | 유예가 지난 임시 object만 삭제, 다음 주기에 이어서 삭제, 확정한 파일 보존 |

## 실행 기록 형식

| 항목 | 기록 값 |
| --- | --- |
| 환경 | 날짜, commit 또는 diff 식별자, OS/arch, JDK·브로커·DB·이미지 버전 |
| 입력 | 테스트 ID, fixture 버전, 토픽·group 이름 또는 fixture seed |
| 결과 | 명령, 성공/실패/미실행, 종료 코드와 핵심 DB/Kafka/파일 증거 |
| 남은 작업 | 미실행 사유, 실패 재현, 기능 또는 단계 종료에 미치는 영향 |

각 단계에서 현재 검증 기록을 [작업 기록](project-log.md)에 연결한다. 증거에 토큰, 실제 object URL, 개인 정보 또는 계정 파일을 첨부하지 않는다.
