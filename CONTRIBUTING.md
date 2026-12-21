# Content Foundry 기여 가이드

[설계 문서 지도](docs/README.md)에서 담당 영역의 계약과 단계별 인수 조건을 확인한다. GitHub 작업 양식은 Commerce Foundry의 기능·버그·PR 템플릿 구조를 참고했다.

## 이슈와 브랜치

| 양식 | 사용하는 경우 | 필수 내용 |
| --- | --- | --- |
| [기능 이슈](.github/ISSUE_TEMPLATE/feature-issue.md) | 새 기능, 플랫폼 기반 구성 | 단계, 요구사항, 완료 조건, 검증 명령 |
| [버그 이슈](.github/ISSUE_TEMPLATE/bug-issue.md) | 정상 동작에서 벗어난 문제 | 재현 순서, 예상/실제, 환경, 영향 |
| [설계 제안](.github/ISSUE_TEMPLATE/design-issue.md) | API, 이벤트·DB 스키마, 승인·운영 경계 변경 | 결정 근거, 의존 계약, 호환성, 검증 계획 |
| [PR](.github/PULL_REQUEST_TEMPLATE.md) | 구현·설계 증분 리뷰 | 연관 이슈, 변경 계약, 검증 결과, 공유 환경 영향 |

제목은 `[영역] type: 요약`을 사용한다. 주요 영역은 `BE`, `WEB`, `MEDIA`, `INFRA`, `DOCS`다. 타입은 `feat`, `fix`, `docs`, `test`, `refactor`, `chore` 중 실제 목적에 맞춘다. 예시는 `[BE] feat: 작업 수락 트랜잭션과 lease 추가`다.

이슈 본문에는 P0~P6 단계와 선행 이슈를 적는다. 2026-12-21 조회 기준으로 원격 기본 브랜치는 `main`이며 조회한 `develop` ref는 없다. 로컬 `develop`는 `origin/main`을 추적한다. 변경은 합의된 통합 브랜치에서 분기하고, 게시 전에 리뷰 및 브랜치 보호 설정을 확인한다.

## 담당자와 라벨

초기 담당자는 이슈·PR 모두 `shindonggeun`이다. 이슈 양식이 담당자를 기본으로 지정한다. PR을 게시할 때도 담당자를 지정하고, 해당 이슈의 작업 범위 라벨을 함께 적용한다.

| 구분 | 라벨 |
| --- | --- |
| 변경 유형 | `documentation`, `enhancement`, `bug`, `refactor` |
| 문서 및 백엔드 | `common-docs`, `backend-docs`, `backend-core` |
| 실행 영역 | `frontend-web`, `media`, `infra`, `repository-setup` |
| 로드맵 | `phase:p0`, `phase:p1` |

변경 유형과 실제 영향 영역을 조합한다. 예를 들어 초기 저장소 가이드는 `documentation`, `common-docs`, `repository-setup`을 사용한다. 단계 라벨은 이슈의 인수 범위에 해당할 때 추가한다.

## 커밋과 PR

- 목적을 한국어 제목과 본문에 기록한다. 본문은 실제 변경, 관찰한 검증, 유의할 권한·상태·DB/API 계약을 포함한다. 도구 공동 작성 트레일러는 실제 참여 도구에 맞춘다.
- 저장소에서 템플릿을 사용할 경우 `git config --local commit.template .gitmessage.txt`로 설정한다. 이 명령은 사용자가 적용할 수 있는 선택 설정이다.
- 이슈 전체를 충족한 PR은 `Closes #번호`, 일부 범위의 PR은 `Refs #번호`로 연결한다. 상태 전이, 마이그레이션, 이벤트 키 또는 권한이 바뀌면 관련 계약·인수 테스트·복구 절차 링크를 제공한다.
- 검증은 실행한 명령과 결과를 적고, 실행하지 못한 항목에는 사유를 적는다. 설계 문서 PR에는 문서 링크와 템플릿 형식 등 실제 확인 범위를 명시한다.
- 외부 계정, 키, 실제 영상 식별자·스토리지 서명 URL, 원문 전체, 타 서비스 고객 정보는 이슈·PR과 검증 로그에서 제거한다.

GitHub에서는 양식이 기본 브랜치에 반영된 뒤 제공된다. [이슈 템플릿 구성](https://docs.github.com/en/communities/using-templates-to-encourage-useful-forms-and-pull-requests/configuring-issue-templates-for-your-repository) · [PR 템플릿 구성](https://docs.github.com/en/communities/using-templates-to-encourage-useful-forms-and-pull-requests/creating-a-pull-request-template-for-your-repository)

## UTF-8 확인

- 저장소 텍스트는 UTF-8과 LF를 사용한다. 편집기는 `.editorconfig`를 적용하고 Git은 `.gitattributes`로 줄바꿈을 관리한다.
- 한국어 커밋 메시지는 UTF-8 파일로 저장하고 `git commit -F <파일>`로 작성한다. `git -c i18n.logOutputEncoding=UTF-8 log -1 --format=%B`로 제목과 본문을 확인한다.
- 이슈와 PR 본문은 입력 단계부터 UTF-8 파일로 작성한다. `gh`에는 `--body-file` 또는 `gh api --input`으로 전달한다. Windows PowerShell에서 한글이 포함된 스크립트를 외부 프로그램의 표준 입력에 전달하는 경우 파이프의 인코딩을 명시한다.
- 파일을 만든 뒤 게시하기 전에 한글과 줄바꿈을 확인한다. 게시 후에는 GitHub에서 본문을 다시 읽어 원본과 대조하고, 물음표로 치환된 구간이나 대체 문자가 있는지 확인한다.
