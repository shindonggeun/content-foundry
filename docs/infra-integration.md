# 기존 인프라 재사용과 격리

설계 기준은 Infra 원격 `main`의 `c71b1e043396daa1c4ffdc5770204d16a53005fa`다. 로컬 체크아웃, 원격 추적 ref, `git ls-remote` 결과가 일치했다. 저장소에 선언된 구성과 운영에서 실제 적용된 구성은 별도 확인 항목이다. P0·P1은 로컬 의존성으로 진행하며 공유 dev와 prod 도입은 승인 이후 계획한다. [Infra 호스트 및 컴포넌트 배치](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/README.md)

## 배치 후보

| 컴포넌트 | Infra에 기록된 배치 | Content Foundry 제안과 확인 조건 |
| --- | --- | --- |
| Kafka, Vault, Jenkins | `ollama-01`, x86_64 | 전용 계정·토픽·그룹·credential, 승인된 앱망 연결. 빌드 시간대와 디스크·메모리 경합 확인 |
| 개발 PostgreSQL | `main-server`, ARM64, 문서상 PostgreSQL 17 | 별도 DB 및 migration/runtime role. 기존 앱 풀 포함 총 연결 수, CPU·I/O와 백업 공간 실측 |
| Dev API, Orchestrator, Worker | `backend-1`, ARM64 | 기존 앱 별도 Compose project와 네트워크, 역할별 자원 한도. ARM64 native 의존성 스모크 |
| MinIO · 기존 인그레스 | `storage`, ARM64 | 환경별 비공개 버킷·쿼터·서비스 계정. IO 부하 검사. 새 애플리케이션 및 FFmpeg는 다른 호스트에 배치 |
| 관측 | `deploy`, ARM64, Prometheus/Grafana/Loki/Alloy | 전용 scrape job과 label, 제한된 cardinality와 수집량. 다른 앱 경보에 영향 없는지 대조 |
| Prod 앱 | `backend-server`, x86_64 | 운영 DB와 복구 증거, 변경 승인 후 전용 실행 단위로 배치 |
| Prod DB와 렌더 | 운영 DB 후보 미정, 렌더 전용 x86 후보 필요 | DB 별도 인스턴스와 복원 시험, 렌더 초기 동시성 1과 scratch 상한. GPU는 CPU 기준을 측정한 뒤 검토 |

출처는 [PostgreSQL 운영 문서](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/PostgreSQL/README.md), [MinIO 구성](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa/MinIO), [관측 구성](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa/monitoring)이다. 인그레스는 기존 도메인과 라우팅을 보존하는 신규 호스트 경로 후보만 검토하고, 실제 경로는 당시 Security Gateway 전환 상태와 SSE·multipart 요구사항 확인 후 정한다. [Security Gateway 전환 체크리스트](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/security-gateway/docs/ingress-cutover-checklist.md)

## 환경별 자원 경계

| 경계 | Local · CI | 공유 Dev 제안 | Prod 제안 |
| --- | --- | --- | --- |
| 프로세스 | 프로젝트별 Compose와 테스트별 임시 컨테이너, loopback 및 테스트 네트워크 | `content-foundry-dev` Compose, 내부 앱망 | `content-foundry-prod` Compose, 별도 host 및 배포 프로필 |
| Kafka | `content-foundry.local.` 또는 테스트별 격리 prefix, RF1 | `content-foundry.dev.`, 전용 SCRAM·topic/group ACL | `content-foundry.prod.`, 별도 인증·토픽·그룹 |
| PostgreSQL | 테스트별 격리 DB/볼륨 | `content_foundry_dev`, migration/runtime 별도 role | 전용 PostgreSQL, `content_foundry_prod` 사용자와 backup |
| MinIO | fixture 및 결과 전용 테스트 bucket | `content-foundry-dev`의 private object만 허용 | `content-foundry-prod`, 독립 정책·보존 |
| Vault / Jenkins | 로컬 fixture 설정 | `kv/content-foundry/backend/dev/env` 후보, 전용 AppRole과 잡 credential | prod 전용 경로·배포 권한·승인 |

Kafka 저장소의 현재 Compose/가이드는 Apache Kafka `4.3.1` 3개, 앱 접속에 SASL_SSL/SCRAM과 프로젝트별 ACL을 기술한다. 최초 접근 전 운영 담당자가 실제 이미지, 클라이언트용 리스너 상태, 인증서 SAN·CA, ACL 및 quota 지원을 확인한다. 전환 미완료 또는 권한 격리 미충족 시 공유 연결을 보류한다. 프로비저닝 주체가 환경별 토픽과 DLT를 생성하고 앱에는 업무별 read/write 권한만 준다. 인증 전환이나 브로커 재시작이 필요한 경우 영향 서비스와 별도 작업으로 조율한다. 3개 브로커가 같은 물리 호스트에 있어 호스트 장애 시 함께 내려갈 수 있다. [Kafka 운영 가이드](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/kafka/README.md) · [공유 클러스터 온보딩](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/kafka/SHARED-CLUSTER.md)

DB 앱 role에는 업무 스키마의 필요 권한만 부여한다. MinIO는 버킷 한정 정책만 부여하고 V1에서 공개 object 권한을 부여하지 않는다. 앱에는 `GetObject`, `PutObject`, `ListBucket`과 `uploads/*`에 한정한 `DeleteObject`가 필요하고 multipart 권한은 필요 없다. `ListBucket`이 없으면 없는 파일이 404가 아니라 403으로 와서 확정이 503으로 멈춘다. 연결 전에 `If-None-Match: *`를 붙인 `PutObject`가 이미 있는 키에 412를 주는지 확인한다([ADR-033](decisions.md)). Dev 배포 자격증명은 prod 경로에 접근할 수 없어야 한다. 후보 Vault 경로와 credential 이름은 환경 소유자가 확정한다. [Vault 운영 가이드](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/vault/README.md)

## 공유 환경 연결의 종료 조건

1. **관찰** — 기존 서비스 health와 p95 응답, Kafka lag·ISR·broker 디스크, PostgreSQL 연결·잠금·I/O, MinIO 지연·용량, 호스트 CPU/RSS와 디스크 여유를 승인된 읽기 경로에서 기록한다. 피크 구간과 평상시를 구분한다.
2. **리뷰** — Content Foundry의 CPU·메모리, Hikari 총 연결, Kafka producer/consumer 수·retention·처리율, 파일 크기·버킷 quota, render slot·FFmpeg thread 예산을 운영 담당자와 확정한다. 안전 용량은 이 시점의 측정값으로 정한다.
3. **격리 검증** — 신규 dev 주체가 다른 환경의 DB·버킷·Kafka 토픽/그룹·Vault 경로에 접근할 수 없는지 승인된 테스트 자원에서 확인한다. 기존 토픽의 offset, DNS/라우팅, Jenkins 잡과 공유 설정을 보존한다.
4. **한정 배포** — 외부 공급사를 끈 채 신규 dev API와 worker를 제한된 부하로 시작한다. 기존 SLO·자원 예산 이탈 시 Content Foundry의 신규 요청·consumer부터 멈추고 직전 앱 이미지 및 설정으로 복귀한다. 스키마 되돌리기는 승인된 복원 절차와 호환성 검토를 거친다.
5. **증거 보관** — 작업 시간, 적용 자원, 기능 테스트와 기존 서비스 지표 비교, 부하 기준과 롤백 결과를 기록한다. 운영 DB·복구 훈련 완료 이후 prod 계획을 별도 검토한다.
