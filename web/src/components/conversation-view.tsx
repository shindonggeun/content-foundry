'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useEffectEvent, useLayoutEffect, useRef, useState } from 'react';
import { getContent, getConversation, stopAnswer, type Message } from '@/api/conversations';
import { threadKey, useAnswers, type Activity } from '@/conversations/answers';
import { sentKey, useDraft } from '@/conversations/drafts';
import { addMessages, isStreaming, merge, type Thread } from '@/conversations/thread';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { ANSWER_STATES, mayHaveUsedQuota, MessageItem } from './answer-parts';
import { UUID } from './asset-view';
import { Composer } from './composer';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { recoverFocus } from './focus';
import { GptStatus } from './gpt-status';
import { button, heading } from './styles';
import { useCoveredHeight } from './use-covered-height';

/** 이 탭이 받지 않는 답변의 상태를 다시 읽는 간격. 서버가 글을 저장하는 간격과 같다. */
const POLL_MS = 2_000;
const BOTTOM_SLACK_PX = 64;

export function ConversationView() {
  const conversationId = useSearchParams()?.get('id') ?? '';
  if (UUID.test(conversationId)) return <Loader key={conversationId} conversationId={conversationId} />;
  return (
    <>
      <h1 className={heading}>GPT 대화</h1>
      <p>대화를 찾을 수 없습니다. 주소를 확인하세요</p>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Loader({ conversationId }: { conversationId: string }) {
  const { user } = useSession();
  const { activityOf, stopReceiving } = useAnswers();
  const answerId = activityOf(conversationId)?.answerId ?? null;
  const queryKey = threadKey(user.userId, conversationId);
  const thread = useQuery({
    queryKey,
    // 읽는 사이 스트림이 써 넣은 글이 있어 읽기가 끝난 순간의 캐시와 합친다
    queryFn: async ({ client, signal }): Promise<Thread> => {
      const detail = await getConversation(conversationId, null, signal);
      return merge(client.getQueryData<Thread>(queryKey), detail);
    },
    refetchInterval: ({ state }) =>
      answerId === null && isStreaming(state.data?.messages.at(-1)) && state.error?.status !== 404 && POLL_MS,
  });

  // 마지막 답변이 아니라 받는 중인 그 답변을 본다. 접수를 아직 대화에 넣지 못했으면 마지막은 앞 답변이다
  const received = thread.data?.messages.find(({ messageId }) => messageId === answerId);
  const ended = received !== undefined && !isStreaming(received);
  const onEnded = useEffectEvent(() => stopReceiving(conversationId));
  useEffect(() => {
    if (ended) onEnded();
  }, [ended]);

  return (
    <>
      {!thread.data && <h1 className={heading}>GPT 대화</h1>}
      {thread.isPending && <p role="status">대화를 불러오는 중입니다</p>}
      {thread.error && (
        <ErrorNotice error={thread.error}>
          {thread.data && <p>보이는 내용이 최신이 아닐 수 있습니다.</p>}
          <button type="button" className={button} onClick={() => void thread.refetch()}>
            다시 시도
          </button>
        </ErrorNotice>
      )}
      {thread.data ? (
        <ThreadView thread={thread.data} />
      ) : (
        <Link href="/channels" className={button}>
          채널 목록
        </Link>
      )}
    </>
  );
}

const resendKey = (answer: Message) => `resend-${answer.messageId}`;

function ThreadView({ thread: { conversation, messages, olderCursor } }: { thread: Thread }) {
  const { conversationId, channelId } = conversation;
  const { user } = useSession();
  const { activityOf, send, dismissBusy } = useAnswers();
  const draftKey = sentKey(useDraft(user.userId, conversationId));
  const covered = useCoveredHeight();
  const activity = activityOf(conversationId);
  const last = messages.at(-1);
  const streaming = isStreaming(last);
  const mine = conversation.createdBy === user.userId;
  const sending = activity?.step === 'sending';
  const { away, toBottom, keepPosition } = useFollow(messages, activity, covered);
  const older = useOlderMessages(conversationId, olderCursor, keepPosition);

  const log = useRef<HTMLElement>(null);
  /** 누른 버튼은 곧 사라진다. 입력창으로 옮기면 폰에서 키보드가 올라온다. */
  const leaveButton = () =>
    recoverFocus(log.current, document.activeElement?.closest('button') ?? null, { preventScroll: true });

  const onStreamingEnd = useEffectEvent(() => dismissBusy(conversationId));
  useEffect(() => (streaming ? () => onStreamingEnd() : undefined), [streaming]);

  const press = (text: string, key: string) => {
    leaveButton();
    toBottom();
    send(conversationId, text, key);
  };
  // 글을 고치거나 그사이 답변이 바뀌었으면 지금 보낼 메시지의 실패가 아니다
  const failed = activity?.step === 'failed' && [draftKey, last && resendKey(last)].includes(activity.key) ? activity : null;

  let status = '';
  if (sending) status = '보내는 중입니다';
  else if (activity?.step === 'failed' && !streaming) status = '보내지 못했습니다';
  else if (last?.answer) status = ANSWER_STATES[last.answer.state];

  return (
    <>
      <Link href={`/channels/conversations?id=${channelId}`} className="inline-flex min-h-11 items-center self-start underline">
        대화 목록
      </Link>
      <div className="flex flex-col gap-1">
        <h1 className={`${heading} break-words`}>{conversation.title ?? '제목 없는 대화'}</h1>
        <p className="text-sm break-words text-muted">
          {conversation.contentId === null ? '자유 메모' : <ContentTitle contentId={conversation.contentId} />}
        </p>
        <p className="text-sm">답변은 사실 근거로 쓰지 않습니다</p>
        <GptStatus lastAnswer={last} />
      </div>

      {/* 위에 넣거나 아래에 붙은 만큼 useFollow 가 옮긴다. 브라우저도 옮기면 두 번 움직인다 */}
      <section ref={log} tabIndex={-1} aria-label="대화 내용" className="flex flex-col gap-4 [overflow-anchor:none]">
        {olderCursor !== null && (
          <button
            type="button"
            className={button}
            disabled={older.isPending}
            onClick={() => {
              leaveButton();
              older.mutate();
            }}
          >
            {older.isPending ? '불러오는 중' : '이전 메시지 보기'}
          </button>
        )}
        {older.error && <ErrorNotice error={older.error} />}
        {messages.length === 0 && <p>아직 메시지가 없습니다</p>}
        <ol className="flex flex-col gap-4">
          {messages.map((message) => (
            <MessageItem key={message.messageId} message={message} />
          ))}
        </ol>
        {streaming && activity?.step !== 'receiving' && (
          <p>다른 화면에서 받고 있거나 연결이 끊겼습니다. 서버에 저장된 답변을 확인하고 있습니다</p>
        )}
        {mine && last?.answer && !streaming && last.answer.state !== 'COMPLETED' && (
          <Resend answer={last} question={messages.at(-2)} sending={sending} onResend={press} />
        )}
        {failed && <SendFailure activity={failed} onRetry={() => press(failed.text, failed.key)} />}
      </section>
      {/* 조각마다 읽지 않고 상태가 바뀔 때만 읽는다 */}
      <p role="status" className="sr-only">
        {status}
      </p>

      {/* 여백이 없으면 끝까지 내려도 마지막 메시지가 키보드 뒤에 있다. 1.5rem 은 화면의 아래 여백이다 */}
      <div
        className="sticky z-10 -mx-4 flex flex-col gap-2 border-t border-line bg-page px-4 py-2"
        style={{ bottom: covered, marginBottom: `calc(${covered}px - 1.5rem)` }}
      >
        {away && (
          <button
            type="button"
            className={`${button} absolute -top-14 right-4`}
            onClick={() => {
              leaveButton();
              toBottom();
            }}
          >
            맨 아래로
          </button>
        )}
        {streaming && last && <Stop key={last.messageId} conversationId={conversationId} answer={last} onLeave={leaveButton} />}
        {mine ? (
          <Composer
            userId={user.userId}
            conversationId={conversationId}
            step={activity?.step ?? null}
            answering={streaming || activity?.step === 'receiving'}
            onSend={press}
          />
        ) : (
          <p>대화를 만든 사람만 메시지를 보낼 수 있습니다</p>
        )}
      </div>
    </>
  );
}

function ContentTitle({ contentId }: { contentId: string }) {
  const { user } = useSession();
  const { data, error } = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
  });
  return data?.topic.title ?? (error ? '콘텐츠 대화' : '콘텐츠를 불러오는 중입니다');
}

/** 맨 아래를 보고 있을 때만 새 글을 따라간다. 위를 읽고 있으면 건드리지 않는다. */
function useFollow(messages: Message[], activity: Activity | null, covered: number) {
  const [away, setAway] = useState(false);
  const following = useRef(true);
  /** 이전 메시지를 앞에 넣기 직전의, 문서 끝에서 잰 위치. */
  const fromEnd = useRef<number | null>(null);

  const toBottom = () => {
    following.current = true;
    const root = document.documentElement;
    root.scrollTop = root.scrollHeight;
  };
  const keepPosition = () => {
    const root = document.documentElement;
    fromEnd.current = root.scrollHeight - root.scrollTop;
  };

  useEffect(() => {
    const root = document.documentElement;
    const onScroll = () => {
      following.current = root.scrollHeight - root.scrollTop - root.clientHeight < BOTTOM_SLACK_PX;
      setAway(!following.current);
    };
    const onResize = () => following.current && toBottom();
    window.addEventListener('scroll', onScroll, { passive: true });
    window.addEventListener('resize', onResize);
    // 뒤로 왔을 때 브라우저가 떠나던 자리(목록 링크가 있는 맨 위)로 되돌리지 않게 한다
    history.scrollRestoration = 'manual';
    // 화면을 옮겨 오면 Next 가 이 화면의 layout effect 뒤에 맨 위로 올린다
    toBottom();
    return () => {
      history.scrollRestoration = 'auto';
      window.removeEventListener('scroll', onScroll);
      window.removeEventListener('resize', onResize);
    };
  }, []);

  useLayoutEffect(() => {
    if (fromEnd.current !== null) {
      const root = document.documentElement;
      root.scrollTop = root.scrollHeight - fromEnd.current;
      fromEnd.current = null;
    } else if (following.current) toBottom();
  }, [messages, activity, covered]);

  return { away, toBottom, keepPosition };
}

function useOlderMessages(conversationId: string, cursor: string | null, keepPosition: () => void) {
  const client = useQueryClient();
  const { user } = useSession();
  return useMutation({
    mutationFn: () => getConversation(conversationId, cursor),
    onSuccess: (detail) => {
      const queryKey = threadKey(user.userId, conversationId);
      const thread = client.getQueryData<Thread>(queryKey);
      const merged = thread && merge(thread, detail);
      if (merged === thread) return;
      keepPosition();
      client.setQueryData(queryKey, merged);
    },
  });
}

function Stop({ conversationId, answer, onLeave }: { conversationId: string; answer: Message; onLeave: () => void }) {
  const client = useQueryClient();
  const { user } = useSession();
  const stop = useMutation({
    mutationFn: () => stopAnswer(conversationId, answer.messageId, currentCsrfToken(client)),
    onSuccess: (message) =>
      client.setQueryData<Thread>(threadKey(user.userId, conversationId), (thread) => thread && addMessages(thread, [message])),
  });
  const stopping = stop.isPending || answer.answer?.stopRequested;

  // 누르기 전에 답변이 끝나도 사라진다
  const root = useRef<HTMLButtonElement>(null);
  const leave = useEffectEvent(onLeave);
  useLayoutEffect(() => {
    const own = root.current;
    return () => {
      if (document.activeElement === own) leave();
    };
  }, []);

  return (
    <>
      <button
        ref={root}
        type="button"
        className={`${button} self-start`}
        disabled={stopping}
        onClick={() => {
          onLeave();
          stop.mutate();
        }}
      >
        {stopping ? '중지하는 중' : '답변 중지'}
      </button>
      {stop.error && <ErrorNotice error={stop.error} />}
    </>
  );
}

type ResendProps = {
  answer: Message;
  question: Message | undefined;
  sending: boolean;
  onResend: (text: string, key: string) => void;
};

/** 키가 답변마다 하나라 두 번 누르거나 두 기기에서 눌러도 메시지는 하나다. */
function Resend({ answer, question, sending, onResend }: ResendProps) {
  if (question?.role !== 'USER') return null;
  return (
    <div className="flex flex-col items-start gap-2">
      <button type="button" className={button} disabled={sending} onClick={() => onResend(question.text, resendKey(answer))}>
        질문 다시 보내기
      </button>
      {mayHaveUsedQuota(answer) && <p className="text-sm text-muted">다시 보내면 GPT 사용량을 한 번 더 쓸 수 있습니다</p>}
    </div>
  );
}

function SendFailure({ activity, onRetry }: { activity: Activity; onRetry: () => void }) {
  const { limitUntil } = useAnswers();
  const error = activity.error!;
  return (
    <ErrorNotice error={error}>
      {error.outcomeUnknown && (
        <>
          <p>저장됐는지 확인하지 못했습니다. 다시 보내도 같은 메시지는 한 번만 저장됩니다.</p>
          <button type="button" className={button} onClick={onRetry}>
            다시 보내기
          </button>
        </>
      )}
      {error.code === 'PROVIDER_LIMIT_REACHED' && (
        <p>
          쓴 글은 그대로 있고 자동으로 보내지 않습니다.
          {limitUntil !== null && ` ${localTime(new Date(limitUntil).toISOString())}부터 다시 보낼 수 있습니다.`}
        </p>
      )}
    </ErrorNotice>
  );
}
