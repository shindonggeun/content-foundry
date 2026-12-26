# ChatGPT 연결

운영자의 ChatGPT 구독을 앱에서 쓰기 위한 로그인과 토큰 관리다([#34](https://github.com/shindonggeun/content-foundry/issues/34), [ADR-038](decisions.md)). 상태와 API 규칙은 [계약 문서](contracts.md#chatgpt-연결)에 있다.

**실제 계정으로는 아직 실행하지 않았다.** 가짜 인증 서버로만 시험했다. 실제로 연결하기 전에 운영자가 레포 공개 여부를 정하고, [구독 연결 시험](chatgpt-plan-spike.md)의 결과를 먼저 확인한다.

## 명령

API와 같은 jar에서 실행하고, API와 같은 DB 접속 정보를 쓴다. API를 한 번 띄워 migration이 끝난 뒤에 실행한다.

```bash
java -jar api.jar chatgpt login --login-id <관리자 로그인 ID>
java -jar api.jar chatgpt status
java -jar api.jar chatgpt logout --login-id <관리자 로그인 ID>
```

- 로그인한 관리자가 연결의 주인이 된다. 다른 사용자의 요청에는 이 연결을 쓰지 않는다.
- 화면에 나온 주소를 브라우저에서 열고 5분 안에 로그인한다. 주소에는 토큰이 없다.
- 이미 연결돼 있으면 먼저 `logout`을 실행한다. 재로그인이 필요한 상태에서는 바로 `login`하면 된다.
- 종료 코드는 0 성공, 1 실패, 2 잘못된 인자, 3 CI에서 실행이다.

## 토큰 폴더

`CHATGPT_TOKEN_DIR`에 절대 경로를 적는다. 비우면 Linux와 macOS는 `~/.config/content-foundry/chatgpt`, Windows는 `%LOCALAPPDATA%\content-foundry\chatgpt`를 쓴다. Git 저장소 안의 경로는 거절한다.

- 폴더와 파일은 앱을 실행한 사용자만 읽는다. 암호화하지 않으므로 백업하거나 다른 곳에 복사하지 않는다.
- API, worker, 명령은 **같은 서버의 같은 로컬 폴더를 같은 OS 사용자로** 써야 한다. 파일 잠금으로 갱신을 하나로 묶기 때문이다. 네트워크 파일시스템에는 두지 않는다.
- trading-desk의 토큰 파일을 복사하거나 함께 쓰지 않는다. 앱마다 따로 로그인한다.

## 홈서버에서 로그인

콜백은 홈서버의 `127.0.0.1`로만 받는다. PC에서 SSH 터널을 연다.

```bash
# PC: PC의 1455를 홈서버의 1455로 연결
ssh -L 1455:127.0.0.1:1455 <홈서버>
# 홈서버: 포트를 고정해서 로그인
java -jar api.jar chatgpt login --login-id <관리자 로그인 ID> --port 1455
```

출력된 주소를 PC 브라우저에서 연다. `--port`를 적으면 그 포트가 사용 중일 때 다른 포트로 바꾸지 않고 멈춘다.

컨테이너에서 실행하면 콜백이 컨테이너 안의 `127.0.0.1`에만 열려 `-p 127.0.0.1:1455:1455`로는 닿지 않는다. 로그인하는 일회용 컨테이너만 `--network host`로 띄우고, API와 worker가 쓰는 전용 볼륨과 사용자를 똑같이 지정한다. 앱 이미지가 아직 없어 이 절차는 시험하지 않았다.

## 다시 로그인해야 하는 경우

| 상황 | 앱의 동작 |
| --- | --- |
| 갱신 요청의 응답을 받지 못함, 갱신 중 프로세스가 죽음, 응답을 해석할 수 없음 | 토큰이 이미 바뀌었을 수 있어 다시 보내지 않고 `RELOGIN_REQUIRED` |
| 토큰이 폐기·만료됨, 플랜 권한이 빠짐 | `RELOGIN_REQUIRED` |
| 인증 서버에 연결하지 못함, 5xx나 429 같은 오류 응답 | 토큰을 유지하고 1분 뒤의 요청부터 다시 시도. 그동안 access token이 남아 있으면 그대로 사용 |

DB만 복원했다면 파일의 연결과 어긋나 토큰을 쓰지 않는다. `logout` 뒤 `login`으로 다시 연결한다.

## 연결을 끊을 때

`logout`이나 관리 API로 해제한다. 원격 해지를 확인하지 못했다고 나오면 ChatGPT 설정에서 앱 연결을 직접 끊는다. OpenAI가 홈서버 보관을 허용하지 않는다고 답하면 해제한 뒤 토큰 폴더를 지우고 PC에서만 실행한다.
