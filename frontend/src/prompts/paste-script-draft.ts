import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import type { Edit } from '@/api/revisions';
import { blankScene, normalized } from '@/contents/revisions';
import { plainSections, spliceFrame, suggestedDurationMs, suggestedOffset, validOutline, type Frame, type Marker } from './scene-splitting';
import { readScript } from './scene-preview';

type Scene = Edit['scenes'][number];

export type PasteWork = {
  version: number;
  edit: Edit;
  structured?: true;
  outlineSource?: string;
  markers?: Marker[];
  undo?: Frame[];
  redo?: Frame[];
  typing?: string;
};

export function frameOf(work: PasteWork): Frame {
  const { scenes } = work.edit;
  return { scenes, markers: work.markers ?? scenes.map(() => ({ label: '' })) };
}

// 한 기기의 저장 공간을 고려해 최근 구성만 남긴다. 글자 입력마다 전체 초안을 복제하지 않는다.
function remember(previous: Frame[], frame: Frame) {
  const history = [frame, ...previous.slice(0, 9)];
  let size = 0;
  return history.filter((entry, i) => {
    size += JSON.stringify(entry).length;
    return !i || size <= 200_000;
  });
}

export function changeFrame(work: PasteWork, next: Frame, action: 'structure' | 'undo' | 'redo' | { field: string }): PasteWork {
  const { undo = [], redo = [] } = work;
  const current = frameOf(work);
  const typing = typeof action === 'object' ? action.field : undefined;
  return {
    ...work, edit: { ...work.edit, scenes: next.scenes }, markers: next.markers,
    typing,
    undo: action === 'undo' ? undo.slice(1) :
      typing && work.typing === typing ? undo : remember(undo, current),
    redo: action === 'undo' ? remember(redo, current) : [],
  };
}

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

function structuredPaste(text: string) {
  const whole = text.trim();
  const fenced = whole.match(/^(`{3,}|~{3,})[ \t]*(?:json)?[ \t]*\n([\s\S]*?)\n {0,3}\1[ \t]*$/i);
  const candidate = fenced ? fenced[2].trim() : whole;
  if (!candidate.startsWith('{') && !/^(`{3,}|~{3,})[ \t]*json\b/i.test(whole) &&
      !/^\[\s*\{/.test(candidate)) return null;
  try {
    // 앞뒤 설명이 있는 글에서 JSON 일부만 떼어 내지 않는다.
    if (!candidate.startsWith('{')) throw new SyntaxError();
    JSON.parse(candidate);
    return readScript(candidate);
  } catch {
    return '대본 JSON 형식을 읽지 못했습니다.';
  }
}

export function preparePaste(source: string, fallbackTitle: string) {
  const text = sourceForDisplay(source);
  const structured = structuredPaste(text);
  if (typeof structured === 'string') {
    return {
      problem: structured,
      edit: { title: fallbackTitle, scenes: [{ ...blankScene(), narration: text, caption: text }] },
      markers: [{ label: '', autoCaption: true }],
    };
  }
  if (structured) {
    const scenes = structured.scenes.map(({ durationMs, narration, caption, imagePrompt, videoPrompt }) => ({
      durationMs, narration, caption, imagePrompt: imagePrompt ?? null, videoPrompt: videoPrompt ?? null,
    }));
    return { structured: true as const, edit: { title: structured.title, scenes } };
  }
  const { title, parts } = plainSections(text, fallbackTitle);
  const scenes = parts.map(({ narration }) => ({
    ...blankScene(), durationMs: suggestedDurationMs(narration), narration, caption: narration,
  }));
  // 설명과 섞인 JSON은 떼어 내지 않는다. 장면으로 나누지 못한 이유만 알린다.
  const problem = /"scenes"\s*:/.test(text) ? '글에 대본 JSON이 섞여 있습니다. JSON만 남기면 장면을 자동으로 나눕니다.' : undefined;
  return { problem, edit: { title, scenes }, markers: parts.map(({ label }) => ({ label, autoCaption: true })) };
}

/** 대화 답변 검토의 초안. 응답을 잃은 저장을 같은 내용으로 다시 확인하므로 일반 글의 길이는 기본값 그대로 둔다. */
export function seedPaste(source: string, fallbackTitle: string): Edit {
  const { edit, structured } = preparePaste(source, fallbackTitle);
  const { durationMs } = blankScene();
  return structured ? edit : { ...edit, scenes: edit.scenes.map(scene => ({ ...scene, durationMs })) };
}

export function splitScene(scene: Scene, offset: number, suggest = false): [Scene, Scene] | null {
  if (!Number.isInteger(offset) || offset <= 0 || offset >= scene.narration.length || !Number.isInteger(scene.durationMs) || scene.durationMs < 2) return null;
  const first = scene.narration.slice(0, offset);
  const next = scene.narration.slice(offset);
  if (!first.trim() || !next.trim()) return null;
  // A caret can be placed inside a surrogate pair by assistive technology or script.
  if (/[\uD800-\uDBFF]$/.test(first) && /^[\uDC00-\uDFFF]/.test(next)) return null;
  // 붙여넣기에서 제안한 길이 그대로면 조각마다 다시 제안하고, 따로 정한 길이는 나눠 합을 지킨다.
  const suggested = suggest && scene.durationMs === suggestedDurationMs(scene.narration);
  const half = Math.floor(scene.durationMs / 2);
  const sameCaption = scene.caption === scene.narration;
  return [
    { ...scene, durationMs: suggested ? suggestedDurationMs(first) : half, narration: first, caption: sameCaption ? first : scene.caption },
    {
      ...blankScene(), durationMs: suggested ? suggestedDurationMs(next) : scene.durationMs - half,
      narration: next, caption: sameCaption ? next : '',
    },
  ];
}

export function splitFrame(frame: Frame, index: number, offset: number): Frame | null {
  const scene = frame.scenes[index];
  const parts = splitScene(scene, offset, true);
  if (!parts) return null;
  const marker = frame.markers[index];
  const mirrored = scene.caption === scene.narration;
  if (!mirrored) parts[1].caption = parts[1].narration;
  return spliceFrame(frame, index, 1, parts, [marker, {
    // 따로 쓴 자막에서 갈라진 조각은 다시 나눠도 그 자막에 덧붙일 원문이 아니다.
    label: marker.label, continuation: true, captionJoin: mirrored && marker.captionJoin !== 'generated' ? 'direct' : 'generated',
    autoCaption: mirrored ? marker.autoCaption : true,
    outline: marker.outline,
  }]);
}

/** 더 나눌 제안이 없거나 장면이 60개가 될 때까지 앞에서부터 나눈다. */
export function splitSuggested(frame: Frame): Frame {
  let result = frame;
  for (let index = 0; index < result.scenes.length && result.scenes.length < 60;) {
    const offset = suggestedOffset(result.scenes[index].narration);
    const next = offset === null ? null : splitFrame(result, index, offset);
    if (next) result = next;
    else index++;
  }
  return result;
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

function validMarkers(value: unknown, count: number): value is Marker[] {
  return Array.isArray(value) && value.length === count &&
    value.every(m => m && typeof m.label === 'string' && (m.continuation === undefined || typeof m.continuation === 'boolean') &&
      (m.outline === undefined || validOutline(m.outline)) &&
      (m.autoCaption === undefined || typeof m.autoCaption === 'boolean') &&
      (m.captionJoin === undefined || m.captionJoin === 'direct' || m.captionJoin === 'generated'));
}

function validHistory(value: unknown): value is Frame[] {
  return Array.isArray(value) && value.length <= 10 && value.every(entry =>
    entry && storedEdit({ title: '', scenes: entry.scenes }) && validMarkers(entry.markers, entry.scenes.length));
}

export function readPasteWork(text: string): PasteWork | null {
  try {
    const value = JSON.parse(text) as PasteWork;
    if (!Number.isSafeInteger(value.version) || value.version < 1 || !storedEdit(value.edit)) return null;
    if (typeof value.outlineSource !== 'string') delete value.outlineSource;
    if (value.structured !== true) delete value.structured;
    if (!validMarkers(value.markers, value.edit.scenes.length)) delete value.markers;
    if (!validHistory(value.undo)) delete value.undo;
    if (!validHistory(value.redo)) delete value.redo;
    return value;
  } catch {
    return null;
  }
}

/** 비운 제목도 사용자가 정한 값이다. 고친 적이 없거나 형식이 깨졌으면 null 이다. */
export function readPasteTitle(text: string): string | null {
  try {
    const value: unknown = JSON.parse(text);
    return typeof value === 'string' ? value : null;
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
