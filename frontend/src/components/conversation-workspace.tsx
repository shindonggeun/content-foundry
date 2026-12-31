'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useState } from 'react';
import { createConversation, getContent, getConversation, listContents, listConversations, type Content, type Conversation } from '@/api/conversations';
import { threadQuery, useAnswers } from '@/conversations/answers';
import { SaveResearch } from '@/conversations/save-research';
import { merge, toThread, isStreaming } from '@/conversations/thread';
import { PromptExchange } from '@/prompts/exchange';
import { DraftEditor } from '@/prompts/draft-editor';
import { denied as accessLost } from '@/api/jobs';
import { useRequestKey } from '@/prompts/request-key';
import { currentCsrfToken } from '@/session/session';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConversationList } from './conversation-list';
import { ErrorNotice } from './error-notice';
import { button, heading, input, primaryButton, section, sectionHeading } from './styles';
import { useChannelName } from './use-channels';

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
  return <DraftWorkspace channelId={channelId} contentId={params.get('content')} list={list} />;
}

function DraftWorkspace({ channelId, contentId, list }: { channelId: string; contentId: string | null; list: string }) {
  const nameOfChannel = useChannelName(channelId);
  return (
    <>
      <Link href={list} className="underline">대화 목록</Link>
      <h1 className={heading}>
        프롬프트와 초안 작업실 <span className="font-normal wrap-anywhere text-muted">{nameOfChannel}</span>
      </h1>
      {contentId === null ? <Picker key={channelId} channelId={channelId} /> :
        <ScriptStart key={channelId + contentId} channelId={channelId} contentId={contentId} />}
    </>
  );
}

function ScriptStart({ channelId, contentId }: { channelId: string; contentId: string }) {
  const { user } = useSession();
  const content = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
    enabled: UUID.test(contentId),
  });
  const warning = content.error && (
    <ErrorNotice error={content.error}>
      {!accessLost(content.error) && (
        <button className={button} onClick={() => void content.refetch()}>콘텐츠 다시 확인</button>
      )}
    </ErrorNotice>
  );
  if (content.error && (!content.data || accessLost(content.error))) return warning;
  if (content.isLoading || (UUID.test(contentId) && !content.isFetchedAfterMount)) {
    return <p role="status">콘텐츠를 확인하고 있습니다</p>;
  }
  if (!UUID.test(contentId) || content.data?.channelId !== channelId || content.data.contentId !== contentId) {
    return <p role="alert">이 채널에서 콘텐츠를 찾을 수 없습니다.</p>;
  }
  // 외부 답변을 복사해 돌아왔을 때 일시적인 조회 오류로 입력 중인 글을 버리지 않는다.
  return (
    <>
      {warning}
      <Picker channelId={channelId} target={content.data} />
    </>
  );
}

function Picker({ channelId, target }: { channelId: string; target?: Content }) {
  const client = useQueryClient();
  const keyFor = useRequestKey();
  const contentId = target?.contentId ?? null;
  const { user } = useSession();
  const [id, setId] = useState('');
  const list = useInfiniteQuery({
    queryKey: ['conversations', user.userId, channelId, contentId],
    queryFn: ({ pageParam, signal }) => listConversations(channelId, contentId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const create = useMutation({
    mutationFn: () => createConversation(channelId, contentId, currentCsrfToken(client), keyFor(contentId)),
    onSuccess: () => void client.invalidateQueries({ queryKey: ['conversations', user.userId, channelId] }),
  });
  const denied = [list.error, create.error].find(accessLost);
  if (target && denied) return (
    <ErrorNotice error={denied}>
      {denied.code === 'CHANNEL_ACCESS_DENIED' && <p>채널 관리자에게 편집 권한을 요청하세요.</p>}
      <Link href="/channels" className={button}>채널 목록</Link>
    </ErrorNotice>
  );
  const items = list.data?.pages.flatMap(page => page.items)
    .filter(item => !target || (item.channelId === channelId && item.contentId === contentId)) ?? [];
  if (create.data) {
    if (create.data.channelId !== channelId || create.data.contentId !== contentId) {
      return <p role="alert">연결된 대화를 확인할 수 없습니다.</p>;
    }
    if (!items.some(item => item.conversationId === create.data.conversationId)) items.unshift(create.data);
  }
  return (
    <>
      {target && <>
        <h2 className={`${sectionHeading} break-words`}>{target.topic.title}</h2>
        <Link href={`/contents/view?id=${contentId}`} className="underline">제작 단계로 돌아가기</Link>
        <p>ChatGPT 계정을 연결하지 않아도 됩니다. 새 대화를 시작하거나 아래에서 기존 대화를 고르세요.</p>
        <ol className="list-decimal space-y-2 pl-5">
          <li>‘직접 쓴 요청’에 주제와 원하는 대본 길이를 적으세요.</li>
          <li>‘외부 답변 가져오기’에서 복사할 내용을 확인한 뒤 ‘프롬프트 복사’를 누르세요. 앞 대화도 포함됩니다.</li>
          <li>다른 서비스에서 받은 답변을 붙여넣고 ‘대화에 가져오기’를 누른 뒤 초안으로 저장하세요.</li>
        </ol>
        {!create.isSuccess && <button type="button" className={primaryButton} disabled={create.isPending}
          onClick={() => create.mutate(undefined, { onSuccess: result => setId(result.conversationId) })}>
          대본 작업 시작
        </button>}
        {create.error && <ErrorNotice error={create.error}>
          {create.error.outcomeUnknown && <p>다시 눌러도 대화는 하나만 만들어집니다.</p>}
        </ErrorNotice>}
      </>}
      <label>작업할 대화
        <select className={input} value={id} disabled={create.isPending} onChange={event => setId(event.target.value)}>
          <option value="">대화 선택</option>
          {items.map(item => <option key={item.conversationId} value={item.conversationId}>
            {target && item.createdBy !== user.userId && '다른 사람의 대화 · '}
            {item.title ?? '제목 없는 대화'} · {item.messageCount}개 · {new Date(item.createdAt).toLocaleString('ko-KR')}
          </option>)}
        </select>
      </label>
      {list.error && <ErrorNotice error={list.error} />}
      {!target && list.data && items.length === 0 && <p>대화 목록에서 새 대화를 만들어 주세요.</p>}
      {list.hasNextPage && <button className={button} onClick={() => void list.fetchNextPage()}>대화 더 보기</button>}
      {id && <Work key={id} id={id} target={target} />}
    </>
  );
}

function Work({ id, target }: { id: string; target?: Content }) {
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
  if (target && error && accessLost(error)) return <ErrorNotice error={error} />;
  if (target && (conversation.channelId !== target.channelId || conversation.contentId !== target.contentId)) {
    return <p role="alert">이 콘텐츠에 연결된 대화가 아닙니다.</p>;
  }
  const busy = isStreaming(messages.at(-1)) || activity?.step === 'sending' || activity?.step === 'receiving';
  const answers = messages.filter(m => m.role === 'ASSISTANT' && !isStreaming(m) && m.text).reverse();
  const selected = answers.find(m => m.messageId === chosen) ?? answers[0];
  return (
    <>
      <Link href={`/conversations/view?id=${id}`} className="underline">전체 대화 보기</Link>
      {error && <ErrorNotice error={error} />}
      {target && conversation.createdBy !== user.userId && (
        <p>다른 사람이 만든 대화입니다. 기존 답변은 초안으로 저장할 수 있습니다. 새 요청을 쓰려면 본인의 대화를 선택하거나 새로 시작하세요.</p>
      )}
      {conversation.createdBy === user.userId && (
        <>
          {target && <a href="#exchange" className="underline">요청 미리보기로 이동</a>}
          <PromptExchange conversation={conversation} busy={busy} rewrite={rewrite}
            onAnswer={choose} onClear={() => setRewrite('')} />
        </>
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
      <Target fixed={!!target} conversation={conversation} messageId={selected?.messageId} onRewrite={text => {
        setRewrite(text);
        if (text) document.getElementById('exchange')?.scrollIntoView();
      }} />
      <SaveResearch conversation={conversation} answer={selected} busy={busy}
        picked={!!selected && selected.messageId === chosen} />
    </>
  );
}

function Target({ fixed, conversation, messageId, onRewrite }: {
  fixed: boolean;
  conversation: Conversation; messageId?: string; onRewrite: (text: string) => void;
}) {
  const { user } = useSession();
  const { channelId } = conversation;
  const [id, setId] = useState(conversation.contentId ?? '');
  const list = useInfiniteQuery({
    enabled: !fixed,
    queryKey: ['contents', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: last => last.nextCursor,
  });
  const contents = list.data?.pages.flatMap(page => page.items);
  return (
    <section className={section}>
      {!fixed && <>
        <label>저장할 콘텐츠
          <select className={input} value={id} onChange={e => { onRewrite(''); setId(e.target.value); }}>
            <option value="">콘텐츠 선택</option>
            {id && !contents?.some(item => item.contentId === id) && <option value={id}>연결된 콘텐츠</option>}
            {contents?.map(item => <option key={item.contentId} value={item.contentId}>{item.topic.title}</option>)}
          </select>
        </label>
        {list.error && <ErrorNotice error={list.error} />}
        {list.hasNextPage && <button className={button} onClick={() => void list.fetchNextPage()}>콘텐츠 더 보기</button>}
      </>}
      {id && <DraftEditor key={id} contentId={id} conversationId={conversation.conversationId}
        messageId={messageId} onRewrite={conversation.createdBy === user.userId ? onRewrite : undefined} />}
    </section>
  );
}
