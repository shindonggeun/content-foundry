'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useMemo, useRef, useState } from 'react';
import { ApiError } from '@/api/client';
import { getConversation, listConversations, saveDraft, type Content, type Conversation, type DraftSave, type Message } from '@/api/conversations';
import { getTemplate, listTemplates } from '@/api/prompts';
import { readScript as readRevision, type Edit } from '@/api/revisions';
import { UUID } from '@/components/asset-view';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { Changes } from '@/contents/revision-history';
import { blankScene, editPolicy, fields, normalized, scriptOf, validation } from '@/contents/revisions';
import { draftKey, readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, currentUserId } from '@/session/session';
import { nextStep } from './next-step';
import { readPasteWork, scriptFingerprint, seedPaste, splitScene, type PasteWork } from './paste-script-draft';
import { readScript, ScenePreview } from './scene-preview';

type Pin = { id: string; cursor: string | null };
type Selection = { archived: boolean; conversation?: Pin; answer?: Pin };
const emptySelection: Selection = { archived: false };

function readSelection(text: string): Selection {
  function pin(value: Pin | undefined) {
    return value && UUID.test(value.id) && (value.cursor === null || typeof value.cursor === 'string') ? value : undefined;
  }
  try {
    const stored = JSON.parse(text) as Selection;
    const conversation = pin(stored.conversation);
    return { archived: stored.archived === true, conversation, answer: conversation ? pin(stored.answer) : undefined };
  } catch {
    return emptySelection;
  }
}

function belongsToTarget(conversation: Conversation, target: Content) {
  return UUID.test(conversation.conversationId) && conversation.channelId === target.channelId &&
    conversation.contentId === target.contentId;
}

export function eligibleAnswer(message: Message | null | undefined): message is Message {
  return !!message && UUID.test(message.messageId) && message.role === 'ASSISTANT' &&
    message.answer?.state === 'COMPLETED' && !!message.text.trim();
}

export function ExistingScriptSources({ target }: { target: Content }) {
  const { user } = useSession();
  const { channelId, contentId } = target;
  const key = 'script-source-selection-' + contentId;
  const selection = readSelection(useDraft(user.userId, key).text);
  const { archived, conversation, answer } = selection;
  const setSelection = (next: Selection) => writeDraft(user.userId, key, JSON.stringify(next));
  const listKey = ['script-source-conversations', user.userId, channelId, contentId, archived];
  const conversations = useInfiniteQuery({
    queryKey: listKey,
    queryFn: ({ pageParam, signal }) => listConversations(channelId, contentId, pageParam, signal, archived),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const matches = (item: Conversation) => belongsToTarget(item, target) && !!item.archivedAt === archived;
  const items = new Map(conversations.data?.pages.flatMap((page, index) => page.items.filter(matches).map(item => [
    item.conversationId, { item, cursor: conversations.data!.pageParams[index] },
  ] as const)));
  const savedPage = useQuery({
    queryKey: [...listKey, 'selected', conversation?.id, conversation?.cursor],
    queryFn: ({ signal }) => listConversations(channelId, contentId, conversation!.cursor, signal, archived),
    enabled: !!conversation && conversation.cursor !== null && conversations.isFetchedAfterMount &&
      !conversations.error && !items.has(conversation.id),
  });
  if (savedPage.isFetchedAfterMount && !savedPage.error && conversation) {
    const saved = savedPage.data?.items.find(item => item.conversationId === conversation.id && matches(item));
    if (saved && !items.has(saved.conversationId)) items.set(saved.conversationId, { item: saved, cursor: conversation.cursor });
  }
  const selected = !conversations.error && conversations.isFetchedAfterMount && conversation ? items.get(conversation.id) : undefined;

  return <>
    <section className={section}>
      <h2 className={sectionHeading}>3. 기존 대화에서 답변 고르기</h2>
      <button type="button" className={button} aria-pressed={archived}
        onClick={() => setSelection({ archived: !archived })}>보관한 대화 보기</button>
      <label>콘텐츠 대화
        <select className={input} value={selected?.item.conversationId ?? ''} onChange={event => {
          const item = items.get(event.target.value);
          setSelection({ archived, conversation: item && { id: item.item.conversationId, cursor: item.cursor } });
        }}>
          <option value="">대화 선택</option>
          {[...items.values()].map(({ item }) => <option key={item.conversationId} value={item.conversationId}>
            {item.title ?? '제목 없는 대화'} · {localTime(item.createdAt)}
          </option>)}
        </select>
      </label>
      {conversations.error && <ErrorNotice error={conversations.error} />}
      {savedPage.error && <ErrorNotice error={savedPage.error} />}
      {(conversations.isPending || savedPage.isFetching) && <p role="status">콘텐츠에 연결된 대화를 확인하는 중입니다.</p>}
      {conversations.isSuccess && !items.size && <p>이 콘텐츠에 연결된 대화가 없습니다.</p>}
      {conversation && conversations.isSuccess && !selected && !savedPage.isFetching && conversations.hasNextPage &&
        <p>고른 대화를 이 쪽에서 찾지 못했습니다. 대화 더 보기에서 계속 확인하세요.</p>}
      {conversations.hasNextPage && <button type="button" className={button} disabled={conversations.isFetching}
        onClick={() => void conversations.fetchNextPage()}>대화 더 보기</button>}
    </section>
    {selected && <SourceMessages key={selected.item.conversationId} target={target} conversationId={selected.item.conversationId}
      chosen={answer} choose={next => setSelection({
        archived, conversation: { id: selected.item.conversationId, cursor: selected.cursor }, answer: next,
      })} />}
  </>;
}

function SourceMessages({ target, conversationId, chosen, choose }: {
  target: Content; conversationId: string; chosen?: Pin; choose: (next?: Pin) => void;
}) {
  const { user } = useSession();
  const key = ['script-source-messages', user.userId, target.channelId, target.contentId, conversationId];
  const messages = useInfiniteQuery({
    queryKey: key,
    queryFn: ({ pageParam, signal }) => getConversation(conversationId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const expected = (value: Conversation) => value.conversationId === conversationId && belongsToTarget(value, target);
  const verified = messages.isFetchedAfterMount && !messages.error &&
    !!messages.data?.pages.every(page => expected(page.conversation));
  const options = new Map(verified ? messages.data?.pages.flatMap((page, index) => page.messages.filter(eligibleAnswer).map(message => [
    message.messageId, { message, cursor: messages.data!.pageParams[index] },
  ] as const)) : []);
  const savedPage = useQuery({
    queryKey: [...key, 'selected', chosen?.id, chosen?.cursor],
    queryFn: ({ signal }) => getConversation(conversationId, chosen!.cursor, signal),
    enabled: verified && !!chosen && !options.has(chosen.id),
  });
  const restored = savedPage.isFetchedAfterMount && !savedPage.error && savedPage.data && expected(savedPage.data.conversation)
    ? savedPage.data.messages.find(message => eligibleAnswer(message) && message.messageId === chosen?.id) : undefined;
  const answer = chosen && verified ? options.get(chosen.id)?.message ?? restored : undefined;
  const conversation = verified ? messages.data?.pages[0]?.conversation : undefined;
  if (answer && conversation) return <ScriptSourceReview key={answer.messageId}
    target={target} answer={answer} conversation={conversation} onBack={() => choose()} />;

  return <section className={section} aria-label="대화 답변">
    {messages.error && <ErrorNotice error={messages.error} />}
    {savedPage.error && <ErrorNotice error={savedPage.error} />}
    {(messages.isPending || savedPage.isFetching) && <p role="status">대화의 답변을 확인하는 중입니다.</p>}
    {messages.isFetchedAfterMount && messages.data && !verified && !messages.error &&
      <p role="alert">이 콘텐츠에 연결된 대화를 확인할 수 없습니다.</p>}
    {verified && <>
      {!options.size && <p>이 쪽에 검토할 수 있는 완료된 답변이 없습니다.</p>}
      <ul className="flex flex-col gap-3">
        {[...options.values()].sort((a, b) => b.message.seq - a.message.seq).map(({ message, cursor }) => (
          <li key={message.messageId} className="min-w-0 rounded-lg bg-surface p-3">
            <p className="line-clamp-3 whitespace-pre-wrap wrap-anywhere">{[...message.text].slice(0, 180).join('')}</p>
            <p className="text-sm text-muted">{localTime(message.createdAt)}</p>
            <button type="button" className={button} onClick={() => choose({
              id: message.messageId, cursor: cursor ?? String(message.seq + 1),
            })}>답변 {message.seq} 검토하기</button>
          </li>
        ))}
      </ul>
      {messages.hasNextPage && <button type="button" className={button} disabled={messages.isFetching}
        onClick={() => void messages.fetchNextPage()}>이전 답변 더 보기</button>}
    </>}
  </section>;
}

type Work = Partial<Pick<PasteWork, 'edit'>> & { version: number; edited?: boolean };
type Receipt = {
  key: string;
  identity: string;
  kind: 'unknown' | 'conflict' | 'saved';
  savedVersion?: number;
  revisionNo?: number;
  created?: boolean;
};
type Attempt = { body: DraftSave; version: number; key: string; identity: string; csrf: string; replay: boolean };

function readWork(text: string): Work | null {
  const edit = readPasteWork(text);
  if (edit) return edit;
  try {
    const value = JSON.parse(text) as Work;
    return !('edit' in value) && Number.isSafeInteger(value.version) && value.version >= 1 ? { version: value.version } : null;
  } catch {
    return null;
  }
}

function standaloneScript(text: string) {
  const whole = text.trim();
  const fenced = whole.match(/^(`{3,}|~{3,})[ \t]*(?:json)?[ \t]*\n([\s\S]*?)\n {0,3}\1[ \t]*$/i);
  const candidate = fenced ? fenced[2].trim() : whole;
  if (!candidate.startsWith('{')) return null;
  try {
    JSON.parse(candidate);
    const parsed = readScript(candidate);
    return typeof parsed === 'string' ? null : parsed;
  } catch {
    return null;
  }
}

function readReceipt(text: string): Receipt | null {
  try {
    const value = JSON.parse(text) as Receipt;
    return typeof value.key === 'string' && typeof value.identity === 'string' &&
      ['unknown', 'conflict', 'saved'].includes(value.kind) ? value : null;
  } catch {
    return null;
  }
}

type ReviewProps = { target: Content; conversation: Conversation; answer: Message; onBack?: () => void };

export function ScriptSourceReview(props: ReviewProps) {
  if (!belongsToTarget(props.conversation, props.target) || !eligibleAnswer(props.answer)) return null;
  return <Review key={`${props.target.contentId}:${props.conversation.conversationId}:${props.answer.messageId}`} {...props} />;
}

type ReferenceProps = { target: Content; conversation?: Conversation };

export function ScriptReferences({ target, conversation }: ReferenceProps) {
  const [open, setOpen] = useState(false);
  return <>
    <button type="button" className={button} aria-expanded={open}
      onClick={() => setOpen(!open)}>이전 요청과 양식 참고</button>
    {open && <ReferenceMaterials key={`${target.channelId}:${target.contentId}`} target={target} conversation={conversation} />}
  </>;
}

function ReferenceMaterials({ target, conversation }: ReferenceProps) {
  const { user } = useSession();
  const { channelId, contentId } = target;
  const [conversationId, setConversationId] = useState(conversation?.conversationId ?? '');
  const [templateId, setTemplateId] = useState('');
  const list = useInfiniteQuery({
    queryKey: ['script-reference-conversations', user.userId, channelId, contentId],
    queryFn: ({ pageParam, signal }) => listConversations(channelId, contentId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const choices = new Map<string, Conversation>();
  if (conversation && belongsToTarget(conversation, target)) choices.set(conversation.conversationId, conversation);
  if (list.isFetchedAfterMount && !list.error) {
    for (const item of list.data?.pages.flatMap(page => page.items) ?? []) {
      if (belongsToTarget(item, target)) choices.set(item.conversationId, item);
    }
  }
  const templates = useInfiniteQuery({
    queryKey: ['templates', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listTemplates(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const available = new Map(templates.isFetchedAfterMount && !templates.error
    ? templates.data?.pages.flatMap(page => page.items.filter(item => item.archivedAt === null && UUID.test(item.templateId))
      .map(item => [item.templateId, item] as const)) : []);
  const selected = available.get(templateId);
  const detail = useQuery({
    queryKey: ['script-reference-template', user.userId, channelId, contentId, templateId, selected?.version],
    queryFn: ({ signal }) => getTemplate(templateId, signal),
    enabled: !!selected,
  });
  const template = detail.data;

  return <div className="flex min-w-0 flex-col gap-3 rounded-lg bg-surface p-3">
    <p className="text-sm text-muted">{conversation
      ? '참고 자료를 바꿔도 편집한 대본과 저장할 답변 출처는 그대로 유지됩니다.'
      : '참고 자료를 열어도 붙여넣은 원문과 편집한 장면은 그대로 유지됩니다. 참고한 대화는 출처로 저장되지 않습니다.'}</p>
    <label>참고할 대화
      <select className={input} value={choices.has(conversationId) ? conversationId : ''}
        onChange={event => setConversationId(event.target.value)}>
        {!choices.has(conversationId) && <option value="">대화 선택</option>}
        {[...choices.values()].map(item => <option key={item.conversationId} value={item.conversationId}>
          {item.title ?? '제목 없는 대화'} · {localTime(item.createdAt)}
        </option>)}
      </select>
    </label>
    {list.error && <ErrorNotice error={list.error} />}
    {list.isSuccess && !list.hasNextPage && !choices.size && <p>이 콘텐츠에 연결된 대화가 없습니다.</p>}
    {list.hasNextPage && <button className={button} disabled={list.isFetching}
      onClick={() => void list.fetchNextPage()}>참고 대화 더 보기</button>}
    {choices.has(conversationId) && <PreviousRequests key={conversationId} target={target} conversationId={conversationId} />}
    <label>참고할 양식
      <select className={input} value={selected?.templateId ?? ''} onChange={event => setTemplateId(event.target.value)}>
        <option value="">양식 선택</option>
        {[...available.values()].map(item => <option key={item.templateId} value={item.templateId}>
          {item.name} · 버전 {item.version}
        </option>)}
      </select>
    </label>
    {templates.error && <ErrorNotice error={templates.error} />}
    {templates.hasNextPage && <button className={button} disabled={templates.isFetching}
      onClick={() => void templates.fetchNextPage()}>양식 더 보기</button>}
    {templates.isSuccess && !available.size && !templates.hasNextPage && <p>사용 가능한 양식이 없습니다.</p>}
    {selected && (detail.error ? <ErrorNotice error={detail.error} /> : !detail.isFetchedAfterMount
      ? <p role="status">양식을 확인하는 중입니다.</p>
      : template?.channelId === channelId && template.templateId === templateId &&
        template.archivedAt === null && template.version === selected.version
        ? <p className="whitespace-pre-wrap wrap-anywhere">{template.body}</p>
        : <p role="alert">선택한 양식을 확인할 수 없습니다.</p>)}
  </div>;
}

function PreviousRequests({ target, conversationId }: { target: Content; conversationId: string }) {
  const { user } = useSession();
  const [requestId, setRequestId] = useState('');
  const history = useInfiniteQuery({
    queryKey: ['script-reference-requests', user.userId, target.channelId, target.contentId, conversationId],
    queryFn: ({ pageParam, signal }) => getConversation(conversationId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  if (history.error) return <ErrorNotice error={history.error} />;
  if (!history.isFetchedAfterMount || !history.data) return <p role="status">이전 요청을 확인하는 중입니다.</p>;
  if (!history.data.pages.every(page => page.conversation.conversationId === conversationId &&
    belongsToTarget(page.conversation, target))) return <p role="alert">이 콘텐츠의 요청을 확인할 수 없습니다.</p>;
  const requests = new Map(history.data.pages.flatMap(page => page.messages)
    .filter(message => message.role === 'USER' && message.text.trim())
    .sort((a, b) => b.seq - a.seq).map(message => [message.messageId, message]));
  const selected = requests.get(requestId);
  return <>
    <label>이전 요청
      <select className={input} value={selected?.messageId ?? ''} onChange={event => setRequestId(event.target.value)}>
        <option value="">요청 선택</option>
        {[...requests.values()].map(message => <option key={message.messageId} value={message.messageId}>
          요청 {message.seq} · {message.text.slice(0, 48)}
        </option>)}
      </select>
    </label>
    {!requests.size && !history.hasNextPage && <p>이 대화에 이전 요청이 없습니다.</p>}
    {history.hasNextPage && <button className={button} disabled={history.isFetching}
      onClick={() => void history.fetchNextPage()}>이전 요청 더 보기</button>}
    {selected && <p className="whitespace-pre-wrap wrap-anywhere">{selected.text}</p>}
  </>;
}

function Review({ target, conversation, answer, onBack }: ReviewProps) {
  const { user } = useSession();
  const client = useQueryClient();
  const { contentId, channelId } = target;
  const { conversationId } = conversation;
  const scope = `script-source-${contentId}-${conversationId}-${answer.messageId}`;
  const workKey = scope + '-work';
  const receiptKey = scope + '-receipt';
  const sending = useRef(false);
  const mounted = useRef(false);
  const [initialVersion] = useState(target.version);
  const [errors, setErrors] = useState<string[]>([]);
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  }, []);
  const work = readWork(useDraft(user.userId, workKey).text);
  const receipt = readReceipt(useDraft(user.userId, receiptKey).text);
  const parsed = useMemo(() => standaloneScript(answer.text), [answer.text]);
  const initial = useMemo(() => parsed
    ? { title: parsed.title, scenes: parsed.scenes.map(scene => ({ ...blankScene(), ...scene })) }
    : seedPaste(answer.text, target.topic.title), [answer.text, parsed, target.topic.title]);
  const edit = work?.edit ?? initial;
  const version = work?.version ?? initialVersion;
  const edited = work?.edited === true || !parsed;
  const sent = useMemo(() => normalized(edit), [edit]);
  const identity = `${version}:${edited ? scriptFingerprint(sent) : 'original'}`;
  const unknown = receipt?.kind === 'unknown';
  const sameAttempt = receipt?.identity === identity;
  const canReplay = unknown && sameAttempt;
  const saved = receipt?.kind === 'saved' && sameAttempt ? receipt : null;
  const stale = !saved && (receipt?.kind === 'conflict' || (!canReplay && version !== target.version) || (unknown && !sameAttempt));
  const readonly = !!target.archivedAt || editPolicy(target.state) === 'readonly';
  const contentKey = ['content', user.userId, contentId];
  const reviewKey = ['script-source-review-latest', user.userId, channelId, contentId, conversationId, answer.messageId];
  const latest = useQuery({
    queryKey: reviewKey,
    queryFn: ({ signal }) => readRevision(contentId, signal),
    enabled: false,
    gcTime: 0,
  });
  const checked = !latest.isFetching && !latest.error && latest.data?.content.contentId === contentId &&
    latest.data.content.channelId === channelId && latest.data.content.version >= target.version ? latest.data : undefined;
  const store = (next: Work) => writeDraft(user.userId, workKey, JSON.stringify(next));
  const record = (next: Receipt | null) => writeDraft(user.userId, receiptKey, next ? JSON.stringify(next) : '');

  function mayRecord(attempt: Attempt) {
    const current = readReceipt(readDraft(user.userId, receiptKey).text);
    return currentUserId(client) === user.userId && current?.kind === 'unknown' &&
      current.key === attempt.key && current.identity === attempt.identity;
  }

  const save = useMutation({
    retry: false,
    mutationFn: (attempt: Attempt) => {
      if (!mounted.current || currentUserId(client) !== user.userId || currentCsrfToken(client) !== attempt.csrf) {
        throw new ApiError(null, null);
      }
      return saveDraft(conversationId, attempt.body, attempt.version, attempt.csrf, attempt.key);
    },
    onSuccess: (result, attempt) => {
      if (!mayRecord(attempt)) return;
      if (result.contentId !== contentId) return;
      record({
        key: attempt.key, identity: attempt.identity, kind: 'saved', savedVersion: result.version,
        revisionNo: result.revisionNo, created: result.created,
      });
      void client.invalidateQueries({ queryKey: contentKey, exact: true });
      void client.invalidateQueries({ queryKey: ['contents', user.userId, channelId] });
    },
    onError: (error, attempt) => {
      if (!mayRecord(attempt)) return;
      if (error.code === 'VERSION_CONFLICT') {
        record({ key: attempt.key, identity: attempt.identity, kind: 'conflict' });
      } else if (!attempt.replay && !error.outcomeUnknown) record(null);
    },
    onSettled: () => { sending.current = false; },
  });

  function update(next: Edit) {
    store({ version, edit: next, edited: true });
    setErrors([]);
    if (!stale) save.reset();
  }

  function submit() {
    const csrf = currentCsrfToken(client);
    if (readonly || stale || saved || sending.current || !csrf || currentUserId(client) !== user.userId) return;
    const problems = edited ? validation(sent) : [];
    if (edited && sent.title.includes('\n')) problems.push('대본 제목은 한 줄로 입력하세요.');
    setErrors(problems);
    if (problems.length) return;
    sending.current = true;
    const body = { contentId, messageId: answer.messageId, ...(edited ? { draft: sent } : {}) };
    store(edited ? { version, edit, edited } : { version });
    const key = canReplay && receipt ? receipt.key : draftKey(user.userId, scope + '-attempt', identity);
    record({ key, identity, kind: 'unknown' });
    void client.resetQueries({ queryKey: reviewKey, exact: true });
    save.mutate({ body, version, key, identity, csrf, replay: canReplay });
  }

  function rebase() {
    if (!checked || checked.content.archivedAt || editPolicy(checked.content.state) === 'readonly') return;
    store(edited ? { version: checked.content.version, edit, edited } : { version: checked.content.version });
    record(null);
    client.setQueryData<Content>(contentKey, current => current && current.version > checked.content.version ? current : checked.content);
    save.reset();
    setErrors([]);
  }

  return <section className={section} aria-labelledby="script-source-review">
    <h2 className={sectionHeading} id="script-source-review">답변 검토</h2>
    <p className="wrap-anywhere">{conversation.title ?? '제목 없는 대화'} · 답변 {answer.seq}</p>
    <details className="min-w-0 rounded-lg bg-surface p-4">
      <summary className="cursor-pointer font-medium">답변 원문 보기</summary>
      <p className="mt-3 whitespace-pre-wrap wrap-anywhere">{answer.text}</p>
    </details>
    <ScriptReferences target={target} conversation={conversation} />
    <ScenePreview result={edit} />
    <form className="flex min-w-0 flex-col gap-4" noValidate onSubmit={event => { event.preventDefault(); submit(); }}>
      <fieldset className="flex min-w-0 flex-col gap-4" disabled={readonly || save.isPending || unknown || !!saved}>
        <label>대본 제목<input className={input} value={edit.title}
          onChange={event => update({ ...edit, title: event.target.value })} /></label>
        <ReviewScenes scenes={edit.scenes} update={scenes => update({ ...edit, scenes })} />
      </fieldset>
      {readonly && <p>현재 상태에서는 대본을 저장할 수 없습니다.</p>}
      {!readonly && <p>저장한 제목과 장면으로 초안을 만들고, 선택한 답변을 출처로 기록합니다.</p>}
      {errors.length > 0 && <ul role="alert" className="list-disc pl-5 text-danger">{errors.map(error => <li key={error}>{error}</li>)}</ul>}
      {save.error && !unknown && !stale &&
        <p role="status">편집한 내용과 답변 출처는 그대로 있습니다. {nextStep(save.error, '저장하세요')}</p>}
      {unknown && !save.isPending && <p role="status">저장 결과를 확인하지 못했습니다. 입력한 내용과 답변 출처를 유지했습니다.</p>}
      {stale && <div className={section}>
        <p role="status">최신 대본을 확인한 뒤 같은 답변의 편집을 계속하세요.</p>
        <button type="button" className={button} disabled={latest.isFetching}
          onClick={() => void latest.refetch()}>최신 대본 확인</button>
        {latest.error && <ErrorNotice error={latest.error} />}
        {checked && <>
          <p>편집 기준 {version} · 서버 {checked.content.version}</p>
          {checked.revision ? <Changes before={edit} after={scriptOf(checked.revision)} left="내 편집" right="서버 최신 대본" />
            : <p>서버에 저장된 대본이 아직 없습니다.</p>}
          {!checked.content.archivedAt && editPolicy(checked.content.state) !== 'readonly' &&
            <button type="button" className={button} onClick={rebase}>최신 버전을 기준으로 편집 계속</button>}
        </>}
      </div>}
      {save.error && <ErrorNotice error={save.error} />}
      {saved ? <>
        <p role="status">대본 버전 {saved.revisionNo} · {saved.created ? '초안 저장 완료' : '내용이 같아 기존 버전을 유지했습니다.'}</p>
        <Link className={primaryButton} href={`/contents/view?id=${contentId}#script`}>저장한 대본 검수하기</Link>
        <button type="button" className={button} disabled={readonly || target.version < (saved.savedVersion ?? version)}
          onClick={() => {
            store(edited ? { version: target.version, edit, edited } : { version: target.version });
            record(null);
            save.reset();
          }}>계속 편집</button>
      </> : <button className={primaryButton} disabled={readonly || stale || save.isPending}>
        {save.isPending ? '저장 중' : canReplay ? '같은 저장 다시 확인' : '답변을 초안으로 저장'}
      </button>}
      {onBack && <button type="button" className={button} onClick={onBack}>다른 답변 고르기</button>}
    </form>
  </section>;
}

function ReviewScenes({ scenes, update }: { scenes: Edit['scenes']; update: (scenes: Edit['scenes']) => void }) {
  const narration = useRef(new Map<number, HTMLTextAreaElement>());
  const [splitError, setSplitError] = useState<number>();

  function replace(index: number, count: number, ...added: Edit['scenes']) {
    const next = scenes.slice();
    next.splice(index, count, ...added);
    update(next);
    setSplitError(undefined);
  }

  return <>
    <p className="text-sm text-muted">내레이션 중간에 커서를 놓으면 장면을 나눌 수 있습니다.</p>
    {scenes.map((scene, index) => <fieldset key={index} className="grid min-w-0 gap-3 rounded-xl bg-surface p-4 sm:grid-cols-2">
      <legend className="px-1 font-semibold">장면 {index + 1}</legend>
      {fields.map(([field, label]) => <label key={field} className="min-w-0">{label}
        <textarea className={`${input} block py-2`} rows={3} value={scene[field] ?? ''}
          ref={field === 'narration' ? node => {
            if (node) narration.current.set(index, node);
            else narration.current.delete(index);
          } : undefined}
          onChange={event => replace(index, 1, { ...scene, [field]: event.target.value })} />
      </label>)}
      <label>길이(ms)<input className={input} type="number" min={1} max={60000} value={scene.durationMs || ''}
        onChange={event => replace(index, 1, { ...scene, durationMs: Number(event.target.value) })} /></label>
      <div className="flex flex-wrap gap-2 sm:col-span-2">
        <button type="button" className={button} disabled={scenes.length >= 60} onClick={() => {
          const parts = splitScene(scene, narration.current.get(index)?.selectionStart ?? 0);
          if (parts) replace(index, 1, ...parts);
          else setSplitError(index);
        }}>장면 나누기</button>
        <button type="button" className={button} disabled={scenes.length === 1} onClick={() => {
          if (window.confirm(`장면 ${index + 1}을 삭제할까요?`)) replace(index, 1);
        }}>장면 삭제</button>
      </div>
      {splitError === index && <p role="alert" className="sm:col-span-2">내레이션 중간에 커서를 놓고 길이를 2밀리초 이상으로 입력하세요.</p>}
    </fieldset>)}
    <button type="button" className={button} disabled={scenes.length >= 60}
      onClick={() => replace(scenes.length, 0, blankScene())}>장면 추가</button>
  </>;
}
