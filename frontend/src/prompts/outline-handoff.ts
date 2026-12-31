import type { Revision } from '@/api/contents';
import type { Edit } from '@/api/revisions';
import { scriptOf } from '@/contents/revisions';
import { scriptFingerprint } from './paste-script-draft';
import { parseProductionOutline, type ProductionOutline } from './production-outline';
import { validOutline, type Marker } from './scene-splitting';

/** 보낸 대본의 장면이 제작안의 몇 번째 장면에서 왔는지 남긴다. outline 은 0부터 센 순번이다. */
type Handoff = {
  fingerprint: string;
  source: string;
  scenes: { narration: string; outline: number[] }[];
};

/** from 은 outline 의 장면이 제작안에서 몇 번째인지다. */
export type LinkedScene = { outline: ProductionOutline['scenes']; from: number[]; split: boolean };
export type LinkedOutline = { exact: boolean; source: string; titles: string[]; guidance: string; scenes: LinkedScene[] };

export const handoffKey = (contentId: string) => 'script-outline-handoff-' + contentId;

function validHandoff(value: unknown): value is Handoff {
  if (!value || typeof value !== 'object') return false;
  const { fingerprint, source, scenes } = value as Handoff;
  return typeof fingerprint === 'string' && /^[a-f0-9]{64}$/.test(fingerprint) && typeof source === 'string' &&
    Array.isArray(scenes) && scenes.length >= 1 && scenes.length <= 60 &&
    scenes.every(scene => scene && typeof scene.narration === 'string' && validOutline(scene.outline));
}

export function readHandoffs(text: string): Handoff[] {
  try {
    const value: unknown = JSON.parse(text);
    return Array.isArray(value) ? value.filter(validHandoff).slice(0, 3) : [];
  } catch {
    return [];
  }
}

/** 저장에 실패해도 앞 기록이 남아 서버의 이전 대본과 계속 맞는다. */
export function addHandoff(text: string, source: string, sent: Edit, markers: Pick<Marker, 'outline'>[]) {
  const fingerprint = scriptFingerprint(sent);
  const scenes = sent.scenes.map(({ narration }, index) => ({ narration, outline: markers[index]?.outline ?? [] }));
  const previous = readHandoffs(text).filter(item => item.fingerprint !== fingerprint);
  return JSON.stringify([{ fingerprint, source, scenes }, ...previous].slice(0, 3));
}

function sameNarration(handoff: Handoff, revision: Revision) {
  const saved = revision.scenes.map(scene => scene.narration.normalize());
  const known = handoff.scenes.map(scene => scene.narration.normalize());
  const once = (list: string[], text: string) => list.indexOf(text) === list.lastIndexOf(text);
  return saved.map(text => once(saved, text) && once(known, text) ? known.indexOf(text) : -1);
}

function link(handoff: Handoff, matches: number[], exact: boolean): LinkedOutline | null {
  const outline = parseProductionOutline(handoff.source);
  if (!outline) return null;
  const scenes = matches.map(match => {
    const used = (handoff.scenes[match]?.outline ?? []).filter(index => index < outline.scenes.length);
    return {
      outline: used.map(index => outline.scenes[index]),
      from: used,
      split: handoff.scenes.some((other, at) => at !== match && other.outline.some(index => used.includes(index))),
    };
  });
  const titles = [...new Set(outline.titles.map(title => title.normalize()))];
  return scenes.some(scene => scene.outline.length) ? { exact, source: handoff.source, titles, guidance: outline.guidance, scenes } : null;
}

/** 저장한 대본의 장면마다 제작안 장면을 찾는다. 대본이 바뀌었으면 내레이션이 하나뿐이고 같은 장면만 잇는다. */
export function outlineForRevision(handoffs: Handoff[], revision: Revision): LinkedOutline | null {
  if (!handoffs.length) return null;
  const fingerprint = scriptFingerprint(scriptOf(revision));
  const same = handoffs.find(item => item.fingerprint === fingerprint && item.scenes.length === revision.scenes.length);
  if (same) return link(same, revision.scenes.map((_, index) => index), true);
  // 인사말처럼 흔한 문장 하나로 다른 제작안을 잇지 않도록 가장 많이 맞는 기록을 고르고, 절반은 맞아야 한다.
  let best: LinkedOutline | null = null;
  let most = Math.ceil(revision.scenes.length / 2) - 1;
  for (const handoff of handoffs) {
    const linked = link(handoff, sameNarration(handoff, revision), false);
    const count = linked?.scenes.filter(scene => scene.outline.length).length ?? 0;
    if (count > most) [best, most] = [linked, count];
  }
  return best;
}
