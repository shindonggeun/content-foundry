import type { Edit } from '@/api/revisions';

// 표제와 원래 한 문장이었던 경계는 편집기에만 둔다.
// autoCaption 은 자막이 아직 내레이션에서 만든 초안이라는 표시다. 자막을 직접 고치면 지운다.
// outline 은 이 장면이 온 제작안 장면의 순번(0부터)이다. 장면 번호는 중복될 수 있어 쓰지 않는다.
export type Marker = {
  label: string;
  continuation?: boolean;
  captionJoin?: 'direct' | 'generated';
  autoCaption?: boolean;
  outline?: number[];
};
export type Frame = { scenes: Edit['scenes']; markers: Marker[] };

export const validOutline = (value: unknown): value is number[] =>
  Array.isArray(value) && value.every(index => Number.isSafeInteger(index) && index >= 0);

const numbered = /^장면[ \t]*\d+(?:[ \t.:：·–—-]|$)/u;
const sectionName = /^(?:도입|소개|서론|설명|본론|전개|결론|마무리|엔딩|오프닝|인트로|아웃트로)$/u;
const markdown = /^ {0,3}(#{1,6})[ \t]+(.+?)\s*$/u;

function unwrap(text: string) {
  return text.trim().replace(/^(\*\*|__)(.+)\1$/u, '$2').trim();
}

function section(line: string) {
  if (/^(?: {4}|\t)/u.test(line)) return null;
  const heading = line.match(markdown);
  const text = unwrap(heading ? heading[2].replace(/\s+#+$/u, '') : line);
  const bracket = text.match(/^\[([^\[\]]+)\]$/u)?.[1].trim();
  if (bracket && (sectionName.test(bracket) || numbered.test(bracket) || heading || line.trim() !== text)) return { label: bracket, keep: false };
  if (numbered.test(text)) {
    // 번호 뒤에 설명을 적은 기존 대본은 해당 줄도 본문으로 보존한다.
    const keep = !/^장면[ \t]*\d+$/u.test(text);
    return { label: keep ? '' : text, keep };
  }
  if (sectionName.test(text)) return { label: text, keep: false };
  // 구분인지 본문인지 모호한 일반 Markdown 표제는 기존처럼 본문에도 남긴다.
  if (heading && heading[1].length > 1 && text) return { label: text, keep: true };
  return null;
}

export function plainSections(text: string, fallbackTitle: string) {
  const lines = text.split('\n');
  const first = lines.findIndex(line => line.trim());
  const line = (lines[first] ?? '').replace(/^\uFEFF/u, '');
  const h1 = line.match(markdown);
  const named = line.trim().replace(/^(\*\*|__)(제목\s*[:：]?)\1/u, '$2');
  const explicit = unwrap(named).match(/^제목\s*[:：]\s*(.+)$/u);
  const title = (explicit && unwrap(explicit[1])) ||
    (h1?.[1] === '#' && !section(line) ? unwrap(h1[2].replace(/\s+#+$/u, '')) : '');
  if (title) lines.splice(first, 1);
  const original = lines.join('\n');
  const single = [{ label: '', narration: original }];
  const result = (parts: typeof single) => ({ title: title || fallbackTitle, parts });
  if (lines.some(value => /^ {0,3}(?:`{3,}|~{3,})/.test(value))) return result(single);
  const headings = lines.flatMap((value, index) => {
    const marker = section(value);
    return marker ? [{ ...marker, index }] : [];
  });
  if (!headings.length || headings.length > 60) return result(single);
  const parts = [];
  for (const [i, heading] of headings.entries()) {
    const end = headings[i + 1]?.index ?? lines.length;
    const body = lines.slice(heading.index + 1, end);
    // 연속 표제나 마지막 빈 표제는 해석을 강제하지 않는다.
    if (!body.some(value => value.trim())) return result(single);
    if (heading.keep) {
      parts.push({ label: heading.label, narration: lines.slice(i ? heading.index : 0, end).join('\n') });
      continue;
    }
    const withIntro = i === 0 ? lines.slice(0, heading.index).concat(body) : body;
    while (withIntro.length && !withIntro.at(-1)?.trim()) withIntro.pop();
    parts.push({ label: heading.label, narration: withIntro.slice(withIntro.findIndex(value => value.trim())).join('\n') });
  }
  return result(parts);
}

// 제작안 미리보기와 같은 속도와 쉼 기준이다.
export function readingTenths(text: string) {
  return [...text.replace(/\s/gu, '')].length * 2 + (text.match(/[.,!?;:…。，！？；：]/gu)?.length ?? 0) * 3;
}

/** 처음 넣을 장면 길이. 서버가 받는 60초를 넘지 않고, 너무 짧은 장면은 1초로 둔다. */
export function suggestedDurationMs(text: string) {
  return text.trim() ? Math.min(60_000, Math.max(1000, readingTenths(text) * 100)) : 5000;
}

/** 긴 글에서 가운데에 가까운 문단 또는 문장 끝을 제안한다. 공백도 양쪽 중 하나에 남긴다. */
export function suggestedOffset(text: string) {
  if (readingTenths(text) < 150) return null;
  for (const boundary of [/\n[ \t]*\n+/gu, /[.!?…。！？][”’"']?\s+/gu]) {
    let best: number | null = null;
    for (const match of text.matchAll(boundary)) {
      const offset = match.index + match[0].length;
      if (offset < text.length && (best === null || Math.abs(offset - text.length / 2) < Math.abs(best - text.length / 2))) best = offset;
    }
    if (best !== null && text.slice(0, best).trim() && text.slice(best).trim()) return best;
  }
  return null;
}

export function spliceFrame(frame: Frame, index: number, count: number, scenes: Edit['scenes'], markers: Marker[]): Frame {
  const result = { scenes: frame.scenes.slice(), markers: frame.markers.slice() };
  result.scenes.splice(index, count, ...scenes);
  result.markers.splice(index, count, ...markers);
  // 삭제한 장면의 뒷조각은 앞의 다른 장면과 이어진 문장이 아니다.
  if (!scenes.length && result.markers[index]) {
    result.markers[index] = { ...result.markers[index], continuation: undefined, captionJoin: undefined };
  }
  return result;
}
