# Google Chirp 3 HD 음성 어댑터의 가짜 서버 검증

#51의 첫 단계는 읽는 문구 한 구간을 음성 파일 하나로 받는 `ProviderPort` 어댑터다.
`GoogleChirpProvider`에는 Spring 등록, 운영 전송 구현, 주소, 키, 계정, 가격 설정이 없다.
`SpeechTransport`의 유일한 구현은 테스트의 `FakeSpeechServer`이고, 실제 Google API는 부르지 않았다.
기본 공급사인 `FakeProvider`도 `fake-ko` 음색으로 무음 WAV를 만들고, 읽는 문구를 같은 규칙(`requireReadable`)으로 거른다.
어댑터는 응답의 WAV를 speech의 `readWav`로 확인하므로 speech에 두었고, 그래서 speech가 provider의 포트를 참조한다.

## 요청과 응답

2026-12-31에 [text.synthesize](https://docs.cloud.google.com/text-to-speech/docs/reference/rest/v1/text/synthesize),
[Chirp 3 HD](https://docs.cloud.google.com/text-to-speech/docs/chirp3-hd),
[한도](https://docs.cloud.google.com/text-to-speech/quotas) 문서를 확인했다.

```text
POST /v1/text:synthesize
{"input":{"text":"읽는 문구"},"voice":{"languageCode":"ko-KR","name":"ko-KR-Chirp3-HD-Kore"},"audioConfig":{"audioEncoding":"LINEAR16"}}

{"audioContent":"<WAV 머리말이 있는 음성의 base64>"}
```

- 읽는 문구만 보낸다. 화면 문구, SSML, 속도 조절은 보내지 않는다.
- 음색은 문서의 30개이고 우리 ID는 `chirp3-hd-<소문자 이름>`이다. 모르는 음색을 다른 음색으로 대신하지 않는다. 듣고 고르기 전이라 채널 설정의 `VOICE_IDS`에는 아직 없다.
- 문구는 1~1000자이고 글자나 숫자가 있어야 한다. UTF-8로 최대 4,000바이트라 요청당 5,000바이트 한도 안이다.
- 과금 단위는 공백과 줄바꿈을 포함한 글자 수다. `speechCharacters`로 세며 예산 미리보기(`GenerationPlanPreview`)와 같은 규칙이다.
- 음성은 PCM 16비트 모노 WAV만 받는다. 길이는 `readWav`가 프레임 수로 재서 올림한다.
- 영수증의 사용량은 보낸 글자 수다. 무료 한도 안이었는지는 응답에 없으므로 현금은 0이 아니라 비워 둔다.

## 오류 분류

| 관찰 | 어댑터 결과 | `ProviderCalls`의 다음 행동 |
| --- | --- | --- |
| 모르는 음색, 1000자 초과, 기호뿐인 문구 | `IllegalArgumentException` | 예약하지 않고 보내지 않는다. 분류하지 않은 예외라 작업은 대조 상태가 되므로 처리기가 먼저 걸러야 한다 |
| 400, 401, 403, 422, 429 | `ProviderRejectedException`. 429의 `Retry-After`는 초 단위만 전달 | 예약을 풀고 작업을 재시도 대기로 둔다 |
| 5xx와 그 밖의 상태, 시간 초과, 연결 끊김, 인터럽트 | `ProviderResponseLostException` | 예약을 유지하고 대조로 넘긴다 |
| 200이지만 JSON, base64, WAV가 깨졌거나 32MiB를 넘음 | `ProviderResponseLostException` | 위와 같다. 값은 치렀을 수 있다 |
| 같은 요청 키로 다시 제출 | `DuplicateSpeechSubmitException` | 보내지 않는다 |

예외에는 요청 키만 남는다. 문구, 응답 본문, 원인 예외를 넣지 않는다.

## 결과 보관

공급사는 접수 번호도 조회 API도 주지 않는다. 참조는 요청 키의 해시로 만들고, 음성은 어댑터의 메모리에만 둔다. 합이 32MiB를 넘으면 오래된 것부터 버리고, 방금 받은 것은 크기와 상관없이 남긴다.
재시작했거나 오래돼 버린 결과를 조회하면 `UnknownProviderRequestException`이나 null이 나온다. 그 뒤는 요청의 상태에 따라 다르다.

- **정산 전**: `ProviderCalls`는 다시 사지 않는다. 작업은 `NEEDS_RECONCILIATION`이 되고 사람이 대조한다.
- **정산 뒤**: 작업이 다시 실행되면 `ProviderCalls.execute`가 `replaces`로 새로 예약하고 **다시 산다**. 정산한 뒤 파일을 저장하기 전에 재시작했거나, 다른 worker 프로세스가 이어받았거나, 사람이 결과 불명을 정산으로 닫고 다시 실행하면 글자 수가 두 번 든다.

## 실제 연결 전 남은 조건

1. [줄 음성 생성](speech-narration.md#줄-음성-생성)을 부르는 작업 종류를 등록하고 worker에 저장소를 연결한다. 저장 순서와 멈춘 지점마다의 동작은 정해져 있다. 결과가 이 어댑터의 메모리에만 있어, 정산 뒤 파일을 저장하기 전에 프로세스가 재시작되면 다시 낼 때 한 번 더 산다.
2. 음색 30개 중 채널에 쓸 것을 사람이 듣고 골라 `VOICE_IDS`에 등록한다([고르기 전에 할 시험](voice-options.md#고르기-전에-할-시험)).
3. 운영 전송을 구현한다. 인증, 요청 시작부터 본문 끝까지의 제한 시간(응답 머리말을 기다리는 시간이 곧 생성 시간이다), 재전송 금지, 리디렉션 금지, 본문 크기 제한이 필요하다.
4. 실제 응답의 WAV 머리말을 확인한다. 청크 크기가 실제와 다르거나 홀수 크기 청크에 채움 바이트가 없으면 `readWav`가 거절해 값을 치른 요청이 대조로 넘어간다.
5. 월 한도와 가격 행(모델 `chirp3-hd`, 기능 `SPEECH`, 단위 `CHARACTERS`)을 등록하고, 거절된 요청의 과금 여부와 이모지를 포함한 과금 글자 수를 청구 내역에서 확인한다. 응답에 사용량이 없어 원장이 실제 청구와의 차이를 스스로 찾지 못한다. 막는 것은 앱 상한과 잔량 관측뿐이다.
6. 400, 401, 403처럼 다시 보내도 같은 거절을 작업이 재시도하지 않게 할지 정한다. 지금은 `ProviderCalls`가 모든 거절을 재시도로 본다. [OpenAI 이미지 어댑터](openai-image-adapter.md)와 같은 규칙으로 맞춘다.
7. 약관과 비용을 다시 확인하고 운영자의 승인을 받는다.

## 검증

```sh
cd backend
./gradlew :apps:api:test --tests 'foundry.domainlayer.speech.*' --tests '*FakeProviderTest' --tests '*ProviderCallsPostgresTest' --tests '*ArchitectureTest'
```

`ProviderCallsPostgresTest`는 Docker가 필요하고, 가짜 공급사로 음성의 예약과 정산, 한도 초과를, 이 어댑터와 가짜 서버로 정산 전 재시작을 확인한다.
