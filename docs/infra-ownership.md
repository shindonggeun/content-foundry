# 운영 구성의 담당 저장소

P3~P5에서 **운영 배포와 공유 자원 변경은 [Infra](https://github.com/8llow8llowMe/Infra)에서 요청하고 승인받는다.** Content Foundry는 실행할 이미지, 앱이 요구하는 권한과 설정, 지표·로그 계약과 테스트를 관리한다. 아래 경로는 [Infra 점검 기준 커밋](https://github.com/8llow8llowMe/Infra/tree/a85e3bdd74ac5627cdf36a6149180e4afcce682b)에서 확인했다. 경로 링크는 변경을 요청할 `main`을 가리킨다. 저장소에 파일이 있어도 서버에 반영됐는지는 운영자가 따로 확인한다.

## 배포와 공유 자원

| 변경할 대상 | Infra에서 검토할 위치 | 승인 전에 확인할 조건 |
| --- | --- | --- |
| 배포 작업과 실행 권한 | [jenkins/README.md](https://github.com/8llow8llowMe/Infra/blob/main/jenkins/README.md), [배포 agent](https://github.com/8llow8llowMe/Infra/blob/main/jenkins/docker-compose-jenkins-deploy-agent.yml) | 기존 API·웹 작업의 대상은 CI를 통과한 `main`이며 PR을 실행하지 않는다. 수동 시작, 폴더별 자격증명과 배포 잠금을 확인한다. 백업 작업의 등록·일정과 신규 worker 배치는 별도 확인한다. |
| HTTPS와 로그인 보호 | [nginx/conf.d/studio.8llow8llowme.conf](https://github.com/8llow8llowMe/Infra/blob/main/nginx/conf.d/studio.8llow8llowme.conf), [로그인 필터](https://github.com/8llow8llowMe/Infra/blob/main/fail2ban/filter.d/nginx-studio-login.conf) | 인증서, 전용 호스트, 화면 서버로만 연결하는 방화벽과 [스트리밍 조건](infra-integration.md#nginx와-스트리밍)을 확인한다. 기존 서비스 경로를 보존한다. |
| PostgreSQL | [PostgreSQL/README.md](https://github.com/8llow8llowMe/Infra/blob/main/PostgreSQL/README.md), [프로젝트 DB 준비](https://github.com/8llow8llowMe/Infra/blob/main/PostgreSQL/scripts/create-content-foundry-db.sh) | 운영 DB와 접속 출발지를 한정한다. migration과 runtime을 분리하고 worker용 최소 권한, 연결 수, 백업 복원 결과를 확인한다. |
| Kafka | [kafka/SHARED-CLUSTER.md](https://github.com/8llow8llowMe/Infra/blob/main/kafka/SHARED-CLUSTER.md), [kafka/](https://github.com/8llow8llowMe/Infra/tree/main/kafka) | 앱의 TLS·SCRAM 지원이 선행 조건이다. [토픽 계약](../contracts/kafka/topics.txt)과 [역할별 ACL](infra-integration.md#필요한-권한)을 근거로 전용 주체, 토픽·DLT, 그룹과 quota를 요청한다. 다른 프로젝트의 발급 스크립트나 계정을 재사용하지 않는다. |
| MinIO | [MinIO/docker-compose-minio.yml](https://github.com/8llow8llowMe/Infra/blob/main/MinIO/docker-compose-minio.yml) | 앱 파일과 DB 백업의 비공개 버킷, 계정, 보관 기간과 quota를 구분한다. [객체별 권한과 조건부 쓰기](infra-integration.md#환경별-자원-경계)를 점검한다. |
| Vault | [프로젝트 초기 설정](https://github.com/8llow8llowMe/Infra/blob/main/vault/scripts/bootstrap-content-foundry.sh), [Jenkins 정책](https://github.com/8llow8llowMe/Infra/blob/main/vault/policies/jenkins-content-foundry.hcl), [운영자 정책](https://github.com/8llow8llowMe/Infra/blob/main/vault/policies/ui-content-foundry.hcl) | 배포 역할이 읽을 경로를 제한하고 백업 복호화 키를 분리한다. 새 역할의 경로와 AppRole은 필요한 변수 목록과 함께 요청한다. |

## 관측 변경

[공유 모니터링](https://github.com/8llow8llowMe/Infra/tree/main/monitoring)을 사용한다. 아래는 신규 수집을 요청할 때의 순서다. 점검 기준 커밋에는 Content Foundry 전용 Prometheus 대상 파일이 없다.

1. **지표 접근 경계를 정한다.** API·orchestrator·worker는 기본적으로 지표를 열지 않는다. 켜면 별도 포트의 `GET /metrics`를 제공한다. `METRICS_BIND_ADDRESS` 기본값은 루프백이고 `METRICS_ALLOWED_HOSTS`는 Host만 검사한다. 인증이 없으므로 수집기만 닿는 사설 경로를 먼저 정한다. 호스트 공개 포트, nginx, 웹 프록시에는 연결하지 않는다. 현재 앱 Compose에는 `METRICS_PORT` 등 세 변수가 전달되지 않는다. 연결 전 변수 전달과 사설망 경로를 함께 검토한다.
2. **Prometheus 대상을 등록한다.** [prometheus.yml](https://github.com/8llow8llowMe/Infra/blob/main/monitoring/prometheus/prometheus.yml)의 파일 탐색 패턴과 [targets/](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/prometheus/targets)의 대상 파일을 함께 요청한다. 현재 패턴은 프로젝트별로 한정돼 있어 새 파일만 두면 읽히지 않는다. 역할별 주소, 경로, 허용 Host, 환경 라벨과 주기를 명시하고 중복 수집과 기존 대상의 누락을 확인한다.
3. **로그 수집 범위를 정한다.** [Alloy의 Docker 수집 설정](https://github.com/8llow8llowMe/Infra/blob/main/monitoring/alloy/docker.alloy)에서 프로젝트·서비스·환경을 구분하고 [Loki](https://github.com/8llow8llowMe/Infra/blob/main/monitoring/loki/loki.yml)의 보존량을 확인한다. `traceId`, `jobId`, `contentId`는 로그에서 검색한다. 지표나 Loki의 인덱스 라벨로 쓰지 않는다. 토큰·쿠키·프롬프트·대본·서명 주소가 수집되지 않는지 확인한다.
4. **대시보드와 경고를 검토한다.** [Grafana 템플릿](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/grafana/dashboard-templates), [대시보드](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/grafana/dashboards), [provisioning](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/grafana/provisioning)은 Infra에서 관리한다. 운영 경고는 Prometheus가 읽는 [targets/rules/](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/prometheus/targets/rules)와 [tests/](https://github.com/8llow8llowMe/Infra/tree/main/monitoring/prometheus/tests)에 요청한다. 작업·외부 호출과 한도 경고를 함께 검토한다. 실측한 임계값, 표본 누락과 복구 조건, 통지 대상과 담당자를 정한다. 기존 경고와 중복되는지 확인한다.

## Content Foundry에 남기는 파일과 사용처

| 자산 | 실제 사용처와 경계 |
| --- | --- |
| [API](../backend/apps/api/api.Dockerfile)·[웹](../frontend/web.Dockerfile)·[렌더](../workers/render/render.Dockerfile) 이미지 | 앱 빌드와 버전 고정은 이 저장소에서 관리한다. 운영 서버와 자원 할당은 Infra에서 결정한다. |
| [API](../backend/apps/api/docker-compose-api.yml)·[웹](../frontend/docker-compose-web.yml) Compose | [Jenkinsfile-api](../Jenkinsfile-api), [Jenkinsfile-web](../Jenkinsfile-web), [공통 파이프라인](../Jenkinsfile.deploy-common.groovy)과 [배포 스크립트](../scripts/jenkins/deploy.sh)가 참조한다. [백업 작업](../Jenkinsfile-backup)도 저장소에 남아 있다. 이 파일들은 기존 Infra 작업의 입력이다. 이동하려면 작업 등록과 호출 경로를 함께 바꾸고 되돌림을 검증해야 한다. |
| [orchestrator](../backend/apps/api/docker-compose-orchestrator.yml)·[worker](../backend/apps/api/docker-compose-worker.yml)·[렌더](../workers/render/docker-compose-render.yml) Compose | [worker-image-ci](../.github/workflows/worker-image-ci.yml)의 [작업 역할 검사](../.github/scripts/worker-image-smoke.sh)는 API와 두 역할을 임시 DB·Kafka로 검증한다. [렌더 검사](../.github/scripts/render-image-smoke.sh)는 네트워크를 차단한 렌더를 검증한다. |
| [지표·로그 계약](observability.md), [작업·외부 호출 경고 초안](../contracts/prometheus/content-foundry.rules.yml), [한도 경고 초안](../contracts/prometheus/content-foundry-budget.rules.yml), [규칙 입력](../contracts/prometheus/content-foundry.rules.test.yml) | [backend-ci](../.github/workflows/backend-ci.yml)에서 `AlertRulesTest`가 작업·외부 호출 규칙의 지표·라벨을 대조한다. `AlertRulesPromtoolTest`는 임시 컨테이너에서 작업·외부 호출 규칙의 문법을 검사하고 두 파일의 발화 조건을 시험한다. 운영 Prometheus에 이 디렉터리를 마운트하거나 동기화하지 않는다. |
| [로컬 개발](../Makefile)과 [render-ci](../.github/workflows/render-ci.yml) | `make dev`는 개발용 DB 설정을 읽고 `make dev-web`은 화면을 실행한다. 백엔드 통합 테스트는 임시 컨테이너를 사용한다. 렌더 CI는 타입 검사·단위 테스트·한글 자막과 장면 합성을 실행한다. 공유 수집기나 운영 계정은 필요 없다. |

## 변경 요청과 검증

Infra 변경 요청에 위 대상 경로, 필요한 권한과 연결 방향, 앱 이미지 SHA, 선행 변경, 기존 서비스의 기준 지표, 적용·복귀 담당자를 적는다. 비밀값은 기록하지 않는다. 계정 발급, 공유 설정 적용, 실제 배포는 별도 승인이 필요하다. 적용 후 [격리와 복귀 조건](infra-integration.md#공유-환경-연결의-종료-조건)을 대조하고, 이상이 있으면 새 대상과 경로부터 이전 Infra 설정으로 되돌린다. 앱 이미지 복귀와 DB 복원은 별도로 판단한다.
