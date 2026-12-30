'use client';

import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useId, useState } from 'react';
import { newKey } from '@/api/client';
import { createConversation, listContents, listConversations, type Conversation } from '@/api/conversations';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, heading, input, rows, primaryButton } from './styles';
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
  const conversations = useInfiniteQuery({
    queryKey: ['conversations', user.userId, channelId, contentId],
    queryFn: ({ pageParam, signal }) => listConversations(channelId, contentId, pageParam, signal),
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
  const items = conversations.data?.pages.flatMap((loaded) => loaded.items);
  const select = (value: string) => {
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
        <select id={id} className={input} value={contentId ?? ''} disabled={create.isPending} onChange={(event) => select(event.target.value)}>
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
      <button type="button" className={primaryButton} disabled={create.isPending || create.isSuccess} onClick={open}>
        {contentId === null ? '새 자유 메모' : '이 콘텐츠로 새 대화'}
      </button>
      {create.error && (
        <ErrorNotice error={create.error}>
          {create.error.outcomeUnknown && <p>만들어졌는지 확인하지 못했습니다. 다시 눌러도 대화는 하나만 만들어집니다.</p>}
        </ErrorNotice>
      )}

      {conversations.isPending && <p role="status">대화를 불러오는 중입니다</p>}
      {items?.length === 0 && <p>{contentId === null ? '대화가 없습니다' : '이 콘텐츠의 대화가 없습니다'}</p>}
      {items && items.length > 0 && (
        <ul className={rows}>
          {items.map((conversation) => (
            <ConversationItem
              key={conversation.conversationId}
              conversation={conversation}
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
          disabled={conversations.isFetchingNextPage}
          onClick={() => void conversations.fetchNextPage()}
        >
          {conversations.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

function ConversationItem({ conversation, contentTitle }: { conversation: Conversation; contentTitle: string }) {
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
    </li>
  );
}
