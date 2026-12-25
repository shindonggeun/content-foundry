# ChatGPT 구독 연결 시험

대본을 만들 때 API 과금 대신 운영자의 ChatGPT 구독 한도를 쓸 수 있는지 확인하는 시험이다([#33](https://github.com/shindonggeun/content-foundry/issues/33)). 시험 도구, 실행 순서, 연결 방식 비교, OpenAI 문의 초안을 담는다. 사용 방식은 [ADR-029](decisions.md)에 **제안**으로 적었고, 사용자가 시험 결과를 보고 확정한다.

실제 로그인과 호출은 아직 하지 않았다. 공식 문서의 내용은 2026-12-25에 확인했다.

## 공식 문서에서 확인한 것

| 항목 | 내용 | 출처 |
| --- | --- | --- |
| 대상 | "open-source and locally hosted apps". 유료 앱이나 원격으로 제공하는 앱은 별도 양식으로 문의 | [개요](https://developers.openai.com/siwc/token-sharing-open-source) |
| 로그인 | 앱 등록과 client secret 없이 시작. `http://127.0.0.1:<포트>/auth/callback`으로만 돌아옴 | [로그인](https://developers.openai.com/siwc/token-sharing-open-source/sign-in) |
| 토큰 | access token 1시간, refresh token 30일. 갱신할 때마다 refresh token이 바뀜 | [토큰](https://developers.openai.com/siwc/token-sharing-open-source/token-reference) |
| 호출 | `https://api.openai.com/v1`의 `/models`와 `/responses`. `store: false`, `stream: true` 필수. `response.completed`를 받아야 성공 | [모델과 호출](https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference) |
| 도구 | 웹 검색은 지원하지만 모델과 계정 정책에 따라 막힐 수 있음. 함수 도구는 `namespace`로 묶거나 `additional_tools` 입력으로 보냄 | [기능 제한](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations) |
| 이미지·파일 입력 | 고른 모델이 받을 수 있으면 지원. 이미지 생성은 지원하지 않음 | [기능 제한](https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations) |
| 한도 초과 | 오류로 멈추고 다른 과금 경로로 자동 전환하지 않음 | [오류](https://developers.openai.com/siwc/token-sharing-open-source/errors-and-recovery) |
| 원격 서버 | 오픈소스 앱을 VM에서 돌릴 때 인증 파일을 옮기는 절차가 있음. 옮긴 세션만 따로 해지하는 기능은 아직 없음 | [자체 서버](https://developers.openai.com/siwc/token-sharing-open-source/self-hosted-vms) |

문서에 답이 없는 것:

- JSON Schema 출력(`text.format`)을 지원하는지. 시험으로 확인한다.
- 비공개 레포의 1인용 앱도 대상인지, 홈서버에 토큰을 둘 수 있는지. 아래 약관을 읽고 문의로 확인한다.
- 토큰 응답의 `earliest_refresh_at`이 무엇을 뜻하는지. 갱신 시험이 실패하면 함께 살펴본다.

## 약관에서 확인한 것

[Sign in with ChatGPT 약관](https://openai.com/policies/sign-in-with-chatgpt-terms/)(2026-11-04 시행)과 [이용약관](https://openai.com/policies/row-terms-of-use/)(2026-01-01 시행)을 2026-12-25에 직접 열어 확인했다. 원문 위치만 옮기며 법률 해석은 하지 않는다.

| 주제 | 원문 | 위치 |
| --- | --- | --- |
| 실행 위치 | "the user's local runtime or a remote runtime only that user controls" | 3.1 User control |
| 자동 작업 | "expressly authorized automations or background processes", "Obtain express consent before background use." | 3.1 User authorization |
| 다른 도구에 제공 | "Do not provide general-purpose API access for other tools or unrelated requests." | 3.1 Connected application only |
| 다른 사용자 | "Using one user's subscription to fulfill another user's requests."를 금지 | 3.1 금지 목록 |
| 공유와 우회 | 사용량이나 토큰의 공유·양도, 여러 계정으로 한도를 피하는 것을 금지 | 3.1 금지 목록 |
| 토큰 보관 | "must be local and under the user's control, not in a remote or managed environment" | 1조 |
| 다른 약관 | "These Terms incorporate the Terms of Use and our Service Terms" | 도입부 |
| 출력 추출 | "Automatically or programmatically extract data or Output"을 금지. 이 연결로 받은 출력에 어떻게 적용되는지는 두 약관에 없음 | 이용약관 What you cannot do |

- 약관의 조건에 레포 공개는 없다. 하지만 개발 문서는 대상을 오픈소스와 로컬 호스팅 앱으로 적었다.
- **홈서버는 확인이 더 필요하다.** 3.1은 사용자만 통제하는 원격 실행을 허용하지만, 1조는 토큰을 원격 환경에 보관하지 말라고 한다. 본인 소유 홈서버가 어느 쪽인지 약관과 자체 서버 문서에 설명이 없다.

## Windows에서 실행하는 순서

JDK 21이 필요하다. 저장소 루트의 PowerShell에서 한 줄씩 실행한다. DB, Docker, API 키는 필요 없다.

```powershell
# 1. 외부 호출 없는 테스트가 통과하는지 확인
.\backend\gradlew.bat -p backend :spikes:chatgpt-plan:test

# 2. 로그인. 브라우저가 열리면 본인 계정으로 승인
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="login"

# 3. 연결 상태와 쓸 수 있는 모델 확인
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="status"
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="models"

# 4. 시험. 구독 한도를 쓰는 호출이 최대 8번 나감
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="probe"

# 5. 토큰 갱신
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="refresh"

# 6. 연결 해제. 원격 해지를 확인하고 이 PC의 토큰을 지움
.\backend\gradlew.bat -q -p backend :spikes:chatgpt-plan:run --args="logout"
```

- 결과가 성공이 아니면 안내 문구 뒤에 Gradle의 `BUILD FAILED`가 붙는다. 종료 코드 1은 오류나 해지 미확인, 2는 잘못된 인자, 3은 CI에서 실행한 경우다. `probe`는 표를 냈으면 실패 항목이 있어도 정상 종료한다.
- 모델을 고르려면 `--args="probe --model <slug>"`처럼 `models` 출력의 각 줄 첫 번째 값을 적는다. 적지 않으면 목록의 첫 모델을 쓴다.
- 하나만 시험하려면 `--args="probe korean-long"`처럼 적는다. `json-schema`를 고르면 비교를 위해 `json-text`도 함께 호출한다. 시험 이름은 `stream`, `json-schema`, `json-text`, `function-call`, `web-search`, `image`, `korean-long`이다.
- 만든 글은 기본으로 보여 주지 않는다. 대본 품질을 직접 볼 때만 `--show-text`를 붙이고, 그 출력은 이슈나 PR에 붙이지 않는다.
- 4번이 끝에 출력하는 표에는 토큰, 계정 정보, 생성한 글이 없다. 이 표와 2, 3, 5, 6번의 성공 여부를 이슈 #33에 남기면 [작업 기록](project-log.md)에 옮긴다.
- 인증 파일은 저장소 밖 `%LOCALAPPDATA%\content-foundry\chatgpt-plan\`에 현재 사용자만 읽게 저장한다. 암호화는 하지 않으므로 다른 곳에 복사하거나 백업하지 않는다. `logout`은 토큰만 지우고 이 PC의 앱 등록 번호는 남긴다. 다시 로그인되지 않거나 모두 지우려면 이 폴더를 삭제한다.
- 한도 초과나 네트워크 오류가 나도 다시 보내지 않는다. 결과를 모르는 항목은 `미확인`으로 남는다.
- 사용량은 [ChatGPT 설정](https://chatgpt.com/settings/usage)에서 확인한다. 6번이 실패하면 ChatGPT 설정에서 앱 연결을 직접 끊는다.

### 판정 기준

| 시험 | 성공 | 성공이 아닌 경우 |
| --- | --- | --- |
| `stream` | 글을 받고 `response.completed`로 끝남 | 아래 공통 기준 |
| `json-schema`, `json-text` | 받은 JSON이 앱의 스키마 검증을 통과하고 장면이 있음 | JSON이 아니거나 스키마와 다르면 실패 |
| `function-call` | 모델이 요청한 `searxng_search` 함수에 앱이 답하고, 그 값이 최종 글에 나옴. 2번 호출 | 함수 이름이나 인자가 다르면 실패, 함수를 부르지 않거나 값이 글에 없거나, 되돌려 보낼 추론 항목이 불완전하면 미확인 |
| `web-search` | 완료되고 성공한 검색 호출이 보임 | 완료됐지만 성공한 검색 호출이 없으면 미확인 |
| `image` | 앱이 만든 색 띠 그림의 색 4개를 순서대로 읽음 | 색이나 순서가 다르면 실패, 영어 색 이름으로 답하지 않으면 미확인 |
| `korean-long` | 한글 3,000자 이상, 깨진 글자 없음, NFC | 글자가 깨지면 실패, 분량만 모자라면 미확인 |

공통으로 서비스가 요청을 거절하거나 출력이 잘렸다고 알리거나, 모델이 답을 거절하거나, 글이 비어 있으면 실패, 완료 신호 없이 끝났거나 응답을 잃었거나 한도·인증·서버 오류면 미확인이다. 전체 시험에서 `stream`이 성공하지 않거나, 한도 초과나 자격 없음이 나오면 남은 항목은 호출하지 않는다. 항목 하나만 시험할 때는 `stream`이 성공한 모델인지 먼저 확인한다. 그렇지 않으면 연결 문제를 기능 미지원으로 잘못 읽을 수 있다.

`function-call`은 실제 SearXNG에 연결하지 않고 정해진 결과를 돌려준다. 함수 호출이 오가는지만 본다.

## 연결 방식 비교

| 기준 | Kotlin에서 직접 호출 (추천) | Codex app-server |
| --- | --- | --- |
| 구성 | JDK의 HTTP 클라이언트만 사용 | Codex 실행 파일을 설치하고 자식 프로세스로 관리 |
| 로그인과 토큰 갱신 | 앱이 담당 | 같은 토큰을 쓰면 역시 앱이 담당. 갱신할 때마다 프로세스를 다시 띄움 |
| 요청 제어 | 모델, 지시문, 출력 형식, 도구를 요청마다 지정 | 정해진 RPC 입력만 가능. 임의의 Responses 필드는 못 넣음 |
| 출력 형식 | `text.format`을 직접 시험 | `turn/start`에 `outputSchema`가 있다고 안내됨(원문 확인 필요) |
| 부수 기능 | 필요한 도구만 켬 | 셸 실행 등 코딩 도구가 있어 막는 설정이 따로 필요 |
| 결과 불명 처리 | 요청 1개가 HTTP 호출 1번이라 기존 작업 규칙에 맞추기 쉬움 | 턴 하나가 여러 호출로 나뉠 수 있어 횟수와 결과를 맞추기 어려움 |
| 허용 범위 | 위의 대상 문구를 따름 | app-server 자체 로그인은 상업·호스팅 서비스에 허용된 적이 없고 Sign in with ChatGPT를 쓰라고 안내([문서](https://learn.chatgpt.com/docs/app-server)) |

**추천은 Kotlin 직접 호출이다.** 대본 생성에는 코딩 에이전트가 필요 없고, 호출 횟수와 실패를 기존 작업 규칙으로 다룰 수 있다. 직접 호출에서 웹 검색이나 긴 대본이 막히면 app-server를 다시 검토한다.

두 방식 모두 `store: false`라 응답을 잃으면 나중에 조회할 방법이 없다. 서버에 연결할 때는 자동으로 다시 보내지 않고 `NEEDS_RECONCILIATION`에서 사람이 재실행을 고르게 한다.

## 자동 제작 문서와의 관계

[ADR-026](decisions.md)과 [자동 제작 문서](free-tier-automation.md)는 구독을 운영자가 웹에서 나누는 대화에, API 크레딧을 사람이 없을 때의 조사·대본·검수에 나눠 쓴다. 이 시험은 그 구분을 바꾸지 않는다. 시험이 성공하면 **운영자가 직접 시작한 작업**에 구독을 쓰는 선택지가 하나 늘어난다. 약관 3.1은 명시적으로 허락한 자동 작업도 허용하지만, 거기까지 넓히려면 ADR-026을 바꾸는 결정이 먼저 필요하다.

## 시험에서 확인하지 않는 것

- 5시간 또는 주간 한도의 실제 크기. 문서에 수치가 없다.
- 30일 뒤 refresh token 만료, 홈서버로 인증 파일을 옮기는 절차
- 실제 SearXNG 검색, 영상 화면 속 한글 자막을 읽는 정확도
- 대본의 사실성과 품질. `korean-long`은 길이와 한글 깨짐만 본다.

## OpenAI 문의 초안

**아직 보내지 않았다.** 보낼지는 사용자가 정한다. 공식 창구는 [Help Center](https://help.openai.com)의 채팅이다. [관심 양식](https://openai.com/form/sign-in-with-chatgpt-interest/)은 상업 파트너용이라 이 경우와 맞지 않는다. 계정 이메일이나 토큰은 본문에 적지 않는다.

> **Subject:** Sign in with ChatGPT: plan usage in a private, single-user app
>
> Hello,
>
> I am building a personal tool that drafts Korean video scripts. I am its only user, and I would sign in with my own ChatGPT account. The docs describe ChatGPT plan usage for "open-source and locally hosted apps". My source code is in a private repository, and I do not offer the app to anyone else.
>
> 1. Is a private, single-user app like this eligible for ChatGPT plan usage through Sign in with ChatGPT, or must the source code be public?
> 2. I may later run the app on a home server that I own and that only I can access. Section 3.1 of the Sign in with ChatGPT Terms allows "a remote runtime only that user controls", while Section 1 says stored tokens must be "local" and "not in a remote or managed environment". May I store the tokens on that server?
>
> References:
> https://openai.com/policies/sign-in-with-chatgpt-terms/
> https://developers.openai.com/siwc/token-sharing-open-source
> https://developers.openai.com/siwc/token-sharing-open-source/self-hosted-vms
>
> Thank you.

1번은 비공개 레포의 1인용 앱도 대상인지, 2번은 본인만 접근하는 홈서버에 토큰을 보관해도 되는지 묻는다. 1번의 답이 대상이 아니라는 것이면 본인 PC에서도 쓰지 않는다.
