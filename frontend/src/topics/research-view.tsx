'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useCallback, useEffect, useRef, useState, type ComponentProps, type RefObject } from 'react';
import type { ApiError } from '@/api/client';
import { getContent } from '@/api/conversations';
import { denied } from '@/api/jobs';
import { getResearch, type Research } from '@/api/research';
import { getCandidate } from '@/api/topics';
import { UUID } from '@/components/asset-view';
import { ErrorNotice } from '@/components/error-notice';
import { recoverFocus } from '@/components/focus';
import { openFile } from '@/components/sound-parts';
import { badge, button, heading, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { Claims } from './claims';
import { EvidenceApproval, NOTHING_DECIDED } from './evidence-approval';
import { createWork, Held, Reviewing, type Work } from './reviewing';

const MAX_REVISION = 2 ** 31 - 1;
type HrefOf = (revision: number | null) => string;

export function ResearchView() {
  const params = useSearchParams();
  const topicId = params?.get('id') ?? '';
  const asked = params?.get('revision') ?? null;
  const contentId = params?.get('content') ?? '';
  const candidateId = params?.get('candidate') ?? '';
  const revision = asked === null ? null : Number(asked);
  const validRevision = asked === null || (/^[1-9]\d*$/.test(asked) && Number(asked) <= MAX_REVISION);

  const hrefOf: HrefOf = (next) => '/topics/research?' + new URLSearchParams({
    id: topicId,
    ...(next !== null && { revision: String(next) }),
    ...(UUID.test(contentId) && { content: contentId }),
    ...(UUID.test(candidateId) && { candidate: candidateId }),
  });

  if (UUID.test(topicId) && validRevision) {
    return <Loaded key={topicId} {...{ topicId, revision, contentId, candidateId, hrefOf }} />;
  }
  return (
    <>
      <h1 className={heading}>근거 확인</h1>
      {UUID.test(topicId) ? (
        <>
          <p>조사 회차를 찾을 수 없습니다. 주소를 확인하세요</p>
          <Link href={hrefOf(null)} className={button}>최근 회차 보기</Link>
        </>
      ) : (
        <p>주제를 찾을 수 없습니다. 주소를 확인하세요</p>
      )}
      <Link href="/channels" className={button}>채널 목록</Link>
    </>
  );
}

type LoadedProps = { topicId: string; revision: number | null; contentId: string; candidateId: string; hrefOf: HrefOf };

function Loaded({ topicId, revision, contentId, candidateId, hrefOf }: LoadedProps) {
  const research = useResearch(topicId, revision);
  const origin = useOrigin(topicId, contentId, candidateId);
  const { data, error } = research;
  // 없는 회차와 볼 수 없는 주제는 같은 404 다. 최근 회차를 읽어 봐야 구별된다
  const missing = revision !== null && error?.status === 404;
  const readable = !denied(error) && data !== undefined && matches(data, topicId, revision);
  // 볼 수 있는 주제인지 한 번 확인했으면 회차를 옮기는 동안에도 제목을 둔다
  const [known, setKnown] = useState(false);
  if (known ? denied(error) : readable) setKnown(!known);

  const title = useRef<HTMLHeadingElement>(null);
  const shown = useRef(revision);
  useEffect(() => {
    // 누른 링크는 앞 회차와 함께 사라졌다. 새 회차를 읽은 뒤 그 제목으로 초점을 옮긴다
    if (shown.current === revision || !title.current) return;
    shown.current = revision;
    recoverFocus(title.current, null);
  }, [revision, readable]);

  const { user } = useSession();
  const client = useQueryClient();
  const router = useRouter();
  const [saved, setSaved] = useState<number | null>(null);
  const savedNotice = useRef<HTMLParagraphElement>(null);
  // 저장을 누른 버튼은 사라졌다. 그사이 다른 곳을 쓰고 있으면 초점을 빼앗지 않는다
  useEffect(() => recoverFocus(savedNotice.current, null), [saved]);
  const [work] = useState(createWork);
  // 담지 않은 입력과 보낸 요청은 새로고침하면 이어 갈 수 없다
  useEffect(() => {
    const confirmLeave = (event: BeforeUnloadEvent) => {
      const { forms, sending } = work.get();
      if (forms.size > 0 || sending !== null) event.preventDefault();
    };
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [work]);
  /** 화면을 떠났으면 undefined 다. */
  const showing = useRef<number | null | undefined>(undefined);
  useEffect(() => {
    showing.current = revision;
    return () => void (showing.current = undefined);
  }, [revision]);
  const refresh = useCallback(() => client.invalidateQueries({ queryKey: ['topic-research', user.userId, topicId] }),
    [client, user.userId, topicId]);
  const [memory, setMemory] = useState(NOTHING_DECIDED);
  const focusedRef = useRef<Element>(null);
  const approval = {
    failed: error !== null, saved, memory, onMemory: setMemory, focusedRef, latestHref: hrefOf(null), refresh,
  };
  function onSaved(no: number) {
    setSaved(no);
    void refresh();
    // 기다리는 사이 다른 회차나 화면으로 갔으면 끌고 오지 않는다
    if (revision !== null && showing.current === revision) router.push(hrefOf(null));
  }

  return (
    <>
      <h1 className={heading}>근거 확인</h1>
      {saved !== null && (
        <p ref={savedNotice} tabIndex={-1} role="status" className="rounded-lg bg-surface p-4 font-semibold">
          조사 회차 {saved}에 검토를 저장했습니다. 승인한 것은 아닙니다.
        </p>
      )}
      {missing ? (
        <Missing topicId={topicId} revision={revision} origin={origin} hrefOf={hrefOf} />
      ) : (
        <>
          <Origin origin={origin} state={denied(error) ? 'refused' : known ? 'known' : 'waiting'} />
          {error && <Failure error={error} retry={research.refetch} />}
          {!data && !error && <p role="status">조사 결과를 불러오는 중입니다</p>}
          {!denied(error) && data && (
            <Result data={data} topicId={topicId} revision={revision} hrefOf={hrefOf} title={title}
              refreshing={research.isFetching} refresh={() => void research.refetch()} saved={saved} onSaved={onSaved} work={work} approval={approval} />
          )}
        </>
      )}
    </>
  );
}

function useResearch(topicId: string, revision: number | null) {
  const { user } = useSession();
  return useQuery({
    queryKey: ['topic-research', user.userId, topicId, revision],
    queryFn: ({ signal }) => getResearch(topicId, revision, signal),
    enabled: (query) => !denied(query.state.error),
    // 검증 상태와 최근 회차는 조회한 때의 값이다. 떠난 회차를 다시 열면 앞에 읽은 것을 보이지 않는다
    gcTime: 0,
  });
}

function Failure({ error, retry }: { error: ApiError; retry: () => unknown }) {
  return (
    <ErrorNotice error={error}>
      {!denied(error) && <button type="button" className={button} onClick={() => void retry()}>다시 시도</button>}
    </ErrorNotice>
  );
}

type Known = ReturnType<typeof useOrigin>;

/** 조사 응답에는 주제의 이름이 없다. 주소에 적힌 콘텐츠나 후보가 이 주제의 것일 때만 이름과 돌아갈 길로 쓴다. */
function useOrigin(topicId: string, contentId: string, candidateId: string) {
  const { user } = useSession();
  const content = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
    enabled: UUID.test(contentId),
    gcTime: 0,
  });
  const candidate = useQuery({
    queryKey: ['research-candidate', user.userId, candidateId],
    queryFn: ({ signal }) => getCandidate(candidateId, signal),
    enabled: UUID.test(candidateId),
    gcTime: 0,
  });
  const found = content.error ? undefined : content.data;
  const idea = candidate.error ? undefined : candidate.data?.candidate;
  return {
    content: found?.contentId === contentId && found.topic.topicId === topicId ? found : null,
    idea: idea?.candidateId === candidateId && idea.topicId === topicId ? idea : null,
    loading: content.isLoading || candidate.isLoading,
  };
}

function Origin({ origin, state }: { origin: Known; state: 'waiting' | 'known' | 'refused' }) {
  const { content, idea, loading } = origin;
  const title = content?.topic.title ?? idea?.question;
  if (state === 'known' && title) {
    return (
      <>
        <p className="font-semibold wrap-anywhere">{title}</p>
        <div className="flex flex-wrap gap-x-4">
          {content && <Link href={`/contents/view?id=${content.contentId}`} className={openFile}>콘텐츠로 돌아가기</Link>}
          {idea && <Link href={`/ideas?id=${idea.channelId}`} className={openFile}>아이디어로 돌아가기</Link>}
        </div>
      </>
    );
  }
  return (
    <>
      {/* 늦게 온 제목이 아래 내용을 밀지 않게 한 줄을 비워 둔다 */}
      {state !== 'refused' && (loading || title) && <p aria-hidden="true" className="font-semibold">&nbsp;</p>}
      <div className="flex"><Link href="/channels" className={openFile}>채널 목록</Link></div>
    </>
  );
}

type MissingProps = { topicId: string; revision: number; origin: Known; hrefOf: HrefOf };

function Missing({ topicId, revision, origin, hrefOf }: MissingProps) {
  const { data, error, refetch } = useResearch(topicId, null);
  const read = !error && data && matches(data, topicId, null);
  return (
    <>
      <Origin origin={origin} state={read ? 'known' : denied(error) ? 'refused' : 'waiting'} />
      {error && <Failure error={error} retry={refetch} />}
      {!error && !data && <p role="status">최근 회차를 확인하는 중입니다</p>}
      {!error && data && !read && <Mismatch />}
      {read && <p role="alert">조사 회차 {revision}번은 없는 회차입니다.</p>}
      {read && (data.latestRevision === null
        ? <p>아직 이 주제를 조사한 적이 없습니다.</p>
        : <Link href={hrefOf(null)} className={button}>최근 회차 {data.latestRevision} 보기</Link>)}
    </>
  );
}

function matches({ topicId, latestRevision, research }: Research, asked: string, revision: number | null) {
  return topicId === asked && (research === null
    ? latestRevision === null && revision === null
    : latestRevision !== null && research.researchRevision === (revision ?? latestRevision));
}

const Mismatch = () => <p role="alert">요청한 주제나 회차의 조사 결과가 아니라서 보이지 않습니다. 다시 열어 주세요.</p>;

type ResultProps = {
  data: Research; topicId: string; revision: number | null; hrefOf: HrefOf;
  title: RefObject<HTMLHeadingElement | null>; refreshing: boolean; refresh: () => void;
  onSaved: (revision: number) => void; saved: number | null; work: Work;
  approval: Omit<ComponentProps<typeof EvidenceApproval>, 'data' | 'research' | 'onShow'>;
};

function Result({ data, topicId, revision, hrefOf, title, refreshing, refresh, saved, onSaved, work, approval }: ResultProps) {
  if (!matches(data, topicId, revision)) return <Mismatch />;
  const { latestRevision, research } = data;
  if (!research || latestRevision === null) return <p>아직 이 주제를 조사한 적이 없습니다.</p>;
  const { researchRevision: no, checkedAt } = research;
  const claims = (
    <Claims key={no} research={research} hrefOf={hrefOf}>
      {(onShow) => <EvidenceApproval data={data} research={research} onShow={onShow} {...approval} />}
    </Claims>
  );
  return (
    <>
      <div className="flex flex-col gap-2">
        <h2 ref={title} tabIndex={-1} className={`scroll-mt-4 ${sectionHeading} flex flex-wrap items-center gap-2`}>
          조사 회차 {no} {no === latestRevision && <span className={badge}>최근</span>}
        </h2>
        {no !== latestRevision && (
          <p>
            앞선 회차입니다. 최근 회차는 {latestRevision}번입니다. 검토와 근거 승인은 최근 회차에서만 할 수 있습니다.{' '}
            <Link href={hrefOf(null)} className={openFile}>최근 회차 보기</Link>
          </p>
        )}
        {latestRevision > 1 && (
          <nav aria-label="조사 회차 이동" className="flex flex-wrap gap-x-4">
            {no > 1 && <Link href={hrefOf(no - 1)} className={openFile}>이전 회차 {no - 1}</Link>}
            {no < latestRevision && <Link href={hrefOf(no + 1)} className={openFile}>다음 회차 {no + 1}</Link>}
          </nav>
        )}
        {/* 초까지 적어야 같은 분에 다시 확인해도 글이 바뀌어 화면 낭독기가 읽는다 */}
        <p role="status" className="text-sm text-muted">
          검증 상태를 계산한 시각{' '}
          <time dateTime={checkedAt}>{new Date(checkedAt).toLocaleString('ko-KR', { dateStyle: 'medium', timeStyle: 'medium' })}</time>
        </p>
        <p className="text-sm text-muted">근거의 기한이 지나면 같은 회차도 상태가 바뀝니다.</p>
        {/* disabled 로 두면 누른 버튼이 초점을 잃는다 */}
        <button type="button" className={`${button} aria-disabled:opacity-50`} aria-disabled={refreshing}
          onClick={() => { if (!refreshing) refresh(); }}>상태 다시 확인</button>
        <p className="rounded-lg bg-surface p-3">
          근거를 읽고 검토하고 승인하는 화면입니다. 모든 주장이 뒷받침됐어도 승인한 것이 아닙니다. 근거는 맨 아래 ‘근거 승인’에서, 대본은
          콘텐츠에서 따로 승인합니다.
        </p>
      </div>
      {no === latestRevision
        ? <Reviewing topicId={topicId} research={research} work={work} saved={saved} onSaved={onSaved} refresh={refresh}>{claims}</Reviewing>
        : <><Held topicId={topicId} research={research} work={work} />{claims}</>}
    </>
  );
}
