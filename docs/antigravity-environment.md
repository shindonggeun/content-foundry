# Antigravity Remote Agents 환경 초기화와 검증

Content Foundry의 개발 환경을 Google 관리 클라우드 환경인 **Antigravity Remote Agents**에서도 재현하기 위한 저장소 기반 초기화와 검증 기준이다. 기존 Codex Cloud·Claude Code on the Web 초기화 절차와 제품 코드·계약·마이그레이션은 변경하지 않는다.

## 1. 저장소 설정과 Project Settings Setup script 분리

Antigravity 공식 문서([Remote Agents](https://antigravity.google/docs/remote-agents/))에 따르면 새 Remote Agent 대화는 저장소의 `.agents/environment.json`을 먼저 실행하고, 이후 Project Settings의 Setup script(`/home/antigravity/env-setup.sh`)를 추가로 실행한다.

| 설정 위치 | 용도 | 권장값 |
| --- | --- | --- |
| 저장소 `.agents/environment.json` | 기본 환경 구성(팀·세션 공통) | `{"install": "bash scripts/setup-antigravity.sh"}` |
| Project Settings → Environment → Setup script | 저장소에 넣지 않는 개인 보조 설정만 필요할 때 | **비워둠(권장)**. 중복 `bash scripts/setup-antigravity.sh`를 입력하지 않는다. |

- `.agents/environment.json`에는 `terminals`를 기본으로 두지 않는다. 모든 작업 세션에서 상시 개발 서버나 watcher를 자동 기동하지 않는다.
- 기존 Codex와 Claude Code 설정(`AGENTS.md`, `CLAUDE.md`, `.codex/`, `.claude/`)에는 `.agents/environment.json`을 자동 실행하는 연결을 넣지 않는다.

## 2. 스크립트 역할 분리

| 파일 | 책임 | 비고 |
| --- | --- | --- |
| `scripts/setup-common.sh` | 공통 런타임(Git, Python 3, Java 21, Node 엔진, npm, Gradle Wrapper) 확인 및 lockfile 기반 `npm ci` | 멱등 실행(lockfile SHA-256 캐시), 타임아웃 적용(`CF_SETUP_TIMEOUT_SEC=300`), `sudo`/전체 패키지 업그레이드 금지 |
| `scripts/setup-antigravity.sh` | `.agents/environment.json` 진입점. 공통 초기화 후 필수 스킬 확인 및 `verify-environment.sh --provider antigravity --json` 기록 | 선택 플러그인 미설치로 일반 개발 환경을 차단하지 않음. 중첩 `agy` 세션 실행 금지 |
| `scripts/setup-codex.sh` | Codex용 보조 공통 점검 진입점 | 기존 Codex Cloud 설정을 변경·초기화하지 않음 |
| `scripts/setup-claude.sh` | Claude Code용 보조 공통 점검 진입점 | 기존 Claude Code on the Web 설정을 변경·초기화하지 않음 |
| `scripts/verify-environment.sh` | 필수 런타임, 선택 도구, 저장소·체크아웃, 환경 설정 해시 검증 | 환경 변수 실제 값·비밀값 비출력(`secrets_logged: false`), `--json` 지원 |

## 3. Content Foundry 기준 버전과 선택 기능 정책

저장소 빌드 파일과 lockfile의 현재 버전을 그대로 적용하며 임의로 업그레이드하지 않는다.

| 구분 | 항목 | 기준 근거 | 미설치/미지원 시 처리 |
| --- | --- | --- | --- |
| 필수 | Java 21 | `backend/apps/api/build.gradle.kts` (`jvmToolchain(21)`) | 초기화 실패(종료 코드 10) |
| 필수 | Gradle Wrapper 8.14.3 | `backend/gradle/wrapper/gradle-wrapper.properties` (`distributionSha256Sum`, `validateDistributionUrl=true`) | 초기화 실패(종료 코드 10) |
| 필수 | Node.js / npm | `frontend/package.json` (`^22.22.2 \|\| ^24.15.0 \|\| >=26.0.0`), `workers/render/package.json` (`>=22.18`), CI Node 26 | 초기화 실패(종료 코드 10) |
| 필수 | Python 3, Git | 감독·동기화·검증 스크립트 | 초기화 실패(종료 코드 10) |
| 필수 | 핵심 프로젝트 스킬 | `.agents/skills/{orchestrator,issue,issue-start,pr,cloud-supervisor}/SKILL.md` | 초기화 실패(종료 코드 13) |
| 선택 | Docker / PostgreSQL / Kafka / MinIO | 백엔드 `@Testcontainers` + `@EnabledWithDockerOrOnCi` | `DEGRADED_OPTIONAL` 기록. 로컬/원격 mock 테스트 실행 후 PR `backend-ci`에서 컨테이너 검증 |
| 선택 | FFmpeg / ffprobe / Chromium | `workers/render` 영상 렌더·품질 검사 | `DEGRADED_OPTIONAL` 기록. 타입·단위 테스트 실행 후 PR `render-ci`에서 Linux 렌더 검증 |
| 선택 | GitHub CLI (`gh`), `curl` | 이슈·PR 조회 및 HTTP smoke | `DEGRADED_OPTIONAL` 기록. 필요 시 GitHub 원격 플러그인 또는 감독 측 `gh`로 처리 |

## 4. `/env-setup` 및 다음 원격 대화 검증 절차

1. Antigravity App, Web([antigravity.google.com](https://antigravity.google.com)) 또는 `agy --remote-agent`에서 Content Foundry GitHub 저장소가 연결된 원격 프로젝트를 연다.
2. 필요하면 대화 안에서 `/env-setup`을 실행해 저장소 `.agents/environment.json` 인식을 확인한다(이미 저장소에 커밋되어 있으므로 중복 Setup script는 비워둔다).
3. 새 원격 대화를 열어 아래 검증 명령을 실행하고 결과를 확인한다.

```bash
bash scripts/verify-environment.sh --provider antigravity --json
```

확인 항목: `runtime_type`, `repository == "shindonggeun/content-foundry"`, `checkout_clean == true`, `missing_required == []`, `environment_version`(설정 파일 해시).

## 5. Network secrets와 Environment variables

저장소 파일(`.agents/environment.json`, 스크립트, PR, 로그)에는 API 키, OAuth 토큰, GitHub Token, 유료 서비스 인증정보를 절대 넣지 않는다.

| 구분 | 설정 위치 | 용도 |
| --- | --- | --- |
| **Network secrets** (우선) | 전역 `Settings > Environments` / 프로젝트 `Project Settings > Environment` / CLI `/credentials` | 허용된 호스트의 아웃바운드 HTTP 요청에만 프록시가 주입. 원격 셸 환경에 비밀값이 직접 노출되지 않는다. 외부 API 키·토큰에 우선 사용한다. |
| **Environment variables** | 전역 또는 프로젝트 `Environment` (`.env` 붙여넣기 지원) | 런타임이 직접 읽어야 하는 비비밀 설정 또는 반드시 필요한 환경 변수(예: `PROVIDER_MODE=fake`, `NEXT_TELEMETRY_DISABLED=1`). |

전역 설정은 모든 원격 프로젝트에 상속되며, Content Foundry 전용 재정의가 필요한 항목만 프로젝트 범위에 둔다.

## 6. 검증 증거 구분

- **합성 원격 환경 검증 완료**: `scripts/test_antigravity_environment.py`에서 `.agents/environment.json` 형식, 2회 반복 멱등 실행, Java 21 누락(코드 10), `npm ci` 네트워크 실패(코드 21), 선택 도구(Docker/FFmpeg/gh) 누락 시 `DEGRADED_OPTIONAL` 구분, 비밀값 비노출, Codex/Claude 미간섭 및 스킬 동기화 보존을 검증했다.
- **실제 Remote Agents 실측 대기**: 실제 Google 관리 Remote Agents 컨테이너에서의 저장소 클론·초기화 리비전·Docker/FFmpeg/Chromium 가용성·`/env-setup` 결과는 승인된 실제 원격 대화를 열어 실측한 뒤 `docs/project-log.md`에 별도 기록한다.
