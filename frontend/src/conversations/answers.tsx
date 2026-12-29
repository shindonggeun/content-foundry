'use client';

import { queryOptions, replaceEqualDeep, useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useEffect, useRef, useState, type ReactNode } from 'react';
import type { ApiError } from '@/api/client';
import { getConversation, type Message, type MessageTemplate } from '@/api/conversations';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, recheckSession } from '@/session/session';
import { dropSent } from './drafts';
import { sendMessage } from './stream';
import { addMessages, merge, toThread, type Thread } from './thread';

/** 접수되기 전에 실패했으면 error 가 있다. 접수된 뒤 끊긴 것은 대화를 다시 읽어 확인하므로 남기지 않는다. */
export type Activity = {
  key: string;
  text: string;
  template?: MessageTemplate;
  step: 'sending' | 'receiving' | 'failed';
  /** 받는 중인 답변의 messageId. */
  answerId: string | null;
  error: ApiError | null;
};

type Answers = {
  activityOf: (conversationId: string) => Activity | null;
  /** 공급사가 한도에 닿아 서버가 거절했을 때 다시 보낼 수 있는 시각. */
  limitUntil: number | null;
  /** 사람이 누른 것만 보낸다. 같은 대화에 보내는 중이면 무시한다. */
  send: (conversationId: string, text: string, key: string, template?: MessageTemplate) => void;
  /** 조회가 끝을 먼저 알렸다. 폰이 잠든 사이 죽은 연결은 한참 뒤에야 끊긴 줄 안다. */
  stopReceiving: (conversationId: string) => void;
  /** 앞 답변이 끝나지 않아 거절된 것이었으면 이제 보낼 수 있다. */
  dismissBusy: (conversationId: string) => void;
};

const AnswersContext = createContext<Answers | null>(null);

export function useAnswers(): Answers {
  const answers = useContext(AnswersContext);
  if (!answers) throw new Error('useAnswers 는 AnswersProvider 안에서만 쓴다');
  return answers;
}

const threadKey = (userId: string, conversationId: string) => ['conversation', userId, conversationId];

export const threadQuery = (userId: string, conversationId: string) =>
  queryOptions({
    queryKey: threadKey(userId, conversationId),
    queryFn: async ({ signal }) => toThread(await getConversation(conversationId, null, signal)),
    // 읽는 사이 스트림이 써 넣은 글이 있다. queryFn 에서 합치면 저장하기까지의 틈에 온 조각을 옛 글로 덮는다
    structuralSharing: (before, next) => replaceEqualDeep(before, merge(before as Thread | undefined, next as Thread)),
  });

const MINUTE_MS = 60_000;
/** 그릴 때마다 답변 전체의 서식을 다시 읽는다. 조각마다 그리면 긴 답변에서 화면이 멈춘다. */
const DRAW_EVERY_MS = 100;

/** 연결을 끊으면 서버가 공급사 호출도 끊는다. 화면을 옮겨도 받고, 로그아웃하거나 세션이 끝나 사라지면 끊는다. */
export function AnswersProvider({ children }: { children: ReactNode }) {
  const client = useQueryClient();
  const { userId } = useSession().user;
  const [activities, setActivities] = useState<Record<string, Activity | null>>({});
  const [limitUntil, setLimitUntil] = useState<number | null>(null);
  // 화면의 상태는 다음 렌더에야 바뀌어 연달아 누른 두 번째를 막지 못한다
  const running = useRef(new Map<string, AbortController>());

  useEffect(() => {
    const controllers = running.current;
    return () => controllers.forEach((controller) => controller.abort());
  }, []);

  const busy = Object.values(activities).some((activity) => activity && activity.step !== 'failed');
  useEffect(() => {
    if (!busy) return;
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [busy]);

  const setActivity = (conversationId: string, activity: Activity | null) =>
    setActivities((before) => ({ ...before, [conversationId]: activity }));

  /** 연결이 풀렸거나 다시 로그인해야 해서 받지 못했을 수 있다. */
  const recheckConnection = () => void client.invalidateQueries({ queryKey: ['chatgpt', userId] });

  async function receive(conversationId: string, text: string, key: string, signal: AbortSignal, template?: MessageTemplate) {
    const queryKey = threadKey(userId, conversationId);
    const show = (step: Activity['step'], rest: Partial<Activity> = {}) =>
      setActivity(conversationId, { key, text, template, step, answerId: null, error: null, ...rest });
    const put = (...messages: Message[]) =>
      client.setQueryData<Thread>(queryKey, (thread) => thread && addMessages(thread, messages));
    const reload = () => client.invalidateQueries({ queryKey });

    // 캐시가 비어 있던 동안의 조각도 잃지 않게 받은 글 전체를 여기에 모은다
    let answer: Message | null = null;
    let drawing: ReturnType<typeof setTimeout> | undefined;
    const draw = () => {
      drawing = undefined;
      if (answer && !signal.aborted) put(answer);
    };
    show('sending');
    try {
      const finished = await sendMessage(conversationId, template ?? text, {
        csrfToken: currentCsrfToken(client),
        idempotencyKey: key,
        signal,
        onAccepted: (event) => {
          answer = event.answer;
          dropSent(userId, conversationId, key);
          setLimitUntil(null);
          show('receiving', { answerId: answer.messageId });
          put(event.userMessage, answer);
          // 첫 메시지면 서버가 제목을 정했다
          void reload();
          void client.invalidateQueries({ queryKey: ['conversations', userId] });
        },
        onDelta: (piece) => {
          if (!answer) return;
          answer = { ...answer, text: answer.text + piece };
          drawing ??= setTimeout(draw, DRAW_EVERY_MS);
        },
      });
      clearTimeout(drawing);
      if (signal.aborted) return;
      put(finished);
      setActivity(conversationId, null);
      if (finished.answer?.state !== 'COMPLETED') recheckConnection();
    } catch (failure) {
      clearTimeout(drawing);
      if (signal.aborted) return;
      draw();
      const error = failure as ApiError;
      if (answer) setActivity(conversationId, null);
      else show('failed', { error });
      if (error.code === 'PROVIDER_LIMIT_REACHED' && error.retryAfterSeconds !== null) {
        // 화면은 분까지만 보인다. 내림하면 적힌 시각에 눌러도 거절된다
        setLimitUntil(Math.ceil((Date.now() + error.retryAfterSeconds * 1000) / MINUTE_MS) * MINUTE_MS);
      }
      void recheckSession(client, error);
    }
    running.current.delete(conversationId);
    void reload();
  }

  const answers: Answers = {
    activityOf: (conversationId) => activities[conversationId] ?? null,
    limitUntil,
    send: (conversationId, text, key, template) => {
      if (running.current.has(conversationId)) return;
      const controller = new AbortController();
      running.current.set(conversationId, controller);
      void receive(conversationId, text, key, controller.signal, template);
    },
    stopReceiving: (conversationId) => {
      running.current.get(conversationId)?.abort();
      running.current.delete(conversationId);
      setActivity(conversationId, null);
      recheckConnection();
    },
    dismissBusy: (conversationId) =>
      setActivities((before) =>
        before[conversationId]?.error?.code === 'ANSWER_IN_PROGRESS' ? { ...before, [conversationId]: null } : before,
      ),
  };
  return <AnswersContext value={answers}>{children}</AnswersContext>;
}
