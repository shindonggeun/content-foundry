import { useMemo, useSyncExternalStore } from 'react';
import { newKey } from '@/api/client';

/** sent 는 마지막으로 보낸 글과 키다. 같은 글을 다시 보내면 같은 키라, 응답을 잃거나 새로고침해도 메시지는 하나다. */
export type Draft = { text: string; sent: { text: string; key: string } | null };

const PREFIX = 'content-foundry.draft.';
const EMPTY: Draft = { text: '', sent: null };

/** localStorage 가 원본이라 한 기기의 탭은 글과 키를 함께 쓴다. 저장소가 막혀 쓰지 못한 것만 여기에 둔다. */
const unsaved = new Map<string, string | null>();
const listeners = new Set<() => void>();

const nameOf = (userId: string, conversationId: string) => `${PREFIX}${userId}.${conversationId}`;

function read(name: string): string | null {
  const held = unsaved.get(name);
  if (held !== undefined) return held;
  try {
    return localStorage.getItem(name);
  } catch {
    return null;
  }
}

function write(name: string, draft: Draft | null) {
  const value = draft && JSON.stringify(draft);
  try {
    if (value === null) localStorage.removeItem(name);
    else localStorage.setItem(name, value);
    unsaved.delete(name);
  } catch {
    unsaved.set(name, value);
  }
  listeners.forEach((listener) => listener());
}

function parse(value: string | null): Draft {
  try {
    const { text, sent } = JSON.parse(value ?? '{}') as Partial<Draft>;
    if (typeof text !== 'string') return EMPTY;
    return { text, sent: typeof sent?.text === 'string' && typeof sent.key === 'string' ? sent : null };
  } catch {
    return EMPTY;
  }
}

function subscribe(listener: () => void) {
  listeners.add(listener);
  // 다른 탭이 바꿨거나, 뒤로 가기 캐시에 있는 동안 바뀐 것을 듣지 못했다
  window.addEventListener('storage', listener);
  window.addEventListener('pageshow', listener);
  return () => {
    listeners.delete(listener);
    window.removeEventListener('storage', listener);
    window.removeEventListener('pageshow', listener);
  };
}

export function readDraft(userId: string, conversationId: string): Draft {
  return parse(read(nameOf(userId, conversationId)));
}

export function useDraft(userId: string, conversationId: string): Draft {
  const name = nameOf(userId, conversationId);
  const value = useSyncExternalStore(subscribe, () => read(name), () => null);
  return useMemo(() => parse(value), [value]);
}

/** 지금 글을 보낸 적이 있으면 그 키. */
export const sentKey = ({ text, sent }: Draft) => (sent?.text === text ? sent.key : null);

/** 보낸 글은 남긴다. 고쳤다가 되돌려도 같은 메시지다. */
export function writeDraft(userId: string, conversationId: string, text: string) {
  const name = nameOf(userId, conversationId);
  write(name, text === '' ? null : { text, sent: parse(read(name)).sent });
}

/** 보내기 전에 저장한다. 보내고 나서 저장하면 그 사이 새로고침했을 때 새 키로 또 보낸다. */
export function draftKey(userId: string, conversationId: string, text: string): string {
  const name = nameOf(userId, conversationId);
  const key = sentKey({ ...parse(read(name)), text }) ?? newKey();
  write(name, { text, sent: { text, key } });
  return key;
}

/** 접수된 글을 지운다. 그사이 다른 탭에서 다른 글을 썼으면 그 글은 둔다. */
export function dropSent(userId: string, conversationId: string, key: string) {
  const name = nameOf(userId, conversationId);
  const { text, sent } = parse(read(name));
  if (sent?.key === key) write(name, text === sent.text ? null : { text, sent: null });
}

/** exceptUserId 가 없으면 이 기기의 것을 모두 지운다. */
export function forgetDrafts(exceptUserId?: string) {
  const names = [...unsaved.keys()];
  try {
    names.push(...Object.keys(localStorage));
  } catch {
    // 막힌 저장소에는 남긴 것이 없다
  }
  for (const name of names) {
    if (name.startsWith(PREFIX) && !(exceptUserId && name.startsWith(`${PREFIX}${exceptUserId}.`))) write(name, null);
  }
}
