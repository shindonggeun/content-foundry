import type { Scene } from '@/api/contents';
import type { VideoToolInfo } from '@/api/video-tools';
import type { LinkedOutline } from '@/prompts/outline-handoff';
import { toolProblem } from './manual-tools';

/** 장면 설명은 한 줄로 저장한다. 서버가 줄바꿈을 받지 않는다. */
export const oneLine = (text: string) => text.normalize().replace(/\s+/gu, ' ').trim();

const MAX = 2000;
/** 장면마다 붙일 공통 지침의 길이. 장면 지시를 적을 자리를 남긴다. */
const COMMON_MAX = 1000;

const visible = (char: string) => /[\p{C}\p{M}\p{Z}\p{Default_Ignorable_Code_Point}]/u.test(char)
  ? `보이지 않는 글자(U+${char.codePointAt(0)!.toString(16).toUpperCase().padStart(4, '0')})` : char;

/** 서버(SceneTool 의 safeVisual, sensitive, FENCE)가 프롬프트를 만들지 않는 이유. 규칙을 바꾸면 함께 고친다. */
export function descriptionProblems(text: string): string[] {
  const value = oneLine(text);
  const problems: string[] = [];
  const blocked = [...new Set(value.replace(/[가-힣a-zA-Z0-9 ,.!?()'-]/g, ''))].map(visible);
  if (blocked.length) problems.push(`쓸 수 없는 글자가 있습니다: ${blocked.join(' ')} (한글, 영문, 숫자와 , . ! ? ( ) ' - 만 됩니다)`);
  if (/\.(?=\S)/.test(value)) problems.push('마침표 뒤를 띄우지 않으면 주소로 봅니다. 소수점, 확장자와 말줄임표는 풀어 쓰세요.');
  const secret = /[a-z0-9-]{24}|localhost|bearer|password|secret|token|api[ -]?key|sk-|토큰|비밀번호/i.exec(value);
  if (secret) problems.push(`주소나 인증 정보로 보이는 글이 있습니다: ${secret[0]}`);
  if (value.includes('---')) problems.push('--- 는 내레이션을 나누는 표시라 쓸 수 없습니다.');
  if ([...value].length > MAX) problems.push(`${MAX}자까지 저장할 수 있습니다.`);
  return problems;
}

/** 설명을 저장해도 Muse 프롬프트가 나오지 않을 이유. 서버는 설명이 없으면 이것을 알려 주지 않는다(SceneTool 의 narrationProblem). */
export function spokenProblem({ narration, durationMs }: Scene, tools: readonly VideoToolInfo[]): string | null {
  const muse = tools.find(({ tool }) => tool === 'MUSE');
  const problem = muse && toolProblem(muse, durationMs);
  if (problem) return `Muse ${problem}`;
  const count = [...narration.replace(/\s/gu, '')].length;
  const limit = Math.floor(durationMs / 100);
  if (count > limit) return `내레이션이 공백을 빼고 ${count}자라 장면 길이 안에 다 읽지 못합니다. ${limit}자까지 줄이거나 장면을 늘리세요.`;
  if (narration.includes('---') ||
      /:\/\/|@|[\p{L}\p{N}-]\.[a-z]|\d+\.\d+\.\d+\.\d+|[a-z0-9_-]{24}|(?<![a-z])sk-[a-z0-9]{8}|akia[a-z0-9]{16}|bearer\s+\S|localhost/iu.test(narration)) {
    return '내레이션에 주소나 인증 정보처럼 보이는 글자나 --- 가 있습니다. 읽는 대로 한글로 적으세요.';
  }
  return null;
}

const sentence = (line: string) => /[.!?,]$/.test(line) ? line : line + '.';
const lines = (text: string) => text.split('\n').map(line => oneLine(line).replace(/^[-*•] /, '')).filter(Boolean);

/** 공통 지침은 저장할 수 있는 줄만 장면마다 붙인다. 화면비와 해상도는 서버의 문구에 이미 있다. */
export function commonLines(guidance: string) {
  const usable: string[] = [];
  const omitted: { line: string; reason: string }[] = [];
  let length = 0;
  for (const line of lines(guidance)) {
    const problems = descriptionProblems(line);
    const next = length + [...line].length + 2;
    if (!problems.length && next > COMMON_MAX) problems.push(`공통 지침은 ${COMMON_MAX}자까지만 장면마다 붙입니다.`);
    if (problems.length) omitted.push({ line, reason: problems.join(' ') });
    else {
      usable.push(line);
      length = next;
    }
  }
  return { usable, omitted };
}

/** key 는 대본이 새 버전이 되어도 같은 내레이션의 장면을 찾는다. */
export type Description = { scene: Scene; key: string; text: string; split: boolean };

/** 저장한 설명이 없고 제작안에 영상 지시가 있는 장면의 설명 초안. */
export function describeScenes(scenes: readonly Scene[], outline: LinkedOutline): Description[] {
  const { usable } = commonLines(outline.guidance);
  const seen = new Map<string, number>();
  return scenes.flatMap((scene, index) => {
    const nth = seen.get(scene.narration) ?? 0;
    seen.set(scene.narration, nth + 1);
    const from = outline.scenes[index];
    const visual = from?.outline.flatMap(item => lines(item.video)) ?? [];
    if (scene.imagePrompt || scene.videoPrompt || !visual.length) return [];
    return [{ scene, key: `${nth}:${scene.narration}`, split: from.split, text: [...usable, ...visual].map(sentence).join(' ') }];
  });
}

export const descriptionKey = (contentId: string) => `scene-descriptions.${contentId}`;

/** 고친 설명. 화면을 떠나거나 다시 읽어도 남도록 이 기기에 둔다. */
export function readDescriptions(text: string): Record<string, string> {
  try {
    const value: unknown = JSON.parse(text);
    if (!value || typeof value !== 'object' || Array.isArray(value)) return {};
    return Object.fromEntries(Object.entries(value).filter(([, item]) => typeof item === 'string'));
  } catch {
    return {};
  }
}
