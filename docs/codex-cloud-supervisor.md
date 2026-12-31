# Codex Cloud 감독 운영

Content Foundry를 연 로컬 Codex 채팅에서 `$cloud-supervisor`를 단독 호출하면 열린 이슈와 Cloud 슬롯을 확인하고, 동시에 시작할 수 있는 작업을 기존 유휴 세션에 바로 배정한다. 첫 요청에 작업과 소유 경로의 읽기·생성·쓰기·수정·삭제 권한을 함께 적는다. 신규 세션 생성과 감독 인계는 사용자의 선택을 받는다. 예약 실행은 별도 요청으로 재개한다. `status`, `whoami`, `environments`, `history`, `help`는 읽기 전용이다. 스킬이 표시되지 않으면 저장소를 새 로컬 Codex 세션에서 열고 `.agents/skills` 로딩 여부를 확인한다.

## 일회 배정

예약이 중지된 상태의 `tick assign`은 배정을 보류한다. 이번 호출에서 직접 배정하려면 기존 `Store.writer` 잠금 안에서 `authorize`로 현재 감독의 권한 세대를 확인하고 `recover`로 미확정 상태를 복구한 뒤 `Supervisor.dispatch`를 호출한다. 권한 문단을 추가할 때는 `Remote.cloud_turn`에 넘기는 배정 메시지만 보완한다. `Supervisor.dispatch`가 슬롯 유휴 상태, 변경 경로 충돌, 원격 요청 기록과 수신 결과를 처리한다.

## 권한과 상태

- 로컬 도구 실행 환경의 `CODEX_THREAD_ID`를 UUID로 검증한다. 스레드 목록의 시간순, 환경 이름, 대화 제목은 식별 근거로 쓰지 않는다. ID를 얻을 수 없으면 대상 저장소를 연 로컬 Codex 채팅에서 다시 호출한다.
- `origin` GitHub 저장소와 Git common directory를 정규화해 상태 범위를 계산한다. 동일 OS 사용자의 연결 워크트리는 `~/.codex/cloud-supervisor/<범위>/supervisor.sqlite3`을 공유한다. 호스트를 여러 대 쓰는 운영은 이 로컬 잠금의 적용 범위 밖이다.
- DB는 소유자·권한 세대·마지막 감독 접근, 인계 이력, 기본 Environment ID와 리비전, 모델 요청과 플러그인 검증, 슬롯과 작업자 ID, 이슈·브랜치·PR·CI, 운영 승인·대기열·외부 요청 이력을 저장한다. 현재 Cloud 화면의 사실과 저장 장부의 마지막 관측을 구분한다.
- 감독 세대 변경과 상태 변경은 같은 OS 잠금을 쓴다. 감독 전용 명령은 잠금 안에서 현재 세션과 세대를 검사한다. 스케줄러는 저장된 운영 승인과 현재 세대를 잠금 안에서 읽는다. Windows 작업 스케줄러나 별도 서비스에서 실행할 때도 같은 OS 사용자, 저장소 및 `_scheduler` 진입점을 사용한다.
- 외부 요청 전에 요청과 대상 트랜잭션을 커밋한다. 요청 준비·제출 확인까지는 권한 전환을 보류한다. 이후 기존 작업자의 Cloud 턴은 독립적으로 진행한다. 프로세스가 비정상 종료하면 OS가 잠금을 해제하고, 새 실행은 미확정 요청과 제출 중 작업을 `UNKNOWN`으로 복구한다.
- 배정은 `QUEUED → SUBMITTING → SUBMITTED`를 거친다. Cloud의 대상 스레드와 턴 시작 이벤트까지 확인하면 `SUBMITTED`다. 작업자의 실제 수신·착수 근거는 `reconcile` 또는 브랜치·PR에서 확인한다. 브랜치가 일치하는 PR은 `PR_OPEN`, 실제 머지는 `DONE`, 닫힌 미머지 PR은 `BLOCKED`다. `UNKNOWN` 상태는 해당 이슈·슬롯과 겹치는 소유 경로의 재배정을 막는다. `DONE` 이후 슬롯의 유휴 상태는 재확인한다.
- 같은 세션에서 다시 호출하면 세대를 유지한다. `handoff`는 기존 권한의 변경 작업과 예약 효과를 보류한다. 인수는 장부의 환경·슬롯·운영 승인을 보존한다. 이미 중지한 예약은 명시적으로 `resume`할 때 재개한다.
- Claude 감독의 장부가 있으면 현황에서 감지한다. Claude 세션과 예약은 Claude 화면과 Cron 도구에서 확인하고 멈춘다. 같은 저장소의 Claude 예약, 별도 PR 봇이나 수동 직접 호출은 이 잠금에 참가하지 않으므로 운영 재개 전에 충돌을 정리한다. 기존 Claude 작업자의 작업과 PR은 계속 이어갈 수 있다.

## 운영 명령

아래 인자는 `python -B -X utf8 scripts/codex_cloud_supervisor.py` 뒤에 붙인다. 최초 호출은 세션 등록과 상태 조회만 수행한다.

| 인자 | 확인과 동작 |
| --- | --- |
| `environments` | 저장된 기본 환경을 읽는다. 연결된 계정의 전체 목록은 [Codex Cloud 환경](https://chatgpt.com/codex/settings/environments)에서 확인한다. |
| `environment ENV_ID [REV] --name 이름 --model gpt-6.2-sol --effort high --evidence 근거` | 사용자가 지정한 저장 환경 ID를 기록한다. 확인된 리비전을 함께 저장할 수 있다. 기존 슬롯을 유지한다. |
| `reuse [S1 S2 …]` | 기존에 연결된 지정 슬롯을 읽는다. 슬롯을 생략하면 모든 기존 작업자를 조회한다. 세션과 제목, 스케줄러 설정을 유지한다. |
| `probe-worker S1 작업링크` | 제목과 유휴 상태를 확인한 기존 Cloud 세션에 읽기 전용 진단을 보낸다. Cloud가 턴 시작을 수락했는지 장부에 기록한다. 링크 대신 UUID를 쓸 수 있다. |
| `collect-worker S1` | 완료된 같은 세션의 응답에서 저장소, 깨끗한 작업 트리, 저장소 작업 스킬을 확인하고 슬롯을 연결한다. 적용 환경 ID·설정 버전·보조 플러그인은 관측한 값만 기록한다. 결과 미도착은 `probe_pending`이며 진단을 재전송하지 않는다. |
| `provision S1` | 사용자 선택에 따라 새 슬롯에 검증 턴을 열고 서울 날짜로 작성한 제목과 Cloud UUID를 기록한다. 제목과 환경 검증을 마칠 때까지 `VERIFY_REQUIRED`다. |
| `attach S1 WORKER_UUID ENV_ID REV --evidence 근거` | Cloud 화면에서 확인한 UUID·환경·리비전·실제 유휴 상태를 연결한다. `--role`로 슬롯 역할을 기록할 수 있다. |
| `replace-idle S1 WORKER_UUID ENV_ID REV --evidence 근거` | 환경 변경·장애·명시적 교체 요청에서 유휴 확인 후 슬롯 연결을 바꾼다. 기존 연결은 이력에 남긴다. |
| `plugins-verify passed\|failed --evidence 근거` | 수동으로 연결한 프로필의 도구 검증을 기록한다. 읽기 전용 진단으로 연결한 작업자는 각자의 저장소·작업 스킬 검증을 사용한다. |
| `enqueue 123 feat/be/123-scope backend/api` | 이슈·작업 브랜치와 소유 경로를 등록한다. 먼저 진행 중 작업, PR, 선행 이슈를 대조한다. |
| `scope 123 backend/api` | 아직 배정하지 않은 작업의 소유 경로를 다시 지정한다. 공통 작업 기록을 감독이 맡으면 작업자는 PR에 실제 검증 결과를 남긴다. |
| `retry 123 feat/be/123-retry --evidence 근거` | `BLOCKED` 작업의 종료와 UNKNOWN 해소를 확인한 뒤 새 시도를 대기열에 등록한다. 이전 배정·브랜치·PR은 이력에 남기고 작업자 상태와 머지 승인을 다시 확인한다. |
| `resume --evidence 근거` | Cloud 배정 승인과 기존 감독·예약 확인을 기록한다. 이미 실행 중인 스케줄러가 있으면 사용한다. 가동 확인은 `status`의 heartbeat에서 한다. |
| `pause assign` / `pause pr` / `stop` | 지정 역할 또는 전체 예약 효과를 멈춘다. 배정과 작업자 연결은 저장된다. |
| `tick pr` / `tick assign` | 현재 감독 권한으로 한 회차를 실행한다. 멈춘 상태의 `tick pr`은 관측용이다. |
| `merge-approve 123 --evidence 근거` / `merge-revoke 123` | 이슈의 `main` 대상 PR 자동 머지 권한을 부여하거나 회수한다. 소유 경로, 최신 HEAD 필수 CI, GitHub 머지·리뷰 상태를 확인하고 `--match-head-commit`을 쓴다. 실제 머지는 다음 관측에서 확인한다. |
| `reconcile EFFECT_ID applied\|not-applied --evidence 근거` | 원격 기록으로 확인한 UNKNOWN 요청의 실제 결과를 기록한다. 생성 성공은 `--thread`로 확인한 Cloud 작업자 UUID도 제공한다. |

스케줄러는 5분마다 PR을 점검하고 10분마다 배정을 확인한다. 작업별 마지막 시작 시각과 잠금으로 중복 실행을 막는다. 감독 역할을 잃은 채팅은 `STALE_OWNER`로 거절된다.

기존 감독 채팅에서 `assignment-report on`을 실행하면 새 배정을 수락한 회차의 S1~S10 전체 표를 그 채팅으로 보낸다. 표에는 이번 배정, 진행 중인 작업과 이슈 번호, 미배정 상태가 표시된다. 방금 켰을 때의 이전 배정과 새 배정이 없는 회차는 알림을 보내지 않는다. `status`에서 알림 설정과 마지막 전송 결과를 확인하고, 알림만 끄려면 `assignment-report off`를 실행한다. 감독이 바뀌면 새 감독 채팅에서 다시 켠다.

작업명을 직접 수정할 때는 UTF-8 파일에 한 줄로 저장하고 `python -B -X utf8 scripts/codex_cloud_supervisor.py assignment-summary 217 --file summary.txt`를 실행한다. 잘못 인코딩된 파일이나 치환 문자가 포함된 작업명으로 저장을 요청하면 오류를 반환한다. 기존 장부의 손상된 값은 보고에서 정상 작업 범위 설명이나 브랜치명으로 대체한다.

### Windows 연속 운영

사용자가 전체 자동 머지와 재배정을 승인한 경우 `resume --continuous --evidence 근거`로 시작한다. 기본 예약은 개별 이슈의 머지 승인을 사용한다. `stop`은 현재 모드를 보존한다. 모드 전환은 정지 후 `status`에서 runner 종료를 확인하고 `resume --no-continuous --evidence 근거` 또는 `resume --continuous --evidence 근거`를 사용한다.

- 연속 운영은 같은 저장소의 모든 열린 main 대상 PR을 살핀다. 최신 커밋의 검사가 한 건 이상이고 전부 성공했으며 리뷰와 머지 상태가 허용할 때만 리베이스 머지한다. GitHub가 이전 머지로 상태를 재계산하면 한 회차 안에서 다시 확인한다. 등록된 작업은 `merge-revoke`로 제외할 수 있다.
- 활성화 이후 머지한 PR의 연결 이슈는 로컬 Codex가 본문과 변경 파일 목록, 검사 결과로 검토한다. 증거가 있는 체크박스만 갱신하고 남은 항목이 있으면 이슈를 열어 둔다. 검토 도중 이슈가 변경되면 다음 회차에 다시 확인한다.
- Cloud 목록에서 Ready를 확인한 작업자는 기존 작업 종료 후 환경 확인을 거친다. 열린 PR, 선행 이슈와 담당 경로를 대조하고 독립적인 개발·버그 작업을 기존 슬롯에 배정한다. 미확정 요청은 원격 상태를 대조할 때까지 보류한다.
- Windows에서 Python 3.12와 `pywinpty` 3.1.2로 검증했다. 감독용 Python 환경에 `python -m pip install pywinpty==3.1.2`로 설치하거나 개별 감독 상태 디렉터리의 `lib`에 설치한다. Cloud 목록 조회에는 가상 터미널을 쓴다. 감독은 `pythonw.exe`가 있으면 이를 사용하며, npm으로 설치한 Codex의 Windows 실행 파일이 하나이면 직접 실행한다. 대화형 제목 변경은 기존 TTY를 사용한다.
- PC가 켜져 있고 GitHub와 Codex에 로그인되어 있어야 한다. `status`에서 heartbeat, cloud_observation, last_ticks와 policy를 확인한다. 회차 오류는 상태 디렉터리의 `scheduler.log`에 남는다.

## 신규 제목 설정

로컬 Codex 채팅에서 `$cloud-supervisor start reuse S1 S2` 또는 `기존 S1, S2 이어 써줘`로 방식과 슬롯을 고를 수 있다. `$cloud-supervisor start new S3` 또는 `새 작업자 하나 만들어줘`는 신규 슬롯 생성 요청이다. 세션 선택과 스케줄러 가동은 독립적이다.

1. `provision S3` 결과에서 해당 슬롯의 UUID와 `title.expected`를 읽는다. 제목 형식은 `Content Foundry S3 - 20261229`다. 생성 요청이 자정을 넘기거나 인계돼도 원래 기록한 서울 날짜를 쓴다. `UNKNOWN`이면 먼저 같은 요청의 Cloud UUID를 확인해 `reconcile … applied`로 연결한다.
2. 대화형 터미널 도구를 사용할 수 있으면 `rename-session S3`을 TTY에서 실행한다. 이 명령은 현재 감독 권한을 확인한 뒤 `codex resume --cloud --no-alt-screen`으로 정확한 기존 Cloud UUID를 연다. Codex CLI 0.180.0의 비대화형 생성에는 제목 인자가 없으므로 프롬프트와 별도로 TUI에 `/rename <title.expected>`를 입력한다. Cloud의 이름 변경 확인 또는 같은 UUID의 제목 재조회 후 `/exit`으로 대화형 클라이언트를 닫는다. 공식 Cloud 화면에서 같은 UUID의 제목을 확인하는 경로도 사용할 수 있다.
3. 읽어 온 제목으로 `verify-title S3 WORKER_UUID 'Content Foundry S3 - 20261229' --evidence 근거`를 실행한다. 같은 UUID와 정확히 일치한 문자열만 기록한다. Cloud 접근이나 제목 확인이 불가능하면 검증 대기 상태를 보고하고 같은 슬롯에 새 세션을 시작하지 않는다. 환경과 유휴 상태까지 확인한 뒤 `attach`한다.

## 장애 복구

1. 새 로컬 채팅에서 `$cloud-supervisor`를 호출한다. `BUSY`면 외부 요청이 정리될 때까지 상태를 대조한 뒤 다시 시도한다. 이전 채팅에 메시지를 보낼 필요는 없다.
2. `status`에서 `UNKNOWN` 요청과 영향을 받은 작업을 확인한다. 상태 디렉터리의 `evidence/<요청 ID>.jsonl`, Cloud 작업자의 해당 턴과 프로젝트·환경, GitHub 브랜치·PR·머지 상태를 대조한다. 공개 자료에 로그나 세션 ID를 복사하지 않는다.
3. 확인된 원격 효과를 `reconcile … applied`로 기록한다. 효과가 발생하지 않았다는 증거를 확인한 경우에만 `not-applied`를 기록한다. 재배정 전에 슬롯 유휴 상태와 플러그인 검증을 확인한다. 로그 부재·오래된 시각·종료 코드 하나만으로 재배정하지 않는다.
4. 필수 CI·머지와 관련 이슈 인수 항목을 확인한다. PR 통합 뒤 이슈 체크와 종료는 전체 완료 근거 및 승인 범위에 맞춰 처리한다.

Codex Cloud 입력과 JSONL은 UTF-8이며 자격증명은 장부에 저장하지 않는다. 비밀값을 요청 프롬프트나 `--evidence`에 넣지 않는다. 같은 사용자 범위의 CLI·서비스가 저장 파일을 공유하므로 해당 디렉터리를 공개하거나 네트워크 동기화 폴더로 옮기지 않는다.
