import { UUID } from '@/components/asset-view';
import { useDraft, writeDraft } from '@/conversations/drafts';

export type Method = 'external' | 'direct';
type ScriptMethod = Method | 'paste';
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
    if (value.method === 'paste') {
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

// 기존 대화 초안과 함께 사용자별로 보관하고 로그아웃할 때 같이 지운다.
export function useScriptProgress(userId: string) {
  const key = 'script-progress';
  const selected = resume(useDraft(userId, key).text);
  const contentKey = 'script-progress-' + selected.contentId;
  const previous = resume(useDraft(userId, contentKey).text);
  const matches = selected.contentId && selected.contentId === previous.contentId && selected.channelId === previous.channelId;
  return {
    progress: matches ? previous : selected,
    update: (next: Progress) => {
      if (next.method && next.contentId === selected.contentId) writeDraft(userId, contentKey, JSON.stringify(next));
      else writeDraft(userId, key, JSON.stringify(next));
    },
  };
}
