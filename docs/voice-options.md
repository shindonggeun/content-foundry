# 무료 한국어 음성 후보

2026-12-25에 공식 문서를 확인한 결과다. 가격과 한도는 바뀔 수 있으므로 계정을 연결하기 전에 링크에서 다시 확인한다. 실제 음질은 아직 들어 보지 않았다.

## 결론

| 상태 | 후보 | 이유 |
| --- | --- | --- |
| **채택** | Google Cloud Chirp 3 HD | 월 100만 자 무료, 한국어 지원, 서버에서 무인으로 호출 가능 |
| 서버 확장 뒤 | Qwen3-TTS (홈서버) | Apache-2.0, 한국어 전용 음색 포함. 외부 한도가 없지만 홈서버 속도는 미측정 |
| 목소리 시험용 | ElevenLabs 공식 MCP | 사용자가 직접 만들어 비교. 자동 제작에서는 부르지 않음 |
| 예비 후보 | Gemini 3.8 Flash TTS 무료 등급 | 감정과 말투를 지시할 수 있음. 하루 한도가 문서에 없어 계정 화면에서 확인해야 함 |

채널의 음성 방식(`voiceSource`)이 앱이 만드는 음성일 때 쓸 후보다. `SCENE_VIDEO`를 골랐거나 음성 방식과 음색을 모두 고르지 않은 채널은 가져온 장면 영상의 목소리를 쓰며 음성 API가 필요 없다([ADR-080](decisions.md)). 이때 Muse 프롬프트에는 장면의 내레이션이 들어가고, 받은 영상은 운영자가 듣고 확인해야 완성본에 쓴다([계약](contracts.md#장면-영상-연결)).

**ElevenLabs와 Typecast의 MCP는 무료로 쓸 수 있지만 수익을 내는 유튜브 영상에는 쓰지 않는다.** MCP는 호출 방법일 뿐이고 상업 이용 조건은 요금제가 정한다.

## 필요한 양

45초 쇼츠의 내레이션을 400자로 잡으면(기준 명세의 가정) 월 30편을 두 번씩 만들어도 24,000자다. Chirp 3 HD 무료 한도의 약 2.4%다.

## API 무료 한도

| 서비스 | 무료 한도 | 한국어 | 수익 영상에 사용 | 주의할 점 |
| --- | --- | --- | --- | --- |
| [Chirp 3 HD](https://cloud.google.com/text-to-speech/pricing) | 월 100만 자, 이후 100만 자당 $30 | [지원](https://docs.cloud.google.com/text-to-speech/docs/chirp3-hd) | 읽은 문서에 금지 문구 없음. 연결 전 약관 확인 | 결제 계정이 필요하고 넘으면 자동 청구. 단어별 시간 정보는 문서에 없음 |
| [Gemini 3.8 Flash TTS, Flash-Lite TTS](https://aistudio.google.com/docs/pricing) | 입력과 출력 무료. 요청 한도는 [계정 화면](https://aistudio.google.com/rate-limit)에서만 확인 | [지원](https://aistudio.google.com/docs/speech-generation) | 읽은 약관에 금지 문구 없음 | [무료 등급의 입력과 결과는 Google 제품 개선에 쓰임](https://aistudio.google.com/docs/terms) |
| [Azure Speech F0](https://azure.microsoft.com/en-us/pricing/details/cognitive-services/speech-services/) | 월 50만 자 | 미확인 | 미확인 | 새 계정이 필요 |
| [Amazon Polly](https://aws.amazon.com/polly/pricing/) | Neural 월 100만 자, 첫 12개월만 | 미확인 | 미확인 | 기간이 끝나면 유료 |
| [ElevenLabs Free](https://elevenlabs.io/pricing) | 월 1만 크레딧, 약 1만 자 | 90개 이상 언어 지원. 한국어 표기는 미확인 | **불가.** [약관](https://elevenlabs.io/terms-of-use)이 무료 사용자를 비상업 이용으로 제한. 상업 라이선스는 Starter(월 $6)부터 표시됨 | API와 MCP 모두 요금제 조건을 따름 |
| [Typecast API Free](https://typecast.ai/pricing/api/) | 월 1만 5천 크레딧, 1자당 1크레딧 | 지원 | **불가.** 상업 이용 금지와 출처 표시를 명시 | 유료는 월 $15부터 |
| ChatGPT 음성 | 구독에 포함 | 미확인 | **불가.** [비상업용으로만 허용](https://openai.com/policies/service-terms/) | 음성 파일 제작용이 아님 |
| OpenAI TTS API | Pro의 API 크레딧 적용 여부 미확인 | 지원 | API 약관 적용. AI 음성 고지 필요 | [`tts-1`, `tts-1-hd`, `gpt-4o-mini-tts`는 2027-01-06 종료](https://developers.openai.com/api/docs/guides/text-to-speech) |

확인하지 못한 서비스: Supertone API(주소가 404), NAVER CLOVA.

## MCP

| MCP | 할 수 있는 일 | 판단 |
| --- | --- | --- |
| [ElevenLabs 공식 MCP](https://elevenlabs.io/docs/agents-platform/operate/hosted-mcp) | 음성을 만들고 짧은 시간만 유효한 링크로 받음. OAuth 로그인 | 목소리 시험에 채택. 무료 결과는 공개 불가로 저장하고 영상에 쓰지 않음. 기존 로컬 MCP 저장소는 2026-08-20 보관 처리됨 |
| [Typecast 공식 MCP](https://typecast.ai/docs/integrations/mcp-server) | 음색 검색과 추천, 음성 생성. API 키 필요 | 목소리 시험용. 무료 결과는 영상에 쓰지 않음 |
| [free-elevenlabs](https://github.com/free-elevenlabs/free-elevenlabs) | Google, Azure 무료 한도와 로컬 음성을 묶은 비공식 도구. ElevenLabs와 무관 | 코드를 검토하지 않아 채택하지 않음. 비공식 Edge TTS 경로가 섞여 있음 |

MCP는 Claude나 Codex와 대화하면서 쓰는 도구다. 사람이 없을 때도 돌아야 하는 자동 제작에서는 서버가 음성 API를 직접 부른다. 그래야 사용량 예약, 중복 방지, 결과 저장을 다른 작업과 같은 방식으로 처리할 수 있다. 대화 중에도 음성을 만들고 싶으면 이 서버의 음성 기능을 MCP로 감싸서 제공한다. 그러면 MCP로 만든 음성도 같은 한도 안에서 관리된다.

## 홈서버에서 돌리는 모델

| 모델 | 라이선스 | 한국어 | 확인한 특징 |
| --- | --- | --- | --- |
| [Qwen3-TTS](https://github.com/QwenLM/Qwen3-TTS) 0.6B, 1.7B | Apache-2.0 | 지원. 한국어 음색 `Sohee` | 가장 먼저 시험할 후보. 그래픽카드가 없으면 느릴 수 있음 |
| [MeloTTS-Korean](https://huggingface.co/myshell-ai/MeloTTS-Korean) | MIT | 전용 모델 | 제작자는 CPU 실시간 처리를 안내. 코드 갱신은 2024-12가 마지막 |
| [Chatterbox Multilingual](https://github.com/resemble-ai/chatterbox) | MIT | 지원 | 모든 결과에 들리지 않는 워터마크가 들어감. 제작사 지원은 끝남 |
| [Supertonic 3](https://huggingface.co/supertone-oss-archive/supertonic-3) | 가중치 OpenRAIL | 지원 | 지원이 끝나고 보관 처리됨. 사용 제한 조항을 읽어야 함 |

기존 목소리를 복제하는 기능은 쓰지 않는다. 필요해지면 목소리 주인의 동의를 기록하는 방법부터 정한다.

## 자막 시간 맞추기

Chirp 3 HD 문서에는 단어별 시간 정보가 없다. 자막 한 줄마다 음성을 따로 만들고 파일 길이를 재서 자막 시간을 정한다. 음성 인식을 거치지 않으므로 승인한 자막 문구가 바뀌지 않는다. 줄 사이가 어색하면 문장 단위로 묶어 다시 시험한다.

## 고르기 전에 할 시험

1. 같은 한국어 대본 3개(IT 약어, 숫자와 단위, 30~60초 이야기)를 Chirp 3 HD의 음색별로 만들고, 필요하면 ElevenLabs 음성과 비교한다.
2. 이름을 가리고 들으며 발음, 자연스러움, 끊김을 비교한다.
3. 서버를 확장하면 Qwen3-TTS로 45초 음성을 만드는 시간과 메모리를 잰다.
4. 채널마다 음색 하나를 정한다. 한도가 끝나도 영상 중간에 다른 목소리로 바꾸지 않고 멈춘다.

1번과 2번의 이름 가리기와 청취표는 [음성 청취 시험](speech-listening-test.md) 도구로 만든다.

Chirp 3 HD 시험에는 운영자의 Google Cloud 계정과 결제 설정이, ElevenLabs 시험에는 계정 로그인이 필요하다.
