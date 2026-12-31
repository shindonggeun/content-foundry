# 줄 음성과 발음 사전 저장

#51의 저장 단계다([ADR-073](decisions.md)). **아직 음성을 만들거나 트랙을 계획하는 코드는 없다.** V32의 테이블과 제약, 그리고 [발음 사전](speech-pronunciation.md)을 버전으로 읽고 쓰는 서버 내부용 서비스까지만 있다. `narration_*` 세 테이블에 쓰는 코드는 다음 PR에서 온다.

## 테이블

| 테이블 | 한 행 | 쓰는 코드 |
| --- | --- | --- |
| `pronunciation_dictionaries` | 채널의 발음 사전 한 버전. 항목 전체를 담는다 | `PronunciationDictionaryService` |
| `narration_lines` | 한 번 만든 줄 음성. 파일, 길이, 글자 수, 상업 이용 판정 | 없음 |
| `narration_tracks` | 대본 승인 하나와 음색, 사전 버전으로 고정한 줄 계획 | 없음 |
| `narration_track_lines` | 계획의 한 줄. 화면 문구, 승인한 읽기 원문, 사전을 적용해 읽을 문구 | 없음 |

네 테이블 모두 추가만 한다. 수정, 삭제, TRUNCATE는 거절한다.

## line_key

트랙은 음성을 만들기 전에 저장하는 계획이라 그때는 줄 음성의 행이 없다. 그래서 트랙 줄은 FK 대신 `line_key`로 줄 음성을 찾는다.

```text
stableHash('narration-line-v1', provider, model, source_mode, commercial_use, voice_id, spoken_text)
```

- 같은 채널에서 키가 같으면 같은 음성이다. 이미 저장된 줄이 있으면 다른 revision도 다시 쓰고 새로 사지 않는다.
- `commercial_use`는 음색과 요금제로 판정한 값이다. 요금제를 올려도 무료로 만든 음성은 상업 불가로 남고, 키가 달라 새로 만든다.
- 화면 문구, 승인, 사전 버전은 키에 없다. 읽는 문구가 같으면 음성도 같다. DB는 키의 형식만 보고 계산은 쓰는 코드가 맡는다. 줄은 고칠 수 없어 키와 내용이 어긋나면 그 문장은 계속 틀린 음성을 쓴다. 그래서 키는 저장할 값에서만 계산하고, 계획한 뒤 공급사, 모델, 판정이 바뀌어 트랙 줄의 키와 다르면 공급사에 보내지 않고 다시 계획하게 한다.

## 제약이 막는 실패

| 제약 | 막는 실패 |
| --- | --- |
| `narration_lines_key` | 같은 줄을 두 번 저장. 경쟁에서 진 쪽은 먼저 저장된 행을 읽는다 |
| `narration_lines_asset_key`, `narration_lines_asset_fk` | 한 파일을 두 줄이 쓰거나 다른 채널의 파일을 연결 |
| `narration_lines_asset_is_speech` | 준비되지 않았거나 WAV가 아닌 파일, 길이나 만든 방식이 다른 파일, 공개 불가로 표시하지 않은 파일에 상업 불가 줄을 연결 |
| `narration_lines_mock_not_commercial` | 가짜 음성을 상업 이용 가능으로 기록 |
| `narration_lines_character_count` | 읽는 문구와 글자 수 기록의 불일치. 코드 포인트로 세어 이모지도 앱과 같다 |
| `narration_tracks_approval_fk` | 다른 revision이나 채널의 승인에 묶인 트랙 |
| `narration_tracks_follow_approval` | 반려한 결정, 음색 없이 한 승인, 승인과 다른 음색으로 만든 트랙 |
| `narration_tracks_dictionary_fk` | 없는 버전이나 다른 채널의 사전 |
| `narration_tracks_input_key` | 같은 계획을 두 번 저장 |
| `narration_track_lines_fit_track`, `narration_track_lines_scene_fk` | 다른 revision이나 채널의 장면, 줄 수를 넘는 번호 |
| `narration_tracks_lines_complete` | 커밋할 때 줄이 빠졌거나 줄 없는 장면이 있는 트랙 |
| `quota_pools_characters_cap` (V33) | SQL로 넣는 첫 행과 정책 변경, 다음 기간 행이 500,000자를 넘는 것. 날마다 새로 차는 하루 단위 글자 수 한도 |

- 커밋된 트랙은 1부터 `line_count`까지 모두 차 있다. 나중에 줄을 더하면 그 번호는 기본 키가, 더 큰 번호는 `fit_track`이, 0 이하는 CHECK가 거절한다.
- 트리거는 다른 채널의 파일, 승인, 장면을 없는 것과 같은 말로 거절한다.
- 파일의 권리와 길이는 줄을 저장할 때만 본다. 저장한 뒤 그 파일을 음원으로 등록해 권리를 확인하면 상업 불가 줄의 파일도 `CLEARED`가 될 수 있다. 상업 이용은 `commercial_use`와 그때의 권리를 함께 봐야 한다. 최종 영상 승인은 `commercial_use = true`와 `CLEARED`를 모두 요구한다.
- 줄 순서가 장면 순서와 같은지는 DB가 보지 않는다. 트랙을 만드는 코드가 지킨다.

## 무효와 재사용

줄 음성과 트랙은 지우지 않는다. 트랙이 지금도 유효한지는 저장하지 않으며, 음성을 만들기 직전과 시간을 맞출 때 유효한 승인인지 다시 확인해야 한다.

| 변화 | 대본 승인 | 트랙 | 줄 음성 |
| --- | --- | --- | --- |
| 읽는 문구를 고친 새 revision | 새로 필요 | 새 트랙 | 바뀐 줄만 새로 만든다 |
| 화면 문구만 고친 새 revision | 새로 필요 | 새 트랙 | 읽는 단위가 그대로면 모두 다시 쓴다. 자막 줄 수가 바뀌어 읽는 단위가 달라지면 그 장면은 새로 만든다 |
| 같은 revision을 다시 승인 | 앞 승인은 무효 | 새 트랙. `input_hash`에 승인 ID가 있다 | 모두 다시 쓴다 |
| 사전의 새 버전 | 그대로 | 다시 계획할 때 읽는 문구가 하나라도 바뀌면 새 트랙이다. 하나도 바뀌지 않으면 `input_hash`가 같아 옛 버전을 적은 기존 트랙을 그대로 쓴다 | 읽는 문구가 바뀐 줄만 새로 만든다 |
| 음색 변경 | 다시 승인해야 반영된다 | 새 트랙 | 모두 새로 만든다 |
| 공급사, 모델, 요금제 판정 변경 | 그대로 | 새 트랙 | 모두 새로 만든다 |

- 지금 API로는 승인된 revision을 다시 승인할 수 없고, 글자가 같으면 새 revision도 생기지 않는다. 음색 없이 승인했거나 승인한 뒤 음색을 바꾸면 대본 글자를 고쳐 새로 승인받아야 음성을 만들 수 있다. 음색을 정한 뒤 승인한다.
- 같은 문장을 같은 음색으로 다시 녹음하는 길은 없다. 필요해지면 `line_key` 계산에 몇 번째 녹음인지를 더한다.

## 적용과 되돌리기

1. V31 다음에 V32, V33을 차례로 적용한다. V32는 새 테이블뿐이라 이전 앱에 영향이 없다.
2. V33은 500,000을 넘거나 하루 단위인 `CHARACTERS` 한도가 있으면 이유를 알리고 멈춘다. V32는 적용된 채로 남고 새 앱은 뜨지 않는다. 배포 전에 아래 조회로 먼저 확인한다.

   ```sql
   SELECT id, period_key, period_unit, app_limit FROM quota_pools
   WHERE unit = 'CHARACTERS' AND (app_limit > 500000 OR period_unit = 'DAY');
   ```

   이미 멈췄다면 직전 이미지를 다시 배포해 서비스를 살린 뒤 정리한다. 지금 기간의 한도는 정책 변경 API로 낮춘다. 지난 기간의 행은 정책 변경이 받지 않으므로 SQL로 낮춘다.

   ```sql
   UPDATE quota_pools SET app_limit = 500000, alerted_percent = 0, version = version + 1
   WHERE unit = 'CHARACTERS' AND app_limit > 500000;
   ```

   하루 단위 행은 기간 규칙을 고칠 수 없다. 예약과 관측이 없으면 지우고 `MONTH`로 다시 넣는다. 쓴 기록이 있으면 지우지 말고 새 migration을 정한 뒤 진행한다. 지금까지 글자 수 한도를 등록하는 절차는 없었다.
3. 정리한 뒤 새 이미지를 다시 배포한다. 배포 도중 이전 앱에 500,000을 넘는 정책 변경을 보내면 422가 아니라 500이다. 값은 바뀌지 않는다.
4. 되돌릴 때는 이전 이미지만 배포하고 테이블과 제약은 남긴다. 상한을 올리거나 없애려면 새 migration을 더한다.

## 후속

- 읽는 문구는 1,000자까지인데 줄 음성은 60초까지다. 가짜 음성은 599자부터 넘는다. 공급사에 보내기 전에 예상 길이로 거절하고, 만든 결과가 60초를 넘으면 정산한 뒤 저장하지 못하므로 다시 사지 않게 멈춘다.
- `line_key`가 문구와 맞는지는 DB가 보지 않는다. 줄 음성을 찾는 코드는 `voice_id`와 `spoken_text`도 같은지 확인한다.
- 같은 `line_key`를 두 작업이 동시에 만들면 저장은 하나지만 구매는 둘이 될 수 있다. 작업은 서로 다른 `line_key`마다 하나만 만든다. 파일 ID는 채널과 `line_key`로 정하고, 파일 행이나 줄이 이미 있으면 롤백한 뒤 먼저 저장된 줄을 읽는다. 줄의 INSERT 트리거가 `ON CONFLICT`보다 먼저 돌아 준비된 파일 행이 없으면 오류로 끝나기 때문이다.
- 줄 음성 파일은 음원 등록에서 뺀다. 음색 없이 승인하려 할 때 막거나 알리는 것과, 승인한 뒤 음색만 바꿔 다시 승인하는 길은 콘텐츠 승인 쪽에서 정한다.
- 장면을 줄로 나누고 트랙을 저장하는 계획, 줄마다 음성을 만드는 작업, 실제 길이로 자막 시간을 맞추는 단계.
- 사전 조회·편집 API. 지금 서비스는 채널 권한과 감사 기록을 다루지 않으므로 HTTP에 바로 연결하지 않는다.
- 줄 음성을 쓰기 시작하는 PR에서 [파일 사용처 조회](asset-retention-preflight.md)에 `narration_lines`를 더한다. 지금은 이 연결을 사용처로 세지 않는다.

## 검증 (`backend`에서, Docker 필요)

```sh
./gradlew :apps:api:test --tests 'foundry.domainlayer.speech.*' --tests 'foundry.PostgresMigrationTest' --tests '*Budget*'
```
