import { useEffect, useState } from 'react';
import { UUID } from '@/components/asset-view';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';

export type Method = 'external' | 'direct';
type ScriptMethod = Method | 'paste' | 'existing';
type Progress = {
  channelId: string;
  contentId: string;
  conversationId: string;
  method?: ScriptMethod;
  savedMessage?: string;
};

export const empty: Progress = { channelId: '', contentId: '', conversationId: '' };

function resume(text: string): Progress {
  try {
    const value = JSON.parse(text);
    if (!UUID.test(value.channelId)) return empty;
    if (!UUID.test(value.contentId)) return { ...empty, channelId: value.channelId };
    if (value.method === 'paste' || value.method === 'existing') {
      return { ...value, conversationId: UUID.test(value.conversationId) ? value.conversationId : '' };
    }
    if (!UUID.test(value.conversationId) || !['external', 'direct'].includes(value.method)) {
      return { ...empty, channelId: value.channelId, contentId: value.contentId };
    }
    return value;
  } catch {
    return empty;
  }
}

// 주소로 시작한 작업도 /scripts에서 이어간다. 쓰기 가능한 소재를 확인한 뒤에만 기억한다.
const key = 'script-progress';
export function useRememberTarget(userId: string, channelId: string, contentId: string) {
  useEffect(() => {
    const path = new URL(window.location.href);
    if (!path.searchParams.has('id') && !path.searchParams.has('channel')) {
      path.searchParams.set('channel', channelId);
      path.searchParams.set('id', contentId);
      window.history.replaceState(null, '', path.pathname + path.search + path.hash);
    }
    writeDraft(userId, key, JSON.stringify({ ...empty, channelId, contentId }));
  }, [userId, channelId, contentId]);
}

// 기존 대화 초안과 함께 사용자별로 보관하고 로그아웃할 때 같이 지운다.
export function useScriptProgress(userId: string, addressed?: Pick<Progress, 'channelId' | 'contentId'>) {
  // 주소가 없는 진입에서만 한 번 읽는다. 다른 탭이 마지막 소재를 바꿔도 현재 편집 대상은 고정한다.
  const [remembered] = useState(() => resume(readDraft(userId, key).text));
  const selected = addressed ? { ...empty, ...addressed } : remembered;
  const contentKey = 'script-progress-' + selected.contentId;
  const previous = resume(useDraft(userId, contentKey).text);
  const matches = selected.contentId && selected.contentId === previous.contentId && selected.channelId === previous.channelId;
  return {
    progress: matches ? previous : selected,
    update: (next: Progress) => {
      if (next.channelId === selected.channelId && next.contentId === selected.contentId) {
        writeDraft(userId, contentKey, JSON.stringify(next));
      }
    },
  };
}
