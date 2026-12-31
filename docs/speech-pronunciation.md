# 발음 사전으로 가짜 음성 길이 계산하기

[자막 시간 미리보기](speech-caption-timing.md)에 채널별로 준비한 발음 사전을 전달할 수 있다. 호출자는 승인된 자막과 읽기 원문을 구분해 넘긴다. 이 모듈은 승인 상태를 조회하거나 바꾸지 않는다.

```kotlin
val timing = SpeechTiming(FakeSpeech())
val script = listOf(
    SpeechSegment(1, "API"),
    SpeechSegment(2, "메시지 처리", spokenText = "Kafka"),
)
val dictionary = PronunciationDictionary(mapOf("API" to "에이피아이", "Kafka" to "카프카"))
val cues = timing.preview(script, CaptionTarget(1200), dictionary = dictionary)
```

| 승인 자막 | 읽기 원문 | 음성 포트에 전달한 문구 | 표시 구간(ms) |
| --- | --- | --- | --- |
| API | API | 에이피아이 | [0, 700) |
| 메시지 처리 | Kafka | 카프카 | [700, 1200) |

## 자막과 읽기 원문

- `displayText`의 공백, 줄바꿈, 기호를 그대로 자막에 쓴다. `spokenText`를 생략하면 생성 시점의 표시 문구가 읽기 원문이 된다. 자막만 고칠 때 `copy(displayText = ...)`는 기존 읽기 원문을 유지한다.
- `preview`에는 매번 치환 전 구간을 전달한다. 사전을 생략하면 기존 읽기 원문을 그대로 사용한다. `dictionary.applyTo(segment)`로 원본을 바꾸지 않고 치환 결과를 따로 확인할 수 있다.
- 호출자가 같은 채널·대본·음색에서만 `SpeechTiming`을 순차 사용한다. 사전은 생성 시 입력 맵을 복사한다. 사전을 편집하려면 새 사전을 전달한다.

## 치환 규칙

1. 대소문자를 구별해 앞에서부터 일치하는 가장 긴 표기를 고른다. 정규식을 해석하지 않으며 치환 결과를 다시 치환하지 않는다.
2. 영문자·숫자·밑줄로 이어지는 ASCII 식별자를 쪼개지 않는다. `API는`은 `에이피아이는`으로 읽고 `OpenAPI`, `API2`, `API_KEY`는 유지한다. 붙여 쓴 단위는 `10GB`처럼 전체 표기를 등록한다. 숫자와 단위의 뜻은 사전 작성자가 확인한다.
3. 표기와 발음은 각각 NFC 한 줄 1~1,000 코드 포인트다. 공백뿐인 값과 제어 문자는 거절한다. 치환 후 각 구간의 읽는 문구도 기존 1,000자 제한을 만족해야 한다. 모든 구간을 검사한 뒤 음성 포트를 호출한다.

## 다시 계산하는 범위

같은 미리보기 또는 직전 성공한 미리보기와 최종 발음이 같으면 길이를 재사용한다. 예시에서 `API`의 발음만 `에이피`로 바꾸면 첫 구간 길이만 다시 요청한다. 두 번째 구간의 길이는 500ms로 같지만 시작 시각은 700ms에서 500ms로 이동한다. 영상 길이 초과 등으로 미리보기가 실패하면 직전 성공 기록을 유지한다.

## 저장

사전은 채널마다 버전으로 저장한다. `PronunciationDictionaryService`가 위 규칙을 통과한 항목만 최대 500개까지 받고, 읽을 때도 같은 `PronunciationDictionary`로 돌려준다. 같은 표기가 두 번 있으면 거절한다. 저장할 때는 고치기 전에 읽은 버전을 함께 넘기며(없으면 0) 그 사이 다른 저장이 끝났으면 `VersionConflictException`이다. 테이블은 [내레이션 저장](speech-narration.md)에 있다.

미리보기는 여전히 메모리에서 가짜 음성의 길이만 계산하며 저장한 사전을 스스로 읽지 않는다. 저장한 사전은 [줄 계획](speech-narration.md#줄-계획)이 승인한 대본에 적용한다. 사전 조회·편집 API와 권한·감사, 실제 음성 합성과 렌더 연결은 후속이다.
