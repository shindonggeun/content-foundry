import { useQueryClient, type QueryClient } from '@tanstack/react-query';
import { useSyncExternalStore } from 'react';
import { newKey, type ApiError } from '@/api/client';
import { createContent, createTopic } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { currentCsrfToken, currentUserId, recheckSession } from '@/session/session';
import { tidy } from '@/sounds/track';

type Field = 'title' | 'brief';

export type Attempt = Record<Field, string> & {
  topicKey: string;
  contentKey: string;
  /** 주제가 등록됐으면 그 ID. 다시 보낼 때는 콘텐츠만 만든다. */
  topicId: string | null;
  sending: boolean;
  /** 지금 단계의 요청에서 응답을 잃은 적이 있다. 그 뒤의 거절은 앞 요청이 처리되지 않았다는 증거가 아니다. */
  unsettled: boolean;
  /** 마지막으로 보낸 것이 실패한 이유. */
  error: ApiError | null;
  /** 칸마다 틀린 이유. 그 칸을 고치면 지운다. */
  errors: Record<Field, string[]>;
};

type Store = {
  attempts: Map<string, Attempt>;
  listeners: Set<() => void>;
  subscribe: (listener: () => void) => () => void;
  /** 만들어지면 상세를 열 화면. 떠나면 없다. */
  viewers: Map<string, (content: Content) => void>;
  /** 화면을 떠난 사이 만들어진 것. 알리지 않으면 돌아와 빈 폼을 보고 같은 글을 또 보낸다. */
  missed: Map<string, Content>;
};

const stores = new WeakMap<QueryClient, Store>();

/**
 * 쓰던 글과 보낸 요청. 화면을 떠났다 돌아와도 새 키로 또 보내지 않게 폼보다 오래 둔다. 세션이 끝나 다시 로그인해도
 * 남으므로 사용자마다 나눈다. 새로고침하면 사라진다.
 */
function storeOf(client: QueryClient): Store {
  let store = stores.get(client);
  if (!store) {
    const listeners = new Set<() => void>();
    const subscribe = (listener: () => void) => {
      listeners.add(listener);
      return () => void listeners.delete(listener);
    };
    stores.set(client, (store = { attempts: new Map(), listeners, subscribe, viewers: new Map(), missed: new Map() }));
  }
  return store;
}

const idOf = (userId: string, channelId: string) => `${userId}/${channelId}`;

export function useAttempt(userId: string, channelId: string): Attempt | undefined {
  const { attempts, subscribe } = storeOf(useQueryClient());
  return useSyncExternalStore(subscribe, () => attempts.get(idOf(userId, channelId)), () => undefined);
}

/** 떠난 사이 만들어진 콘텐츠. 다음 글을 보낼 때까지 남는다. */
export function useMissed(userId: string, channelId: string): Content | undefined {
  const { missed, subscribe } = storeOf(useQueryClient());
  return useSyncExternalStore(subscribe, () => missed.get(idOf(userId, channelId)), () => undefined);
}

export function editAttempt(client: QueryClient, userId: string, channelId: string, change: Partial<Attempt>) {
  const { attempts, listeners } = storeOf(client);
  const id = idOf(userId, channelId);
  const before = attempts.get(id) ?? {
    title: '',
    brief: '',
    topicKey: newKey(),
    contentKey: newKey(),
    topicId: null,
    sending: false,
    unsettled: false,
    error: null,
    errors: { title: [], brief: [] },
  };
  attempts.set(id, { ...before, ...change });
  listeners.forEach((listener) => listener());
}

/** 다음에 쓰는 글은 새 키로 보낸다. */
export function dropAttempt(client: QueryClient, userId: string, channelId: string) {
  const { attempts, listeners } = storeOf(client);
  attempts.delete(idOf(userId, channelId));
  listeners.forEach((listener) => listener());
}

export function whenCreated(client: QueryClient, userId: string, channelId: string, show: (content: Content) => void) {
  const { viewers } = storeOf(client);
  const id = idOf(userId, channelId);
  viewers.set(id, show);
  return () => void viewers.delete(id);
}

/** 주제를 등록하고 그 콘텐츠를 만든다. 사람이 누를 때만 부르고, 화면을 떠나도 결과를 적는다. */
export async function sendAttempt(client: QueryClient, userId: string, channelId: string) {
  const { attempts, viewers, missed } = storeOf(client);
  const id = idOf(userId, channelId);
  const attempt = attempts.get(id);
  // 화면의 버튼은 다음 렌더에야 바뀌어 연달아 누른 두 번째를 막지 못한다
  if (!attempt || attempt.sending) return;
  const edit = (change: Partial<Attempt>) => editAttempt(client, userId, channelId, change);
  missed.delete(id);
  edit({ sending: true, error: null });
  let { topicId, unsettled } = attempt;
  try {
    if (topicId === null) {
      const brief = tidy(attempt.brief);
      const body = { title: tidy(attempt.title), ...(brief && { brief }) };
      ({ topicId } = await createTopic(channelId, body, currentCsrfToken(client), attempt.topicKey));
      unsettled = false;
      edit({ topicId, unsettled });
    }
    // 기다리는 사이 같은 탭에서 다른 사람이 로그인했으면 그 사람 이름으로 만들게 된다. 돌아오면 콘텐츠만 다시 보낸다
    if (currentUserId(client) !== userId) return edit({ sending: false });
    const content = await createContent(topicId, currentCsrfToken(client), attempt.contentKey);
    const show = viewers.get(id);
    if (!show) missed.set(id, content);
    dropAttempt(client, userId, channelId);
    client.setQueryData(['content', userId, content.contentId], content);
    void client.invalidateQueries({ queryKey: ['contents', userId, channelId] });
    show?.(content);
  } catch (failure) {
    const error = failure as ApiError;
    const reasons = (name: Field) => error.details.filter(({ path }) => path === `/${name}`).map(({ reason }) => reason);
    edit({
      sending: false,
      unsettled: unsettled || error.outcomeUnknown || error.code === 'IDEMPOTENCY_CONFLICT',
      error,
      errors: { title: reasons('title'), brief: reasons('brief') },
    });
    void recheckSession(client, error);
  }
}
