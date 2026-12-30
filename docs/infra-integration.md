# 기존 인프라 재사용과 격리

API와 관리 화면을 개인용 운영 서버에 올리는 절차는 [API와 웹 배포](#api와-웹-배포)에, 작업을 전달하고 실행하는 역할은 [orchestrator와 worker 배포](#orchestrator와-worker-배포)에, 렌더 이미지는 [렌더 이미지](#렌더-이미지)에 있다. 나머지는 배치 후보와 자원 경계다.

설계 기준은 Infra 원격 `main`의 `c71b1e043396daa1c4ffdc5770204d16a53005fa`다. 로컬 체크아웃, 원격 추적 ref, `git ls-remote` 결과가 일치했다. 저장소에 선언된 구성과 운영에서 실제 적용된 구성은 별도 확인 항목이다. P0·P1은 로컬 의존성으로 진행한다. dev 환경은 두지 않고 `main`을 바로 운영에 올리며([ADR-062](decisions.md)), 공유 자원 연결과 배포는 승인을 받은 뒤 한다. [Infra 호스트 및 컴포넌트 배치](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/README.md)

## 배치 후보

| 컴포넌트 | Infra에 기록된 배치 | Content Foundry 제안과 확인 조건 |
| --- | --- | --- |
| Kafka, Vault, Jenkins | `ollama-01`, x86_64 | 전용 계정·토픽·그룹·credential, 승인된 앱망 연결. 빌드 시간대와 디스크·메모리 경합 확인 |
| PostgreSQL | `main-server`, ARM64, 문서상 PostgreSQL 17 | 운영 DB `content_foundry_prod`와 migration/runtime role을 따로 둔다. 다른 앱의 개발 DB와 인스턴스를 함께 쓰므로 정기 백업과 복원 시험이 조건이다. 기존 앱 풀 포함 총 연결 수, CPU·I/O와 백업 공간 실측 |
| MinIO · 기존 인그레스 | `storage`, ARM64 | 환경별 비공개 버킷·쿼터·서비스 계정. IO 부하 검사. 새 애플리케이션 및 FFmpeg는 다른 호스트에 배치 |
| 관측 | `deploy`, ARM64, Prometheus/Grafana/Loki/Alloy | 전용 scrape job과 label, 제한된 cardinality와 수집량. 다른 앱 경보에 영향 없는지 대조. 역할마다 지표 포트를 하나씩 읽고 외부로 열지 않음([운영 지표](observability.md)) |
| API, 화면, Orchestrator, Worker | `backend-server`, x86_64 | 다른 운영 앱과 함께 쓰므로 별도 Compose project와 네트워크, 역할별 자원 한도를 둔다. 변경 승인 후 배치하고 실제 데이터를 쌓기 전에 복원을 시험 |
| 렌더 | 렌더 전용 x86 후보 필요 | 렌더 초기 동시성 1과 scratch 상한. GPU는 CPU 기준을 측정한 뒤 검토 |

출처는 [PostgreSQL 운영 문서](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/PostgreSQL/README.md), [MinIO 구성](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa/MinIO), [관측 구성](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa/monitoring)이다. 인그레스는 기존 도메인과 라우팅을 보존하는 신규 호스트 경로 후보만 검토하고, 실제 경로는 당시 Security Gateway 전환 상태와 SSE·multipart 요구사항 확인 후 정한다. [Security Gateway 전환 체크리스트](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/security-gateway/docs/ingress-cutover-checklist.md)

## 환경별 자원 경계

| 경계 | Local · CI | 운영 |
| --- | --- | --- |
| 프로세스 | 프로젝트별 Compose와 테스트별 임시 컨테이너, loopback 및 테스트 네트워크 | 역할별 Compose(`content-foundry-api`, `-web`, `-orchestrator`, `-worker`). API와 화면 서버만 전용 네트워크 `content-foundry`를 함께 쓴다 |
| Kafka | `content-foundry.local.` 또는 테스트별 격리 prefix, RF1 | `content-foundry.prod.`, 전용 SCRAM·topic/group ACL |
| PostgreSQL | 테스트별 격리 DB/볼륨 | `content_foundry_prod`, migration/runtime 별도 role과 정기 백업 |
| MinIO | fixture 및 결과 전용 테스트 bucket | `content-foundry-prod`의 private object만 허용. 보존 정책을 따로 둔다 |
| Vault / Jenkins | 로컬 fixture 설정 | `kv/content-foundry/backend/prod/env` 후보, 전용 AppRole과 잡 credential, 배포 승인 |

Kafka 저장소의 현재 Compose/가이드는 Apache Kafka `4.3.1` 3개, 앱 접속에 SASL_SSL/SCRAM과 프로젝트별 ACL을 기술한다. 최초 접근 전 운영 담당자가 실제 이미지, 클라이언트용 리스너 상태, 인증서 SAN·CA, ACL 및 quota 지원을 확인한다. 전환 미완료 또는 권한 격리 미충족 시 공유 연결을 보류한다. 프로비저닝 주체가 토픽과 DLT를 생성하고 앱에는 업무별 read/write 권한만 준다. 인증 전환이나 브로커 재시작이 필요한 경우 영향 서비스와 별도 작업으로 조율한다. 3개 브로커가 같은 물리 호스트에 있어 호스트 장애 시 함께 내려갈 수 있다. [Kafka 운영 가이드](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/kafka/README.md) · [공유 클러스터 온보딩](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/kafka/SHARED-CLUSTER.md)

DB 앱 role에는 업무 스키마의 필요 권한만 부여한다. MinIO는 버킷 한정 정책만 부여하고 V1에서 공개 object 권한을 부여하지 않는다. 앱에는 `GetObject`, `PutObject`, `ListBucket`과 `uploads/*`에 한정한 `DeleteObject`가 필요하고 multipart 권한은 필요 없다. `ListBucket`이 없으면 없는 파일이 404가 아니라 403으로 와서 확정이 503으로 멈춘다. 연결 전에 `If-None-Match: *`를 붙인 `PutObject`가 이미 있는 키에 412를 주는지 확인한다([ADR-033](decisions.md)). 배포 자격증명은 다른 프로젝트의 경로에 접근할 수 없어야 한다. 후보 Vault 경로와 credential 이름은 환경 소유자가 확정한다. [Vault 운영 가이드](https://github.com/8llow8llowMe/infra/blob/c71b1e043396daa1c4ffdc5770204d16a53005fa/vault/README.md)

## 렌더 이미지

`workers/render/render.Dockerfile`은 JRE 21, Node 26, 해시로 고정한 Chromium, Remotion에 든 FFmpeg·FFprobe, 저장소의 한글 폰트를 담는다. 압축한 크기는 약 320MB, 푼 크기는 약 950MB다. 결정과 이유는 [ADR-040](decisions.md)에 있다. [실행 구성](#렌더-실행-구성)은 `workers/render/docker-compose-render.yml`이고, 렌더 작업을 받는 Kotlin worker는 아직 붙이지 않았다. 지금 기본 명령은 5초 한글 영상을 만드는 확인용이다. 아래 태그는 로컬 확인용이고, 배포용 태그는 [다른 이미지](#파일과-이미지)와 같이 커밋 SHA로 쓴다.

```bash
docker build -f workers/render/render.Dockerfile -t content-foundry-render .
docker run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges \
  --cpuset-cpus 0-3 --memory 4g --memory-swap 4g --pids-limit 512 -v /tmp \
  -v render-out:/app/workers/render/out content-foundry-render
```

실행할 때 지킬 것은 다음과 같다.

- 작업 폴더를 `/app/workers/render`로 둔다. Remotion은 작업 폴더를 기준으로 Chromium을 찾으므로 다른 곳에서 실행하면 내려받으려다 실패한다.
- 쓰기는 `out`과 `/tmp`에만 필요하다. `out`에 호스트 폴더를 연결하면 UID 10001이 쓸 수 있어야 한다.
- 작업마다 새 컨테이너와 새 볼륨을 쓰고 입력 폴더는 읽기 전용으로 연결한다. 볼륨을 같이 쓰면 잘못된 입력에 뚫린 렌더가 다른 작업의 영상과 기록을 바꿀 수 있고, 강제로 끝낸 렌더의 `.build-*` 폴더도 남는다. 위의 `render-out`은 로컬 확인용 이름이다.
- `/tmp`를 메모리(tmpfs)로 두지 않는다. Remotion이 입력 영상을 `/tmp`에 다시 복사하므로 큰 입력에서 공간이나 메모리가 모자란다. `-v /tmp`로 만든 볼륨은 `--rm`과 함께 지워진다.
- 읽기 전용으로 띄우면 번들 캐시를 쓰지 못한다는 경고가 나오지만 결과에는 영향이 없다.
- Remotion은 Chromium을 `--no-sandbox`로 실행한다. 컨테이너가 유일한 격리이므로 위의 네트워크 차단과 권한 제한을 함께 쓴다. 이 격리는 비밀값과 네트워크가 없는 렌더 전용 컨테이너에서만 성립한다. 같은 UID의 프로세스는 서로의 환경변수를 읽을 수 있으므로, DB와 Kafka, MinIO에 접속하는 Kotlin worker를 붙일 때는 컨테이너를 나누는 방법을 먼저 검토하고 격리를 다시 확인한다.

### 렌더 실행 구성

`docker-compose-render.yml`은 위 명령과 같은 격리와 한도를 담는다. 계속 떠 있는 서비스가 아니라 한 번 렌더하고 끝난다. 작업 ID가 프로젝트 이름에 들어가 컨테이너와 볼륨을 작업마다 새로 만들고, 결과를 꺼낸 뒤 함께 지운다. 같은 ID로 다시 돌리면 앞의 볼륨을 다시 쓰므로 먼저 지운다.

```bash
# 작업 ID 는 소문자, 숫자, - 로 적는다
export RENDER_IMAGE=content-foundry-render:<커밋 SHA> RENDER_JOB_ID=<작업 ID>
docker compose -f docker-compose-render.yml up --exit-code-from render   # 렌더의 종료 코드로 끝난다
docker compose -f docker-compose-render.yml cp render:/app/workers/render/out ./out
docker compose -f docker-compose-render.yml down -v
```

- `RENDER_CPUSET`의 기본값은 `0-3`이다. 코어가 4개보다 적거나 다른 앱과 나눠 쓰는 서버에서는 비어 있는 코어 번호를 적는다. 없는 번호를 적으면 컨테이너가 시작하지 않는다.
- 파일 하나가 2GiB를 넘으면 쓰기가 실패하고 렌더도 실패로 끝난다. `out`과 `/tmp`의 합계는 Compose로 막지 못한다. Docker 볼륨의 `size` 옵션은 Docker 폴더가 프로젝트 쿼터를 켠 xfs에 있을 때만 동작하고, ext4에서는 볼륨 생성이 거절된다. 렌더 서버의 Docker 데이터 폴더를 전용 파티션에 두어 다른 서비스의 디스크를 채우지 못하게 하고, 렌더마다 4GiB가 비어 있는지 확인한 뒤 시작한다.
- 꺼낸 결과를 그대로 믿지 않는다. 심볼릭 링크가 아닌 일반 파일인지, 크기와 형식이 맞는지 확인한 뒤 쓴다. 잘못된 입력에 뚫린 렌더가 호스트 파일을 가리키는 링크를 남길 수 있다.
- 동시 실행 수는 이 파일이 막지 못한다. 처음에는 한 번에 하나만 돌린다.

### 권장 한도

렌더 하나를 기준으로 한 시작값이다. 실제 서버에서 다시 잰 뒤 정한다.

| 자원 | 권장 | 근거 |
| --- | --- | --- |
| CPU | 4코어, `cpuset`으로 지정 | 45초 영상에 4코어 60초대, 2코어 90초 안팎. Remotion은 보이는 코어 수만큼 탭을 연다. cgroup v1 호스트에서 `--cpus 2`를 줘도 4코어로 인식했고 `--cpuset-cpus`는 인식했다. cgroup v2는 확인하지 않음 |
| 메모리 | 4GiB | 탭 4개에서 최대 2.3GiB, 379MiB 영상을 넣으면 2.5GiB. 작은 영상은 3GiB에서 성공하고 2GiB에서 메모리 초과로 실패했다. 남는 부분은 큰 입력과 재지 못한 순간값의 몫이고, 같은 컨테이너에 다른 프로세스를 더하면 다시 잰다. 코어를 늘리면 탭도 늘어 다시 재야 한다 |
| 임시 디스크 | `out`과 `/tmp`를 합쳐 4GiB | 379MiB 영상을 넣으면 `out` 1,044MiB, `/tmp` 621MiB로 입력의 약 4.4배를 썼다. 입력 영상 하나의 상한은 512MiB다. 여러 개면 합계의 5배로 잡는데, 이 비율은 한 번 잰 값에서 추정했다. 작은 시험 영상은 합쳐서 113MiB였다. 위 명령은 용량을 제한하지 않는다. 실행 구성은 파일 하나를 2GiB로 막지만 합계는 [디스크에서 제한한다](#렌더-실행-구성) |
| 프로세스 | 512 | 최대 163개 |
| 종료 대기 | 10초 | 렌더 중 SIGTERM을 보내면 0.2초 안에 Chromium과 FFmpeg까지 끝나고 종료 코드는 143이다. 작업을 마무리하는 시간은 Kotlin worker를 넣을 때 다시 정한다 |

측정 환경은 Linux x86_64 4코어, 메모리 15GiB, Docker 29.10.2이고, 이미지 5장과 15초 영상을 섞은 1080×1920 45초 영상(`scenes-5-images-video`)을 썼다. 메모리는 페이지 캐시를 뺀 값을 0.3초 간격으로 잰 최댓값이라 짧은 순간의 값은 빠졌을 수 있다.

### 갱신

베이스 이미지와 Chromium은 고정돼 있어 보안 수정이 저절로 들어오지 않는다. 배포용 이미지를 만들기 전에 Node, Temurin, Remotion의 새 버전을 확인하고 `--pull --no-cache`로 빌드해 Debian 패키지도 새로 받는다. Chromium과 FFmpeg은 Remotion 버전을 올려야 바뀐다.

### 아키텍처

같은 Dockerfile로 x86_64와 ARM64를 모두 빌드한다. 베이스 이미지, Chromium, Remotion이 두 아키텍처를 모두 제공한다. API, 화면 이미지와 달리 마지막 단계에서 Debian 패키지를 설치하므로, x86_64에서 ARM64 이미지를 만들려면 QEMU 에뮬레이터가 필요하다.

| 아키텍처 | 확인한 것 | 판단 |
| --- | --- | --- |
| x86_64 | 네트워크 없이 5초와 45초 영상을 렌더 | 렌더 서버의 기본값. 위의 한도는 여기에서 쟀다 |
| ARM64 | QEMU 에뮬레이션에서 빌드하고 네트워크 없이 5초 영상을 렌더. 30번째 프레임이 x86_64와 픽셀까지 같음 | 동작은 하지만 실제 ARM64 장비의 속도와 메모리는 재지 않았다. 쓰기 전에 그 서버에서 45초 영상으로 다시 잰다 |

두 아키텍처의 MP4 해시는 서로 다르다. 한 작업의 결과를 해시로 비교하려면 같은 아키텍처에서 렌더한다. 렌더는 CPU를 오래 쓰므로 다른 앱이 없는 x86_64 서버를 먼저 검토한다. 다른 역할은 [아키텍처별 역할](#아키텍처별-역할)에 있다.

## 공유 환경 연결의 종료 조건

1. **관찰** — 기존 서비스 health와 p95 응답, Kafka lag·ISR·broker 디스크, PostgreSQL 연결·잠금·I/O, MinIO 지연·용량, 호스트 CPU/RSS와 디스크 여유를 승인된 읽기 경로에서 기록한다. 피크 구간과 평상시를 구분한다.
2. **리뷰** — Content Foundry의 CPU·메모리, Hikari 총 연결, Kafka producer/consumer 수·retention·처리율, 파일 크기·버킷 quota, render slot·FFmpeg thread 예산을 운영 담당자와 확정한다. 안전 용량은 이 시점의 측정값으로 정한다.
3. **격리 검증** — 신규 주체가 다른 프로젝트의 DB·버킷·Kafka 토픽/그룹·Vault 경로에 접근할 수 없는지 승인된 테스트 자원에서 확인한다. 기존 토픽의 offset, DNS/라우팅, Jenkins 잡과 공유 설정을 보존한다.
4. **한정 배포** — 외부 공급사를 끈 채 신규 API와 worker를 제한된 부하로 시작한다. 기존 SLO·자원 예산 이탈 시 Content Foundry의 신규 요청·consumer부터 멈추고 직전 앱 이미지 및 설정으로 복귀한다. 스키마 되돌리기는 승인된 복원 절차와 호환성 검토를 거친다.
5. **증거 보관** — 작업 시간, 적용 자원, 기능 테스트와 기존 서비스 지표 비교, 부하 기준과 롤백 결과를 기록한다. 실제 데이터를 쌓기 전에 백업 복원과 되돌리기를 한 번씩 마친다.

## API와 웹 배포

폰에서 관리 화면을 쓰기 위해 API와 웹만 `backend-server`에 먼저 올리는 구성이다(#41, [ADR-041](decisions.md), [ADR-062](decisions.md)). dev 서버를 거치지 않으므로 [배포 전 확인](#배포-전-확인)을 마친 뒤 올린다. 지금은 파일과 절차만 있고 배포하지 않았다. 홈서버, DNS, nginx, Vault, DB를 바꾸는 단계는 실행 직전에 운영자 승인을 받는다. orchestrator와 worker는 [따로 올린다](#orchestrator와-worker-배포).

```text
폰 ─HTTPS─> nginx(기존 인그레스) ─내부망 HTTP─> 화면 서버:3000 ─content-foundry 네트워크─> API:18080 ──> PostgreSQL
```

### 외부 공개 조건

**아래를 모두 확인하기 전에는 DNS와 nginx 경로를 열지 않는다.** 그 전에는 SSH 터널로만 쓴다.

1. #64(PR #83)가 머지됐고, 그 코드가 든 API 이미지를 쓴다. 이전 이미지는 `AUTH_MFA_REQUIRED=true`를 오류 없이 무시하므로 설정만 보고 판단하지 않는다.
2. 비밀번호로만 로그인한 세션이 `GET /api/v1/channels`에서 401 `MFA_REQUIRED`를 받는다.
3. 운영자의 TOTP 등록을 터널 안에서 마쳤다. 첫 등록은 비밀번호로만 보호되므로 공개한 뒤에 하지 않는다.
4. 화면에서 인증 코드를 넣을 수 있다. 이 화면은 #74 범위이고, 없으면 폰에서 로그인을 마칠 수 없다.
5. nginx 서버가 아닌 내부망 기기에서 화면 서버 포트에 접속하지 못한다.

**2단계 인증 없이 여는 예외**([ADR-064](decisions.md)): Vault에 `AUTH_MFA_REQUIRED=false`와 `AUTH_MFA_OPTIONAL_IN_PROD=true`를 함께 넣으면 2번과 3번을 건너뛴다. 이때는 비밀번호를 아는 사람이 곧 관리자다. 로그인 시도 제한, fail2ban, 5번은 그대로 지킨다. 최근 2단계 인증을 요구하는 관리자 작업(예산 변경 등)은 TOTP를 등록하기 전까지 쓸 수 없다. 되돌리려면 두 값을 지우고 API를 다시 배포한 뒤 등록한다. 등록은 nginx 경로를 닫고 터널 안에서 한다.

공개한 뒤에는 #64 이전 이미지를 서버에서 지워 자동 복귀로도 뜨지 않게 한다.

### 파일과 이미지

| 파일 | 내용 |
| --- | --- |
| `backend/apps/api/api.Dockerfile`, `frontend/web.Dockerfile` | 저장소 루트에서 빌드한다. 기반 이미지는 버전과 다이제스트로 고정했다 |
| `*.Dockerfile.dockerignore` | 빌드에 보낼 파일만 적는다. `.env`는 들어가지 않는다 |
| `backend/apps/api/docker-compose-api.yml`, `frontend/docker-compose-web.yml` | 실행 구성. 비밀값 없이 환경 변수 이름만 둔다 |

두 이미지 모두 UID 10001로 돌고 파일 주인은 root다. Compose는 루트 파일 시스템을 읽기 전용으로 두고 권한(capability)을 모두 뺀다. JVM과 Node.js의 실행 결과물은 CPU 구조와 상관없어서, x86_64에서 에뮬레이터 없이 ARM64 이미지도 만들 수 있다. 운영 서버는 x86_64다.

`main`에 들어가 CI를 통과한 커밋만 빌드한다. 커밋하지 않은 변경이 섞이지 않게 `git status --short`가 비어 있는 곳에서 빌드한다.

```bash
git fetch origin
# main 에 없는 커밋이면 sha 가 비어 아래 빌드가 태그 오류로 실패한다
sha=$(git merge-base --is-ancestor HEAD origin/main && git rev-parse --short=12 HEAD)
docker buildx build --platform linux/amd64 -f backend/apps/api/api.Dockerfile -t content-foundry-api:$sha --load .
docker buildx build --platform linux/amd64 -f frontend/web.Dockerfile -t content-foundry-web:$sha --load .
```

[Jenkins로 배포](#jenkins로-배포)하면 서버의 agent가 그 자리에서 빌드하므로 이미지를 옮기지 않는다. 태그는 커밋 SHA로 쓰고, 되돌릴 수 있게 직전 이미지를 서버에 남긴다.

### 환경 변수

Vault에서 만든 env 파일을 `--env-file`로 넘긴다. 파일은 배포 계정만 읽게(0600) 하고 저장소에 두지 않는다. **값은 작은따옴표로 감싼다.** 감싸지 않으면 비밀번호의 `$` 뒤가 경고만 남기고 잘린다.

| 이름 | 비밀 | 내용 |
| --- | --- | --- |
| `API_IMAGE`, `WEB_IMAGE` | | 커밋 SHA 태그까지 적은 이미지 이름 |
| `DB_URL` | | 전용 DB의 JDBC 주소. DB가 다른 서버에 있으므로 TLS와 `sslmode=verify-full`을 권한다. `require`는 서버 인증서를 확인하지 않는다 |
| `DB_USERNAME`, `DB_PASSWORD` | O | 앱이 평소 쓰는 계정. 테이블을 만들거나 지울 수 없다 |
| `SPRING_FLYWAY_USER`, `SPRING_FLYWAY_PASSWORD` | O | 기동할 때 migration만 하는 계정 |
| `AUTH_MFA_ENCRYPTION_KEY` | O | `openssl rand -base64 32`로 만든다. 잃으면 등록한 TOTP를 쓸 수 없고, DB 백업과 함께 새면 암호화한 의미가 없으므로 백업과 따로 보관한다 |
| `AUTH_TRUSTED_PROXIES` | | `content-foundry` 네트워크의 대역(CIDR). 비우면 모든 사용자의 로그인 시도를 한 주소로 센다 |
| `STORAGE_ENDPOINT`, `STORAGE_BUCKET`, `STORAGE_ACCESS_KEY`, `STORAGE_SECRET_KEY` | 키 두 개만 O | 파일 저장소(#42). 넷을 모두 비우면 파일 기능만 꺼지고, 일부만 적으면 기동하지 않는다 |
| `TEXT_PROVIDER`, `CHATGPT_MODEL` | | GPT 대화의 공급사(#35). 비우면 가짜 공급사다. `chatgpt`면 모델 이름도 있어야 기동한다 |
| `PUSH_VAPID_PUBLIC_KEY` | | 웹 푸시 공개 키. 비우면 기기를 등록할 수 없다. orchestrator의 값과 같아야 한다 |
| `SEARCH_PROVIDER`, `SEARXNG_URL` | | GPT 대화의 검색(#58). 비우면 가짜 검색이고, `TEXT_PROVIDER`가 `chatgpt`면 도구를 주지 않는다. `searxng`면 `http(s)://호스트[:포트]` 모양의 주소도 있어야 기동한다. `off`는 도구를 끈다 |
| `WEB_PUBLIC_HOST` | | 폰에서 접속할 이름. 스킴과 포트 없이 적는다 |
| `WEB_BIND_ADDRESS`, `WEB_PORT` | | 화면 서버를 열 주소와 포트. 기본값은 `127.0.0.1`과 `3000` |

`api,prod` 프로필, `API_ALLOWED_HOSTS`, `CHATGPT_TOKEN_DIR`은 Compose에 고정했다. `AUTH_MFA_REQUIRED`는 적지 않으면 `true`다. 토큰 폴더에는 전용 볼륨 `content-foundry-chatgpt`를 붙인다. ChatGPT를 연결하지 않아도 볼륨은 있어야 API가 뜬다.

### Infra 레포에 등록할 작업

| 대상 | 요청할 내용 |
| --- | --- |
| PostgreSQL | 전용 DB와 계정 두 개(아래 SQL). `pg_hba`는 두 계정이 앱 서버에서 `content_foundry_prod`에만 `scram-sha-256`으로 접속하게 한다. 연결 풀은 API와 worker가 4개씩, orchestrator가 7개로 모두 15개이고, 앱 계정의 한도 23은 여기에 `chatgpt` 명령이 쓰는 4개와 점검용 4개를 더한 값이다. worker를 더 띄우거나 풀을 늘리면 함께 올린다. API가 기동할 때는 migration 계정의 연결이 잠깐 더해진다 |
| Vault | `kv/content-foundry/backend/prod/env`에 위 표의 API 변수. 화면 서버의 `WEB_*` 값은 `kv/content-foundry/frontend/prod/env`에 두며 비밀값이 없다. Jenkins용 AppRole `jenkins-content-foundry`는 이 두 경로만 읽는다. orchestrator와 worker의 경로와 AppRole은 [따로 둔다](#필요한-권한) |
| 정기 백업 | 이 인스턴스에는 정기 백업이 없으므로 새로 만든다. 매일 한 번 [백업 명령](#db-백업과-복원)을 실행해 DB 서버가 아닌 곳에 두고, 실패하거나 하루 넘게 새 백업이 없으면 알린다 |
| Docker 네트워크 | 앱 서버에 `docker network create --subnet <비어 있는 대역> content-foundry`. 대역을 고정해야 `AUTH_TRUSTED_PROXIES`가 바뀌지 않는다 |
| Docker 볼륨 | 앱 서버에 `docker volume create content-foundry-chatgpt`. ChatGPT 토큰만 둔다. 암호화하지 않으므로 백업 대상에서 뺀다. 빈 볼륨은 처음 붙일 때 UID 10001만 읽는 폴더가 된다. API만 쓴다 |
| 방화벽 | 화면 서버 포트는 nginx 서버에서만 닿게 한다. 같은 서버의 다른 컨테이너도 막는다. Docker가 연 포트는 ufw 규칙을 거치지 않으므로 `DOCKER-USER` 체인에서 막고(아래 예시) 다른 기기에서 확인한다. API 포트는 호스트에 열지 않는다 |
| SearXNG | `content-foundry` 네트워크에서 API가 닿게 하고 외부에는 열지 않는다. `search.formats`에 `json`을 넣는다. 없으면 검색이 403이다. limiter를 쓰면 API의 주소는 예외로 둔다 |
| 원문 읽기의 바깥 접속 | API 컨테이너에서 DNS와 바깥의 80, 443 포트로 나갈 수 있어야 한다. API 컨테이너에서 내부 대역과 자기 공인 IP로 나가는 연결은 막고 SearXNG, DB, 파일 저장소처럼 필요한 곳만 예외로 둔다. 앱도 사설 대역을 막지만 자기 공인 IP는 구별하지 못한다 |
| nginx | 전용 호스트 이름의 server 블록과 인증서(아래 예시) |
| fail2ban | 로그인 실패 차단(아래 예시). 이 서비스 전용 로그를 쓴다 |
| 배포 작업 | Jenkins 폴더 `content-foundry`와 멀티브랜치 작업 두 개([Jenkins로 배포](#jenkins로-배포)). 폴더 범위 credential `content-foundry-vault-role-id`, `content-foundry-vault-secret-id` |

화면 서버 포트를 nginx 밖에서 부를 수 있으면 `X-Forwarded-For`를 지어내 주소별 시도 제한을 피할 수 있다. nginx와 화면 서버 사이는 암호화하지 않은 내부망이다. 이 구간을 믿을 수 없으면 VPN이나 TLS를 더한다.

```bash
# 이 체인에서는 목적지 포트가 이미 컨테이너 포트로 바뀌어 있다. --dport <WEB_PORT> 로는 막히지 않는다
# 인터페이스를 정하지 않아 같은 서버의 다른 컨테이너에서 온 연결도 막는다. SSH 터널은 걸리지 않는다
iptables -I DOCKER-USER -p tcp -m conntrack --ctorigdst <WEB_BIND_ADDRESS> --ctorigdstport <WEB_PORT> \
  --ctdir ORIGINAL ! -s <nginx 서버 주소> -j DROP
```

DB는 관리자 계정의 `psql`에서 만든다. `\password`는 입력을 숨기고 해시만 보내므로 비밀번호가 셸 기록이나 DB 로그에 남지 않는다.

```sql
CREATE ROLE content_foundry_migrator LOGIN;
CREATE ROLE content_foundry_app LOGIN CONNECTION LIMIT 23;
\password content_foundry_migrator
\password content_foundry_app
CREATE DATABASE content_foundry_prod OWNER content_foundry_migrator;
REVOKE ALL ON DATABASE content_foundry_prod FROM PUBLIC;
GRANT CONNECT ON DATABASE content_foundry_prod TO content_foundry_app;
\connect content_foundry_prod
GRANT USAGE ON SCHEMA public TO content_foundry_app;
ALTER DEFAULT PRIVILEGES FOR ROLE content_foundry_migrator IN SCHEMA public
  GRANT SELECT, INSERT, UPDATE, DELETE ON TABLES TO content_foundry_app;
ALTER DEFAULT PRIVILEGES FOR ROLE content_foundry_migrator IN SCHEMA public
  GRANT USAGE, SELECT ON SEQUENCES TO content_foundry_app;
```

API가 처음 뜬 뒤 `REVOKE ALL ON flyway_schema_history FROM content_foundry_app`을 한 번 실행한다. 앱 계정이 migration 기록을 고치지 못하게 한다.

### nginx와 스트리밍

```nginx
# 로그인 실패를 세는 로그. $uri 는 쿼리를 빼고 인코딩을 푼 경로라 주소를 바꿔 적어도 같은 줄이 된다
log_format cf_auth '$remote_addr [$time_local] $request_method $uri $status';

server {
    listen 443 ssl;
    http2 on;
    server_name <WEB_PUBLIC_HOST>;
    ssl_certificate     <인증서>;
    ssl_certificate_key <개인 키>;
    add_header Strict-Transport-Security "max-age=31536000" always;
    access_log /var/log/nginx/content-foundry.access.log combined;
    access_log /var/log/nginx/content-foundry.auth.log cf_auth;

    proxy_http_version 1.1;
    proxy_set_header Connection "";
    proxy_set_header Host $host;
    # 더하지 않고 덮어쓴다. 클라이언트가 적은 주소를 전달하지 않는다
    proxy_set_header X-Forwarded-For $remote_addr;
    proxy_set_header X-Forwarded-Proto $scheme;
    # API 의 내부 주소가 든 응답 헤더다
    proxy_hide_header X-Middleware-Rewrite;
    # 스트리밍과 내려받는 파일을 nginx 에 모으지 않는다
    proxy_buffering off;
    proxy_cache off;
    gzip off;

    location / {
        proxy_pass http://<화면 서버 내부 주소>:<WEB_PORT>;
        proxy_read_timeout 60s;
        # 파일이 아닌 요청의 본문은 API 가 64KiB, 답변 가져오기와 콘텐츠 편집만 1MiB 까지 받는다. 이보다 작으면 nginx 가 413 으로 거절한다
        client_max_body_size 1m;
    }

    # 파일 본문과 확정. 화면 서버도 이 두 경로만 따로 흘려보낸다(ADR-030)
    location ~ ^/api/v1/assets/[^/]+/(content|complete)$ {
        proxy_pass http://<화면 서버 내부 주소>:<WEB_PORT>;
        # 영상 한도(ADR-033). 이보다 작으면 nginx 가 413 으로 거절한다
        client_max_body_size 512m;
        # 본문을 nginx 디스크에 모두 받은 뒤에 넘기지 않는다
        proxy_request_buffering off;
        # API 의 확정 제한 10분보다 길게 둔다
        proxy_read_timeout 11m;
    }
}
```

- `http2 on`은 nginx 1.25.1부터 쓴다. 그 전 버전은 `listen 443 ssl http2`로 적는다.
- API로 바로 가는 location을 만들지 않는다. 화면 서버가 `/api/v1/*`만 넘기므로 `/actuator`는 밖에서 404다.
- 파일 두 경로를 뺀 나머지는 30초 동안 조용하면 화면 서버가 연결을 끊는다(ADR-030). SSE(#22)는 그보다 자주 heartbeat를 보내고, `proxy_read_timeout`은 30초보다 길게 둔다.
- 파일은 512MiB까지 화면을 거쳐 올린다(#75). 한 번의 올리기는 API가 30분, 화면 서버가 31분에서 끊는다. nginx의 시간 제한은 전체 시간이 아니라 데이터가 멈춘 시간을 재므로 오래 걸리는 올리기를 끊지 않는다. 파일 한도를 바꾸면 `client_max_body_size`도 함께 바꾼다.
- 앞에 CDN을 두면 그쪽의 본문 크기와 시간 제한이 먼저 걸린다. 큰 파일이 통과하는지 확인한다.
- 앞에 다른 프록시나 CDN을 더 두면 `$remote_addr`가 그 서버의 주소가 된다. `real_ip` 설정을 먼저 맞춘다.
- 이름이 맞지 않는 요청은 기본 server 블록에서 거절한다. 같은 nginx의 다른 서비스에 영향이 없게 `nginx -t`로 확인하고 reload만 한다.

```ini
# filter.d/content-foundry-login.conf
[Definition]
failregex = ^<HOST> \[[^\]]*\] POST /api/v1/auth/(?:login|mfa/verify) (?:401|422|429)$

# jail.d/content-foundry.conf
[content-foundry-login]
enabled  = true
port     = http,https
logpath  = /var/log/nginx/content-foundry.auth.log
findtime = 10m
maxretry = 10
bantime  = 1h
```

차단은 짧게 둔다. 이동통신망은 여러 사람이 한 주소를 쓰고 운영자도 막힐 수 있다. 앱의 시도 제한(PR #83)이 기본이고 fail2ban은 그 앞에서 요청 수를 줄인다.

### 배포 전 확인

- [ ] 앱 서버의 여유 메모리, CPU, 디스크와 기존 서비스의 상태를 기록한다. 아래 한도를 더해도 여유가 남는지 본다
- [ ] 쓰려는 포트와 네트워크 대역이 비어 있다
- [ ] 이미지의 커밋 SHA가 `main`의 CI 통과 커밋이고, 직전 이미지가 서버에 남아 있다
- [ ] DB를 백업했고, 최근 백업을 한 번 복원해 봤다
- [ ] 새 migration 번호가 DB에 적용된 번호보다 모두 크다. 작은 번호가 나중에 들어오면 기동하지 않는다. 적용된 번호는 `SELECT max(version::int) FROM flyway_schema_history`로 본다
- [ ] 외부에 연 상태면 [공개 조건](#외부-공개-조건)을 새 이미지에서도 만족한다

첫 배포에는 직전 이미지와 백업이 없다. 그 두 항목은 첫 배포 직후, 실제 데이터를 쌓고 외부에 열기 전에 [백업 복원](#db-백업과-복원)과 [되돌리기](#되돌리기)를 한 번씩 해서 채운다.

| 항목 | API | 화면 서버 | 근거와 확인 방법 |
| --- | --- | --- | --- |
| 메모리 | 768MiB, heap은 그 절반 | 384MiB | **가정.** 샌드박스에서 512MiB 파일 두 개를 동시에 올리고 내려받을 때 컨테이너 최댓값은 API 245MB, 화면 서버 160MB였다. 대상 서버에서 `docker stats`로 하루 이상 보고, 최댓값이 한도의 70%를 넘으면 늘린다 |
| CPU | 1.0 | 0.5 | **가정.** 로그인의 비밀번호 비교와 기동 시간을 대상 서버에서 잰다 |
| 기동 대기 | 120초 | 30초 | **가정.** 대상 서버에서 `up --wait` 시간을 잰다 |
| 종료 대기 | 45초 | 15초 | API는 처리 중인 요청을 최대 30초 기다린다. 화면 서버에 스트리밍이나 파일 전송이 남아 있으면 15초 뒤 강제로 끝난다 |
| 로그 | 10MB 3개 | 10MB 3개 | 기존 수집기가 컨테이너 로그를 읽는지 확인한다 |

### Jenkins로 배포

| 작업 | Script Path | 배포하는 것 | Vault 경로 |
| --- | --- | --- | --- |
| `content-foundry-api` | `Jenkinsfile-api` | API | `kv/content-foundry/backend/prod/env` |
| `content-foundry-web` | `Jenkinsfile-web` | 화면 | `kv/content-foundry/frontend/prod/env` |

작업을 등록할 때 지킬 것은 다음과 같다.

- **`main` 브랜치만 찾고 PR은 찾지 않는다.** 공개 저장소이므로 PR의 Jenkinsfile이 서버의 Docker를 쓰는 agent에서 돌면 안 된다. Jenkinsfile도 `main`이 아니면 끝낸다.
- **Build with Parameters로 시작한 빌드만 배포한다.** 브랜치를 처음 찾거나 `main`이 바뀌어 시작된 빌드는 아무것도 배포하지 않는다. 처음 한 번은 이 빌드가 끝나야 파라미터가 나타난다.

배포는 다음 순서로 진행한다. 처음에는 API, 화면 순서로 시작한다.

1. 배포할 내용이 `main`의 CI를 통과했는지 확인한다. API는 `backend-ci`와 `web-ci`, 화면은 `web-ci`를 본다. CI가 도는 경로가 바뀌지 않은 커밋은 같은 내용을 검사한 앞선 실행으로 판단한다. 이 저장소의 PR에서 통과한 실행도 그 경로의 내용이 배포할 커밋과 완전히 같으면 인정하므로, 머지 직후에도 기다리지 않는다. 다른 PR이 먼저 들어와 내용이 달라졌거나 `main`의 실행이 실패했으면 인정하지 않는다.
2. Vault에서 Compose가 쓰는 값만 읽어 임시 파일로 만들고, 끝나면 지운다.
3. 이미지를 빌드하고 컨테이너를 바꾼 뒤, 로그인하지 않은 업무 API 요청이 401인지 본다.
4. 확인에 실패하면 직전 이미지로 되돌린다. 직전 이미지가 없는 첫 배포는 컨테이너를 멈춘다. DB는 되돌리지 않는다.

이전 버전으로 되돌릴 때는 `DEPLOY_COMMIT`에 `main`의 이전 SHA를 넣는다. 먼저 [되돌리기](#되돌리기)를 읽는다. `ROLLBACK_DRILL`은 확인을 일부러 실패시켜 되돌림을 시험한다. orchestrator나 worker가 떠 있으면 API 작업은 멈추므로 [올리는 순서](#올리는-순서)를 따른다. DB 백업은 Jenkins가 하지 않는다.

### 배포

Jenkins를 쓰지 않을 때의 명령이다.

```bash
# compose 파일과 env 파일이 있는 폴더에서 실행한다
docker compose --env-file api.env -f docker-compose-api.yml up -d --wait
docker compose --env-file web.env -f docker-compose-web.yml up -d --wait
```

orchestrator나 worker가 떠 있으면 API를 바꾸기 전에 [올리는 순서](#올리는-순서)를 따른다. API를 먼저 올리고 healthy가 된 뒤 화면을 올린다. 컨테이너를 바꾸는 동안 잠시 끊기고, 옮기던 파일은 처음부터 다시 올려야 한다. API는 한 개만 띄운다.

**첫 관리자**는 처음 한 번, 외부에 열기 전에 만든다. `prod` 프로필은 관리자 생성을 거절하므로 이때만 `dev` 프로필로 따로 띄운다. 이 컨테이너는 포트와 서비스 이름이 없어 화면 서버도 닿지 못한다. "로컬 관리자를 만들었습니다"가 나오면 Ctrl+C로 끝낸다. 이미 있는 로그인 ID의 비밀번호는 바꾸지 않으며, 비밀번호를 바꾸는 기능은 아직 없다.

```bash
read -r BOOTSTRAP_ADMIN_LOGIN_ID; read -rs BOOTSTRAP_ADMIN_PASSWORD
export BOOTSTRAP_ADMIN_LOGIN_ID BOOTSTRAP_ADMIN_PASSWORD
docker compose --env-file api.env -f docker-compose-api.yml run --rm \
  -e SPRING_PROFILES_ACTIVE=api,dev -e BOOTSTRAP_ADMIN_LOGIN_ID -e BOOTSTRAP_ADMIN_PASSWORD content-foundry-api
unset BOOTSTRAP_ADMIN_LOGIN_ID BOOTSTRAP_ADMIN_PASSWORD
```

공개 전 확인은 `ssh -L 3000:<WEB_BIND_ADDRESS>:<WEB_PORT> <앱 서버>`로 연결하고 Chrome에서 `http://127.0.0.1:3000`을 연다.

**ChatGPT 명령**([ChatGPT 연결](chatgpt-connection.md))도 같은 이미지와 볼륨으로 실행한다.

```bash
docker compose --env-file api.env -f docker-compose-api.yml run --rm content-foundry-api chatgpt status
```

`login`만 다르다. 로그인 결과를 컨테이너 안의 `127.0.0.1`로 받으므로 그 컨테이너만 서버의 네트워크를 그대로 쓴다. 아래 파일을 `login.yml`로 만들고, PC에서 앱 서버로 `ssh -L 1455:127.0.0.1:1455 <앱 서버>`를 연 상태에서 실행한다.

```yaml
services:
  content-foundry-api:
    network_mode: host
    networks: !reset null
```

```bash
docker compose --env-file api.env -f docker-compose-api.yml -f login.yml \
  run --rm content-foundry-api chatgpt login --login-id <관리자 로그인 ID> --port 1455
```

배포 뒤에는 다음을 확인하고 기록한다.

| 확인 | 기대 결과 |
| --- | --- |
| 로그인하지 않고 `/api/v1/channels` | 401 |
| 비밀번호만으로 로그인한 뒤 같은 요청 | 401 `MFA_REQUIRED` |
| 폰의 이동통신망에서 로그인하고 채널 목록 조회 | 정상 표시 |
| 외부와 내부망의 다른 기기에서 API, DB, Vault, 화면 서버 포트 접속 | 연결 실패 |
| 다른 Host 이름으로 요청 | nginx가 거절하거나 400 |
| 로그인 기록(`user_sessions.client_address`) | 폰의 공인 주소. 화면 서버나 nginx 주소면 `AUTH_TRUSTED_PROXIES`나 nginx 헤더가 틀린 것이다 |
| 폰에서 10MB가 넘는 영상 올리기와 확정, 미리보기(파일 저장을 켰을 때) | 정상 완료 |
| 스트리밍 응답(#22 이후) | 폰에 나뉘어 도착 |
| 기존 서비스의 상태와 자원 | 배포 전 기록과 차이 없음 |

### DB 백업과 복원

Jenkins 작업 `content-foundry-backup`(`Jenkinsfile-backup`)이 매일 새벽 4시대(한국 시간)에 백업한다. 배포 직전에는 "지금 빌드"로 한 번 더 만든다. 덤프에는 비밀번호 해시와 세션 해시가 있으므로 파일로 쓰기 전에 암호화하고, DB 서버가 아닌 MinIO에 둔다.

| 항목 | 값 |
| --- | --- |
| 위치 | 비공개 버킷 `content-foundry-backup`의 `content_foundry_prod.<UTC 시각>.dump.cms` |
| 보관 | 30일. 버킷의 수명 규칙이 지운다. **백업이 30일 넘게 실패하면 남은 백업이 없어지므로** Jenkins 결과를 확인한다 |
| 암호화 | OpenSSL CMS, AES-256-GCM. 공개 인증서는 `kv/content-foundry/backend/prod/env`의 `BACKUP_CERT_BASE64` |
| 복호화 키 | `kv/content-foundry/backup/prod/key`의 `BACKUP_PRIVATE_KEY`. 배포용 AppRole은 읽지 못한다. Vault를 잃으면 백업도 풀 수 없으므로 `AUTH_MFA_ENCRYPTION_KEY`와 함께 따로 보관한다 |

백업은 DB만 담는다. 파일 버킷 `content-foundry-prod`는 백업하지 않는다. 아래 `psql`, `pg_restore`는 DB 서버에서 관리자 계정으로 실행한다.

복원은 새 DB에 먼저 하고 확인한 뒤 이름을 바꾼다. 기존 DB를 지우거나 덮어쓰지 않는다.

1. **nginx 경로를 닫는다.** 오래된 백업에는 TOTP 등록이 없을 수 있고, 그러면 비밀번호를 아는 사람이 먼저 등록할 수 있다.
2. DB 서버에서 새 DB에 복원하고 행 수와 `flyway_schema_history`를 대조한다. 지난 복원의 `content_foundry_prod_old`가 남아 있으면 4번에서 멈추므로, 필요 없는지 확인하고 먼저 정리한다.

   ```bash
   psql -v ON_ERROR_STOP=1 <<'SQL'
   CREATE DATABASE content_foundry_prod_restore OWNER content_foundry_migrator;
   REVOKE ALL ON DATABASE content_foundry_prod_restore FROM PUBLIC;
   GRANT CONNECT ON DATABASE content_foundry_prod_restore TO content_foundry_app;
   SQL
   openssl cms -decrypt -binary -inform DER -inkey <개인 키 파일> -in <백업 파일> \
     | pg_restore --exit-on-error --no-owner --role=content_foundry_migrator -d content_foundry_prod_restore
   ```

3. 앱 서버에서 [작업을 비운 뒤](#올리는-순서) 세 역할을 차례로 멈춘다. 연결이 남아 있으면 이름을 바꿀 수 없다. 올리지 않은 역할은 건너뛴다.

   ```bash
   docker compose --env-file orchestrator.env -f docker-compose-orchestrator.yml stop
   docker compose --env-file worker.env -f docker-compose-worker.yml stop
   docker compose --env-file api.env -f docker-compose-api.yml stop
   ```

4. DB 서버에서 이름을 바꾸고 되살아난 세션을 모두 끝낸다.

   ```bash
   psql -v ON_ERROR_STOP=1 -c 'ALTER DATABASE content_foundry_prod RENAME TO content_foundry_prod_old' \
     -c 'ALTER DATABASE content_foundry_prod_restore RENAME TO content_foundry_prod'
   psql -d content_foundry_prod -c 'UPDATE user_sessions SET revoked_at = now() WHERE revoked_at IS NULL'
   ```

5. 앱 서버에서 API를 다시 띄운다. SSH 터널로 로그인해 TOTP 등록이 남아 있는지 확인하고, 없으면 다시 등록한다. 이미 쓴 복구 코드도 되살아나므로 새로 발급한다. ChatGPT를 연결해 뒀으면 `chatgpt status`로 토큰과 어긋나지 않는지 본다.
6. [공개 조건](#외부-공개-조건)을 다시 확인하고 nginx 경로를 연다.

파일과 Kafka까지 쓰기 시작하면 [복원 리허설](recovery-runbook.md#백업-후-복원-리허설)의 대조도 함께 한다. orchestrator와 worker는 대조를 마친 뒤에 띄운다. 먼저 띄우면 백업에 남아 있던 명령과 푸시가 다시 나간다. 대조한 뒤에도 orchestrator는 `PUSH_VAPID_*`를 비워 띄우고, `push_deliveries`에 남은 `PENDING`을 확인한 뒤 키를 넣는다.

### 되돌리기

1. **외부 노출부터 판단한다.** 되돌릴 이미지가 #64(PR #83) 이전이면 nginx 경로를 먼저 닫는다. 이전 버전은 2단계 인증을 검사하지 않아, 인증 코드를 넣지 않은 세션도 바로 업무 API를 쓸 수 있다.
2. env 파일의 `API_IMAGE`나 `WEB_IMAGE`를 직전 SHA로 바꾸고 `up -d --wait`를 다시 실행한다. orchestrator나 worker가 떠 있으면 [작업 역할을 되돌리는 순서](#작업-역할-되돌리기)를 따른다.
3. DB는 그대로 둔다. 이전 버전은 더 높은 번호의 migration이 적용된 DB에서도 뜬다. 다만 컬럼을 지우거나 뜻을 바꾼 migration이면 이전 버전이 동작하지 않을 수 있으므로 그 PR의 호환성 절을 확인한다.
4. 데이터가 잘못됐을 때만 [백업에서 복원](#db-백업과-복원)한다. 백업 뒤에 쌓인 데이터는 사라진다.
5. 확인 표를 다시 돌리고 원인, 시각, 결과를 기록한다.

서비스를 내릴 때는 nginx 경로를 닫고 orchestrator, worker, 화면, API 순서로 `docker compose down`을 실행한다. DB와 네트워크는 남는다.

## orchestrator와 worker 배포

작업 명령을 보내고 결과를 잇는 orchestrator와 작업을 실행하는 worker의 구성이다(#77, [ADR-049](decisions.md)). 파일과 절차만 있고 배포하지 않았다. 서버, Kafka, DB, Vault를 바꾸는 단계는 실행 직전에 운영자 승인을 받는다.

**아직 공유 Kafka에는 연결할 수 없다.** 공유 Kafka는 SASL_SSL과 SCRAM으로만 받는데, 앱은 `KAFKA_BOOTSTRAP_SERVERS`와 `KAFKA_ENV`만 읽고 인증과 TLS 설정은 읽지 않는다. 앱에 이 설정이 생기기 전에는 배포하지 않는다. 권한 없는 연결을 받는 리스너를 새로 열어 우회하지 않는다.

**orchestrator만 오래 띄우지 않는다.** worker가 없으면 명령이 Kafka로 나가 보존 기간 7일 뒤 사라지고, DB에는 보낸 것으로 남아 다시 나가지 않는다. 지금 worker가 실행하는 작업은 소재 수집(`DISCOVERY_RUN`, #47) 하나다. worker를 처음 올리면 그동안 접수한 수집 명령도 실행된다. 수집만 하고 소재를 고르지는 않지만, 원하지 않으면 올리기 전에 작업을 취소한다.

### 구성

| 파일 | 역할 | 프로필 |
| --- | --- | --- |
| `backend/apps/api/docker-compose-orchestrator.yml` | outbox 발행, 결과 이벤트와 알림 요청 소비, 푸시 전송 | `orchestrator,prod` |
| `backend/apps/api/docker-compose-worker.yml` | 작업 실행 | `worker,prod` |

- [API 이미지](#파일과-이미지)를 그대로 쓰고 프로필로 역할만 고른다. 세 역할의 `API_IMAGE`는 같은 커밋으로 맞춘다.
- 역할마다 Compose 프로젝트와 기본 네트워크가 따로다. API는 `content-foundry` 네트워크에서 온 `X-Forwarded-For`를 믿으므로(`AUTH_TRUSTED_PROXIES`) 두 역할을 그 네트워크에 넣지 않는다.
- 두 역할에는 웹 서버가 없어 healthcheck도 없다. `up --wait`는 컨테이너가 시작하기만 하면 성공으로 끝나고, 설정이 틀려 재시작을 되풀이해도 0을 돌려준다. [기동은 로그로 확인한다](#올리는-순서).
- 하나씩만 띄운다.
- worker의 재시작 정책은 `on-failure:3`이다. 한도를 넘겨 멈추거나 서버를 재부팅하면 기동 상태를 확인하고 필요하면 손으로 올린다. 프로세스 재시작과 작업 회수는 별개다. orchestrator가 만료된 lease를 회수한다.

### 작업 이미지 CI

[`worker-image-ci`](../.github/workflows/worker-image-ci.yml)는 저장소 루트에서 다음 명령을 실행한다. Docker Compose 2.24.4 이상과 메모리 제한을 적용하는 cgroup v2가 필요하다. 이미지는 로컬에서만 쓰고 레지스트리에 올리지 않는다.

```bash
docker build -f backend/apps/api/api.Dockerfile -t cf-api:smoke .
bash .github/scripts/worker-image-smoke.sh cf-api:smoke
docker build -f workers/render/render.Dockerfile -t cf-render:smoke .
bash .github/scripts/render-image-smoke.sh cf-render:smoke
```

- 공통으로 UID 10001, 이미지 환경 변수의 인증 관련 이름과 `/app` 아래 인증 파일명을 검사한다. 임의의 소스에 들어 있는 비밀값까지 찾는 검사는 아니다.
- API가 임시 PostgreSQL을 초기화한다. orchestrator와 worker는 격리된 Kafka와 출처 없는 수집 작업으로 시험한다. 호스트 포트를 열지 않고 임시 네트워크와 볼륨은 종료할 때 지운다. 공유 Kafka의 TLS·인증이나 운영 ACL은 검증하지 않는다.
- P1-06·07 회귀 시험은 작업의 첫 조회를 잠근 뒤 worker의 512MiB 한도를 확인하고 시험용 공유 메모리를 채운다. Docker OOM 이벤트, 자동 재시작, 같은 작업의 `LEASE_EXPIRED`와 `SUCCEEDED`를 차례로 확인한다. 메모리 제어가 없는 로컬에서는 마지막 인자로 `kill`을 붙여 SIGKILL과 수동 재기동으로 회수만 확인할 수 있다.
- 두 번째 작업은 SIGTERM으로 Kafka 구독이 끝나는 것을 확인한 뒤 잠금을 풀어 첫 시도에 완료되는지 본다. 렌더는 Chromium 실행 중 종료를 확인하고, 새 볼륨에서 네트워크 없이 5초 한글 영상과 캡처를 만든다.

### 역할별 환경 변수

env 파일은 역할마다 따로 만든다. API의 파일에는 migration 계정과 TOTP 암호화 키가 있어 함께 쓰지 않는다. 다루는 방법은 [API의 환경 변수](#환경-변수)와 같다.

| 이름 | 비밀 | orchestrator | worker | 내용 |
| --- | --- | --- | --- | --- |
| `API_IMAGE` | | O | O | API와 같은 이미지 |
| `DB_URL`, `DB_USERNAME`, `DB_PASSWORD` | 뒤의 두 개만 O | O | O | API와 같은 DB와 앱 계정. migration 계정은 주지 않는다 |
| `KAFKA_BOOTSTRAP_SERVERS` | | O | O | `호스트:포트`를 쉼표로 잇는다 |
| `KAFKA_ENV` | | O | O | 토픽과 그룹 이름의 환경 자리. 운영은 `prod`. 두 역할이 다르면 보낸 명령을 아무도 읽지 않는다 |
| `PUSH_VAPID_PUBLIC_KEY`, `PUSH_VAPID_PRIVATE_KEY`, `PUSH_VAPID_SUBJECT` | 개인 키만 O | O | | 셋을 모두 비우면 푸시만 꺼지고, 일부만 적으면 기동하지 않는다. [만드는 방법](recovery-runbook.md#vapid-키-만들기와-교체) |
| `PROVIDER_MODE` | | | O | 지금 가능한 값은 `fake` 하나다 |

두 역할 모두 ChatGPT 토큰 볼륨을 붙이지 않는다. 첫 작업인 소재 수집은 토큰을 쓰지 않아 worker에서 뺐다. worker는 채널 `OWNER`가 등록한 피드의 443 포트로 직접 접속한다. 토큰을 쓰는 작업(#48)이 볼륨 `content-foundry-chatgpt`와 `CHATGPT_TOKEN_DIR`을 API와 같은 값으로 다시 더한다. 토큰 갱신을 파일 잠금으로 묶으므로 그때 worker는 API와 같은 서버에 있어야 한다.

### 자원 한도

| 항목 | orchestrator | worker | 근거와 확인 방법 |
| --- | --- | --- | --- |
| 메모리 | 512MiB, heap은 그 절반 | 512MiB, heap은 그 절반 | **가정.** 샌드박스에서 이벤트 3,020건을 발행하고 3,000건을 소비할 때 orchestrator의 최댓값은 226MiB였다. worker는 할 일 없이 149MiB였으므로 작업을 붙일 때마다 다시 잰다. 최댓값이 한도의 70%를 넘으면 늘린다 |
| CPU | 0.5 | 1.0 | **가정.** x86_64에서 기동에 12초와 5초가 걸렸다 |
| 임시 디스크 | `/tmp` 64MiB | `/tmp` 64MiB | 메모리(tmpfs)이며 위 메모리 한도에 들어간다. 지금은 두 역할 모두 파일을 만들지 않는다. 파일을 다루는 작업이 생기면 디스크 볼륨을 따로 붙인다 |
| 프로세스 | 256 | 256 | 스레드까지 센 값이 27개와 14개였다 |
| 종료 대기 | 90초 | 90초 | orchestrator는 발행, 푸시, 복구, 예약 수집을 최대 10초씩, 이어서 구독 둘을 함께 최대 30초 기다린다. worker는 구독을 작업 종류마다 최대 10초, 이어서 실행 중인 작업을 최대 20초 기다린다. 두 역할 모두 그 뒤에 DB와 Kafka 연결을 정리하는 시간이 더 든다. 작업 종류가 넷이면 60초이므로 그보다 많아지면 늘린다. 실행 중인 작업이 없을 때는 둘 다 1초 안에 끝났다 |
| DB 연결 | 7 | 4 | orchestrator는 스레드 일곱 개가 하나씩 쓴다. worker는 작업 종류를 더하면 늘려야 한다 |

네 컨테이너의 메모리 한도를 더하면 약 2.1GiB다(API 768MiB, 화면 서버 384MiB, 두 역할 512MiB씩).

### 아키텍처별 역할

| 역할 | x86_64 | ARM64 | 배치 |
| --- | --- | --- | --- |
| API, orchestrator, worker | 됨 | 됨. 에뮬레이션에서 orchestrator와 worker의 기동을 확인 | `backend-server`(x86_64). 세 역할을 같은 서버에 둔다 |
| 화면 서버 | 됨 | 됨 | API와 같은 서버 |
| 렌더 | 됨. 기본값 | 5초 렌더만 에뮬레이션으로 확인 | 다른 앱이 없는 x86_64 서버를 먼저 검토한다([렌더의 아키텍처](#아키텍처)) |

실제 ARM64 서버의 속도와 메모리는 재지 않았다.

### 필요한 권한

토픽, 계정, 권한은 Infra 레포에서 만든다. 아래에 없는 권한은 주지 않는다.

**Kafka** — 이름은 `content-foundry.<env>.` 뒤에 아래 값을 붙인다. 토픽 목록과 보존 기간의 정본은 [`contracts/kafka/topics.txt`](../contracts/kafka/topics.txt)다. 작업 토픽과 `workflow.events.v1`에만 `.dlt`를 함께 만들고 14일 보관한다. 알림에는 만들지 않는다. 계정은 환경과 역할마다 따로 둔다.

| 계정 | 권한 | 대상 |
| --- | --- | --- |
| orchestrator | 토픽 `Write` | `topics.txt`의 13개 토픽. 다른 역할이 남긴 이벤트도 orchestrator만 발행한다. 아직 쓰지 않는 토픽까지 미리 주는 것은, 하나라도 빠지면 다른 명령의 발행까지 늦어지기 때문이다 |
| orchestrator | 토픽 `Read`, 그룹 `Read` | `workflow.events.v1`은 그룹 `orchestrator-v1`, `workflow.notifications.v1`은 그룹 `notification-v1` |
| worker | 토픽 `Read`, 그룹 `Read` | 현재는 `job.discovery.v1`과 `discovery-v1`만 사용한다. 아래 나머지 조합은 해당 handler가 생기면 추가한다 |
| API, 화면 서버, 렌더 | 없음 | Kafka에 접속하지 않는다 |

| 작업 토픽 | 그룹 | 작업 토픽 | 그룹 |
| --- | --- | --- | --- |
| `job.discovery.v1` | `discovery-v1` | `job.caption.v1` | `caption-v1` |
| `job.research.v1` | `research-v1` | `job.visual-qa.v1` | `visual-qa-v1` |
| `job.verify.v1` | `verify-v1` | `job.render.v1` | `render-v1` |
| `job.text.v1` | `text-v1` | `job.publish.v1` | `publisher-v1` |
| `job.asset.v1` | `asset-v1` | `job.analytics.v1` | `analytics-v1` |
| `job.speech.v1` | `speech-v1` | | |

- Kafka는 `Read`나 `Write`가 있으면 `Describe`도 허용한다. 토픽 생성, 설정 변경, `IdempotentWrite` 같은 클러스터 권한은 필요 없다.
- orchestrator는 `workflow.events.v1.dlt`에, worker는 구독하는 작업 토픽의 `.dlt`에만 `Write`를 받는다. DLT의 `Read`는 운영자에게만 준다.
- 토픽과 권한을 먼저 만들고 앱을 올린다. 토픽 하나만 빠져도 그 토픽의 행이 쌓이면서 다른 작업 명령의 발행까지 늦어진다([Relay](workflow-design.md#relay)). 권한이 없으면 앱은 끝나지 않고 30초마다 다시 구독하므로, 권한을 준 뒤 재시작하지 않아도 된다.

**그 밖의 자원**

| 자원 | orchestrator | worker |
| --- | --- | --- |
| PostgreSQL | 지금은 API와 같은 앱 계정(`content_foundry_app`)이다. 로그인과 승인 테이블까지 쓸 수 있으므로, 외부 자료를 다루는 첫 작업 전에 역할별 계정으로 나눈다([남은 조건](#남은-조건)). 테이블을 만들지 않는다. `pg_hba`는 앱 서버에서 오는 접속만 받는다 | 같음 |
| MinIO | 쓰지 않는다 | 지금은 쓰지 않는다. 파일을 다루는 작업이 생기면 API와 계정을 나누고 [버킷 한정 권한](#환경별-자원-경계) 가운데 필요한 것만 준다. 렌더 컨테이너에는 주지 않는다 |
| Vault | `kv/content-foundry/orchestrator/prod/env` 후보. 위 표에서 이 역할의 변수만 두고, 이 경로만 읽는 AppRole을 따로 만든다 | `kv/content-foundry/worker/prod/env` 후보. AppRole도 따로 만든다 |
| Docker 볼륨 | 없음 | 없음. 토큰을 쓰는 작업이 생기면 `content-foundry-chatgpt` |
| 나가는 접속 | PostgreSQL, Kafka, 푸시 서비스의 443 | PostgreSQL, Kafka, DNS, 등록한 피드를 읽을 공인 주소의 443. 그 밖의 내부 대역은 막는다. 공급사는 연결을 승인할 때 더한다 |
| 들어오는 접속 | 없음. 포트를 열지 않는다 | 없음 |

### 올리는 순서

새 버전으로 바꿀 때는 작업을 비워 멈춘 뒤 API, orchestrator, worker 순서로 올린다. API가 migration을 맡고, 새 종류의 이벤트를 이전 orchestrator가 받으면 처리하지 않고 넘겨 버리기 때문이다. 처음 올릴 때는 3번부터 한다.

1. orchestrator를 멈춘다. 새 명령이 나가지 않고 DB의 outbox에 쌓인다.
2. worker가 받은 작업을 모두 끝낼 때까지 기다렸다가 멈춘다. 작업 그룹의 lag가 0이고 `SELECT count(*) FROM jobs WHERE status = 'RUNNING'`도 0이어야 한다. 그 전에 멈추면 20초 안에 끝나지 않은 작업이 중단될 수 있다. lease가 만료되면 orchestrator가 남은 시도와 외부 효과 여부에 따라 재실행, 실패 또는 대조 대기로 처리한다.
3. API를 올린다. healthy가 되지 않으면 migration이 끝나지 않은 것이므로 다음으로 가지 않는다.
4. orchestrator를 올리고 아래 표로 확인한다.
5. worker를 올리고 다시 확인한다.

```bash
# compose 파일과 역할별 env 파일이 있는 폴더에서 한 줄씩 실행한다
docker compose --env-file orchestrator.env -f docker-compose-orchestrator.yml stop
docker compose --env-file worker.env -f docker-compose-worker.yml stop
docker compose --env-file api.env -f docker-compose-api.yml up -d --wait
docker compose --env-file orchestrator.env -f docker-compose-orchestrator.yml up -d
docker compose --env-file worker.env -f docker-compose-worker.yml up -d
```

작업만 멈추려면 1번과 2번만 한다. API와 화면은 계속 쓸 수 있고 새 작업은 접수만 된다. **worker만 오래 멈추지 않는다.** Kafka로 나간 명령은 7일 뒤 사라지지만 outbox에 있는 명령은 남는다.

올릴 때마다 1분 뒤에 확인한다.

| 확인 | 기대 결과 |
| --- | --- |
| `docker inspect -f '{{.State.Status}} {{.RestartCount}}' <컨테이너>` | `running 0` |
| 로그 | `Started ContentFoundryApplicationKt`가 있다. 이 줄은 DB와 Kafka 연결까지 뜻하지는 않는다 |
| orchestrator 로그 | `HikariPool-1 - Start completed`가 있고 `Authorization Exception`이나 연결 실패 경고가 이어지지 않는다 |
| `kafka-consumer-groups`로 본 `orchestrator-v1`, `notification-v1`(Kafka 운영자) | 멤버가 있고 lag가 줄어든다 |
| `SELECT status, count(*) FROM outbox_events GROUP BY status` | `PENDING`이 쌓이지 않는다 |
| 두 컨테이너에서 화면 서버 포트로 접속(`curl http://<WEB_BIND_ADDRESS>:<WEB_PORT>`) | 연결 실패. 닿으면 접속 주소를 속여 로그인 시도 제한을 피할 수 있다 |
| `docker stats`와 기존 서비스의 상태 | 한도의 70% 아래이고 배포 전 기록과 차이가 없다 |

확인 표의 그룹 멤버와 lag는 배포 뒤에도 계속 본다. 결과 이벤트의 형식이 깨지면 그 구독만 멈추고 프로세스는 떠 있어 `running 0`으로 보인다. 다시 띄워도 같은 자리에서 멈추므로 로그의 토픽과 위치를 보고 원인을 고친다.

### 작업 역할 되돌리기

orchestrator를 마지막 가까이에 되돌린다. 새 버전이 만든 이벤트가 남은 채로 이전 orchestrator를 띄우면, 모르는 종류를 넘기고 다시 처리하지 않아 후속 작업이 멈춘 채 남는다.

1. [외부 노출](#되돌리기)부터 판단한다. #64 이전 이미지로 되돌리는 것이면 nginx 경로를 먼저 닫는다.
2. worker가 받은 작업을 끝낼 때까지 기다렸다가 멈춘다. 이때 orchestrator는 켜 두므로 새 작업을 접수하지 않는다.
3. API를 직전 이미지로 바꾼다. DB는 그대로 둔다.
4. 새 orchestrator가 남은 이벤트를 처리하게 둔다. `outbox_events`의 `PENDING`과 `orchestrator-v1`, `notification-v1`의 lag가 모두 0이 되면 직전 이미지로 바꾼다. 고장 나서 비울 수 없으면 그 PR의 호환성 절을 보고 정한다.
5. worker를 직전 이미지로 올리고 [올릴 때와 같이](#올리는-순서) 확인한다.

### 남은 조건

| 조건 | 맡을 곳 |
| --- | --- |
| 공유 Kafka의 SASL_SSL, SCRAM 설정을 앱이 읽게 하기 | 이슈 #77에 선택지를 남김 |
| worker 자동 재시작 정책 | [작업 이미지 CI](#작업-이미지-ci)의 OOM 복구와 종료를 확인한 뒤 `unless-stopped`로 전환한다 |
| orchestrator와 worker의 DB 계정을 나누고 쓰는 테이블만 허용 | 이 버전의 worker를 배포하기 전. 등록한 피드에 접속하므로 외부에서 온 글을 읽는 프로세스가 앱 계정을 쓴다. 맡을 이슈가 아직 없다 |
| 두 역할의 나가는 접속을 위 표의 대상으로 제한 | Infra 레포. 이 버전의 worker를 배포하기 전. 피드의 호스트는 정해져 있지 않으므로 worker는 내부 대역만 막는다. 앱도 내부 주소를 막지만 지금 Compose는 막지 않는다 |
| Kotlin worker에서 렌더 부르기, 렌더 서버와 worker 사이의 파일 전달 | 렌더 작업을 붙이는 이슈 |
| CI에서 이미지 빌드와 역할별 기동 확인 | #41과 #77의 댓글에 제안. 워크플로는 바꾸지 않음 |
| 대상 서버의 자원 측정과 실제 배포 | 운영자 승인 뒤 |
