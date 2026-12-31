'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useSyncExternalStore } from 'react';
import { ApiError } from '@/api/client';
import { createConversation, getContent, listContents, type Content } from '@/api/conversations';
import { UUID } from '@/components/asset-view';
import { useContentArchive } from '@/components/content-archive';
import { ErrorNotice } from '@/components/error-notice';
import { button, choiceButton, heading, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { useChannels } from '@/components/use-channels';
import { chatGptQuery } from '@/components/use-chatgpt';
import { editPolicy } from '@/contents/revisions';
import { threadQuery, useAnswers } from '@/conversations/answers';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { isStreaming } from '@/conversations/thread';
import { DraftEditor } from '@/prompts/draft-editor';
import { PromptExchange } from '@/prompts/exchange';
import { pasteHeadingId, PasteScript, pasteSourceKey, pasteWorkKey } from '@/prompts/paste-script';
import { ExistingScriptSources, ScriptSourceReview, eligibleAnswer } from '@/prompts/script-source-chooser';
import { useRequestKey } from '@/prompts/request-key';
import { readScript, ScenePreview } from '@/prompts/scene-preview';
import { empty, useRememberTarget, useScriptProgress, type Method } from '@/prompts/script-progress';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, currentUserId } from '@/session/session';

const queryString = () => window.location.search;
const serverSearch = () => '';
function watchAddress(listener: () => void) {
  window.addEventListener('script-target', listener);
  window.addEventListener('popstate', listener);
  window.addEventListener('pageshow', listener);
  return () => {
    window.removeEventListener('script-target', listener);
    window.removeEventListener('popstate', listener);
    window.removeEventListener('pageshow', listener);
  };
}

export default function ScriptsPage() {
  const address = useSyncExternalStore(watchAddress, queryString, serverSearch);
  return <ScriptsWorkspace key={address} address={address} />;
}

function ScriptsWorkspace({ address }: { address: string }) {
  const params = new URLSearchParams(address);
  const addressId = params.get('id') ?? '';
  const addressChannel = params.get('channel') ?? '';
  const hasAddress = params.has('id') || params.has('channel');
  const validAddress = params.has('id')
    ? UUID.test(addressId) && UUID.test(addressChannel)
    : !addressChannel || UUID.test(addressChannel);
  const scoped = hasAddress ? validAddress ? { contentId: addressId, channelId: addressChannel } : empty : undefined;
  const { user } = useSession();
  const workflow = useScriptProgress(user.userId, scoped);
  const { channelId, contentId } = workflow.progress;
  const channels = useChannels();
  const items = channels.data?.pages.flatMap(page => page.items) ?? [];
  const contents = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    enabled: !!channelId,
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const options = contents.data?.pages.flatMap(page => page.items) ?? [];
  const target = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
    enabled: !!contentId,
  });
  const selected = target.data?.channelId === channelId && target.data.contentId === contentId;
  const error = channels.error ?? contents.error ?? target.error;
  const wrongAddress = hasAddress && (!validAddress || (target.isSuccess && !selected));
  function pick(channel: string, content = '') {
    // 소재 전환마다 위치를 남겨 뒤로 가기와 다른 탭의 작업을 분리한다. 본문은 주소에 넣지 않는다.
    const path = new URL(window.location.href);
    if (!hasAddress) {
      path.searchParams.set('channel', channelId);
      if (contentId) path.searchParams.set('id', contentId);
      window.history.replaceState(null, '', path.pathname + path.search + path.hash);
    }
    path.searchParams.set('channel', channel);
    if (content) path.searchParams.set('id', content);
    else path.searchParams.delete('id');
    window.history.pushState(null, '', path.pathname + path.search + path.hash);
    window.dispatchEvent(new Event('script-target'));
  }

  return <>
    <h1 className={heading}>대본 짜기</h1>
    <section className={section}>
      <h2 className={sectionHeading}>1. 채널과 소재 고르기</h2>
      <p>대본을 쓸 콘텐츠를 고른 뒤 작업 방법을 선택하세요.</p>
      <label>채널
        <select className={input} value={channelId} onChange={e => pick(e.target.value)}>
          <option value="">채널 선택</option>
          {channelId && !items.some(c => c.channelId === channelId) && <option value={channelId}>이전 채널</option>}
          {items.map(c => <option key={c.channelId} value={c.channelId}>{c.slug}</option>)}
        </select>
      </label>
      {channels.hasNextPage && <button className={button} onClick={() => void channels.fetchNextPage()}>채널 더 보기</button>}
      {channelId && <>
        <label>소재
          <select className={input} value={contentId} onChange={e => pick(channelId, e.target.value)}>
            <option value="">소재 선택</option>
            {contentId && !options.some(c => c.contentId === contentId) &&
              <option value={contentId}>{selected ? target.data?.topic.title : '이전 소재'}</option>}
            {options.map(c => <option key={c.contentId} value={c.contentId}>{c.topic.title}</option>)}
          </select>
        </label>
        {contents.hasNextPage && <button className={button} onClick={() => void contents.fetchNextPage()}>소재 더 보기</button>}
        <Link href={`/contents/new?channel=${channelId}`} className="underline">새 소재 등록</Link>
      </>}
      {error && <ErrorNotice error={error} />}
    </section>
    {wrongAddress && <p role="alert">콘텐츠 주소와 채널을 확인하세요.</p>}
    {selected && target.data && target.isFetchedAfterMount && !target.error &&
      <WritableTarget key={contentId} target={target.data} workflow={workflow} />}
  </>;
}

type Workflow = ReturnType<typeof useScriptProgress>;

function WritableTarget({ target, workflow }: { target: Content; workflow: Workflow }) {
  const archive = useContentArchive(target);
  if (archive.channel.loading) return <p role="status">채널 상태를 확인하고 있습니다.</p>;
  if (archive.readOnly || editPolicy(target.state) === 'readonly') return <>
    <p>현재 콘텐츠는 대본을 읽을 수 있습니다.</p>
    {target.currentRevision && <SceneVideoLinks contentId={target.contentId} />}
  </>;
  return <Methods target={target} workflow={workflow} />;
}

function Methods({ target, workflow }: { target: Content; workflow: Workflow }) {
  const hasRevision = Boolean(target.currentRevision);
  const { user } = useSession();
  const client = useQueryClient();
  const { progress, update } = workflow;
  const { channelId, contentId, conversationId, method } = progress;
  useRememberTarget(user.userId, channelId, contentId);
  const chatMethod = method === 'direct' || method === 'external';
  const connection = useQuery({ ...chatGptQuery(user.userId), enabled: user.admin && chatMethod });
  const connected = !connection.error && connection.data?.status === 'CONNECTED';
  const keyFor = useRequestKey();
  const mounted = useRef(false);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const start = useMutation({
    mutationFn: () => {
      const csrf = currentCsrfToken(client);
      if (!mounted.current || currentUserId(client) !== user.userId || !csrf) throw new ApiError(null, null);
      return createConversation(channelId, contentId, csrf, keyFor(contentId));
    },
    onSuccess: () => void client.invalidateQueries({ queryKey: ['conversations', user.userId, channelId] }),
  });
  function select(next: Method) {
    if (conversationId) update({ ...progress, method: next });
    else start.mutate(undefined, {
      onSuccess: created => {
        if (currentUserId(client) === user.userId && created.createdBy === user.userId &&
            created.channelId === channelId && created.contentId === contentId && UUID.test(created.conversationId)) {
          update({ ...progress, conversationId: created.conversationId, method: next });
        }
      },
    });
  }
  return <>
    <section className={section}>
      <h2 className={sectionHeading}>2. 방법 고르기</h2>
      <p>이미 쓴 대본은 바로 붙여넣어 장면을 편집할 수 있습니다. 새로 만들려면 대화 방법을 선택하세요.</p>
      {chatMethod && connected && <p>ChatGPT가 연결되어 있습니다.</p>}
      {chatMethod && !connected && <p>연결 없이도 ‘ChatGPT에서’를 선택하면 초안까지 저장할 수 있습니다.{' '}
        {user.admin ? <Link className="underline" href="/connections">ChatGPT 연결 관리</Link> : '연결 설정은 관리자에게 문의하세요.'}
      </p>}
      <div className="flex flex-wrap gap-2">
        <button className={choiceButton} aria-pressed={method === 'paste'} disabled={start.isPending}
          onClick={() => { start.reset(); update({ ...progress, method: 'paste' }); }}>대본 붙여넣기</button>
        <button className={choiceButton} aria-pressed={method === 'existing'} disabled={start.isPending}
          onClick={() => update({ ...progress, method: 'existing' })}>기존 대화에서 고르기</button>
        <button className={choiceButton} aria-pressed={method === 'direct'} disabled={start.isPending}
          onClick={() => select('direct')}>앱에서 바로</button>
      </div>
      <button className={button} aria-pressed={method === 'external'} disabled={start.isPending}
        onClick={() => select('external')}>ChatGPT에서</button>
      {start.error && <ErrorNotice error={start.error} />}
    </section>
    {method === 'paste' && conversationId && <p>
      직접 쓴 요청과 대본 원문은 따로 보관합니다. <button className={button}
        onClick={() => select('direct')}>요청으로 돌아가기</button>
    </p>}
    {method === 'paste' && <PasteScript target={target} />}
    {method === 'existing' && <ExistingScriptSources target={target} />}
    {conversationId && chatMethod
      ? <Writing key={conversationId} method={method} target={target} workflow={workflow} />
      : hasRevision && <SceneVideoLinks contentId={contentId} />}
  </>;
}

function Writing({ method, target, workflow }: { method: Method; target: Content; workflow: Workflow }) {
  const hasRevision = Boolean(target.currentRevision);
  const { user } = useSession();
  const { progress, update } = workflow;
  const { channelId, contentId, conversationId: id } = progress;
  const { activityOf } = useAnswers();
  const activity = activityOf(id);
  const thread = useQuery({
    ...threadQuery(user.userId, id),
    refetchInterval: query => isStreaming(query.state.data?.messages.at(-1)) ? 2000 : false,
  });
  const pasted = useDraft(user.userId, 'script-answer-' + id);
  if (thread.error) return <>
    <ErrorNotice error={thread.error} />
    {hasRevision && <SceneVideoLinks contentId={contentId} />}
  </>;
  if (!thread.data || !thread.isFetchedAfterMount) return <p role="status">대화를 불러오는 중입니다.</p>;
  const { conversation, messages } = thread.data;
  if (conversation.createdBy !== user.userId || conversation.channelId !== channelId ||
      conversation.contentId !== contentId || conversation.conversationId !== id) {
    return <>
      <p role="alert">이 소재에 연결된 내 대화를 찾을 수 없습니다.</p>
      {hasRevision && <SceneVideoLinks contentId={contentId} />}
    </>;
  }
  const last = messages.at(-1);
  const busy = isStreaming(last) || activity?.step === 'sending' || activity?.step === 'receiving';
  const answer = last?.role === 'ASSISTANT' && last.answer?.state === 'COMPLETED' ? last : null;
  const imported = answer?.answer?.importedFrom === 'CHATGPT';
  const samePaste = imported && answer.text === pasted.text.replace(/^\uFEFF/, '').replace(/\r\n?/g, '\n');
  const review = answer && method === 'external' && imported;
  const reason = last?.answer?.reason;
  const limited = reason === 'LIMIT_REACHED' || activity?.error?.code === 'PROVIDER_LIMIT_REACHED';
  const saved = answer && progress.savedMessage === answer.messageId;
  function editPasted() {
    const source = pasteSourceKey(contentId);
    const before = readDraft(user.userId, source).text;
    const editing = !!readDraft(user.userId, pasteWorkKey(contentId)).text;
    if (before !== pasted.text && (before.trim() || editing) && !window.confirm(
      '대본 붙여넣기에 쓰던 글이 있습니다. 원문을 이 답변으로 바꿀까요?' +
      (editing ? ' 편집 중인 장면은 이전 원문의 것으로 남습니다. 옮긴 뒤 새 원문으로 다시 만들 수 있습니다.' : ''),
    )) return;
    writeDraft(user.userId, source, pasted.text);
    update({ ...progress, method: 'paste' });
    requestAnimationFrame(() => document.getElementById(pasteHeadingId)?.focus());
  }
  return <>
    <section className={section}>
      <h2 className={sectionHeading}>3. 대본 받기</h2>
      <p>{method === 'external' ? '요청을 복사해 ChatGPT에 보내세요. 돌아와 답변을 붙여넣고 장면을 확인한 뒤 대화에 가져오세요.'
        : '요청을 보내고 아래에서 답변을 확인하세요. 수정 요청도 이 대화에서 이어갈 수 있습니다.'}</p>
      <PromptExchange key={method} method={method} conversation={conversation} busy={busy} alreadyImported={samePaste}
        pasteHint={limited ? '사용 한도에 닿았습니다.' :
          reason === 'NOT_CONNECTED' || reason === 'TOKEN_UNAVAILABLE' ? '연결을 확인할 수 없습니다.' : undefined}
        onPaste={() => update({ ...progress, method: 'paste' })}
        onEdit={method === 'external' ? editPasted : undefined} />
      <Link className="underline" href={`/conversations/view?id=${id}`}>전체 대화 보기</Link>
      {busy && <p role="status">답변 받는 중입니다.</p>}
      {!busy && last?.answer && !answer && <p role="alert">답변이 완료되지 않았습니다. 전체 대화를 확인하거나 ChatGPT에서 직접 받아 오세요.</p>}
    </section>
    {method === 'direct' && eligibleAnswer(answer) && !busy && <ScriptSourceReview
      key={answer.messageId} target={target} conversation={conversation} answer={answer} />}
    {review && !busy && <section className={section}>
      <h2 className={sectionHeading}>4. 장면 확인하고 저장</h2>
      {!samePaste && <p>아래는 마지막으로 가져온 답변입니다. 수정한 글을 저장하려면 먼저 대화에 가져오세요.</p>}
      {!samePaste && <><p className="whitespace-pre-wrap break-words">{answer.text}</p>
        <ScenePreview result={readScript(answer.text)} /></>}
      <DraftEditor key={answer.messageId} contentId={contentId} conversationId={id} messageId={!samePaste && pasted.text ? undefined : answer.messageId}
        onSaved={() => update({ ...progress, savedMessage: answer.messageId })} />
    </section>}
    {(saved || hasRevision) && <SceneVideoLinks contentId={contentId} />}
  </>;
}

function SceneVideoLinks({ contentId }: { contentId: string }) {
  return <section className={section}>
    <h2 className={sectionHeading}>5. 영상 만들기</h2>
    <p>초안 저장과 대본 승인은 별도입니다. 콘텐츠에서 최신 대본과 검수 단계를 확인하세요.</p>
    <div className="flex flex-col gap-2 sm:flex-row sm:flex-wrap">
      <Link className={primaryButton} href={`/scene-videos?id=${contentId}`}>장면 영상 만들기</Link>
      <Link className={button} href={`/contents/view?id=${contentId}`}>영상 만들기 안내로 이동</Link>
    </div>
  </section>;
}
