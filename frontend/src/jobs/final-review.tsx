'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useId, useRef, useState, type FocusEvent } from 'react';
import { cannotReview } from '@/api/channels';
import { ApiError, newKey } from '@/api/client';
import type { ContentState } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { decideFinalVideo, type FinalReview, type FinalVideoApproval } from '@/api/final-review';
import { denied } from '@/api/jobs';
import { UUID } from '@/components/asset-view';
import { ConfirmedAction } from '@/components/confirmed-action';
import { useContentArchive } from '@/components/content-archive';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { Facts, openFile } from '@/components/sound-parts';
import { alertBox, button, heading, input, section, sectionHeading } from '@/components/styles';
import { useChannel } from '@/components/use-channels';
import { FINAL_APPROVED, FIRST_REVIEW, SCENE_VIDEOS_OPEN, STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { textErrors, tidy } from '@/sounds/track';
import {
  changesOf, decidedAfter, NAMES, readFinalReview, resultOf, RIGHTS, seenOf, stillApproved, targetOf, type Decision, type Read, type Sent,
} from './final-review-data';
import { FinalVideo, isChecked, type Clip } from './final-review-video';
import { readNow, SettingsLink } from './script-review';

export function FinalReviewView() {
  const contentId = useSearchParams()?.get('id') ?? '';
  const known = UUID.test(contentId);
  return (
    <>
      <h1 className={heading}>2차 확인</h1>
      {known ? <Loaded key={contentId} contentId={contentId} /> : <p>콘텐츠를 찾을 수 없습니다. 주소를 확인하세요</p>}
      <Link href={known ? `/contents/view?id=${contentId}` : '/channels'} className={button}>{known ? '콘텐츠로 돌아가기' : '채널 목록'}</Link>
    </>
  );
}

function Loaded({ contentId }: { contentId: string }) {
  const { user } = useSession();
  const [sending, setSending] = useState<Decision | null>(null);
  const query = {
    queryKey: ['final-review', user.userId, contentId],
    queryFn: ({ signal }: { signal: AbortSignal }) => readFinalReview(contentId, signal),
  };
  // 응답을 기다리는 동안은 읽지 않아 내 결정을 남의 변경으로 보이지 않는다
  const { data, error, isFetchedAfterMount, refetch } = useQuery({
    ...query,
    enabled: ({ state }) => sending === null && !denied(state.error),
    gcTime: 0,
    // 읽을 때마다 다른 객체여야 보낸 뒤에 읽은 것인지 안다
    structuralSharing: false,
  });
  function onSending(next: Decision | null) {
    setSending(next);
    // 결과와 관계없이 지금 상태를 읽는다
    if (!next) void refetch();
  }
  if (denied(error)) return <p role="alert">콘텐츠를 볼 수 없습니다</p>;
  if (data && isFetchedAfterMount) {
    return <Review read={data} query={query} failed={error !== null} sending={sending} onSending={onSending} refresh={() => refetch()} />;
  }
  return error ? (
    <ErrorNotice error={error}><button type="button" className={button} onClick={() => void refetch()}>다시 시도</button></ErrorNotice>
  ) : <p role="status">완성본을 불러오는 중입니다</p>;
}

/** 초점을 둔 것이 사라지면 그것이 있던 구역으로 옮긴다. */
function useKeptFocus() {
  const kept = useRef<{ focused: HTMLElement; home: HTMLElement | null }>(null);
  useEffect(() => {
    if (!kept.current || kept.current.focused.isConnected) return;
    const { home } = kept.current;
    kept.current = null;
    recoverFocus(home?.isConnected ? home : document.getElementById('decision'), null, { preventScroll: true });
  });
  return {
    onFocus: ({ target }: FocusEvent<HTMLElement>) => void (kept.current = { focused: target, home: target.closest('section') }),
    // 창만 떠난 것이면 초점은 그대로다
    onBlur: ({ target }: FocusEvent<HTMLElement>) => {
      if (document.activeElement !== target) kept.current = null;
    },
  };
}

/** after 는 거절된 뒤 처음 다시 읽은 내용이다. 그 뒤에 또 바뀌면 지난 이유라 지운다. */
type Refusal = { error: ApiError; read: Read; after: string | null };
const NO_NOTES: Record<Decision, string> = { APPROVE: '', REJECT: '' };
const MAX_NOTE = 2000;

type Props = {
  read: Read;
  query: { queryKey: unknown[]; queryFn: (context: { signal: AbortSignal }) => Promise<Read> };
  /** 마지막으로 다시 읽은 것이 실패했다. */
  failed: boolean;
  /** 응답을 기다리는 결정. */
  sending: Decision | null;
  onSending: (sending: Decision | null) => void;
  refresh: () => Promise<unknown>;
};

function Review({ read, query, failed, sending, onSending, refresh }: Props) {
  const client = useQueryClient();
  const { user } = useSession();
  const { content, review } = read;
  const { contentId, channelId, topic } = content;
  const { archived, channel } = useContentArchive(content);
  // 채널을 읽지 못해 보관했는지나 역할을 모르면 막지 않고 서버의 답을 따른다
  const readOnly = archived || channel.archived;
  const unentitled = cannotReview(useChannel(channelId).channel);
  /** 사람이 본 것으로 치는 내용. 처음 보였거나, 확인을 연 때의 것이거나, 내 결정으로 바뀐 것이다. */
  const [seen, setSeen] = useState(() => seenOf(read));
  const [clips, setClips] = useState<Record<string, Clip>>({});
  const [notes, setNotes] = useState(NO_NOTES);
  const [sent, setSent] = useState<Sent | null>(null);
  /** 확인한 뒤 보내지 않은 결정. */
  const [unsent, setUnsent] = useState<Decision | null>(null);
  const [refused, setRefused] = useState<Refusal | null>(null);
  // 화면을 연 뒤 역할이 바뀌었거나, 역할을 모르다가 거절됐다
  const [forbidden, setForbidden] = useState(false);
  // 거절되거나 보내지 않으면 확인 단계를 닫아, 다시 읽은 내용을 보고 처음부터 확인받는다
  const [round, setRound] = useState(0);
  const [busy, setBusy] = useState<Decision | null>(null);
  const [asked, setAsked] = useState(false);
  /** 완성본과 본문마다 쓴 멱등 키. */
  const keys = useRef(new Map<string, string>());

  const now = seenOf(read);
  if (now && !seen) setSeen(now);
  if (sent && sent.approvalId !== null && !sent.settled && decidedAfter(sent, read)?.approvalId === sent.approvalId) {
    // 내 결정으로 바뀐 것은 결과로 말한다. 그사이 새 완성본이 생겼으면 여기 오지 않아 바뀐 것으로 알린다
    setSent({ ...sent, settled: true });
    setSeen(now);
  }
  const judged = JSON.stringify(now);
  if (refused && refused.after === null && read !== refused.read) setRefused({ ...refused, after: judged });
  else if (refused && refused.after !== null && refused.after !== judged) setRefused(null);

  const video = review?.video ?? null;
  const clip: Clip = (video && clips[video.assetId]) ?? {};
  // 저장한 뒤 아직 앞의 조회면 같은 것을 다시 누르게 하지 않는다
  const behind = sent !== null && sent.approvalId !== null && read === sent.read;
  const open = review?.state === 'REVIEW_REQUIRED' && video !== null && !readOnly && !unentitled && !forbidden && !behind;
  // 막히면 없앤다. 감추기만 하면 풀릴 때 확인 단계가 저절로 다시 열린다. 보내는 동안 없애면 다시 생긴 것이 한 번 더 보낼 수 있다
  const can: Record<Decision, boolean> = {
    APPROVE: (open && review.problems.length === 0 && isChecked(clip)) || sending === 'APPROVE',
    REJECT: open || sending === 'REJECT',
  };
  // 없앤 확인 단계는 끝났다고 알리지 못한다
  if (busy && !can[busy]) setBusy(null);
  const changes = now && seen ? changesOf(seen, now) : [];
  const result = sending ? null : resultOf(sent, read, failed);
  const focus = useKeptFocus();

  async function readTarget(decision: Decision) {
    const target = targetOf(await readNow(client, query), decision);
    if (target === targetOf(read, decision)) return target;
    setUnsent(decision);
    setRound((last) => last + 1);
    return '';
  }

  async function send(decision: Decision, token: string) {
    const { video, lastDecision } = review!;
    const { renderId, productionNo, subjectHash } = video!;
    const note = tidy(notes[decision]);
    // 사람이 본 값을 보낸다. 보내기 직전에 읽은 것은 견주기만 했다
    const body: FinalVideoApproval = {
      decision, subjectVersion: productionNo, subjectHash, lastDecisionId: lastDecision?.approvalId ?? null, ...(note && { notes: note }),
    };
    const id = JSON.stringify([renderId, body]);
    // 응답을 잃은 뒤 같은 내용이면 같은 키라 두 번 저장되지 않는다
    const key = keys.current.get(id) ?? newKey();
    keys.current.set(id, key);
    const latest = client.getQueryData<Read>(query.queryKey) ?? read;
    const record = { id, decision, renderId, productionNo, before: body.lastDecisionId, read: latest, settled: false };
    onSending(decision);
    setUnsent(null);
    setRefused(null);
    try {
      const { approvalId } = await decideFinalVideo(renderId, body, token, key);
      setSent({ ...record, approvalId });
      setNotes(NO_NOTES);
      for (const queryKey of [['content', user.userId, contentId], ['contents', user.userId, channelId], ['content-history', user.userId, contentId]]) {
        void client.invalidateQueries({ queryKey });
      }
    } catch (failure) {
      const { outcomeUnknown, status, code } = failure as ApiError;
      if (outcomeUnknown) setSent({ ...record, approvalId: null });
      else if (code === 'IDEMPOTENCY_CONFLICT') keys.current.clear();
      // 같은 키를 지금 판정해 거절했으니 앞의 요청도 저장되지 않았다. 그 밖의 거절은 앞의 요청이 어떻게 됐는지 말해 주지 않는다
      else if (sent?.id === id && (status === 409 || status === 422)) setSent(null);
      throw failure;
    } finally {
      onSending(null);
    }
  }

  function onError(error: ApiError) {
    if (error.code === 'CHANNEL_ACCESS_DENIED') setForbidden(true);
    else if (error.status !== 409 && error.status !== 422) return;
    setRefused({ error, read: client.getQueryData<Read>(query.queryKey) ?? read, after: null });
    setRound((last) => last + 1);
  }

  async function reread() {
    if (asked) return;
    setAsked(true);
    await refresh();
    setAsked(false);
  }

  const action = (decision: Decision) => ({
    target: targetOf(read, decision),
    available: (busy ?? decision) === decision,
    ready: textErrors(notes[decision], MAX_NOTE).length === 0 && (decision === 'APPROVE' || tidy(notes[decision]) !== ''),
    alwaysRead: true,
    readTarget: () => readTarget(decision),
    onOpen: () => {
      setSeen(now);
      setUnsent(null);
    },
    onSuccess: () => undefined,
    onError,
    onBusyChange: (is: boolean) => setBusy((before) => (is ? decision : before === decision ? null : before)),
    hint: ({ outcomeUnknown, status }: ApiError) => (
      <>
        {outcomeUnknown && <p>자동으로 다시 보내지 않습니다. 다시 누르면 새로 저장된 결정이 있는지 먼저 읽고, 없을 때만 보냅니다.</p>}
        {status === 404 && <p>이번 결정으로 저장된 것은 없습니다. 이 화면이 그대로 보이면 서버를 새 버전으로 바꾸는 중일 수 있습니다. 잠시 뒤 다시 누르세요.</p>}
        {status === 400 && <p>저장하지 않았습니다. 메모에 탭이나 보이지 않는 글자가 있으면 지우고 다시 누르세요.</p>}
      </>
    ),
  });
  const lost = sent !== null && sent.approvalId === null && !decidedAfter(sent, read) ? sent : null;
  // 완성본이 바뀌었으면 앞의 완성본에 보낸 결정은 지금 결정을 막지 않는다
  const pending = lost?.renderId === video?.renderId ? lost?.decision : undefined;
  const note = (decision: Decision) => (
    <Note decision={decision} value={notes[decision]} readOnly={busy === decision}
      onChange={(value) => setNotes((before) => ({ ...before, [decision]: value }))} />
  );

  return (
    <div className="flex flex-col gap-5 wrap-anywhere" {...focus}>
      <div>
        <p className="text-base font-semibold">{topic.title}</p>
        {review && (
          <p className="text-sm text-muted">
            콘텐츠의 상태는 ‘{STATES[review.state]?.name ?? review.state}’입니다.{' '}
            {review.problems.length > 0 ? <a href="#problems" className={openFile}>승인할 수 없는 이유 {review.problems.length}개 보기</a>
              : video && <a href="#decision" className={openFile}>승인과 반려로 가기</a>}
          </p>
        )}
      </div>
      {video && (
        <FinalVideo key={video.assetId} video={video} clip={clip}
          onClip={(next) => setClips((all) => ({ ...all, [video.assetId]: { ...all[video.assetId], ...next } }))} />
      )}
      {review && review.problems.length > 0 && <Problems content={content} review={review} />}

      <section id="decision" tabIndex={-1} aria-labelledby="decision-title" aria-describedby="decision-result" className={`${section} scroll-mt-4`}>
        <div>
          <h2 id="decision-title" className={sectionHeading}>승인과 반려</h2>
          {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
          <div id="decision-result" role="status" className="*:mt-3">
            {result && <p>{result}</p>}
            {(unsent || changes.length > 0) && (
              <p className="rounded-lg bg-surface p-4">
                {[unsent && `확인하는 사이 달라진 것이 있어 ${unsent === 'APPROVE' ? '승인을' : '반려를'} 보내지 않았습니다.`,
                  changes.length > 0 && `앞에서 본 것과 다릅니다. 바뀐 것: ${changes.join(', ')}.`, open && '다시 확인한 뒤 결정하세요.'].filter(Boolean).join(' ')}
              </p>
            )}
            {asked && <p>지금 상태를 다시 읽고 있습니다.</p>}
          </div>
        </div>
        {refused && <Refused error={refused.error} reread={refused.after !== null} failed={failed} problems={review?.problems ?? []} />}
        {failed && <p>지금 상태를 다시 읽지 못했습니다. 이 화면은 앞에서 읽은 내용입니다.</p>}
        {!review && (
          <div className={alertBox}>
            <p className="font-semibold">이 서버에서는 아직 2차 확인을 쓸 수 없습니다.</p>
            <p>서버를 새 버전으로 바꾸는 동안 잠깐 이럴 수 있습니다. 조금 뒤 다시 읽으세요.</p>
          </div>
        )}
        {!sending && (failed || !review || lost) && (
          <button type="button" className={`${button} aria-disabled:opacity-60`} aria-disabled={asked} onClick={() => void reread()}>다시 읽기</button>
        )}
        {review && !video && (
          <>
            <p>지금 볼 완성본이 없습니다. 아직 완성하지 않았거나, 완성한 뒤 대본을 고쳤습니다.</p>
            <ToFirstReview contentId={contentId} state={review.state} />
          </>
        )}
        {review && video && !behind && (
          <>
            <LastDecision last={review.lastDecision} />
            {readOnly && <p role="status">보관한 {channel.archived ? '채널' : '콘텐츠'}입니다. 복원하기 전에는 보기만 할 수 있습니다.</p>}
            {review.state !== 'REVIEW_REQUIRED' ? <Standing contentId={contentId} review={review} />
              : readOnly ? null : unentitled || forbidden ? (
                <p>완성본의 승인과 반려는 이 채널의 REVIEWER 이상만 할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을 새로 여세요.</p>
              ) : (
                <>
                  <p>이 채널의 REVIEWER 이상만 승인하거나 반려할 수 있습니다. {NOT_PUBLISHED}</p>
                  {!can.APPROVE && <Closed problems={review.problems.length > 0} clip={clip} />}
                </>
              )}
          </>
        )}
        {can.APPROVE && (
          <ConfirmedAction key={`APPROVE/${round}`} label="완성본 승인" {...action('APPROVE')} send={(token) => send('APPROVE', token)}>
            <p>제작 {video!.productionNo}번의 완성본을 승인합니다.</p>
            <ul className="list-disc space-y-1 pl-5 text-sm">
              <li>화면과 자막, 소리를 처음부터 끝까지 확인했을 때만 승인하세요.</li>
              <li>{NOT_PUBLISHED}</li>
              <li>지금 본 이 완성본에만 유효합니다. 대본, 근거, 장면 영상이나 {RIGHTS}이 바뀌면 승인이 끝납니다.</li>
              <li>완성본에 든 영상이나 소리를 공개할 수 없게 되거나 이용 기한이 지나도 이 승인을 쓸 수 없습니다.</li>
              {pending === 'REJECT' && <li>응답을 받지 못한 앞의 반려가 먼저 저장됐으면 이 승인은 받지 않습니다.</li>}
            </ul>
            {note('APPROVE')}
          </ConfirmedAction>
        )}
        {can.REJECT && (
          <ConfirmedAction key={`REJECT/${round}`} label="완성본 반려" {...action('REJECT')} send={(token) => send('REJECT', token)}>
            <p>제작 {video!.productionNo}번의 완성본을 반려합니다. 반려한 완성본은 다시 승인할 수 없습니다.</p>
            <ul className="list-disc space-y-1 pl-5 text-sm">
              <li>{REMAKE}</li>
              <li>{REGENERATE}</li>
              {pending === 'APPROVE' && <li>응답을 받지 못한 앞의 승인이 먼저 저장됐으면 이 반려는 받지 않습니다.</li>}
            </ul>
            {note('REJECT')}
          </ConfirmedAction>
        )}
      </section>
    </div>
  );
}

const NOT_PUBLISHED = '승인해도 영상을 올리거나 공개하지 않습니다. 업로드와 공개는 따로 하는 일이고, 그 기능은 아직 없습니다.';
const REMAKE = '장면 영상이나 대본을 고친 뒤 1차 확인부터 다시 하세요. 고칠 것이 없어도 1차 확인을 다시 하면 새 완성본을 만듭니다.';
const REGENERATE = '영상을 연결하지 않은 장면은 앱이 처음부터 다시 만들고, 한도도 다시 씁니다.';

const SceneVideos = ({ contentId }: { contentId: string }) => (
  <Link href={`/scene-videos?id=${contentId}`} className={button}>장면 영상 만들기</Link>
);

/** 1차 확인보다 앞의 상태. */
const SCRIPTING: ContentState[] = ['DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY'];

/** 1차 확인을 할 수 없는 상태면 그 앞의 할 일로 잇는다. */
function ToFirstReview({ contentId, state }: { contentId: string; state: ContentState }) {
  if (FIRST_REVIEW.includes(state)) return <Link href={`/contents/first-review?id=${contentId}`} className={button}>1차 확인 열기</Link>;
  return SCRIPTING.includes(state) && (
    <>
      <p>지금은 1차 확인을 할 수 없습니다. 콘텐츠 화면에서 대본 검수부터 요청하세요.</p>
      <Link href={`/contents/view?id=${contentId}#script`} className={button}>대본 보러 가기</Link>
    </>
  );
}

/** 이유의 글은 서버가 준 그대로다. 문장을 읽어 할 일을 가르지 않고, 글에 나올 수 있는 화면을 모두 잇는다. */
function Problems({ content: { contentId, channelId, topic }, review: { state, problems } }: { content: Content; review: FinalReview }) {
  const places = new Map<number | null, string[]>();
  for (const { sceneNo, reason } of problems) places.set(sceneNo, [...(places.get(sceneNo) ?? []), reason]);
  return (
    <section id="problems" tabIndex={-1} aria-labelledby="problems-title" className={`${section} scroll-mt-4`}>
      <h2 id="problems-title" className={sectionHeading}>승인할 수 없는 이유 {problems.length}개</h2>
      <div className={alertBox}>
        <ul className="w-full divide-y divide-line">
          {[...places].map(([sceneNo, reasons]) => (
            <li key={sceneNo ?? 0} className="py-2">
              <h3 className="font-medium">{sceneNo === null ? '완성본 전체' : `장면 ${sceneNo}`}</h3>
              <ul className="list-disc pl-5">{reasons.map((reason, index) => <li key={index}>{reason}</li>)}</ul>
            </li>
          ))}
        </ul>
        <p>이유에 적힌 일은 아래 화면에서 하세요.</p>
        <div className="flex flex-wrap gap-2">
          <Link href={`/topics/research?id=${topic.topicId}&content=${contentId}`} className={button}>주제와 근거 확인하기</Link>
          <Link href={`/contents/view?id=${contentId}#script`} className={button}>대본 보러 가기</Link>
          {SCENE_VIDEOS_OPEN.includes(state) && <SceneVideos contentId={contentId} />}
          <Link href={`/channels/sounds?id=${channelId}`} className={button}>음악과 효과음 보기</Link>
        </div>
        <SettingsLink channelId={channelId} />
      </div>
    </section>
  );
}

function LastDecision({ last }: { last: FinalReview['lastDecision'] }) {
  if (!last) return <p>이 완성본을 승인하거나 반려한 적이 없습니다.</p>;
  return <Facts facts={[['마지막 결정', NAMES[last.decision]], ['결정한 시각', localTime(last.decidedAt)], ['메모', last.notes ?? '없음']]} />;
}

/** 확인을 기다리는 상태에서 승인 버튼이 없는 까닭. */
function Closed({ problems, clip: { broken, obtainable } }: { problems: boolean; clip: Clip }) {
  if (problems) {
    return (
      <p>
        지금은 승인할 수 없습니다. 위의 이유에 적힌 대로 하세요. 이유가 모두 없어지면 승인할 수 있습니다. 완성본을 새로 만들어야 하면 먼저 반려하세요.{' '}
        <a href="#problems" className={openFile}>이유 보기</a>
      </p>
    );
  }
  return (
    <p>
      {broken ? `완성본을 재생하지 못해 승인할 수 없습니다. ${obtainable ? '다시 열거나, 내려받아 확인한 뒤 확인했다고 표시하세요.' : '다시 열어 보세요.'}`
        : '완성본을 처음부터 끝까지 재생해야 승인할 수 있습니다. 건너뛴 곳이 있으면 그 부분도 재생하세요.'} 반려는 지금도 할 수 있습니다.{' '}
      <a href="#final-video" className={openFile}>완성본으로 가기</a>
    </p>
  );
}

/** 확인을 기다리지 않는 상태에서 앞의 결정이 어떻게 됐고 무엇을 하면 되는지. */
function Standing({ contentId, review }: { contentId: string; review: FinalReview }) {
  const { state, lastDecision, problems } = review;
  if (FINAL_APPROVED.includes(state)) {
    if (stillApproved(review)) return <p><strong>이 완성본의 승인이 유효합니다.</strong> {state === 'APPROVED' && NOT_PUBLISHED}</p>;
    return (
      <div className={alertBox}>
        <p className="font-semibold">앞의 승인이 끝났습니다. 지금 유효한 승인이 없습니다.</p>
        {problems.length > 0 ? <p>위의 이유에 적힌 대로 하세요. <a href="#problems" className={openFile}>이유 보기</a></p>
          : (
            <p>
              승인한 뒤 {RIGHTS}이 바뀌었습니다.
              {state === 'APPROVED' && ' 장면 영상 만들기에서 영상을 풀었다가 다시 연결한 뒤, 1차 확인부터 다시 하세요.'}
            </p>
          )}
        {/* 이유가 없으면 대본 승인은 유효해 다시 승인할 수 없다. 장면 영상을 다시 연결해야 1차 확인을 할 수 있는 상태로 돌아간다 */}
        {state === 'APPROVED' && problems.length === 0 && <SceneVideos contentId={contentId} />}
      </div>
    );
  }
  const name = STATES[state]?.name ?? state;
  if (!FIRST_REVIEW.includes(state) && !SCRIPTING.includes(state)) {
    return <p>콘텐츠가 ‘{name}’ 상태라 지금은 승인하거나 반려할 수 없습니다.</p>;
  }
  return (
    <>
      <p>
        {lastDecision?.decision === 'REJECT' ? '이 완성본을 반려했습니다. 다시 승인할 수 없습니다.'
          : `완성한 뒤 장면 영상이나 대본의 결정이 바뀌어 이 완성본은 승인하거나 반려할 수 없습니다.${lastDecision ? ' 앞의 승인도 끝났습니다.' : ''}`}
      </p>
      <p>{REMAKE} {REGENERATE}</p>
      <div className="flex flex-wrap gap-2">
        <SceneVideos contentId={contentId} />
        <ToFirstReview contentId={contentId} state={state} />
      </div>
    </>
  );
}

function Note({ decision, value, readOnly, onChange }: { decision: Decision; value: string; readOnly: boolean; onChange: (value: string) => void }) {
  const id = useId();
  const length = [...tidy(value)].length;
  const errors = textErrors(value, MAX_NOTE);
  return (
    <div className="flex w-full flex-col gap-1">
      <label htmlFor={id} className="font-medium">{decision === 'REJECT' ? '반려하는 이유' : '승인 메모 (선택)'}</label>
      <textarea id={id} className={`${input} py-2`} rows={3} readOnly={readOnly} required={decision === 'REJECT'} aria-invalid={errors.length > 0}
        aria-describedby={`${id}-hint`} value={value} onChange={({ target }) => onChange(target.value)} />
      <div id={`${id}-hint`} className="text-sm text-muted">
        {errors.map((error) => <p key={error} className="text-danger">{error}</p>)}
        <p>
          {length}/{MAX_NOTE}자. {decision === 'REJECT' && length === 0 && '이유를 적어야 반려할 수 있습니다. '}
          저장한 뒤에는 고칠 수 없고, 대본을 고치거나 새로 제작하기 전까지만 이 화면에 보입니다.
        </p>
      </div>
    </div>
  );
}

type RefusedProps = { error: ApiError; reread: boolean; failed: boolean; problems: FinalReview['problems'] };

function Refused({ error, reread, failed, problems }: RefusedProps) {
  const { status, code, message, traceId, details } = error;
  const next = reread ? '다시 읽은 내용을 확인하세요.' : failed ? '지금 상태는 읽지 못했습니다. 다시 읽은 뒤 확인하세요.' : '지금 상태를 다시 읽고 있습니다.';
  return (
    <ErrorNotice error={code && traceId ? new ApiError(status, { code, message, traceId, details: [] }) : error}>
      <p>이번 결정은 저장하지 않았습니다. 적은 메모는 그대로 있습니다.</p>
      {code === 'APPROVAL_STALE' && <p>본 뒤에 완성본이나 권리, 마지막 결정이 바뀌었거나, 이 완성본을 만들 때의 승인이 끝났습니다. {next}</p>}
      {code === 'CONTENT_STATE_CONFLICT' && <p>콘텐츠의 상태가 바뀌었거나, 콘텐츠나 채널을 보관했습니다. {next}</p>}
      {code === 'IDEMPOTENCY_CONFLICT' && <p>같은 요청 번호로 다른 내용을 보낸 기록이 있습니다. 다시 확인하고 누르면 새 요청으로 보냅니다.</p>}
      {status === 422 && (reread && problems.length > 0 ? <p>위의 승인할 수 없는 이유를 확인하세요.</p> : (
        <>
          <p>이 완성본은 승인할 수 없습니다. {next}</p>
          <ul className="list-disc pl-5">
            {details.map(({ path, reason }) => {
              const sceneNo = /^\/?scenes\/(\d+)$/.exec(path)?.[1];
              return <li key={path}>{sceneNo ? `장면 ${sceneNo}` : '완성본 전체'}: {reason}</li>;
            })}
          </ul>
        </>
      ))}
    </ErrorNotice>
  );
}
