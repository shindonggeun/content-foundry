import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import type { Edit } from '@/api/revisions';
import { blankScene, normalized } from '@/contents/revisions';
import { readScript } from './scene-preview';

type Scene = Edit['scenes'][number];

export type PasteWork = { version: number; edit: Edit };

export type PasteReceipt = {
  version: number;
  fingerprint: string;
} & (
  | { kind: 'unknown' | 'conflict' }
  | { kind: 'saved'; savedVersion: number; revisionNo?: number }
);

export const sourceForDisplay = (source: string) => source.replace(/\r\n?/g, '\n');

/** Textarea selection uses LF offsets even when the pasted source contains CRLF. */
function sourceOffset(source: string, offset: number) {
  let index = 0;
  for (let visible = 0; visible < offset && index < source.length; visible++) {
    if (source[index] === '\r' && source[index + 1] === '\n') index++;
    index++;
  }
  return index;
}

export function replaceSource(source: string, start: number, end: number, addition: string) {
  return source.slice(0, sourceOffset(source, start)) + addition + source.slice(sourceOffset(source, end));
}

export function keepSourceNewlines(source: string, next: string) {
  const visible = sourceForDisplay(source);
  if (visible === next) return source;
  let left = 0;
  while (left < visible.length && visible[left] === next[left]) left++;
  let right = 0;
  while (right < Math.min(visible.length, next.length) - left &&
      visible[visible.length - right - 1] === next[next.length - right - 1]) right++;
  return replaceSource(source, left, visible.length - right, next.slice(left, next.length - right));
}

const sceneHeading = /^ {0,3}(?:#{2,6}[ \t]+\S|(?:#{1,6}[ \t]+)?장면[ \t]*\d+(?:[ \t.:：–—-]|$))/u;

const numberOnly = /^ {0,3}(?:#{1,6}[ \t]+)?장면[ \t]*\d+[ \t]*$/u;

function plainScenes(lines: string[]) {
  const original = lines.join('\n');
  const headings = lines.flatMap((line, index) => sceneHeading.test(line) ? [index] : []);
  // 울타리 속 코드나 내용이 없는 연속 표제는 장면 구분으로 다루지 않는다.
  if (!headings.length || headings.length > 60 || lines.some(line => /^ {0,3}(?:`{3,}|~{3,})/.test(line))) return [original];
  const stops = [...headings.slice(1), lines.length];
  for (const [index, heading] of headings.entries()) {
    if (!lines.slice(heading + 1, stops[index]).some(line => line.trim())) return [original];
  }
  return stops.map((end, index) => {
    const heading = headings[index];
    const start = index === 0 ? 0 : heading;
    const scene = lines.slice(start, end);
    if (!numberOnly.test(lines[heading])) return scene.join('\n');

    // 첫 표제 앞의 도입부를 남기고 구분 줄만 뺀다. 본문 안의 빈 줄과 들여쓰기는 유지한다.
    scene.splice(heading - start, 1);
    while (scene.length && !scene.at(-1)?.trim()) scene.pop();
    return scene.slice(scene.findIndex(line => line.trim())).join('\n');
  });
}

function structuredPaste(text: string) {
  const whole = text.trim();
  const fenced = whole.match(/^(`{3,}|~{3,})[ \t]*(?:json)?[ \t]*\n([\s\S]*?)\n {0,3}\1[ \t]*$/i);
  const candidate = fenced ? fenced[2].trim() : whole;
  if (!candidate.startsWith('{')) return null;
  try {
    JSON.parse(candidate);
    const result = readScript(candidate);
    return typeof result === 'string' ? null : result;
  } catch {
    return null;
  }
}

export function seedPaste(source: string, fallbackTitle: string): Edit {
  const text = sourceForDisplay(source);
  const structured = structuredPaste(text);
  if (structured) {
    return { title: structured.title, scenes: structured.scenes.map(scene => ({ ...blankScene(), ...scene })) };
  }
  const lines = text.split('\n');
  const first = lines.findIndex(line => line.trim());
  const titleLine = lines[first]?.match(/^\uFEFF? {0,3}#[ \t]+(\S.*)$/u);
  const heading = titleLine && !sceneHeading.test(lines[first]) ? titleLine[1].trim() : undefined;
  if (heading) lines.splice(first, 1);
  const title = heading ?? fallbackTitle;
  return { title, scenes: plainScenes(lines).map(narration => ({ ...blankScene(), narration, caption: narration })) };
}

export function splitScene(scene: Scene, offset: number): [Scene, Scene] | null {
  if (offset <= 0 || offset >= scene.narration.length || !Number.isInteger(scene.durationMs) || scene.durationMs < 2) return null;
  const first = scene.narration.slice(0, offset);
  const next = scene.narration.slice(offset);
  // A caret can be placed inside a surrogate pair by assistive technology or script.
  if (/[\uD800-\uDBFF]$/.test(first) && /^[\uDC00-\uDFFF]/.test(next)) return null;
  const durationMs = Math.floor(scene.durationMs / 2);
  const sameCaption = scene.caption === scene.narration;
  return [
    { ...scene, durationMs, narration: first, caption: sameCaption ? first : scene.caption },
    { ...blankScene(), durationMs: scene.durationMs - durationMs, narration: next, caption: sameCaption ? next : '' },
  ];
}

const joinText = (left?: string | null, right?: string | null) => [left, right].filter(Boolean).join('\n');

export function mergeScenes(first: Scene, next: Scene): Scene {
  return {
    durationMs: first.durationMs + next.durationMs,
    narration: joinText(first.narration, next.narration),
    caption: joinText(first.caption, next.caption),
    imagePrompt: joinText(first.imagePrompt, next.imagePrompt) || null,
    videoPrompt: joinText(first.videoPrompt, next.videoPrompt) || null,
  };
}

export const scriptFingerprint = (edit: Edit) => bytesToHex(sha256(new TextEncoder().encode(JSON.stringify(normalized(edit)))));

function storedEdit(value: unknown): value is Edit {
  if (!value || typeof value !== 'object') return false;
  const edit = value as Edit;
  return typeof edit.title === 'string' && Array.isArray(edit.scenes) && edit.scenes.length >= 1 && edit.scenes.length <= 60 &&
    edit.scenes.every(s => s && typeof s.durationMs === 'number' &&
      typeof s.narration === 'string' && typeof s.caption === 'string' &&
      (s.imagePrompt == null || typeof s.imagePrompt === 'string') &&
      (s.videoPrompt == null || typeof s.videoPrompt === 'string'));
}

export function readPasteWork(text: string): PasteWork | null {
  try {
    const value = JSON.parse(text) as PasteWork;
    return Number.isSafeInteger(value.version) && value.version >= 1 && storedEdit(value.edit) ? value : null;
  } catch {
    return null;
  }
}

export function readPasteReceipt(text: string): PasteReceipt | null {
  try {
    const value = JSON.parse(text) as PasteReceipt;
    if (!Number.isSafeInteger(value.version) || value.version < 1 || !/^[a-f0-9]{64}$/.test(value.fingerprint)) return null;
    if (value.kind === 'conflict' || value.kind === 'unknown') return value;
    return value.kind === 'saved' && Number.isSafeInteger(value.savedVersion) && value.savedVersion >= value.version ? value : null;
  } catch {
    return null;
  }
}
