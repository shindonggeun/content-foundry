'use client';

import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useId, useState } from 'react';
import { newKey } from '@/api/client';
import { createConversation, listContents, type Conversation } from '@/api/conversations';
import { latestConversation, listCatalog, renameConversation, setConversationArchived } from '@/api/conversation-catalog';
import { denied as accessLost } from '@/api/jobs';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, currentUserId } from '@/session/session';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, choiceButton, heading, input, rows, primaryButton } from './styles';
import { useChannelName } from './use-channels';

export function ConversationList() {
  const channelId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      {UUID.test(channelId) ? (
        <Conversations key={channelId} channelId={channelId} />
      ) : (
        <>
          <h1 className={heading}>GPT 작업실</h1>
          <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Conversations({ channelId }: { channelId: string }) {
  const id = useId();
  const client = useQueryClient();
  const router = useRouter();
  const { user } = useSession();
  const nameOfChannel = useChannelName(channelId);
  // 응답을 잃은 뒤 다시 눌러도 대화는 하나다. 고른 콘텐츠가 바뀌면 다른 요청이다
  const [target, setTarget] = useState(() => ({ contentId: null as string | null, key: newKey() }));
  const { contentId } = target;

  const contents = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId],
    queryFn: ({ pageParam, signal }) => listContents(channelId, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const [archived, setArchived] = useState(false);
  const [search, setSearch] = useState('');
  const [query, setQuery] = useState('');
  const [edit, setEdit] = useState<Edit | null>(null);
  const [notice, setNotice] = useState('');
  const conversations = useInfiniteQuery({
    queryKey: ['conversations', user.userId, channelId, contentId, archived, query],
    queryFn: ({ pageParam, signal }) => listCatalog(channelId, contentId, archived, query, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const create = useMutation({
    mutationFn: () => createConversation(channelId, contentId, currentCsrfToken(client), target.key),
    onSuccess: () => void client.invalidateQueries({ queryKey: ['conversations', user.userId, channelId] }),
  });
  // 여기에 적은 onSuccess 는 화면을 떠난 뒤에는 불리지 않는다
  const open = () =>
    create.mutate(undefined, { onSuccess: ({ conversationId }) => router.push(`/conversations/view?id=${conversationId}`) });

  const titles = new Map(contents.data?.pages.flatMap(({ items }) => items).map((content) => [content.contentId, content.topic.title]));
  const items = conversations.data?.pages.flatMap((loaded) => loaded.items).filter(item =>
    item.channelId === channelId && !!item.archivedAt === archived && (!contentId || item.contentId === contentId),
  );
  const change = useMutation({
    mutationFn: async ({ item, action, draft }: Edit): Promise<ChangeResult> => {
      const owns = (row: Conversation) => row.channelId === channelId && row.conversationId === item.conversationId &&
        row.createdBy === user.userId && currentUserId(client) === user.userId;
      const current = await latestConversation(item.conversationId);
      if (!owns(current)) return { state: 'denied' };
      // #220에는 If-Match가 없다. 확인한 값이 바뀌면 다시 확인을 받는다.
      if (hasChanged(item, current)) return { state: 'changed', current };
      const csrf = currentCsrfToken(client);
      if (action === 'rename') {
        await renameConversation(item.conversationId, draft.trim(), csrf);
      } else {
        await setConversationArchived(item.conversationId, action === 'archive', csrf);
        if (action === 'archive') {
          // 204에는 보관 시각이 없다. 방금 보관한 상태를 확인한 경우에만 바로 복원을 제공한다.
          const stored = await latestConversation(item.conversationId).catch(() => null);
          if (stored && owns(stored) && stored.archivedAt && stored.title === item.title) {
            return { state: 'archived', stored };
          }
        }
      }
      return { state: 'done' };
    },
    onSuccess(result, selection) {
      if (result.state === 'denied' || result.state === 'changed') return;
      setNotice(selection.action === 'archive' ? '대화를 보관했습니다.' :
        selection.action === 'restore' ? '대화를 복원했습니다.' : '제목을 바꿨습니다.');
      setEdit(result.state === 'archived' ? { ...selection, item: result.stored, action: 'restore', undo: true } : null);
    },
    async onSettled(_data, _error, { item }) {
      await Promise.all([
        client.invalidateQueries({ queryKey: ['conversations', user.userId, channelId] }),
        client.invalidateQueries({ queryKey: ['conversation', user.userId, item.conversationId] }),
      ]);
    },
  });
  function begin(next: Edit | null) {
    change.reset();
    setNotice('');
    setEdit(next);
  }
  const locked = change.isPending || (!!edit && !edit.undo);
  // 다른 탭의 제목 변경으로 검색 결과에서 사라져도 확인한 대화와 쓰던 제목은 유지한다.
  const listed = items?.find(item => item.conversationId === edit?.item.conversationId);
  const latest = change.data?.state === 'changed' ? change.data.current : listed;
  const denied = change.data?.state === 'denied' || accessLost(change.error);
  const stale = change.data?.state === 'changed' || change.error?.code === 'VERSION_CONFLICT' ||
    (edit && !edit.undo && (!listed || hasChanged(edit.item, listed)));
  const targetItem = edit?.undo ? edit.item : latest ?? edit?.item;
  const canConfirm = edit && targetItem && !denied && !change.isPending && !conversations.error &&
    !conversations.isFetching && targetItem.createdBy === user.userId &&
    (edit.action === 'rename' ? validLine(edit.draft, 100) && edit.draft.trim() !== targetItem.title :
      !!targetItem.archivedAt === (edit.action === 'restore') && (!edit.undo || !stale));

  if (accessLost(conversations.error) && conversations.error) return <ErrorNotice error={conversations.error} />;

  const select = (value: string) => {
    begin(null);
    setTarget({ contentId: value || null, key: newKey() });
    create.reset();
  };

  return (
    <>
      <h1 className={heading}>
        GPT 작업실 <span className="font-normal wrap-anywhere text-muted">{nameOfChannel}</span>
      </h1>
      <div className="flex flex-col gap-1">
        <label htmlFor={id} className="font-medium">
          콘텐츠
        </label>
        <select id={id} className={input} value={contentId ?? ''} disabled={create.isPending || locked} onChange={(event) => select(event.target.value)}>
          <option value="">모든 대화</option>
          {[...titles].map(([value, title]) => (
            <option key={value} value={value}>
              {title}
            </option>
          ))}
        </select>
      </div>
      {/* 볼 수 없는 채널이면 아래 대화 목록이 같은 이유를 알린다 */}
      {contents.error && contents.error.status !== 404 && (
        <ErrorNotice error={contents.error}>
          {!contents.isFetchNextPageError && (
            <button type="button" className={button} onClick={() => void contents.refetch()}>
              콘텐츠 다시 불러오기
            </button>
          )}
        </ErrorNotice>
      )}
      {contents.hasNextPage && (
        <button type="button" className={button} disabled={contents.isFetchingNextPage} onClick={() => void contents.fetchNextPage()}>
          {contents.isFetchingNextPage ? '콘텐츠를 불러오는 중' : '콘텐츠 더 불러오기'}
        </button>
      )}
      <button type="button" className={primaryButton} disabled={locked || create.isPending || create.isSuccess} onClick={open}>
        {contentId === null ? '새 자유 메모' : '이 콘텐츠로 새 대화'}
      </button>
      {create.error && (
        <ErrorNotice error={create.error}>
          {create.error.outcomeUnknown && <p>만들어졌는지 확인하지 못했습니다. 다시 눌러도 대화는 하나만 만들어집니다.</p>}
        </ErrorNotice>
      )}

      <div className="flex flex-wrap gap-2">
        {[false, true].map(value => (
          <button key={String(value)} className={choiceButton} aria-pressed={archived === value} disabled={locked}
            onClick={() => { begin(null); setArchived(value); }}>
            {value ? '보관한 대화' : '진행 중인 대화'}
          </button>
        ))}
      </div>
      <form className="flex flex-wrap items-end gap-2" onSubmit={event => {
        event.preventDefault();
        if (!locked && (!search.trim() || validLine(search, 200))) { begin(null); setQuery(search.trim()); }
      }}>
        <label className="flex min-w-0 flex-1 flex-col gap-1">대화 제목 검색
          <input type="search" className={input} value={search} disabled={locked}
            onChange={event => setSearch(event.target.value)} />
        </label>
        <button className={button} disabled={locked || (!!search.trim() && !validLine(search, 200))}>검색</button>
        {query && <button type="button" className={button} disabled={locked}
          onClick={() => { begin(null); setQuery(''); setSearch(''); }}>초기화</button>}
      </form>
      {search.trim() && !validLine(search, 200) && <p role="alert">검색어는 한 줄 200자까지 입력하세요.</p>}
      {archived && <p>보관한 대화는 읽을 수 있습니다. 새 메시지를 보내거나 답변을 가져오려면 먼저 복원하세요.</p>}
      {notice && <p role="status">{notice}</p>}
      {edit && <section className="flex flex-col gap-3 rounded-lg border border-control p-4 wrap-anywhere"
        tabIndex={-1} ref={focusPanel} aria-label="대화 변경 확인">
        <p className="font-semibold">{edit.item.title ?? '제목 없는 대화'}</p>
        {edit.action === 'rename' ? <>
          <label>새 제목
            <input className={input} value={edit.draft} disabled={change.isPending}
              onChange={event => setEdit({ ...edit, draft: event.target.value })} />
          </label>
          {!validLine(edit.draft, 100) && <p role="alert">제목은 공백만 쓸 수 없으며 한 줄 1~100자입니다.</p>}
        </> : edit.action === 'archive' ?
          <p>기본 목록에서 숨깁니다. 기존 메시지와 초안은 남지만 복원하기 전까지 새 메시지 전송과 답변 가져오기가 막힙니다.</p> :
          <p>복원하면 기본 목록에 다시 표시되고 메시지를 보낼 수 있습니다.</p>}
        {denied ? <p role="alert">대화를 찾을 수 없거나 편집 권한이 없습니다. 채널 권한을 확인하세요.</p> :
          change.error?.code === 'ANSWER_IN_PROGRESS' ?
            <p role="alert">답변을 받는 중입니다. 답변이 끝나거나 대화창에서 중지한 뒤 다시 보관하세요.</p> :
          stale ? <p role="alert">대화가 변경되었습니다. {latest && !edit.undo ?
            <>최신 제목을 확인하고 다시 결정하세요. <strong>{latest.title ?? '제목 없는 대화'}</strong>
              {latest.archivedAt ? ` (보관 시각 ${localTime(latest.archivedAt)})` : ' (미보관)'}</> :
            '목록에서 상태를 다시 확인하세요.'}</p> :
          change.error && <ErrorNotice error={change.error} />}
        <div className="flex flex-wrap gap-2">
          <button className={primaryButton} disabled={!canConfirm}
            onClick={() => targetItem && change.mutate({ ...edit, item: targetItem })}>
            {edit.action === 'rename' ? '제목 변경 확인' : edit.action === 'archive' ? '보관 확인' :
              edit.undo ? '바로 복원' : '복원 확인'}
          </button>
          <button className={button} disabled={change.isPending} onClick={() => begin(null)}>{edit.undo ? '닫기' : '취소'}</button>
        </div>
      </section>}

      {conversations.isPending && <p role="status">대화를 불러오는 중입니다</p>}
      {items?.length === 0 && <p>{query ? '검색 결과가 없습니다' : archived ? '보관한 대화가 없습니다' : contentId === null ? '대화가 없습니다' : '이 콘텐츠의 대화가 없습니다'}</p>}
      {items && items.length > 0 && (
        <ul className={rows}>
          {items.map((conversation) => (
            <ConversationItem
              key={conversation.conversationId}
              conversation={conversation}
              disabled={locked}
              manage={conversation.createdBy === user.userId && UUID.test(conversation.conversationId) ?
                action => begin({ action, item: conversation, draft: conversation.title ?? '' }) : undefined}
              contentTitle={conversation.contentId === null ? '자유 메모' : (titles.get(conversation.contentId) ?? '콘텐츠 대화')}
            />
          ))}
        </ul>
      )}
      {conversations.error && (
        <ErrorNotice error={conversations.error}>
          {!conversations.isFetchNextPageError && conversations.error.status !== 404 && (
            <button type="button" className={button} onClick={() => void conversations.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {conversations.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={conversations.isFetching || change.isPending}
          onClick={() => void conversations.fetchNextPage({ cancelRefetch: false })}
        >
          {conversations.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

type Edit = { action: 'rename' | 'archive' | 'restore'; item: Conversation; draft: string; undo?: boolean };

type ChangeResult =
  | { state: 'changed'; current: Conversation }
  | { state: 'archived'; stored: Conversation }
  | { state: 'denied' | 'done' };

function hasChanged(before: Conversation, after: Conversation) {
  return before.title !== after.title || (before.archivedAt ?? null) !== (after.archivedAt ?? null);
}

function validLine(value: string, max: number) {
  const text = value.trim();
  return !!text && [...text].length <= max && !/[\p{Cc}\p{Cs}\p{Zl}\p{Zp}]/u.test(value);
}

function focusPanel(panel: HTMLElement | null) {
  panel?.focus();
}

function ConversationItem({ conversation, contentTitle, manage, disabled }: {
  conversation: Conversation; contentTitle: string; manage?: (action: Edit['action']) => void; disabled: boolean;
}) {
  const { conversationId, title, messageCount, lastMessageAt } = conversation;
  return (
    <li>
      <Link href={`/conversations/view?id=${conversationId}`} className="group flex flex-col gap-1 py-4">
        <span className="font-semibold break-words group-hover:text-accent">{title ?? '제목 없는 대화'}</span>
        <span className="text-sm break-words text-muted">{contentTitle}</span>
        <span className="text-sm text-muted">
          메시지 {messageCount}개{lastMessageAt && `, 마지막 ${localTime(lastMessageAt)}`}
        </span>
      </Link>
      {manage && <div className="mb-4 flex flex-wrap gap-2">
        <button className={button} disabled={disabled} onClick={() => manage('rename')}>이름 바꾸기</button>
        <button className={button} disabled={disabled} onClick={() => manage(conversation.archivedAt ? 'restore' : 'archive')}>
          {conversation.archivedAt ? '복원' : '보관'}
        </button>
      </div>}
    </li>
  );
}
