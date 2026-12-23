# 단계별 구현 계획

현재 상태는 설계다. 아래 구현 및 테스트 작업은 구현 착수 후 수행한다. P0의 인수 조건을 통과한 뒤 P1을 시작하고, P1 인수 결과를 확인한 뒤 실제 리서치와 미디어 기능을 추가한다. 각 단계의 통과 근거는 [인수 테스트](verification-plan.md)와 [작업 기록](project-log.md)에 남긴다.

## P0 · 로컬 기반과 호환성 검증

| 순서 | 작업 | 산출물 | 확인 방법 |
| --- | --- | --- | --- |
| P0-1 | 런타임·빌드 버전 결정 | JDK 21, Boot/Kotlin/Gradle/Jackson, Kafka client/broker, PostgreSQL, MinIO의 버전·이미지 digest·호환성 표 | clean checkout 빌드, 관리자 권한 없는 로컬 경로, 이미지 아키텍처 확인 |
| P0-2 | 로컬 의존 서비스 구성 | PostgreSQL·Kafka·MinIO Compose, loopback 서비스 주소, health check, 토픽 명세 및 로컬 초기화 | 빈 volume에서 초기화 후 재실행, 연결·DB migration·Kafka produce/consume·private object round trip |
| P0-3 | 실행 단위 뼈대와 계약 | API health, Orchestrator/Worker 역할 구성, Flyway 초기 migration, OpenAPI·JSON Schema, 결정적 fake fixtures | 스키마 검증, 권한 없는 health 외 접근 검사, fixture 기반 대조 |
| P0-4 | CI와 로컬 실행 명령 | Gradle wrapper와 lock, 실패 로그를 보관하는 빌드·테스트 작업, README 실제 실행 절차 | clean checkout에서 unit과 smoke, 반복 실행 및 dev/prod 자격증명 없는 동작 확인 |
| P0-5 | 한글 자막 렌더 확인 | 버전을 고정한 Remotion 실행기, 로컬 한글 폰트, 타임라인 스키마와 입력 검증 | 5초 1080×1920 MP4, FFprobe 결과, 한글 육안 확인 |

**종료 조건**은 로컬 서비스를 실제 시작하고 migration, 스모크 검사, 한글 자막 렌더 확인을 완료하는 것이다. 격리된 토픽에 발행한 메시지를 실제 Kafka에서 소비하고, 비공개 object의 해시를 대조한다. 사용한 버전·명령·결과를 기록한다. 목표 명령은 `make dev`, `make test`, `make test-integration`, `make render-spike`, `make down`이다. Windows 진입점은 도구 실측 후 문서화한다.

## P1 · 영속 워크플로와 장애 인수

| 순서 | 작업 | 산출물 | 선행 조건 |
| --- | --- | --- | --- |
| P1-1 | 업무 키·상태·권한 | 채널 멤버십과 테스트용 관리자, job/dependency/attempt/outbox/inbox, 승인·감사, 요청 멱등 처리 | P0 종료 |
| P1-2 | 작업 전달 및 수락 | relay의 짧은 claim과 ACK 확인, 역할별 listener, inbox + lease의 commit 이후 offset ACK | P1-1 |
| P1-3 | 병렬 실행 및 DAG 결합 | bounded executor, fencing과 heartbeat, mock sibling job 2개 이상, 필수 job 조인 후 후속 job 1개 | P1-2 |
| P1-4 | 복구와 운영 제어 | leased retry, 만료 복구, 포화 일시 중지, DLT/관리자 re-drive, 취소, ambiguous mock 결과 대조 | P1-3 |
| P1-5 | 승인·조회·통합 | 현재 버전 승인, 채널별 상태·오류 조회 및 SSE 재연결, 실제 로컬 의존성의 장애 테스트 | P1-4 |
| P1-6 | 예산 통제 | 공급사 계정·가격 버전·한도·관측값, 원자 예약, 원장과 멱등 정산, 불명 요청 유지, 기간 변경. 공급사는 fake만 사용 | P1-4 |

P1의 예제는 내부 fixture를 사용한다. 승인 후 두 작업을 동시에 시작하고, 완료 순서가 뒤집혀도 두 작업의 성공을 확인한 뒤 최종 작업을 한 번 생성한다. 후속 P2와 P3에서는 같은 계약에 실제 근거 및 미디어를 연결한다. API로 상태와 시도를 확인할 수 있어야 하며 SSE를 끊어도 최신 상태로 복귀해야 한다.

**종료 조건**은 [P1 인수 테스트](verification-plan.md)의 실제 결과를 남기는 것이다. DB commit 전후, broker ACK 직후, worker 종료와 rebalance, stale owner, 포화와 DLT, 승인 변경, 교차 채널 접근, 예산 경합과 불명 요청을 각각 검증한다. 압축된 로그와 DB·Kafka 상태 대조를 증거로 남긴다.

## 이후 단계

| 단계 | 종료 시 보여줄 결과 |
| --- | --- |
| P2 | seed 6개 중 1개 주제 승인 → 근거 묶음 → 근거 연결 대본과 장면 승인. 근거 누락·모순·노후·새 주장 테스트 |
| P3 | 로컬 제작 경로에서 장면 2개 이상 병렬 처리와 부분 retry, 음성에 맞춘 한글 자막, 시각 검수, Remotion으로 만든 30~60초 1080×1920 MP4 및 FFprobe QC, 승인 이후 비공개 fake 업로드 |
| P4 | 별도 승인 후 공급사 소규모 비교와 실제 사용량 대조, ARM64 dev 배포, 계정·채널 일치 검사, 실제 비공개 업로드·재개·롤백 |
| P5 | 허용 소스 수집과 추천, 비용 한도, 10회 mock 연속 실행, 운영 용량 및 DB·스토리지 복원 검증 |
| P6 | 롱폼·다국어·추가 채널을 수요와 권리, 운영 비용 실측 후 재검토 |

## 작업 순서와 리뷰 단위

P0 호환성 및 로컬 환경, P0 계약 및 CI, P1 영속화 및 relay, P1 worker 및 복구, P1 승인 및 예산 통제, P1 인수 검증 순서로 이슈를 작성할 수 있다. migration과 계약 버전을 동시에 바꾸는 작업은 먼저 순서를 맞춘다. 각 PR에는 이슈 및 검증 ID, 실제 실행 명령과 결과, 의존 이슈, 스키마·메시지 호환성 및 되돌리는 방법을 적는다.
