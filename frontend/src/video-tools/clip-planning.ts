import type { Scene } from '@/api/contents';
import type { VideoToolInfo } from '@/api/video-tools';
import { toolProblem } from './manual-tools';

// 실제 음성이나 모델 정보를 조회하지 않는 비교용 추정치다.
export function readingMs(narration: string) {
  return Array.from(narration.replace(/\s/gu, '')).length * 200;
}

export function clipRange(tool: VideoToolInfo) {
  const { minDurationMs: min, maxDurationMs: max } = tool;
  if (toolProblem(tool) || min === null || max === null) return null;
  if (!Number.isSafeInteger(min) || !Number.isSafeInteger(max) || min <= 0 || max < min) return null;
  return { min, max };
}

// 모델의 실제 고정 길이는 계약에 없다. 빈칸만 상한 예시로 대체한다.
export function modeLengthMs(value: string, range: { min: number; max: number }) {
  if (value === '') return range.max;
  if (!/^\d+(?:\.\d{1,3})?$/.test(value)) return null;
  const ms = Math.round(Number(value) * 1000);
  return Number.isSafeInteger(ms) && ms >= range.min && ms <= range.max ? ms : null;
}

/** 같은 길이의 클립을 만든 뒤 마지막 클립에서 필요한 부분만 남기는 예시. */
export function clipPlan(target: number, clip: number) {
  if (!Number.isSafeInteger(clip) || clip <= 0 || !Number.isSafeInteger(target) || target <= 0) return null;
  const count = Math.ceil(target / clip);
  return { count, last: target - (count - 1) * clip, trim: count * clip - target };
}

// 두 장면 모두 한 클립에 들어가도록 하고, 가능하면 초 단위로 나눈다.
export function sceneSplit(target: number, clip: number, minimum: number) {
  if (target <= clip || target > 2 * clip || target < 2 * minimum) return null;
  const first = Math.max(minimum, target - clip, Math.floor(target / 2000) * 1000);
  return [first, target - first];
}

// #150의 시각 설명 검사에 맞춘다. 초안에 넣은 화면비와 해상도, 줄바꿈만 추가로 허용한다.
export function safePrompt(value: string) {
  const text = value.replaceAll('9:16', '세로').replaceAll('720×1280', '세로').replaceAll('\n', ' ');
  return !!text.trim() && /^[가-힣a-zA-Z0-9 ·,.!?()'-]+$/.test(text) &&
    !/\.(?=\S)|[a-z0-9-]{24}|localhost|bearer|password|secret|token|api[ -]?key|sk-|토큰|비밀번호/i.test(text);
}

export function promptDrafts(scene: Scene, text: string) {
  const visual = scene.imagePrompt || scene.videoPrompt;
  const subject = visual && safePrompt(visual) ? visual : '';
  return {
    image: subject ? `세로 9:16 시작 이미지. ${subject}\n주요 대상과 배경이 구분되도록 구도를 잡는다. 글자와 로고 없이 하단 자막 공간을 비운다.` : '',
    motion: text ? `제공한 이미지를 시작 프레임으로 사용한다. 대상의 형태와 색을 유지하고 움직임을 자연스럽게 이어간다. 장면의 동작에 맞춰 카메라 움직임을 일관되게 유지한다.\n${text}` : '',
    direct: text,
  };
}
