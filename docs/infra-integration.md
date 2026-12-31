# 기존 인프라 재사용과 격리

**[운영 구성의 담당 저장소](infra-ownership.md)**에서 배포·nginx·공유 자원·관측 설정별 Infra 경로와 변경 조건을 먼저 확인한다. 이 문서는 앱이 요구하는 연결·권한·자원 한도와 검증 기준을 설명한다. 운영 변경은 Infra 담당자가 승인된 작업으로 진행한다.

[API와 웹 배포](#api와-웹-배포) · [orchestrator와 worker 배포](#orchestrator와-worker-배포) · [렌더 이미지](#렌더-이미지) · [지표와 로그 수집](infra-ownership.md#관측-변경)

아래 배치는 [Infra의 호스트 구성](https://github.com/8llow8llowMe/Infra/blob/main/README.md)을 바탕으로 한 후보다. 저장소의 선언과 실제 적용 상태는 따로 확인한다. P0·P1에서는 로컬 의존성을 사용하고, 운영은 별도 dev 서버 없이 CI를 통과한 `main`을 대상으로 한다([ADR-062](decisions.md)).

## 배치 후보

| 컴포넌트 | Infra에 기록된 배치 | Content Foundry 제안과 확인 조건 |
| --- | --- | --- |
| Kafka, Vault, Jenkins | `ollama-01`, x86_64 | 전용 계정·토픽·그룹·credential, 승인된 앱망 연결. 빌드 시간대와 디스크·메모리 경합 확인 |
| PostgreSQL | `main-server`, ARM64, 문서상 PostgreSQL 17 | 운영 DB `content_foundry_prod`와 migration/runtime role을 따로 둔다. 다른 앱의 개발 DB와 인스턴스를 함께 쓰므로 정기 백업과 복원 시험이 조건이다. 기존 앱 풀 포함 총 연결 수, CPU·I/O와 백업 공간 실측 |
| MinIO · 기존 인그레스 | `storage`, ARM64 | 환경별 비공개 버킷·쿼터·서비스 계정. IO 부하 검사. 새 애플리케이션 및 FFmpeg는 다른 호스트에 배치 |
| 관측 | `deploy`, ARM64, Prometheus/Grafana/Loki/Alloy | 전용 scrape job과 label, 제한된 cardinality와 수집량. 다른 앱 경보에 영향 없는지 대조. 역할마다 지표 포트를 하나씩 읽고 외부로 열지 않음([운영 지표](observability.md)) |
| API, 화면, Orchestrator, Worker | `backend-server`, x86_64 | 다른 운영 앱과 함께 쓰므로 별도 Compose project와 네트워크, 역할별 자원 한도를 둔다. 변경 승인 후 배치하고 실제 데이터를 쌓기 전에 복원을 시험 |
| 렌더 | 렌더 전용 x86 후보 필요 | 렌더 초기 동시성 1과 scratch 상한. GPU는 CPU 기준을 측정한 뒤 검토 |

실제 호스트와 수용량은 [공유 환경 연결의 종료 조건](#공유-환경-연결의-종료-조건)에 따라 확인한다. 운영 수집 대상과 경고 규칙은 [Infra 모니터링](https://github.com/8llow8llowMe/Infra/tree/main/monitoring)에서 관리한다. [앱 지표와 로그](observability.md)의 경고 초안은 CI 검증용이다.

## 환경별 자원 경계

| 경계 | Local · CI | 운영 |
| --- | --- | --- |
| 프로세스 | 프로젝트별 Compose와 테스트별 임시 컨테이너, loopback 및 테스트 네트워크 | 역할별 Compose(`content-foundry-api`, `-web`, `-orchestrator`, `-worker`). API와 화면 서버만 전용 네트워크 `content-foundry`를 함께 쓴다 |
| Kafka | `content-foundry.local.` 또는 테스트별 격리 prefix, RF1 | `content-foundry.prod.`, 전용 SCRAM·topic/group ACL |
| PostgreSQL | 테스트별 격리 DB/볼륨 | `content_foundry_prod`, migration/runtime 별도 role과 정기 백업 |
| MinIO | fixture 및 결과 전용 테스트 bucket | `content-foundry-prod`의 private object만 허용. 보존 정책을 따로 둔다 |
| Vault / Jenkins | 로컬 fixture 설정 | `kv/content-foundry/backend/prod/env` 후보, 전용 AppRole과 잡 credential, 배포 승인 |

Kafka 저장소의 현재 Compose/가이드는 Apache Kafka `4.3.1` 3개, 앱 접속에 SASL_SSL/SCRAM과 프로젝트별 ACL을 기술한다. 최초 접근 전 운영 담당자가 실제 이미지, 클라이언트용 리스너 상태, 인증서 SAN·CA, ACL 및 quota 지원을 확인한다. 전환 미완료 또는 권한 격리 미충족 시 공유 연결을 보류한다. 프로비저닝 주체가 토픽과 DLT를 생성하고 앱에는 업무별 read/write 권한만 준다. 인증 전환이나 브로커 재시작이 필요한 경우 영향 서비스와 별도 작업으로 조율한다. 3개 브로커가 같은 물리 호스트에 있어 호스트 장애 시 함께 내려갈 수 있다. [Kafka 운영 가이드](https://github.com/8llow8llowMe/Infra/blob/main/kafka/README.md) · [공유 클러스터 온보딩](https://github.com/8llow8llowMe/Infra/blob/main/kafka/SHARED-CLUSTER.md)

DB 앱 role에는 업무 스키마의 필요 권한만 부여한다. MinIO는 버킷 한정 정책만 부여하고 V1에서 공개 object 권한을 부여하지 않는다. 앱에는 `GetObject`, `PutObject`, `ListBucket`과 `uploads/*`에 한정한 `DeleteObject`가 필요하고 multipart 권한은 필요 없다. `ListBucket`이 없으면 없는 파일이 404가 아니라 403으로 와서 확정이 503으로 멈춘다. 연결 전에 `If-None-Match: *`를 붙인 `PutObject`가 이미 있는 키에 412를 주는지 확인한다([ADR-033](decisions.md)). 배포 자격증명은 다른 프로젝트의 경로에 접근할 수 없어야 한다. 후보 Vault 경로와 credential 이름은 환경 소유자가 확정한다. [Vault 운영 가이드](https://github.com/8llow8llowMe/Infra/blob/main/vault/README.md)

## 렌더 이미지

`workers/render/render.Dockerfile`은 JRE 21, Node 26, 해시로 고정한 Chromium, Remotion에 든 FFmpeg·FFprobe, 저장소의 한글 폰트를 담는다. 압축한 크기는 약 320MB, 푼 크기는 약 950MB다. 결정과 이유는 [ADR-040](decisions.md)에 있다. [로컬·CI 실행 구성](#렌더-실행-구성)은 `workers/render/docker-compose-render.yml`이고, 렌더 작업을 받는 Kotlin worker는 아직 붙이지 않았다. 지금 기본 명령은 5초 한글 영상을 만드는 확인용이다. 아래 태그는 로컬 확인용이고, 운영용 이미지 태그는 [다른 이미지](#파일과-이미지)와 같이 커밋 SHA로 쓴다.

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

`docker-compose-render.yml`은 로컬과 이미지 CI에서 위 명령과 같은 격리와 한도를 담는다. 계속 떠 있는 서비스가 아니라 한 번 렌더하고 끝난다. 작업 ID가 프로젝트 이름에 들어가 컨테이너와 볼륨을 작업마다 새로 만들고, 결과를 꺼낸 뒤 함께 지운다. 같은 ID로 다시 돌리면 앞의 볼륨을 다시 쓰므로 먼저 지운다.

```bash
# 저장소 루트에서 위의 로컬 이미지를 빌드한 뒤 실행한다
cd workers/render
export RENDER_IMAGE=content-foundry-render RENDER_JOB_ID=local-$(date +%s)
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

[Infra의 배포 작업](infra-ownership.md#배포와-공유-자원)에서 확인할 앱 쪽 요구사항이다(#41, [ADR-041](decisions.md), [ADR-062](decisions.md)). API와 웹의 변경 전 [배포 전 확인](#배포-전-확인)을 마친다. 작업 역할이 있으면 [호환 순서](#올리는-순서)도 확인한다.

```text
폰 ─HTTPS─> nginx(기존 인그레스) ─내부망 HTTP─> 화면 서버:3000 ─content-foundry 네트워크─> API:18080 ──> PostgreSQL
```

### 외부 공개 조건

**아래를 모두 확인하기 전에는 DNS와 nginx 경로를 열지 않는다.** 그 전에는 SSH 터널로만 쓴다.

1. #64(PR #83)가 머지됐고, 그 코드가 든 API 이미지를 쓴다. 이전 이미지는 `AUTH_MFA_REQUIRED=true`를 오류 없이 무시하므로 설정만 보고 판단하지 않는다.
2. 비밀번호로만 로그인한 세션이 `GET /api/v1/channels`에서 401 `MFA_REQUIRED`를 받는다.
3. 운영자의 TOTP 등록을 터널 안에서 마쳤다. 첫 등록은 비밀번호로만 보호되므로 공개한 뒤에 하지 않는다.
4. 화면에서 인증 코드를 입력해 폰에서도 로그인을 마칠 수 있다.
5. nginx 서버가 아닌 내부망 기기에서 화면 서버 포트에 접속하지 못한다.

**2단계 인증 없이 여는 예외**([ADR-064](decisions.md)): Vault에 `AUTH_MFA_REQUIRED=false`와 `AUTH_MFA_OPTIONAL_IN_PROD=true`를 함께 넣으면 2번과 3번을 건너뛴다. 이때는 비밀번호를 아는 사람이 곧 관리자다. 로그인 시도 제한, fail2ban, 5번은 그대로 지킨다. 최근 2단계 인증을 요구하는 관리자 작업(예산 변경 등)은 TOTP를 등록하기 전까지 쓸 수 없다. 되돌리려면 두 값을 지우고 API를 다시 배포한 뒤 등록한다. 등록은 nginx 경로를 닫고 터널 안에서 한다.

공개 후 복귀 대상으로는 #64 이후의 인증 조건을 만족하는 이미지만 허용한다.

### 파일과 이미지

| 파일 | 내용 |
| --- | --- |
| `backend/apps/api/api.Dockerfile`, `frontend/web.Dockerfile` | 저장소 루트에서 빌드한다. 기반 이미지는 버전과 다이제스트로 고정했다 |
| `*.Dockerfile.dockerignore` | 빌드에 보낼 파일만 적는다. `.env`는 들어가지 않는다 |
| `backend/apps/api/docker-compose-api.yml`, `frontend/docker-compose-web.yml` | 실행 구성. 비밀값 없이 환경 변수 이름만 둔다 |

두 이미지 모두 UID 10001로 돌고 파일 주인은 root다. 앱 Compose는 루트 파일 시스템을 읽기 전용으로 두고 권한(capability)을 모두 뺀다. 기존 [Jenkins 작업](#jenkins로-배포)이 참조하는 입력이므로 삭제하거나 별도 운영 스택으로 실행하지 않는다. 배포용 태그는 CI를 통과한 `main`의 커밋 SHA를 사용하고 직전 이미지를 보존한다.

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
| `STORAGE_FINAL_DELETE_ENABLED` | | 기본 false. 확정 파일 삭제에 필요한 [DB·MinIO 권한](asset-retention-preflight.md#삭제-접수와-저장소-정리)을 확인한 환경에서만 켠다 |
| `CLAIM_LINKS_SAVE_ENABLED` | | 기본 false. 대본의 주장 연결을 저장하는 요청을 받는다. api와 모든 worker가 `approval-script-v3`를 알고, 대본 검수 화면이 연결과 미연결 문구를 보여 주는 web이 배포된 뒤에 [순서대로](claim-evidence-store.md#연결-저장-켜기와-끄기) 켜고 끈다. 값은 문자열이다. 지금 compose는 이 값을 넘기지 않는다 |
| `NARRATION_JOBS_ENABLED` | | 기본 false. 줄 음성을 실행할 worker를 확인한 뒤에만 켠다. 순서는 [줄 음성 작업 켜기와 끄기](#줄-음성-작업-켜기와-끄기)에 있다. 지금 compose는 이 값을 넘기지 않는다 |
| `TEXT_PROVIDER`, `CHATGPT_MODEL` | | GPT 대화의 공급사(#35). 비우면 가짜 공급사다. `chatgpt`면 모델 이름도 있어야 기동한다 |
| `CHATGPT_REASONING_MODE`, `CHATGPT_REASONING_EFFORT` | | ChatGPT 대화의 추론 옵션(#165). 방식은 `pro`, 강도는 `low`, `medium`, `high`, `xhigh`, `max` 중 하나다. 비운 항목은 공급사 요청에서 생략한다 |
| `PUSH_VAPID_PUBLIC_KEY` | | 웹 푸시 공개 키. 비우면 기기를 등록할 수 없다. orchestrator의 값과 같아야 한다 |
| `YOUTUBE_OAUTH_CLIENT_ID`, `YOUTUBE_OAUTH_CLIENT_SECRET`, `YOUTUBE_OAUTH_REDIRECT_URI`, `YOUTUBE_TOKEN_ENCRYPTION_KEY` | SECRET과 KEY만 O | YouTube 채널 연결(#54, [ADR-102](decisions.md)). 넷을 모두 비우면 연결만 꺼지고, 일부만 적거나 형식이 틀리면 기동하지 않는다. **실제 Google 동작을 확인하는 P4 전에는 적지 않는다.** 주소는 `https://<화면 호스트>/api/v1/oauth/google/callback`이고 Google에 등록한 값과 글자까지 같아야 한다. 키는 `openssl rand -base64 32`로 만들고 DB 백업과 따로 보관한다. 지금 compose는 이 값을 넘기지 않는다 |
| `YOUTUBE_TOKEN_PREVIOUS_KEYS` | O | 앞서 쓰던 `YOUTUBE_TOKEN_ENCRYPTION_KEY`. 쉼표로 잇는다. 읽는 데만 쓴다. 키를 바꿀 때 앞의 키를 여기로 옮긴다. `channel_connections.key_id`에 그 키의 지문이 남아 있으면 빼지 않는다 |
| `SEARCH_PROVIDER`, `SEARXNG_URL` | | GPT 대화의 검색(#58, #167). 비우면 가짜 검색이고, `TEXT_PROVIDER`가 `chatgpt`면 도구를 주지 않는다. `searxng`면 `http(s)://호스트[:포트]` 모양의 주소도 있어야 기동한다. `chatgpt`는 `TEXT_PROVIDER=chatgpt`가 필요하고 SearXNG 주소를 쓰지 않는다. `off`는 도구를 끈다 |
| `FIRST_REVIEW_ACCEPT` | | 1차 확인의 접수(#53). `true`일 때만 받는다. [합성할 worker를 올린 뒤](#합성-작업-켜기와-끄기) 켠다 |
| `FIRST_REVIEW_GENERATE` | | 1차 확인이 영상을 연결하지 않은 장면도 받아 시험용 공급사로 만든다(#53). `true`일 때만 받는다. `FIRST_REVIEW_ACCEPT`도 켜야 한다. [장면을 만들 worker를 올린 뒤](#장면-작업-켜기와-끄기) 켠다. 지금 compose는 이 값을 넘기지 않는다 |
| `RESEARCH_JOB_ACCEPT` | | 주제의 조사 작업 접수(#48). `true`일 때만 받는다. 조사를 끝까지 하는 worker가 아직 없으므로 [적지 않는다](#조사-작업을-켜기-전에). 지금 compose는 이 값을 넘기지 않는다 |
| `WEB_PUBLIC_HOST` | | 폰에서 접속할 이름. 스킴과 포트 없이 적는다 |
| `WEB_BIND_ADDRESS`, `WEB_PORT` | | 화면 서버를 열 주소와 포트. 기본값은 `127.0.0.1`과 `3000` |

`api,prod` 프로필, `API_ALLOWED_HOSTS`, `CHATGPT_TOKEN_DIR`은 Compose에 고정했다. `AUTH_MFA_REQUIRED`는 적지 않으면 `true`다. 토큰 폴더에는 전용 볼륨 `content-foundry-chatgpt`를 붙인다. ChatGPT를 연결하지 않아도 볼륨은 있어야 API가 뜬다.

### Infra 레포에 등록할 작업

[담당 경로와 선행 조건](infra-ownership.md#배포와-공유-자원)을 기준으로 기존 설정과 필요한 차이만 요청한다.

- PostgreSQL은 앱 서버에서 전용 DB에만 접속하도록 제한한다. API 4개, worker 16개, orchestrator 7개, 명령과 점검용 각 4개로 runtime 연결 예산은 총 35개다. 조사 작업을 넣으면서 worker가 12개에서 16개로 늘었고, 조사를 끈 worker도 16개를 연다. 기동 중 migration 연결과 역할 증설분은 따로 산정한다.
- API와 화면만 신뢰 프록시 대역을 공유한다. API는 호스트에 공개하지 않고, 화면 포트는 nginx에서만 닿아야 한다. 같은 서버의 다른 컨테이너에서도 차단을 확인한다. 우회 접속은 로그인 시도 제한에 쓰는 주소를 위조할 수 있다. 내부 구간을 신뢰할 수 없으면 VPN이나 TLS가 필요하다. 토큰 볼륨은 UID 10001로 제한하고 백업에서 제외한다.
- 구독 웹 검색은 V26으로 `web_searches_provider` 제약을 확장하고 모든 API를 새 버전으로 교체한 뒤 운영자 승인으로 켠다. 기존 API는 새 제공자 값을 읽지 못한다. 중단할 때는 새 버전에서 `SEARCH_PROVIDER=off`로 재기동하고 기록과 제약을 유지한다. [모델 정책과 호출 한도](chatgpt-connection.md#웹-검색-선택)를 확인한다.
- `searxng`를 켜려면 내부 SearXNG의 JSON 응답과 API 접근이 필요하다. 원문 읽기는 DNS와 외부 HTTP·HTTPS만 허용하고 내부망과 자기 공인 주소를 차단한다. DB, 저장소와 검색 등 필요한 내부 목적지만 예외로 요청한다.

### nginx와 스트리밍

[Infra의 기존 studio 경로](https://github.com/8llow8llowMe/Infra/blob/main/nginx/conf.d/studio.8llow8llowme.conf)와 [로그인 실패 필터](https://github.com/8llow8llowMe/Infra/blob/main/fail2ban/filter.d/nginx-studio-login.conf)에서 아래 조건을 검토한다. 변경 시 Infra에서 설정 문법과 다른 호스트의 응답도 확인한다.

- 전용 Host만 허용하고 클라이언트가 보낸 `X-Forwarded-For`는 실제 접속 주소로 덮어쓴다. 앞단 프록시가 추가되면 신뢰할 주소 범위를 다시 검토한다. 로그인 실패 기록에는 쿼리를 넣지 않는다. 통신사 공유 주소를 고려해 차단 시간은 짧게 정하고 앱의 시도 제한도 유지한다.
- 화면 서버를 거쳐 업무 API만 전달한다. `/actuator`와 `/metrics`는 외부에서 읽을 수 없어야 한다. 내부 주소가 든 응답 헤더도 노출하지 않는다.
- SSE를 버퍼링하거나 압축·캐시하지 않는다. 대화 답변 경로는 `POST /api/v1/conversations/{conversationId}/messages`다. API가 `accepted`를 먼저 보내고, 글이 없어도 약 10초마다 heartbeat를 흘려보낸다. 화면 서버 프록시의 30초는 응답 바이트 사이의 무응답 제한이다([ADR-030](decisions.md)).
- Infra의 대화 경로에는 `proxy_http_version 1.1`, `proxy_buffering off`를 적용하고 `proxy_read_timeout`은 60초 이상으로 둔다. 이 값은 읽기 사이의 제한이다. 앞단에 전체 요청 시간 제한이 있으면 앱의 답변 한도인 15분과 마지막 상태 전달 시간을 합쳐 16분 이상을 확보한다.
- `GET /api/v1/oauth/google/callback`의 접근 로그에 쿼리와 응답의 `x-middleware-rewrite` 헤더를 남기지 않는다. 일회용 `code`와 `state`가 들어 있다. `YOUTUBE_OAUTH_REDIRECT_URI`의 호스트는 `WEB_PUBLIC_HOST`와 같아야 한다. 다르면 돌아올 때 세션 쿠키가 오지 않아 401이 보인다.
- 대화 POST를 프록시에서 재시도하지 않는다. 스트림이 열리기 전 JSON 오류와 `Retry-After`를 그대로 전달한다. 열린 뒤에 끊기면 화면은 저장된 상태를 조회한다. 공급사 이벤트가 5분 동안 없거나 전체 15분을 넘으면 API는 받은 글과 실패 상태를 저장한다.
- Infra에서 모의 응답으로 첫 글자 전의 heartbeat, 쪼개진 답변과 마지막 상태가 차례로 도착하는지 확인한다. 수집은 경로 템플릿, HTTP 상태와 요청 시간으로 확인한다. SSE의 HTTP 200은 스트림 접수만 뜻하므로 답변의 완료 여부는 마지막 `finished` 이벤트나 저장된 답변 상태로 판단한다. 프롬프트·답변 본문, 인증 헤더와 공급사 토큰은 수집 대상에서 뺀다.
- 답변 가져오기와 콘텐츠 편집은 1MiB, 파일은 512MiB까지 받는다. 파일 본문은 디스크에 모으지 않고 전달하며 확정 요청의 읽기 제한은 API의 10분보다 길어야 한다([ADR-033](decisions.md)).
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

Infra의 [Jenkins 작업 정의](https://github.com/8llow8llowMe/Infra/blob/main/jenkins/README.md)를 따른다. 앱 저장소의 [기존 파이프라인과 Compose](infra-ownership.md#content-foundry에-남기는-파일과-사용처)는 해당 작업이 읽는 입력이다. PR 브랜치는 운영 agent에서 실행하지 않는다.

**Content Foundry API·웹 운영 자동 배포는 2026-12-31 승인됐다.** [전환 작업 #350](https://github.com/shindonggeun/content-foundry/issues/350)에서 [Infra #127](https://github.com/8llow8llowMe/Infra/issues/127)의 작업 정의와 원본 저장소 push 트리거를 확인한 뒤 두 작업에 한정해 활성화한다. 두 작업의 소스를 GitHub Branch Source로 설정하고 원본 저장소의 `main`만 발견하게 한다. 원본 저장소의 push webhook은 HTTPS와 SHA-256 서명 검증을 사용하며, Jenkins에서는 API·웹 작업의 `BranchEventCause`를 확인한다. 활성화 확인과 운영 증거는 [#229](https://github.com/shindonggeun/content-foundry/issues/229)에 남긴다.

- Infra에서 신뢰한 원본 저장소의 `main`만 발견하고, 포크·PR 코드는 운영 노드와 credential에 접근할 수 없게 한다. 저장소 안의 Jenkinsfile 검사만으로 이 경계를 대신할 수 없다. 두 작업 모두 문서 변경까지 포함해 push를 받아야 한다. 오래된 작업이 생략돼도 새 push의 후속 실행이 큐에 남는지 확인한다.
- 승인 뒤 작업 환경에 `CF_AUTO_DEPLOY=true`를 설정한 경우 push로 시작한 빌드(`jenkins.branch.BranchEventCause`)만 자동으로 받는다. 대기 중 들어온 push 여러 개는 Jenkins가 한 빌드로 합쳐 원인을 여러 개 남기므로, push가 하나 이상이고 나머지도 push나 인덱싱이면 받는다. 인덱싱만 있는 빌드, 수동·예약이 섞인 빌드, 태그, 다른 브랜치와 자동 실행의 수동 파라미터는 거부한다. 전환 전 실제 SCM URL·시작 원인, 전체 Git 이력, 배포 노드의 공개 Git 및 GitHub Actions 읽기, curl·jq와 Vault 권한을 확인한다. 자동 실행을 끌 때는 설정을 해제하고 대기 목록을 확인한다. 교체 중인 실행을 강제 중단하지 않는다.
- API와 웹이 함께 바뀔 때 공통 잠금은 동시 교체만 막는다. 서로의 이전 버전과 호환되지 않거나 API 선행이 필수인 변경은 자동 실행을 끈 채 기존 수동 순서를 따른다. 401 응답으로 계약 호환성까지 확인할 수 없다.

#### 후보와 CI 판정

1. 빌드가 시작되면 원격 `main`을 가져온다. 대기 중 Jenkinsfile이나 배포 스크립트가 바뀌었다면 최신 작업에 맡긴다. API는 `backend-ci`와 `web-ci`, 웹은 `web-ci`가 필요하다.
2. [CI 검사](../scripts/jenkins/wait-ci.sh)는 해당 SHA의 원본 저장소 `main` push 실행을 우선한다. 실행이 없고 후보의 `push.paths` 입력이 바뀌지 않았을 때만 첫 부모 이력에서 해당 입력을 마지막으로 바꾼 커밋을 찾는다. 워크플로 파일까지 diff가 비었는지 확인하고 선행 SHA와 비교 경로를 기록한다. PR 성공, 더 오래된 동일 트리 성공, 실패·취소·건너뜀·불명·상충 결과는 대체 근거가 아니다. 조회 장애와 시간 초과도 중단한다. 대기 상한은 45분이며 90초마다 확인한다.
3. 공통 잠금 `content-foundry-prod-deploy` 안에서 [서비스별 판정](../scripts/jenkins/plan.sh)을 한다. 실행 컨테이너의 이미지 ID에서 `org.opencontainers.image.revision` 전체 SHA를 읽는다. 이력이 없거나 모호하면 중단한다. 자동 배포는 그 SHA부터 후보까지 API의 `backend/`, 웹의 `frontend/`와 `contracts/openapi.yaml`, 공통 `.dockerignore`를 비교한다. 동일 SHA나 누적 변경이 없으면 백업과 교체를 생략한다. 끝 커밋이 문서여도 앞의 미배포 변경은 포함된다.
   - 테스트 파일만 바뀌었으면 `NOT_BUILT`로 끝내고 바뀐 파일을 로그에 남긴다. API는 `backend/*/*/src/test/`, 웹은 `frontend/tests/`, `frontend/e2e/`, `playwright.config.ts`, `vitest.config.ts`를 비교에서 뺀다. 커밋 제목은 보지 않는다. 기능 머지 뒤에 테스트 머지가 이어져도 미배포 기능은 그대로 배포한다.
   - 빼는 경로는 각 `Dockerfile.dockerignore`가 이미지에 넣지 않는 파일로 한정한다. `plan.sh`나 `Dockerfile.dockerignore`를 바꾸면 `test-deploy.sh`를 직접 실행해 둘을 대조한다. CI에서는 돌지 않는다. ESLint 설정처럼 목록에 없는 파일은 이미지에 들어가지 않아도 배포 대상으로 본다.
4. 교체 대상이면 잠금 안에서 백엔드 노드가 기존 암호화 백업과 저장 크기 확인을 수행한다. 예약 잡을 중첩 호출하지 않는다. 백업 실패 시 교체하지 않는다. 백업 뒤 재판정하며 배포 계정은 역할별 Vault 값만 임시 파일로 받아 작업 뒤 지운다. API는 orchestrator 또는 worker가 실행 중이면 중단한다.
5. CI 대기 중과 잠금 획득 뒤, 빌드 후 교체 직전에 원격 SHA를 확인한다. 마지막 CI 재조회는 기다리지 않는다. 뒤처지면 `NOT_BUILT`로 끝내며 실행 로그에 대상과 SHA, CI 근거, 생략 사유를 남긴다. 교체가 시작되면 새 push와 관계없이 기동·이미지 라벨·401 응답을 확인한다. 실패하면 빌드 전 이미지 ID에 붙인 복귀 태그로 되돌리고 원래 ID와 접근을 확인한다. 직전 이미지가 없으면 중지한다.

#### Flyway 적용과 확인

Jenkins는 배포 전 암호화 백업을 완료한 뒤 API 이미지를 교체한다. 새 API는 기동 중 전용 migration 계정으로 PostgreSQL에 연결해 이미지에 포함된 `db/migration/V*__*.sql` 중 미적용 버전을 오름차순으로 실행한다. 웹 배포와 API 없이 실행하는 worker·orchestrator에는 이 단계가 없다. 적용할 버전이 없으면 Flyway 이력은 그대로다.

1. 배포 후보 이미지에 포함된 SQL과 운영 DB의 적용 버전을 비교한다. 이미 적용한 SQL의 수정 또는 적용된 번호보다 낮은 SQL의 추가가 있으면 배포 전에 정리한다. 병렬 작업은 다음 번호를 조율하고 앞 버전이 `main`에 들어간 뒤 병합한다.
2. 배포 전에 백업과 격리 복원 검증 결과를 확인한다. 운영 DB와 후보 사이에 여러 버전 차이가 있으면 같은 시작 버전에서 전체 구간을 먼저 검증한다. 2026-12-31 최초 점검은 운영 V25와 당시 `main` V36이었다. 실제 배포 후보를 고를 때 두 값을 다시 읽는다.
3. 첫 API 배포에서 Jenkins 백업·기동 확인, 이미지 revision, 아래 조회의 최근 설치 버전과 성공 여부를 대조한다. 같은 내용을 #350과 #229에 기록한다.

```sql
SELECT version, success
FROM flyway_schema_history
ORDER BY installed_rank DESC
LIMIT 12;
```

마이그레이션에 실패하면 API가 기동하지 못해 Jenkins의 직전 이미지 복귀 절차로 이어진다. 앞서 성공한 버전은 남을 수 있으므로 복귀 뒤 이미지 상태와 Flyway 이력을 함께 확인한다. 스키마 복원이 필요한 경우에는 [DB 백업과 복원](#db-백업과-복원)의 승인 절차를 따른다.

#### 수동 실행과 격리 검증

운영자는 자동 트리거를 멈추고 대기 작업을 확인한 뒤 `Build with Parameters`에서 `DEPLOY_COMMIT`에 main 이력의 이전 SHA를 지정한다. 빈 값은 최신 main이다. 수동 실행은 누적 변경과 무관하게 교체하며, 지정 SHA에 한해 최신성 검사만 면제한다. CI, 공통 잠금, 백업, 작업 역할 및 기동 보호는 유지한다. `ROLLBACK_DRILL`은 수동 복귀 훈련용이다. 빌드 실패 시 로그에서 백업·역할·CI·기동·복귀 결과를 먼저 확인한다. 직전 이미지 복귀도 실패하면 [되돌리기](#되돌리기) 절차를 따른다.

저장소 루트에서 Bash, Git, jq, Groovy 3으로 아래 시험을 실행한다. 임시 Git 이력, 가짜 GitHub 응답·Docker 명령과 Jenkins DSL을 사용한다.

```sh
bash -n scripts/jenkins/wait-ci.sh
bash -n scripts/jenkins/deploy.sh
bash scripts/jenkins/test-ci.sh
bash scripts/jenkins/test-deploy.sh
groovy scripts/jenkins/test-pipeline.groovy
```

파이프라인의 시작 조건, 잠금이나 배포 순서를 바꾸면 실제 Jenkins로도 확인한다. 아래 리허설은 임시 Jenkins 두 개를 루프백에만 띄우고 연속 머지와 실패·복귀를 나눠 돌린다. 커밋한 파일만 시험하며 약 2분 걸린다. Linux(GNU 도구)와 Java 21, curl, openssl이 더 필요하고, 처음에는 Jenkins와 플러그인을 인자로 준 폴더에 받는다. GitHub, CI, Vault, 백업 저장소와 Docker는 가짜이므로 운영의 트리거·플러그인 버전·연결은 #229에서 확인한다.

```sh
bash scripts/jenkins/rehearsal/rehearse.sh <저장소 밖의 폴더>
```

### 배포

Infra 운영자가 API 기동과 migration을 확인한 뒤 웹 연결을 확인한다. 첫 관리자는 공개 전 격리된 경로에서 준비한다. [ChatGPT 연결](chatgpt-connection.md)은 별도 승인이 필요하다. 명령을 사용할 때는 API와 같은 이미지·사용자·토큰 볼륨을 쓰며, 로그인 콜백은 컨테이너 루프백에 묶이므로 일회용 로그인 프로세스의 호스트 네트워크와 SSH 터널을 검토한다. 콜백 포트를 외부에 공개하지 않는다. [앱 명령](chatgpt-connection.md#명령)은 상태 확인에 `chatgpt status`, 로그인에 `chatgpt login --login-id <관리자 로그인 ID> --port 1455`를 사용한다.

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

[백업 파이프라인](../Jenkinsfile-backup)은 매일 새벽 4시대(한국 시간) 백업을 정의한다. Infra에서 작업 등록과 최근 성공 여부를 확인한다. 배포 직전 백업과 하루 이상 백업이 없을 때의 경고도 확인한다. 덤프에는 비밀번호 해시와 세션 해시가 있으므로 파일로 쓰기 전에 암호화하고 DB 서버와 분리한다.

| 항목 | 값 |
| --- | --- |
| 위치 | 비공개 버킷 `content-foundry-backup`의 `content_foundry_prod.<UTC 시각>.dump.cms` |
| 보관 | 30일. 버킷의 수명 규칙이 지운다. **백업이 30일 넘게 실패하면 남은 백업이 없어지므로** Jenkins 결과를 확인한다 |
| 암호화 | OpenSSL CMS, AES-256-GCM. 공개 인증서는 `kv/content-foundry/backend/prod/env`의 `BACKUP_CERT_BASE64` |
| 복호화 키 | `kv/content-foundry/backup/prod/key`의 `BACKUP_PRIVATE_KEY`. 배포용 AppRole은 읽지 못한다. Vault를 잃으면 백업도 풀 수 없으므로 `AUTH_MFA_ENCRYPTION_KEY`와 함께 따로 보관한다 |

DB 백업에는 파일 버킷이 포함되지 않는다. 복원은 별도 승인을 받은 Infra 작업에서 [복원 리허설](recovery-runbook.md#백업-후-복원-리허설)에 따라 진행한다. 이전 백업에 TOTP 등록이 없을 수 있으므로 먼저 nginx 경로를 닫는다. 원본을 보존하고 별도 DB에 복원해 행 수와 Flyway 이력을 비교한다. [작업을 비우고](#올리는-순서) 연결을 종료한 뒤 전환하며, 되살아난 세션을 폐기하고 파일·Kafka와 대조한다. 대조가 끝날 때까지 orchestrator와 worker를 중지해 백업에 남은 명령이나 푸시가 다시 나가지 않게 한다.

- API를 복구한 뒤 SSH 터널에서 관리자 TOTP 등록 상태를 확인하고 필요하면 다시 등록한다. 이미 쓴 복구 코드도 되살아나므로 공개 전에 새로 발급한다. 기존 ChatGPT 연결은 `chatgpt status`로 DB와 토큰이 일치하는지 확인한다.
- 대조가 끝나도 orchestrator의 `PUSH_VAPID_*`는 모두 비워 둔다. `push_deliveries`의 `PENDING` 항목을 확인한 뒤에만 푸시를 다시 켠다.
- [공개 조건](#외부-공개-조건)을 다시 확인한 뒤 Infra 담당자가 경로를 연다.

### 되돌리기

1. **외부 노출부터 판단한다.** 되돌릴 이미지가 #64(PR #83) 이전이면 nginx 경로를 먼저 닫는다. 이전 버전은 2단계 인증을 검사하지 않아, 인증 코드를 넣지 않은 세션도 바로 업무 API를 쓸 수 있다.
2. Infra 배포 작업에서 직전 SHA를 지정한다. orchestrator나 worker가 떠 있으면 [작업 역할을 되돌리는 순서](#작업-역할-되돌리기)를 따른다.
3. DB는 그대로 둔다. 이전 버전은 더 높은 번호의 migration이 적용된 DB에서도 뜬다. 다만 컬럼을 지우거나 뜻을 바꾼 migration이면 이전 버전이 동작하지 않을 수 있으므로 그 PR의 호환성 절을 확인한다.
4. 데이터가 잘못됐을 때만 [백업에서 복원](#db-백업과-복원)한다. 백업 뒤에 쌓인 데이터는 사라진다.
5. 확인 표를 다시 돌리고 원인, 시각, 결과를 기록한다.

서비스 중단 시 Infra에서 nginx 경로를 먼저 닫고 orchestrator, worker, 화면, API 순서로 중지한다. DB와 네트워크는 보존한다.

## orchestrator와 worker 배포

작업 명령을 보내고 결과를 잇는 orchestrator와 작업을 실행하는 worker의 배포 조건이다(#77, [ADR-049](decisions.md)). [Infra의 배포·권한 관리 경로](infra-ownership.md#배포와-공유-자원)에 역할 추가를 별도 요청한다. 아래 Compose는 작업 이미지 CI에서 검증하는 앱 실행 조건이다.

**아직 공유 Kafka에는 연결할 수 없다.** 공유 Kafka는 SASL_SSL과 SCRAM으로만 받는데, 앱은 `KAFKA_BOOTSTRAP_SERVERS`와 `KAFKA_ENV`만 읽고 인증과 TLS 설정은 읽지 않는다. 앱에 이 설정이 생기기 전에는 배포하지 않는다. 권한 없는 연결을 받는 리스너를 새로 열어 우회하지 않는다.

**orchestrator만 오래 띄우지 않는다.** worker가 없으면 명령이 Kafka로 나가 보존 기간 7일 뒤 사라지고, DB에는 보낸 것으로 남아 다시 나가지 않는다. worker가 실행하는 작업은 소재 수집(`DISCOVERY_RUN`, #47), 줄 음성(`NARRATION_LINE`, #51), 장면의 그림과 영상(`SCENE_ASSET`, #53), 완성본 합성(`RENDER_FINAL`, #53)이다. 줄 음성과 장면은 저장소를 설정한 worker만, 합성은 [렌더 실행기](#렌더-이미지)까지 설정한 worker만 받는다. 줄 음성 접수는 API에서 [따로 켜고](#줄-음성-작업-켜기와-끄기), 장면 작업을 만드는 API는 아직 없다. **합성은 `FIRST_REVIEW_ACCEPT`를 켠 API만 접수하고, 켠 뒤에 실행기를 갖춘 worker가 없으면 `READY`로 남는다.** 명령은 7일 뒤 토픽에서 사라지므로, 그 뒤에 worker를 올리면 작업마다 다시 보내거나 취소하고 다시 접수한다. worker를 처음 올리면 그동안 접수한 수집 명령도 실행된다. 수집만 하고 소재를 고르지는 않지만, 원하지 않으면 올리기 전에 작업을 취소한다.

### 구성

| 파일 | 역할 | 프로필 |
| --- | --- | --- |
| `backend/apps/api/docker-compose-orchestrator.yml` | outbox 발행, 결과 이벤트와 알림 요청 소비, 푸시 전송 | `orchestrator,prod` |
| `backend/apps/api/docker-compose-worker.yml` | 작업 실행 | `worker,prod` |

- [API 이미지](#파일과-이미지)를 그대로 쓰고 프로필로 역할만 고른다. 세 역할의 `API_IMAGE`는 같은 커밋으로 맞춘다.
- 역할마다 Compose 프로젝트와 기본 네트워크가 따로다. API는 `content-foundry` 네트워크에서 온 `X-Forwarded-For`를 믿으므로(`AUTH_TRUSTED_PROXIES`) 두 역할을 그 네트워크에 넣지 않는다.
- 두 역할에는 웹 서버가 없어 healthcheck도 없다. `up --wait`는 컨테이너가 시작하기만 하면 성공으로 끝나고, 설정이 틀려 재시작을 되풀이해도 0을 돌려준다. [기동은 로그로 확인한다](#올리는-순서).
- 하나씩만 띄운다.
- worker의 재시작 정책은 `unless-stopped`다. 직접 멈춘 컨테이너는 서버를 재부팅해도 자동으로 뜨지 않는다. 재시작이 반복되면 작업을 비우고 메모리 사용량과 한도를 확인한다. 프로세스 재시작과 작업 회수는 별개다. orchestrator가 만료된 lease를 회수한다.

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
| `STORAGE_ENDPOINT`, `STORAGE_BUCKET`, `STORAGE_ACCESS_KEY`, `STORAGE_SECRET_KEY` | 키 두 개만 O | | O | API와 같은 버킷, worker 전용 계정. 넷을 모두 비우면 worker는 뜨지만 줄 음성, 장면, 합성 작업을 받지 않는다. 일부만 적으면 기동하지 않는다. 저장소가 답하지 않아도 뜬다 |
| `WORKER_TYPES` | | | 선택 | 받을 작업 종류를 쉼표로 잇는다(예: `DISCOVERY_RUN`). 비우면 이 버전이 실행할 수 있는 모든 종류를 받는다. 모르는 종류이거나 실행할 코드가 없는 종류를 적으면 기동하지 않는다. 지금은 비워 둔다. 저장소를 비운 worker에 `NARRATION_LINE`이나 `SCENE_ASSET`을 적어도 기동하지 않는다. 권한은 [받는 종류의 토픽과 그룹](#필요한-권한)에만 준다 |
| `RESEARCH_RUN_ON` | | | | 조사를 실행하는 곳(#48). `off`(기본)나 `worker`. `worker`면 그 worker도 API와 같은 `TEXT_PROVIDER`, `CHATGPT_*`, `SEARCH_PROVIDER`, `SEARXNG_URL`을 읽고, `chatgpt`면 토큰 폴더도 있어야 한다. 조사를 끝까지 하는 handler가 아직 없으므로 [적지 않는다](#조사-작업을-켜기-전에). 지금 compose는 이 값을 넘기지 않는다 |
| `RENDER_WORKER_DIR`, `RENDER_WORK_ROOT`, `REMOTION_BROWSER_EXECUTABLE` | | | | 완성본 합성에 쓴다. 지금 배포하는 이미지에는 렌더 실행기가 없고 compose도 넘기지 않아 이 구성으로는 합성을 켤 수 없다. 조건은 [렌더 이미지](#렌더-이미지)에 있다 |

두 역할 모두 ChatGPT 토큰 볼륨을 붙이지 않는다. 첫 작업인 소재 수집은 토큰을 쓰지 않아 worker에서 뺐다. worker는 채널 `OWNER`가 등록한 피드의 443 포트로 직접 접속한다. 토큰을 쓰는 작업(#48)이 볼륨 `content-foundry-chatgpt`와 `CHATGPT_TOKEN_DIR`을 API와 같은 값으로 다시 더한다. 토큰 갱신을 파일 잠금으로 묶으므로 그때 worker는 API와 같은 서버에 있어야 한다.

### 자원 한도

| 항목 | orchestrator | worker | 근거와 확인 방법 |
| --- | --- | --- | --- |
| 메모리 | 512MiB, heap은 그 절반 | 512MiB, heap은 그 절반 | **가정.** 샌드박스에서 이벤트 3,020건을 발행하고 3,000건을 소비할 때 orchestrator의 최댓값은 226MiB였다. worker는 할 일 없이 149MiB였으므로 작업을 붙일 때마다 다시 잰다. 줄 음성은 파일을 통째로 메모리에 올린다. 60초 WAV(48kHz 모노)가 5.8MB이고, 그 줄의 자리에 이미 있는 파일은 64MiB까지 읽으며, 읽고 다듬는 동안 사본이 더 생긴다. 장면 작업도 그림과 영상을 통째로 올린다. **이 작업들을 붙인 뒤의 최댓값은 아직 재지 않았다.** 최댓값이 한도의 70%를 넘으면 늘린다 |
| CPU | 0.5 | 1.0 | **가정.** x86_64에서 기동에 12초와 5초가 걸렸다 |
| 임시 디스크 | `/tmp` 64MiB | `/tmp` 64MiB | 메모리(tmpfs)이며 위 메모리 한도에 들어간다. 지금은 두 역할 모두 여기에 파일을 만들지 않는다. 줄 음성은 메모리에서 바로 MinIO로 보낸다. 큰 파일을 다루는 작업이 생기면 디스크 볼륨을 따로 붙인다 |
| 프로세스 | 256 | 256 | 스레드까지 센 값이 27개와 14개였다 |
| 종료 대기 | 90초 | 90초 | orchestrator는 발행, 푸시, 복구, 예약 수집을 최대 10초씩, 이어서 구독 둘을 함께 최대 30초 기다린다. worker는 구독을 모두 합쳐 최대 10초, 이어서 실행 중인 작업을 최대 20초 기다린다. 조사하는 worker가 ChatGPT 토큰을 갱신하던 중이면 최대 35초를 더 기다린다. 두 역할 모두 그 뒤에 DB와 Kafka 연결을 정리하는 시간이 더 든다. worker의 합은 65초이고 작업 종류가 늘어도 그대로다. 실행 중인 작업이 없을 때는 둘 다 1초 안에 끝났다 |
| DB 연결 | 7 | 16 | orchestrator는 스레드 일곱 개가 하나씩 쓴다. worker는 작업 종류 5 × (수락 1 + 자리 1 × 2) + 조사 1이고 종류를 더하면 늘려야 한다. API의 4까지 더하면 27이다 |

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
| worker | 토픽 `Read`, 그룹 `Read` | `job.discovery.v1`과 `discovery-v1`, `job.speech.v1`과 `speech-v1`, `job.asset.v1`과 `asset-v1`. 렌더 실행기를 켠 worker는 `job.render.v1`과 `render-v1`도. 아래 나머지 조합은 해당 handler가 생기면 추가한다 |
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
| MinIO | 쓰지 않는다 | 줄 음성과 장면 작업을 켤 때만 쓴다. API와 계정을 나누고 같은 버킷의 `channels/*`에 `GetObject`와 `PutObject`, 버킷에 `ListBucket`만 준다. worker는 지우지 않으므로 `DeleteObject`는 주지 않는다. `ListBucket`이 없으면 [없는 파일이 403으로 와](#환경별-자원-경계) 작업이 `NARRATION_UNAVAILABLE`이나 `SCENE_UNAVAILABLE`로 끝난다. 렌더 컨테이너에는 주지 않는다 |
| Vault | `kv/content-foundry/orchestrator/prod/env` 후보. 위 표에서 이 역할의 변수만 두고, 이 경로만 읽는 AppRole을 따로 만든다 | `kv/content-foundry/worker/prod/env` 후보. AppRole도 따로 만든다 |
| Docker 볼륨 | 없음 | 없음. 토큰을 쓰는 작업이 생기면 `content-foundry-chatgpt` |
| 나가는 접속 | PostgreSQL, Kafka, 푸시 서비스의 443 | PostgreSQL, Kafka, MinIO(줄 음성과 장면 작업을 켤 때), DNS, 등록한 피드를 읽을 공인 주소의 443. 그 밖의 내부 대역은 막는다. 공급사는 연결을 승인할 때 더한다 |
| 들어오는 접속 | 없음. 포트를 열지 않는다 | 없음 |

### 올리는 순서

새 버전으로 바꿀 때는 작업을 비워 멈춘 뒤 API, orchestrator, worker 순서로 올린다. API가 migration을 맡고, 새 종류의 이벤트를 이전 orchestrator가 받으면 처리하지 않고 넘겨 버리기 때문이다. 처음 올릴 때는 3번부터 한다.

1. orchestrator를 멈춘다. 새 명령이 나가지 않고 DB의 outbox에 쌓인다.
2. worker가 받은 작업을 모두 끝낼 때까지 기다렸다가 멈춘다. 작업 그룹의 lag가 0이고 `SELECT count(*) FROM jobs WHERE status = 'RUNNING'`도 0이어야 한다. 그 전에 멈추면 20초 안에 끝나지 않은 작업이 중단될 수 있다. lease가 만료되면 orchestrator가 남은 시도와 외부 효과 여부에 따라 재실행, 실패 또는 대조 대기로 처리한다.
3. API를 올린다. healthy가 되지 않으면 migration이 끝나지 않은 것이므로 다음으로 가지 않는다.
4. orchestrator를 올리고 아래 표로 확인한다.
5. worker를 올리고 다시 확인한다.

위 순서는 Infra 작업의 호환성 검토 기준이다. 실제 중지·기동은 승인된 Infra 절차를 사용한다.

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

### 줄 음성 작업 켜기와 끄기

migration은 없다. 앱보다 자원을 먼저 만든다.

1. Infra에서 `job.speech.v1`과 `job.speech.v1.dlt`, worker의 [Kafka 권한과 MinIO 계정](#필요한-권한)을 만든다.
2. [올리는 순서](#올리는-순서)대로 세 역할을 새 버전으로 바꾸고 worker에 `STORAGE_*` 네 개를 적는다. orchestrator가 worker보다 먼저다. 이전 orchestrator는 이 종류를 몰라 만료된 작업을 회수하지 않고 재시도도 내지 않는다.
3. 그룹 `speech-v1`에 멤버가 있는지 확인한다. worker 로그에 `저장소가 설정되지 않아 줄 음성 작업을 받지 않습니다`가 있으면 `STORAGE_*`가 비어 있는 것이다.
4. API에 `NARRATION_JOBS_ENABLED=true`를 넣고 다시 띄운다. 기본값은 꺼짐이라 그 전에는 새 작업을 접수하지 않는다. **지금 `docker-compose-api.yml`은 이 이름을 넘기지 않아 env 파일에 적어도 꺼진 채다.** 켜기 전에 compose를 함께 고친다.

접수를 켠 뒤 저장소를 설정한 worker가 없어지면 작업은 `READY`로 남았다가 worker가 뜨면 실행된다. 명령은 보존 기간 7일이 지나면 사라진다. 그때는 OWNER가 `READY` 작업을 [`REDISPATCH`](recovery-runbook.md#유형별-복구)한다.

저장소가 약 40초 넘게 답하지 않으면 그동안 받은 작업은 세 번의 시도를 다 쓰고 `FAILED`가 된다. 음성을 사기 전이라 비용은 없다. 저장소를 복구한 뒤 OWNER가 작업마다 `REDISPATCH`한다.

줄 음성을 끄려면 먼저 API의 `NARRATION_JOBS_ENABLED`를 지우고 다시 띄워 [접수를 끈다](speech-narration.md#접수-켜기와-끄기). worker까지 멈추려면 남은 작업이 끝난 뒤 worker의 `STORAGE_*`를 모두 비우고 다시 띄운다. 장면과 합성 작업도 함께 꺼지고 소재 수집은 계속된다.

이전 버전으로 되돌릴 때는 접수를 끄고 아래 순서를 따르되, 먼저 `RUNNING`, `RETRY_WAIT`, `NEEDS_RECONCILIATION`인 `NARRATION_LINE` 작업이 없는지 본다. 이전 orchestrator는 이 종류를 건드리지 않아 그대로 멈추고, 이전 API는 이 종류를 몰라 작업 조회와 취소, 대조가 500으로 끝난다. `READY` 작업도 실행되지 않고 남으며, 새 버전을 다시 올리면 이어진다. 만든 줄 음성과 파일은 지우지 않는다.

### 장면 작업 켜기와 끄기

저장소를 설정한 worker는 새 버전이 뜨면 바로 `job.asset.v1`을 구독한다. 켜는 설정이 따로 없다. 작업은 API의 `FIRST_REVIEW_GENERATE`를 켜야 생긴다.

1. 새 버전의 API가 V40을 적용한다. `jobs`, `productions`, `scenes`, `assets`의 쓰기가 커밋할 때까지 기다린다. 잠금 하나를 5초 넘게 기다리면 되돌리고 API가 뜨지 않으므로 다시 기동한다.
2. worker를 올리기 전에 Infra에서 `job.asset.v1`과 `job.asset.v1.dlt`, 그룹 `asset-v1`의 [권한](#필요한-권한)을 만들고 worker의 DB 연결을 16개까지 허용한다. 권한이 없어도 다른 작업은 계속되지만 30초마다 구독을 다시 시도한다.
3. orchestrator, worker 순서로 새 버전으로 바꾼다. 이전 orchestrator는 이 종류를 몰라 만료된 작업을 회수하지 않고 재시도도 내지 않는다.
4. 접수를 켜기 전에 worker가 만든 영상을 합성에 쓰는 버전([P3-53](verification-plan.md))인지 확인한다. 이전 worker는 승인한 길이로 영상을 만들고, 연결한 영상이 없는 장면의 합성을 `TIMELINE_REJECTED`로 끝낸다.
5. 그룹 `asset-v1`에 멤버가 있는지 확인한다. worker 로그에 `저장소가 설정되지 않아 장면 작업을 받지 않습니다`가 있으면 `STORAGE_*`가 비어 있는 것이다.
6. 켜진 `FAKE`, `MOCK` 공급사 계정을 하나만 두고, 모델 `fake`의 `IMAGE`(단위 `IMAGES`)와 `VIDEO`(단위 `SECONDS`)에 현금이 들지 않는 가격과 이번 기간의 한도를 넣는다. 첫 행은 SQL로만 넣는다. 없으면 접수가 422다.
7. [합성](#합성-작업-켜기와-끄기)과 [줄 음성](#줄-음성-작업-켜기와-끄기)의 접수를 켠 API에 `FIRST_REVIEW_GENERATE=true`를 넣고 다시 띄운다. 기본값은 꺼짐이라 그 전에는 연결한 영상이 없는 장면을 422로 거절한다. **지금 `docker-compose-api.yml`은 이 이름을 넘기지 않아 env 파일에 적어도 꺼진 채다.** 켜기 전에 compose를 함께 고친다.

끌 때는 API의 `FIRST_REVIEW_GENERATE`를 먼저 비우고 다시 띄운다. 접수한 제작은 끝까지 진행되지만, 그 뒤에 멈춘 제작은 다시 켜거나 장면마다 영상을 연결해야 다시 접수할 수 있다. worker까지 멈추거나 되돌리는 것은 장면 작업이 끝난 뒤에 [줄 음성](#줄-음성-작업-켜기와-끄기)과 같은 순서로 한다. 켠 채 worker만 내리면 장면 작업은 `READY`, 합성은 `WAITING_DEPENDENCY`로 남는다. 이전 이미지로 되돌려도 V40의 표와 만든 파일은 지우지 않는다.

### 합성 작업 켜기와 끄기

migration은 없다. API는 `main`에 머지되면 배포되고 worker와 orchestrator는 따로 올린다.

1. orchestrator를 먼저 새 버전으로 올린다. 이전 orchestrator는 명령은 보내지만 만료된 `RENDER_FINAL`을 회수하지 않고 재시도도 내지 않는다.
2. 토픽 `workflow.notifications.v1`과 orchestrator의 `Write`가 있는지 확인한다. `STORAGE_*`와 `RENDER_WORKER_DIR`이 모두 있는 worker를 올리고 그룹 `render-v1`에 멤버가 있는지 확인한다.
3. API에 `FIRST_REVIEW_ACCEPT=true`를 적는다. 그 전에는 1차 확인을 조회할 수만 있고 접수는 409라 작업이 쌓이지 않는다. 지금 compose는 이 값을 넘기지 않으므로 함께 고친다.

끌 때는 `FIRST_REVIEW_ACCEPT`를 먼저 비운다. 켠 채 worker만 내리면 접수한 작업은 `READY`로 남고 콘텐츠는 `RENDER_READY`다. 명령은 7일 뒤 토픽에서 사라지며, 그때는 OWNER가 `REDISPATCH`한다. 기다리는 동안 그 제작의 영상은 지울 수 없고 콘텐츠도 보관할 수 없다. 작업을 취소하면 풀린다.

이 종류를 모르는 버전으로 되돌릴 때는 먼저 끝나지 않은 `RENDER_FINAL` 작업을 취소한다. 이전 API는 이 종류의 작업 조회와 취소를 500으로 끝내고, 이전 orchestrator는 만료된 작업을 그대로 둔다. 완성본과 제작은 지우지 않는다.

### 조사 작업을 켜기 전에

스위치와 관계없이 새 버전의 API가 V41을 적용한다. `jobs`의 읽기와 쓰기가 커밋할 때까지 기다린다. 잠금 하나를 5초 넘게 기다리면 되돌리고 API가 뜨지 않으므로 다시 기동한다.

아직 켜지 않는다. 지금 handler는 조사 회차를 저장하는 데까지만 하고 작업을 `FAILED`로 끝낸다. 회차를 저장한 작업의 `RESEARCH_STAGE_UNSUPPORTED`도 [자동 정지](production-pause-policy.md#스스로-정지하는-기준)에서 세므로, 조사 3건이면 그 채널의 제작이 모두 멈춘다. API에만 `RESEARCH_JOB_ACCEPT=true`를 적으면 받을 worker가 없어 작업이 `READY`로 남고 그 주제에는 다시 접수하지 못한다. `DONE`까지 하는 handler가 생기면 아래 순서로 켠다. 스위치와 관계없이 이 버전의 worker는 DB 연결을 16개까지 열므로, 올리기 전에 [연결 예산](#infra-레포에-등록할-작업)을 늘린다.

1. Infra에서 `job.research.v1`과 `job.research.v1.dlt`, 그룹 `research-v1`의 [Kafka 권한](#필요한-권한)을 만든다. 토픽이 없으면 다른 작업 명령의 발행까지 늦어진다.
2. orchestrator를 worker보다 먼저, 이 종류와 [세지 않는 오류](production-pause-policy.md#스스로-정지하는-기준)를 아는 버전으로 올린다. 이전 orchestrator는 만료된 작업을 회수하지 않고, 한도에 닿았거나 사람이 멈춘 조사를 고장으로 세어 채널을 정지할 수 있다.
3. 회차, 주제의 상태, 근거 승인을 [다시 확인하고](workflow-design.md#조사-실행의-단계) `DONE`까지 실행하는 handler가 있는 worker를 올리고 그룹 `research-v1`에 멤버가 있는지 확인한다. 이 worker에는 `RESEARCH_RUN_ON=worker`와 API와 같은 글·검색 설정, 토큰 폴더를 준다. 올리기 전에 외부 자료를 다루는 프로세스의 DB 계정을 나누고([ADR-049](decisions.md)), SearXNG에 닿는 길을 열고, 원문 읽기의 내부망과 자기 공인 주소 차단을 이 worker에도 적용한다.
4. API에 `RESEARCH_JOB_ACCEPT=true`를 넘긴다.

끌 때는 이 값을 먼저 비운다. 이미 접수한 작업은 그대로 있다. 이 종류를 모르는 버전으로 되돌릴 때는 먼저 끝나지 않은 `TOPIC_RESEARCH` 작업을 모두 닫는다. `RUNNING`은 끝나기를 기다린다. 실행 중에 취소하면 `NEEDS_RECONCILIATION`이 된다. `NEEDS_RECONCILIATION`은 취소할 수 없으므로 OWNER가 확인하고 [`ABANDON`](workflow-design.md#사람이-하는-재처리)으로 닫는다. 나머지는 취소한다. 이전 API는 이 종류의 작업 조회와 취소, 대조를 500으로 끝낸다. V41은 되돌리지 않는다. 이전 앱의 작업은 그대로 들어간다.

V42도 스위치와 관계없이 새 버전의 API가 적용한다. 새 테이블 `research_runs`만 만들지만 커밋할 때까지 `jobs`, `topics`, `claim_pack_seals`, `conversations`, `conversation_messages`, `users`의 쓰기가 기다린다. 읽기는 막지 않는다. 잠금 하나를 5초 넘게 기다리거나 이전 앱의 요청과 교착하면 되돌리고 API가 뜨지 않으므로 다시 기동한다. 되돌릴 때는 이전 이미지를 배포하고 테이블은 남긴다. 이전 앱의 쓰기는 그대로 들어간다. V42를 모르는 버전이 접수한 조사 작업에는 실행 행이 없어 [실행 목록](contracts.md#조사-실행의-조회)에 나오지 않는다. 그런 작업은 접수를 켜기 전에 모두 닫는다.

V43은 `approvals`에 최종 영상의 승인을 더한다. 커밋할 때까지 `approvals`는 읽기까지, `renders`는 쓰기가 기다린다. 있던 승인을 모두 검사하지만 20만 행에 0.1초쯤이다. 잠금 하나를 5초 넘게 기다리면 되돌리고 API가 뜨지 않으므로 다시 기동한다. 이전 API와 worker의 쓰기는 그대로 들어간다. 되돌릴 때는 이전 이미지를 배포하고 컬럼과 결정은 남긴다.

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
| 공유 Kafka의 SASL_SSL, SCRAM 설정을 앱이 읽게 하기 | Content Foundry에서 먼저 지원한 뒤 [Infra에 ACL과 계정을 요청](infra-ownership.md#배포와-공유-자원)한다 |
| orchestrator와 worker의 DB 계정을 나누고 쓰는 테이블만 허용 | 이 버전의 worker를 배포하기 전. 등록한 피드에 접속하므로 외부에서 온 글을 읽는 프로세스가 앱 계정을 쓴다. Content Foundry가 필요한 테이블을 정하고 Infra에 역할 분리를 요청한다 |
| 두 역할의 나가는 접속을 위 표의 대상으로 제한 | Infra 레포. 이 버전의 worker를 배포하기 전. 피드의 호스트는 정해져 있지 않으므로 worker는 내부 대역만 막는다. 앱도 내부 주소를 막지만 지금 Compose는 막지 않는다 |
| Kotlin worker에서 렌더 부르기, 렌더 서버와 worker 사이의 파일 전달 | 렌더 작업을 붙이는 이슈 |
| CI에서 이미지 빌드와 역할별 기동 확인 | [작업 이미지 CI](#작업-이미지-ci)에서 검증한다. 공유 자원 연결은 별도 확인한다 |
| 대상 서버의 자원 측정과 실제 배포 | 운영자 승인 뒤 |
