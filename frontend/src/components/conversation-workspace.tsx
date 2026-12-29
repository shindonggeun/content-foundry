'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useState } from 'react';
import { getConversation, listContents, listConversations, type Conversation } from '@/api/conversations';
import { threadQuery, useAnswers } from '@/conversations/answers';
import { merge, toThread, isStreaming } from '@/conversations/thread';
import { PromptExchange } from '@/prompts/exchange';
import { DraftEditor } from '@/prompts/draft-editor';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConversationList } from './conversation-list';
import { ErrorNotice } from './error-notice';
import { button, heading, input, section } from './styles';

export function ConversationWorkspace() {
  const params = useSearchParams();
  const channelId = params?.get('id') ?? '';
  if (!UUID.test(channelId)) return <ConversationList />;
  const list = `/channels/conversations?id=${channelId}`;
  if (!params?.has('draft')) return (
    <>
      <Link href={list + '&draft=1'} className={button}>프롬프트와 초안 작업실</Link>
      <ConversationList />
    </>
  );
  return (
    <>
      <Link href={list} className="underline">대화 목록</Link>
      <h1 className={heading}>프롬프트와 초안 작업실</h1>
      <Picker key={channelId} channelId={channelId} />
    </>
  );
}

function Picker({ channelId }: { channelId: string }) {
  const { user } = useSession();
  const [id, setId] = useState('');
  const list = useInfiniteQuery({
    queryKey: ['conversations', user.userId, channelId, null],
    queryFn: ({ pageParam, signal }) => listConversations(channelId, null, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const items = list.data?.pages.flatMap(page => page.items);
  return (
    <>
      <label>작업할 대화
        <select className={input} value={id} onChange={event => setId(event.target.value)}>
          <option value="">대화 선택</option>
          {items?.map(item => <option key={item.conversationId} value={item.conversationId}>
            {item.title ?? '제목 없는 대화'} · {item.messageCount}개 · {new Date(item.createdAt).toLocaleString('ko-KR')}
          </option>)}
        </select>
      </label>
      {list.error && <ErrorNotice error={list.error} />}
      {items?.length === 0 && <p>대화 목록에서 새 대화를 만들어 주세요.</p>}
      {list.hasNextPage && <button className={button} onClick={() => void list.fetchNextPage()}>대화 더 보기</button>}
      {id && <Work key={id} id={id} />}
    </>
  );
}

function Work({ id }: { id: string }) {
  const client = useQueryClient();
  const { user } = useSession();
  const { activityOf } = useAnswers();
  const activity = activityOf(id);
  const options = threadQuery(user.userId, id);
  const { data, error } = useQuery({
    ...options,
    refetchInterval: query => isStreaming(query.state.data?.messages.at(-1)) ? 2000 : false,
  });
  const older = useMutation({
    mutationFn: () => getConversation(id, data!.olderCursor),
    onSuccess: detail => client.setQueryData(options.queryKey, before => merge(before, toThread(detail))),
  });
  const [chosen, choose] = useState('');
  const [rewrite, setRewrite] = useState('');
  if (!data) return error ? <ErrorNotice error={error} /> : <p role="status">대화 불러오는 중</p>;
  const { conversation, messages, olderCursor } = data;
  const busy = isStreaming(messages.at(-1)) || activity?.step === 'sending' || activity?.step === 'receiving';
  const answers = messages.filter(m => m.role === 'ASSISTANT' && !isStreaming(m) && m.text).reverse();
  const selected = answers.find(m => m.messageId === chosen) ?? answers[0];
  return (
    <>
      <Link href={`/conversations/view?id=${id}`} className="underline">전체 대화 보기</Link>
      {error && <ErrorNotice error={error} />}
      {conversation.createdBy === user.userId && (
        <PromptExchange conversation={conversation} busy={busy} rewrite={rewrite}
          onAnswer={choose} onClear={() => setRewrite('')} />
      )}
      {busy && <p role="status">답변 받는 중입니다. 전체 대화에서 중지할 수 있습니다.</p>}
      <section className={section}>
        <label>저장할 답변
          <select className={input} value={selected?.messageId ?? ''} onChange={e => choose(e.target.value)}>
            {answers.map(answer => <option key={answer.messageId} value={answer.messageId}>
              {answer.seq}번째 메시지 · {answer.text.slice(0, 48)}
            </option>)}
          </select>
        </label>
        {olderCursor && <button className={button} disabled={older.isPending} onClick={() => older.mutate()}>이전 답변 보기</button>}
        {older.error && <ErrorNotice error={older.error} />}
        {selected ? <p className="max-h-72 overflow-auto whitespace-pre-wrap break-words">{selected.text}</p>
          : <p>답변을 받거나 외부 답변을 가져오세요.</p>}
      </section>
      <Target conversation={conversation} messageId={selected?.messageId} onRewrite={text => {
        setRewrite(text);
        if (text) document.getElementById('exchange')?.scrollIntoView();
      }} />
    </>
  );
}

function Target({ conversation, messageId, onRewrite }: {
  conversation: Conversation; messageId?: string; onRewrite: (text: string) => void;
}) {
  const { user } = useSession();
  const { channelId } = conversation;
  const [id, setId] = useState(conversation.contentId ?? '');
  const list = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: last => last.nextCursor,
  });
  const contents = list.data?.pages.flatMap(page => page.items);
  return (
    <section className={section}>
      <label>저장할 콘텐츠
        <select className={input} value={id} onChange={e => { onRewrite(''); setId(e.target.value); }}>
          <option value="">콘텐츠 선택</option>
          {id && !contents?.some(item => item.contentId === id) && <option value={id}>연결된 콘텐츠</option>}
          {contents?.map(item => <option key={item.contentId} value={item.contentId}>{item.topic.title}</option>)}
        </select>
      </label>
      {list.error && <ErrorNotice error={list.error} />}
      {list.hasNextPage && <button className={button} onClick={() => void list.fetchNextPage()}>콘텐츠 더 보기</button>}
      {id && <DraftEditor key={id} contentId={id} conversationId={conversation.conversationId}
        messageId={messageId} onRewrite={conversation.createdBy === user.userId ? onRewrite : undefined} />}
    </section>
  );
}
