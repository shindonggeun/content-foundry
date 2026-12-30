'use client';

import { useInfiniteQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useId, useState } from 'react';
import { listContentsIn, type ContentState } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { GROUPS, STATES, statesIn, type Group } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { Filter, filterBy, known } from './file-library';
import { localTime } from './file-parts';
import { Meta } from './meta';
import { badge, button, heading, input, primaryButton, row, rowLink, rows, sectionHeading } from './styles';
import { useChannelArchiveState } from './channel-archive';

const NOTES: Partial<Record<Group, string>> = {
  review: '정정이 필요한 콘텐츠는 여기 없고 전체에서만 보입니다.',
  blocked: '작업이 실패해 멈춘 것은 콘텐츠 상태에 나타나지 않아 여기 보이지 않습니다.',
  scheduled: '언제 공개되도록 예약했는지는 아직 이 화면에서 볼 수 없습니다.',
  published: '언제 공개했는지는 아직 이 화면에서 볼 수 없습니다.',
};

export function ContentList() {
  const search = useSearchParams();
  const channelId = search?.get('id') ?? '';
  return (
    <>
      {UUID.test(channelId) ? (
        <Contents key={channelId} channelId={channelId} group={known(GROUPS, search?.get('group'))} />
      ) : (
        <>
          <h1 className={heading}>콘텐츠</h1>
          <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Contents({ channelId, group }: { channelId: string; group: Group | null }) {
  const { user } = useSession();
  const channel = useChannelArchiveState(channelId);
  const params = useSearchParams();
  const archived = params?.get('archived') === 'true';
  const q = params?.get('q')?.trim() ?? '';
  // 서버는 상태를 하나씩만 거른다. 구분을 고르면 그 상태마다 한 쪽씩 받는다
  const states: (ContentState | null)[] = group ? statesIn(group) : [null];
  const contents = useInfiniteQuery({
    queryKey: ['contents', user.userId, channelId, 'list', group, archived, q],
    queryFn: ({ pageParam, signal }) =>
      Promise.all(pageParam.map(async (of) => ({ state: of.state, ...(await listContentsIn(channelId, { ...of, archived, q }, signal)) }))),
    initialPageParam: states.map((state) => ({ state, cursor: null as string | null })),
    getNextPageParam: (last) => {
      const left = last.filter(({ nextCursor }) => nextCursor !== null);
      return left.length > 0 ? left.map(({ state, nextCursor }) => ({ state, cursor: nextCursor })) : null;
    },
  });
  // 볼 수 없게 됐으면 보던 목록도 지운다
  const loaded = contents.error?.status === 404 ? undefined : contents.data?.pages.flat();
  const sections = states
    .map((state) => ({ state, items: loaded?.filter((page) => page.state === state).flatMap(({ items }) => items) ?? [] }))
    .filter(({ items }) => items.length > 0);
  const count = sections.reduce((sum, { items }) => sum + items.length, 0);
  let result = '';
  if (contents.isPending) result = '콘텐츠를 불러오는 중입니다';
  else if (loaded && count === 0 && !contents.hasNextPage) {
    if (q) result = '검색 결과가 없습니다';
    else if (group) result = '이 구분의 콘텐츠가 없습니다';
    else result = archived ? '보관한 콘텐츠가 없습니다' : '콘텐츠가 없습니다';
  } else if (loaded) result = `불러온 콘텐츠 ${count}개${contents.hasNextPage ? ', 더 있습니다' : ''}`;

  return (
    <>
      <div className="flex flex-wrap items-center justify-between gap-2">
        <h1 className={heading}>
          콘텐츠 <span className="font-normal wrap-anywhere text-muted">{channel.name ?? (channel.loading ? '' : channelId)}</span>
        </h1>
        {!archived && !channel.loading && !channel.archived && !channel.unknown && (
          <Link href={`/contents/new?channel=${channelId}`} className={primaryButton}>콘텐츠 만들기</Link>
        )}
      </div>
      {channel.archived && <p>보관한 채널입니다. 채널을 복원하기 전에는 읽기만 가능합니다.</p>}
      {channel.unknown && <p role="alert">채널 상태를 확인할 수 없어 읽기만 가능합니다.</p>}
      <Search key={q} q={q} />
      <button className={button} onClick={() => setFilter('archived', archived ? '' : 'true')}>
        {archived ? '사용 중인 것 보기' : '보관한 것 보기'}
      </button>
      {archived && <p>보관한 콘텐츠만 표시합니다. 콘텐츠를 열면 복원할 수 있습니다.</p>}
      <Filter label="구분" names={GROUPS} value={group} onChange={(value) => filterBy('group', value)} />
      {group && NOTES[group] && <p className="text-sm text-muted">{NOTES[group]}</p>}
      {/* 늘 있어야 거른 결과가 바뀐 것을 화면 낭독기가 읽는다 */}
      <p role="status" className="empty:hidden">
        {result}
      </p>
      {sections.map(({ state, items }) => (
        <section key={state} className="flex flex-col gap-3">
          {state && states.length > 1 && <h2 className={sectionHeading}>{STATES[state].name}</h2>}
          <ul className={rows}>
            {items.map((content) => (
              <ContentItem key={content.contentId} content={content} />
            ))}
          </ul>
        </section>
      ))}
      {contents.error && (
        <ErrorNotice error={contents.error}>
          {!contents.isFetchNextPageError && contents.error.status !== 404 && (
            <button type="button" className={button} onClick={() => void contents.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {loaded && contents.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={contents.isFetchingNextPage}
          onClick={() => void contents.fetchNextPage()}
        >
          {contents.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

function setFilter(name: 'archived' | 'q', value: string) {
  const params = new URLSearchParams(window.location.search);
  if (value) params.set(name, value);
  else params.delete(name);
  window.history.replaceState(null, '', `?${params}`);
}

function Search({ q }: { q: string }) {
  const [text, setText] = useState(q);
  return (
    <form role="search" className="flex flex-col gap-2" onSubmit={event => {
      event.preventDefault();
      setFilter('q', text.trim());
    }}>
      <label>콘텐츠 검색
        <input className={input} type="search" placeholder="주제 또는 현재 대본 제목" maxLength={200}
          value={text} onChange={event => setText(event.target.value)} />
      </label>
      <div className="flex flex-wrap gap-2">
        <button className={primaryButton}>검색</button>
        {(q || text) && <button type="button" className={button} onClick={() => {
          setText('');
          setFilter('q', '');
        }}>검색 지우기</button>}
      </div>
    </form>
  );
}

function ContentItem({ content }: { content: Content }) {
  const id = useId();
  const { contentId, topic, state, currentRevision, createdAt, updatedAt } = content;
  return (
    <li className={row}>
      <div className="flex items-start justify-between gap-3">
        <Link
          href={`/contents/view?id=${contentId}`}
          aria-label={`${topic.title} 열기`}
          aria-describedby={`${id}-state ${id}-traits`}
          className={rowLink}
        >
          {topic.title}
        </Link>
        <span id={`${id}-state`} className={badge}>
          {STATES[state].name}
        </span>
      </div>
      {currentRevision && currentRevision.title !== topic.title && (
        <p className="text-sm wrap-anywhere text-muted">대본 · {currentRevision.title}</p>
      )}
      <Meta
        id={`${id}-traits`}
        items={[
          content.archivedAt && `보관 · ${localTime(content.archivedAt)}`,
          currentRevision ? `버전 ${currentRevision.revisionNo}` : '대본 없음',
          currentRevision && `장면 ${currentRevision.sceneCount}개`,
          <>
            만듦 <time dateTime={createdAt}>{localTime(createdAt)}</time>
          </>,
          <>
            마지막 변경 <time dateTime={updatedAt}>{localTime(updatedAt)}</time>
          </>,
        ]}
      />
    </li>
  );
}
