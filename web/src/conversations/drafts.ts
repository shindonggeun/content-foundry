import { useSyncExternalStore } from 'react';
import { newKey } from '@/api/client';

/** key 는 이 글을 처음 보낼 때 정한다. 응답을 잃거나 새로고침한 뒤 같은 글을 다시 보내도 메시지는 하나다. */
export type Draft = { text: string; key: string | null };

const PREFIX = 'content-foundry.draft.';
const EMPTY: Draft = { text: '', key: null };

/** 원본이다. 저장소가 막혀 있거나 가득 차도 화면은 동작한다. */
const drafts = new Map<string, Draft>();
const listeners = new Set<() => void>();
const notify = () => listeners.forEach((listener) => listener());

const nameOf = (userId: string, conversationId: string) => `${PREFIX}${userId}.${conversationId}`;

function read(name: string): Draft {
  let draft = drafts.get(name);
  if (!draft) drafts.set(name, (draft = restore(name)));
  return draft;
}

function restore(name: string): Draft {
  try {
    const { text, key } = JSON.parse(localStorage.getItem(name) ?? '{}') as Partial<Draft>;
    if (typeof text === 'string') return { text, key: typeof key === 'string' ? key : null };
  } catch {
    // 막힌 저장소이거나 깨진 값
  }
  return EMPTY;
}

function write(name: string, draft: Draft) {
  drafts.set(name, draft);
  try {
    if (draft.text === '') localStorage.removeItem(name);
    else localStorage.setItem(name, JSON.stringify(draft));
  } catch {
    // 새로고침하면 사라질 뿐이다
  }
  notify();
}

/** 다른 탭에서 보냈거나 로그아웃해 지운 글은 이 탭에서도 지운다. */
function onStorage({ key, newValue }: StorageEvent) {
  if (newValue === null && key?.startsWith(PREFIX)) {
    drafts.delete(key);
    notify();
  }
}

function subscribe(listener: () => void) {
  if (listeners.size === 0) window.addEventListener('storage', onStorage);
  listeners.add(listener);
  return () => {
    listeners.delete(listener);
    if (listeners.size === 0) window.removeEventListener('storage', onStorage);
  };
}

export function useDraft(userId: string, conversationId: string): Draft {
  const name = nameOf(userId, conversationId);
  return useSyncExternalStore(subscribe, () => read(name), () => EMPTY);
}

/** 글이 바뀌면 다른 메시지다. */
export const writeDraft = (userId: string, conversationId: string, text: string) =>
  write(nameOf(userId, conversationId), { text, key: null });

/** 보내기 전에 저장한다. 보내고 나서 저장하면 그 사이 새로고침했을 때 새 키로 또 보낸다. */
export function draftKey(userId: string, conversationId: string): string {
  const name = nameOf(userId, conversationId);
  const { text, key } = read(name);
  if (key !== null) return key;
  const created = newKey();
  write(name, { text, key: created });
  return created;
}

/** 접수된 글만 지운다. */
export function dropDraft(userId: string, conversationId: string, key: string) {
  const name = nameOf(userId, conversationId);
  if (read(name).key === key) write(name, EMPTY);
}

/** exceptUserId 가 없으면 이 기기의 것을 모두 지운다. */
export function forgetDrafts(exceptUserId?: string) {
  const kept = exceptUserId === undefined ? null : `${PREFIX}${exceptUserId}.`;
  const forgotten = (name: string) => name.startsWith(PREFIX) && !(kept && name.startsWith(kept));
  for (const name of drafts.keys()) if (forgotten(name)) drafts.delete(name);
  try {
    for (const name of Object.keys(localStorage)) if (forgotten(name)) localStorage.removeItem(name);
  } catch {
    // 막힌 저장소에는 남긴 것이 없다
  }
  notify();
}
