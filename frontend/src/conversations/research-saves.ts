import { skipToken, useMutation, useMutationState, useQuery, useQueryClient } from '@tanstack/react-query';
import type { ApiError } from '@/api/client';
import { saveResearchDraft, type ResearchDraftSave, type ResearchDraftSaved } from '@/api/conversations';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, currentUserId } from '@/session/session';
import { draftKey, dropSent } from './drafts';

type Outcome = { result: ResearchDraftSaved } | { error: ApiError };
type Saves = { outcomes: Record<string, Outcome>; last: ResearchDraftSaved | null };

const NONE: Saves = { outcomes: {}, last: null };
const pairOf = ({ messageId, topicId }: ResearchDraftSave) => `${messageId}.${topicId}`;

/**
 * 같은 답변을 새 키로 보내면 회차가 또 생긴다. 대화를 바꿨다 와도 저장한 것과 진행 중인 것을 알 수 있게 결과는
 * 캐시에, 응답을 잃은 키는 새로고침해도 남게 쓰던 글과 같은 곳에 둔다
 */
export function useResearchSaves(conversationId: string) {
  const client = useQueryClient();
  const { user: { userId } } = useSession();
  const queryKey = ['research-saves', userId, conversationId];
  const mutationKey = ['save-research', userId, conversationId];
  const { data = NONE } = useQuery<Saves>({ queryKey, queryFn: skipToken, staleTime: Infinity, gcTime: Infinity });
  const [pending] = useMutationState({
    filters: { mutationKey, status: 'pending' },
    select: mutation => pairOf(mutation.state.variables as ResearchDraftSave),
  });
  const nameOf = (body: ResearchDraftSave) => `research-draft-${conversationId}.${pairOf(body)}`;

  const record = (body: ResearchDraftSave, outcome: Outcome) => {
    // 기다리는 사이 로그아웃했으면 지운 캐시를 되살리지 않는다
    if (currentUserId(client) !== userId) return;
    client.setQueryData<Saves>(queryKey, (before = NONE) => ({
      outcomes: { ...before.outcomes, [pairOf(body)]: outcome },
      last: 'result' in outcome && outcome.result.topicId === body.topicId ? outcome.result : before.last,
    }));
  };
  const { mutate } = useMutation({
    mutationKey,
    mutationFn: ({ messageId, topicId, key }: ResearchDraftSave & { key: string }) =>
      saveResearchDraft(conversationId, { messageId, topicId }, currentCsrfToken(client), key),
    onSuccess: (result, body) => {
      record(body, { result });
      if (result.topicId !== body.topicId) return;
      dropSent(userId, nameOf(body), body.key);
      void client.invalidateQueries({ queryKey: ['topic-research', userId, body.topicId] });
    },
    onError: (error, body) => record(body, { error }),
  });

  return {
    last: data.last,
    pending: pending !== undefined,
    /** 저장 중이면 앞의 실패를 보이지 않는다. */
    of: (body: ResearchDraftSave) => {
      const saving = pending === pairOf(body);
      const outcome = saving ? undefined : data.outcomes[pairOf(body)];
      const result = outcome && 'result' in outcome ? outcome.result : undefined;
      return {
        saving,
        error: outcome && 'error' in outcome ? outcome.error : undefined,
        saved: result?.topicId === body.topicId ? result : undefined,
        mismatched: result !== undefined && result.topicId !== body.topicId,
      };
    },
    save: (body: ResearchDraftSave) => {
      // 버튼이 잠기기 전에 두 번 눌러도 한 번만 보낸다
      if (client.isMutating({ mutationKey }) > 0) return;
      mutate({ ...body, key: draftKey(userId, nameOf(body), pairOf(body)) });
    },
  };
}
