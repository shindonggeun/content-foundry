'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, type ComponentProps, type Dispatch, type RefObject, type SetStateAction } from 'react';
import { denied } from '@/api/jobs';
import { statuses, useProgress } from '@/jobs/progress';
import { NOTHING_SENT, ScriptReapproval, type ReapprovalMemory } from '@/jobs/script-reapproval';
import { NOT_REVIEWED, ScriptReview } from '@/jobs/script-review';
import { NOT_REQUESTED, rejectedAt, ScriptReviewRequest } from '@/jobs/script-review-request';
import { GenerationPlan } from '@/jobs/generation-plan';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import type { ApiError } from '@/api/client';
import { getRevision, type Revision, type Scene } from '@/api/contents';
import { getContent, type Content } from '@/api/conversations';
import { NarrationLines, type LinesView } from '@/contents/narration-lines';
import { SentenceReview } from '@/contents/sentence-review';
import { editPolicy } from '@/contents/revisions';
import { FINAL_APPROVED, FIRST_REVIEW, GROUPS, STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { recoverFocus } from './focus';
import { VideoGuide } from './video-guide';
import { Meta } from './meta';
import { Facts, seconds, type Fact } from './sound-parts';
import { button, heading, rows, sectionHeading } from './styles';
import { ContentArchive, useContentArchive } from './content-archive';
import type { Snapshot } from '@/api/jobs';
import { History } from '@/contents/revision-history';

export function ContentView() {
  const contentId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      {UUID.test(contentId) ? (
        <Loaded key={contentId} contentId={contentId} />
      ) : (
        <>
          <h1 className={heading}>콘텐츠</h1>
          <p>콘텐츠를 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

type Conflict = { code: string; revisionNo: number; message: string };
type ReviewProps = Omit<ComponentProps<typeof ScriptReview>, 'revision' | 'version' | 'channelId' | 'canApprove' | 'onRejected'>;
type PlanProps = {
  refused: ApiError | null;
  onRefused: (error: ApiError | null) => void;
  pressedRef: RefObject<HTMLButtonElement | null>;
};
type AgainProps = {
  refused: ApiError | null;
  onRefused: (error: ApiError | null) => void;
  onRefresh: () => void;
  memory: ReapprovalMemory;
  onMemory: Dispatch<SetStateAction<ReapprovalMemory>>;
  focusedRef: RefObject<Element | null>;
};
type AskProps = Omit<ComponentProps<typeof ScriptReviewRequest>, 'content' | 'revision' | 'readOnly'>;
/** seen 은 거절된 뒤 처음 다시 읽은 콘텐츠다. 그 뒤에 또 바뀌면 지난 이유라 지운다. */
type Refused = { error: ApiError; at: number; seen: string | null };

/** 콘텐츠를 다시 읽게 한 거절. 그 구역이 사라져도 이유가 남는다. */
function useRefused(seen: string | undefined, readAt: number, reread: () => void) {
  const [refused, setRefused] = useState<Refused | null>(null);
  if (seen && refused && refused.seen === null && readAt >= refused.at) setRefused({ ...refused, seen });
  if (seen && refused && refused.seen !== null && refused.seen !== seen) setRefused(null);
  return {
    refused: refused?.error ?? null,
    onRefused: (reason: ApiError | null) => {
      setRefused(reason && { error: reason, at: Date.now(), seen: null });
      if (reason) reread();
    },
  };
}

function Loaded({ contentId }: { contentId: string }) {
  const { user } = useSession();
  const [blocked, setBlocked] = useState(false);
  const [conflict, setConflict] = useState<Conflict>();
  const client = useQueryClient();
  const pressedRef = useRef<HTMLButtonElement>(null);
  const focusedRef = useRef<Element>(null);
  const [memory, setMemory] = useState(NOTHING_SENT);
  const askedRef = useRef<Element>(null);
  const [asked, setAsked] = useState(NOT_REQUESTED);
  const [linesOpen, setLinesOpen] = useState(false);
  const reviewedRef = useRef<Element>(null);
  const [reviewed, setReviewed] = useState(NOT_REVIEWED);
  const { data, error, refetch, dataUpdatedAt } = useQuery({
    queryKey: ['content', user.userId, contentId],
    queryFn: ({ signal }) => getContent(contentId, signal),
    enabled: (query) => !blocked && !denied(query.state.error),
    gcTime: 0,
    structuralSharing: (old, next) => {
      const previous = old as Content | undefined;
      return previous && previous.version > (next as Content).version ? previous : next;
    },
  });
  const content = denied(error) || blocked ? undefined : data;
  // 보관은 버전을 올리지 않는다
  const seen = content && `${content.version}/${content.archivedAt ?? ''}`;
  // 근거의 승인이 끝나거나 제작 설정이 바뀌어도 콘텐츠의 버전은 그대로라, 그에 따라 달라지는 것도 함께 읽는다
  const reread = () => {
    void refetch();
    void client.invalidateQueries({ queryKey: ['script-reapproval', user.userId] });
    void client.invalidateQueries({ queryKey: ['narration-plan', user.userId] });
  };
  const planRefused = useRefused(seen, dataUpdatedAt, reread);
  const againRefused = useRefused(seen, dataUpdatedAt, reread);
  const askRefused = useRefused(seen, dataUpdatedAt, reread);
  const snapshot = useProgress(content ? contentId : null, refetch, setBlocked);
  const behind = content && snapshot && snapshot.version > content.version;
  useEffect(() => {
    if (!behind || blocked) return;
    const timer = setInterval(() => void refetch({ cancelRefetch: false }), 3000);
    return () => clearInterval(timer);
  }, [behind, blocked, refetch]);

  const review = {
    compareFrom: conflict?.revisionNo,
    onDenied: () => setBlocked(true),
    onRefresh: (reason?: Conflict) => {
      setConflict(reason);
      void refetch();
    },
    memory: reviewed,
    onMemory: setReviewed,
    focusedRef: reviewedRef,
  };

  const plan = { pressedRef, ...planRefused };
  const again = { ...againRefused, onRefresh: reread, memory, onMemory: setMemory, focusedRef };
  // 승인 충돌의 기록은 지우지 않는다. 지우면 검수하는 사람이 보지 못한 버전의 변경이 비교에서 빠진다
  const ask = { ...askRefused, onRefresh: () => void refetch(), memory: asked, onMemory: setAsked, focusedRef: askedRef };
  const lines = { open: linesOpen, onOpen: setLinesOpen, onRefresh: reread };

  if (blocked) return <p role="alert">콘텐츠를 볼 수 없습니다</p>;
  return (
    <>
      <h1 className={`${heading} break-words`}>{content?.topic.title ?? '콘텐츠'}</h1>
      {!content && !error && <p role="status">콘텐츠를 불러오는 중입니다</p>}
      {error && (
        <ErrorNotice error={error}>
          {!denied(error) && (
            <button type="button" className={button} onClick={() => void refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {content && conflict && <p role="alert" className="break-words">{conflict.code} · 검수한 버전 {conflict.revisionNo} → 현재 버전 {content.currentRevision?.revisionNo ?? '없음'} · {conflict.message}</p>}
      {content && (
        <>
          <p role="status" className="text-sm text-muted">
            진행 버전 {Math.max(content.version, snapshot?.version ?? 0)}
            {snapshot && snapshot.version >= content.version && Object.entries(snapshot.jobs).map(([state, count]) => (
              <span key={state}> · {statuses[state as keyof typeof statuses]} {count}건</span>
            ))}
          </p>
          {behind ? <p>최신 콘텐츠를 불러오는 중입니다</p> : <Details content={content} review={review} plan={plan} again={again} ask={ask} lines={lines} jobs={snapshot?.version === content.version ? snapshot.jobs : undefined} />}
        </>
      )}
    </>
  );
}

function Details({ content, review, plan, again, ask, lines, jobs }: {
  content: Content; review: ReviewProps; plan: PlanProps; again: AgainProps; ask: AskProps; lines: LinesView; jobs?: Snapshot['jobs'];
}) {
  const { contentId, channelId, state, currentRevision, createdAt, updatedAt } = content;
  const archive = useContentArchive(content);
  const { readOnly, channel } = archive;
  const nameOfChannel = channel.name ?? (channel.loading ? '' : channelId);
  const { name, group } = STATES[state];
  const facts: Fact[] = [
    ['채널', nameOfChannel],
    ['상태', name],
    ...(group ? [['구분', GROUPS[group]] as Fact] : []),
    ['만듦', localTime(createdAt)],
    ['마지막 변경', localTime(updatedAt)],
  ];
  return (
    <>
      {!readOnly && <VideoGuide content={content} />}
      <Facts facts={facts} />
      <ContentArchive content={content} state={archive} jobs={jobs} />
      <Link href={`/topics/research?id=${content.topic.topicId}&content=${contentId}`} className={button}>
        근거 확인
      </Link>
      {!readOnly && currentRevision && FIRST_REVIEW.includes(state) && (
        <Link href={`/contents/first-review?id=${contentId}`} className={button}>
          1차 확인 열기
        </Link>
      )}
      {/* 보관해도 완성본과 결정은 볼 수 있다. 그 화면이 승인과 반려만 감춘다 */}
      {(state === 'REVIEW_REQUIRED' || FINAL_APPROVED.includes(state)) && (
        <Link href={`/contents/final-review?id=${contentId}`} className={button}>
          2차 확인 열기
        </Link>
      )}
      {/* 반려해서 돌아온 것인지는 콘텐츠만 보고는 모른다 */}
      {state === 'ASSETS_PENDING' && (
        <Link href={`/contents/final-review?id=${contentId}`} className={button}>
          앞의 완성본과 결정 보기
        </Link>
      )}
      {currentRevision && (
        <ScriptReapproval
          content={content}
          revisionId={currentRevision.revisionId}
          revisionNo={currentRevision.revisionNo}
          readOnly={readOnly}
          onDenied={review.onDenied}
          {...again}
          refused={channel.archived ? null : again.refused}
        />
      )}
      <GenerationPlan
        target={!readOnly && state === 'ASSETS_PENDING' && currentRevision ? { revisionId: currentRevision.revisionId, version: content.version } : null}
        onDenied={review.onDenied}
        {...plan}
        refused={channel.archived ? null : plan.refused}
      />
      <section id="script" tabIndex={-1} className="flex flex-col gap-4">
        <div className="flex flex-wrap items-center justify-between gap-3">
          <h2 className={sectionHeading}>대본</h2>
          {!readOnly && (currentRevision || editPolicy(state) !== 'readonly') && (
            /* 별도 문서로 열어 뒤로 가기에서도 저장 전 beforeunload 확인을 받는다. */
            <a href={`/contents/edit?id=${contentId}`} className={button}>
              {editPolicy(state) === 'readonly' ? '버전 이력' : currentRevision ? '직접 편집 · 버전 이력' : '대본 직접 쓰기'}
            </a>
          )}
        </div>
        {currentRevision ? (
          <Script
            key={currentRevision.revisionNo}
            review={review}
            readOnly={readOnly}
            canApprove={!readOnly && state === 'AWAITING_SCRIPT_REVIEW'}
            content={content}
            ask={{ ...ask, refused: channel.archived ? null : ask.refused }}
            revisionNo={currentRevision.revisionNo}
            version={content.version}
            lines={lines}
          />
        ) : (
          <p>아직 대본이 없습니다</p>
        )}
      </section>
      {!readOnly && <Link href={`/channels/jobs?id=${channelId}`} className={button}>이 채널의 작업</Link>}
      <Link href={`/channels/contents?id=${channelId}${archive.archived ? '&archived=true' : ''}`} className={button}>
        이 채널의 콘텐츠
      </Link>
      {!readOnly && <Link href={`/channels/conversations?id=${channelId}`} className={button}>
        GPT 작업실
      </Link>}
    </>
  );
}

function Script({ content, revisionNo, version, lines, review, ask, canApprove, readOnly }: {
  content: Content; revisionNo: number; version: number; lines: LinesView; review: ReviewProps; ask: AskProps; canApprove: boolean; readOnly: boolean;
}) {
  const { contentId, channelId } = content;
  const { focusedRef } = review;
  const { user } = useSession();
  const { data: revision, error, refetch } = useQuery({
    queryKey: ['content-revision', user.userId, contentId, revisionNo],
    queryFn: ({ signal }) => getRevision(contentId, revisionNo, signal),
    // 글은 바뀌지 않는다. 바뀔 수 있는 승인 해시는 ScriptReview 가 새로 읽는다
    staleTime: Infinity,
  });

  useEffect(() => {
    if (denied(error)) review.onDenied();
  }, [error, review]);

  useEffect(() => {
    // 결정한 뒤 검수 구역이 사라지면 옮긴다. 자식의 효과가 먼저 돌아, 구역 안에서 되찾은 초점은 건드리지 않는다
    if (!focusedRef.current || focusedRef.current.isConnected) return;
    focusedRef.current = null;
    recoverFocus(document.getElementById('script-review-request') ?? document.getElementById('script'), null, { preventScroll: true });
  });

  if (denied(error)) return null;
  if (!revision) {
    return error ? (
      <ErrorNotice error={error}>
        {!denied(error) && (
          <button type="button" className={button} onClick={() => void refetch()}>
            대본 다시 시도
          </button>
        )}
      </ErrorNotice>
    ) : (
      <p role="status">대본을 불러오는 중입니다</p>
    );
  }
  return (
    <>
      <p className="font-semibold break-words">{revision.title}</p>
      <Meta
        items={[
          `버전 ${revision.revisionNo}`,
          `장면 ${revision.sceneCount}개`,
          `목표 ${seconds(revision.scenes.reduce((sum, scene) => sum + scene.durationMs, 0))}`,
          `저장 ${localTime(revision.createdAt)}`,
        ]}
      />
      <SentenceReview revision={revision} />
      <SceneStrip scenes={revision.scenes} />
      <ol className={rows}>
        {revision.scenes.map((scene) => (
          <SceneItem key={scene.sceneId} scene={scene} />
        ))}
      </ol>
      <NarrationLines revision={revision} channelId={channelId} version={version} {...lines} />
      {readOnly && <ReadHistory revision={revision} onDenied={review.onDenied} />}
      <ScriptReviewRequest content={content} revision={revision} readOnly={readOnly} {...ask} />
      {!readOnly && (canApprove || review.compareFrom !== undefined) && (
        <ScriptReview
          key={revision.revisionId}
          revision={revision}
          version={content.version}
          channelId={channelId}
          canApprove={canApprove}
          onRejected={() => ask.onMemory((now) => ({ ...now, last: rejectedAt(content) }))}
          {...review}
        />
      )}
    </>
  );
}

function ReadHistory({ revision, onDenied }: { revision: Revision; onDenied: () => void }) {
  const [open, setOpen] = useState(false);
  return <>
    <button className={button} aria-expanded={open} onClick={() => setOpen(!open)}>버전 이력</button>
    {open && <History current={revision} onDenied={onDenied} />}
  </>;
}

/** 장면 길이에 비례한 띠. 어느 장면이 긴지 읽지 않고 본다. 누르면 그 장면으로 간다. */
function SceneStrip({ scenes }: { scenes: Scene[] }) {
  if (scenes.length < 2) return null;
  // 칸이 좁아 번호가 들어가지 않는다
  const crowded = scenes.length > 12;
  return (
    <nav aria-label="장면 구성" className="flex h-14 gap-0.5 overflow-hidden rounded-lg">
      {scenes.map((scene) => (
        <a
          key={scene.sceneId}
          href={`#scene-${scene.seq}`}
          aria-label={`장면 ${scene.seq}로 이동, ${seconds(scene.durationMs)}`}
          title={`장면 ${scene.seq}, ${seconds(scene.durationMs)}`}
          style={{ flex: `${scene.durationMs} 1 0` }}
          className="flex min-w-0 items-end overflow-hidden bg-surface-strong p-2 text-sm font-semibold hover:bg-accent hover:text-on-accent focus-visible:-outline-offset-2"
        >
          {!crowded && scene.seq}
        </a>
      ))}
    </nav>
  );
}

function SceneItem({ scene }: { scene: Scene }) {
  const texts: [string, string | null][] = [
    ['내레이션', scene.narration],
    ['자막', scene.caption],
    ['이미지 프롬프트', scene.imagePrompt],
    ['영상 프롬프트', scene.videoPrompt],
  ];
  return (
    <li id={`scene-${scene.seq}`} className="flex scroll-mt-4 flex-col gap-3 py-5 lg:grid lg:grid-cols-[7rem_minmax(0,1fr)]">
      <h3 className="flex items-baseline gap-2 font-semibold lg:flex-col lg:gap-0">
        장면 {scene.seq} <span className="text-sm font-normal text-muted">목표 {seconds(scene.durationMs)}</span>
      </h3>
      <dl className="flex flex-col gap-3">
        {texts.map(
          ([name, text]) =>
            text !== null && (
              <div key={name}>
                <dt className="text-sm text-muted">{name}</dt>
                <dd className="break-words whitespace-pre-wrap">{text}</dd>
              </div>
            ),
        )}
      </dl>
    </li>
  );
}
