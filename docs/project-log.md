# 설계 및 검증 기록

## 2026-12-21 · 설계 준비

| 확인 항목 | 결과 |
| --- | --- |
| 시작 상태 | Content Foundry `develop`의 시작 커밋 `da2a255`, 로컬 추적 ref `origin/main`. 시작 시 추적 파일은 `README.md` |
| 원격 기준 | `git ls-remote --symref origin HEAD refs/heads/develop`에서 원격 기본 브랜치 `main` 확인 |
| 기준 자료 | D 드라이브의 두 Markdown과 도식 PNG를 분석하고 요청된 `docs/` 이름으로 보존. 도식의 제어 계층, Kafka 파이프라인, 승인을 명세의 상태 및 로드맵과 대조 |
| 시각 자료 해석 | 도식의 DISCOVERY~PUBLISH는 콘텐츠 단계에 해당하고, P0~P6는 구현 로드맵에 해당한다. 도식의 홈랩 배치는 검토 후보로 유지 |
| Infra 참조 | 원격 `main`, 로컬 HEAD, 로컬 추적 ref가 `c71b1e043396daa1c4ffdc5770204d16a53005fa`로 일치. 운영 브로커·공유 서비스·외부 계정의 실제 상태는 확인 대기. [Infra 기준 커밋](https://github.com/8llow8llowMe/infra/tree/c71b1e043396daa1c4ffdc5770204d16a53005fa) |
| Commerce Foundry 참조 | 로컬 `4528eef67`의 기능·버그 이슈와 PR 템플릿에서 제목, 완료 기준, 검증 내역, 운영 영향, 이슈 연결 방식을 가져와 적용 |
| 문서와 템플릿 검증 | 원본 세 파일의 바이트 일치, PNG 3000×1900 무결성, 저장소 내부 Markdown 링크와 이미지, 이슈 템플릿 YAML, PR·커밋 양식 경로, 인수 ID 23개 유일성, Git whitespace 확인 |
| P0/P1 실행 증거 | 미실행. 이번 작업 범위는 설계와 저장소 템플릿이며, 실제 로컬 런타임 및 통합 검증은 각 단계 구현 시 수행 |
| 외부 작업 | 공개 Infra 소스와 GitHub 문서 조회. 공유 인프라 적용, 유료 API, 실제 업로드는 승인 대기 범위 |

## 남은 작업

| 단계 | 해결할 작업 | 종료 근거 |
| --- | --- | --- |
| P0 | 런타임·이미지 버전 lock, Docker Compose·빌드·Flyway·계약·mock·CI 만들기 | P0-01~06 실제 결과 |
| P1 | job·outbox/inbox·lease/retry/DLT·취소·승인·auth·SSE 구현, 실패 복구와 mock DAG 끝까지 수행 | P1-01~17 실제 결과 |
| P2 | 허용 fixture, 근거 최신성 기준, 원천 독립성, claim diff와 검수 UI 구현 | 승인된 근거 묶음 및 대본, 차단 경로 테스트 |
| P3 | 로컬 렌더, 제작물 권리·QC·최종 해시, fake private upload | 실제 MP4와 FFprobe 결과 |
| P4 승인 전 | 공유 Kafka 인증·ACL·quota 상태, Vault 정책, 유효 배치 호스트·DNS·인그레스·SSE, 운영 담당자 확인 | 승인된 계획과 격리 검증 기록 |
| P5 승인 전 | 운영 DB 후보, 자원 예산, backup/restore, 외부 계정·프로바이더 정책과 비용 | 복구 리허설 및 변경 승인 |
| GitHub 게시 | 기본 브랜치에서 이슈·PR 템플릿이 선택되는지 UI 확인 | 승인된 템플릿 반영 이후 표시 여부 |
