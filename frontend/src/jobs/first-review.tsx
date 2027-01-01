'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState, type FocusEvent, type ReactNode, type SyntheticEvent } from 'react';
import { ApiError, newKey } from '@/api/client';
import { approveFirstReview, type AcceptedProduction, type FirstApproval, type FirstReview, type ScriptDecision } from '@/api/first-review';
import { denied } from '@/api/jobs';
import type { Content } from '@/api/conversations';
import { UUID } from '@/components/asset-view';
import { ConfirmedAction } from '@/components/confirmed-action';
import { useContentArchive } from '@/components/content-archive';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { recoverFocus } from '@/components/focus';
import { Meta } from '@/components/meta';
import { VOICES } from '@/components/setup-readiness';
import { Facts, openFile, seconds } from '@/components/sound-parts';
import { alertBox, badge, button, dangerBadge, heading, section, sectionHeading } from '@/components/styles';
import { FIRST_REVIEW, STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import {
  acceptedOf, blocksOnlyNew, BRIEF, changesOf, clipOf, continues, DECISION, doubtOf, EVIDENCE, GENERATED, generatedOf, isEnded, lastJobOf, mayBeHeld, readFirstReview,
  sceneNames, scenesOf, SCRIPT, seenOf, SETTINGS, standingOf, TITLE, TOPIC, VOICE, voicesOf, withAccepted, withDecision, type Read, type Seen, type Voice,
} from './first-review-data';
import { clipKey, ReviewScenes, type Clip, type Clips } from './first-review-scenes';
import { unheardOf, useVoicePlayer, VoiceBar, VoiceLines } from './first-review-voices';
import { RenderProgress, useLiveRender } from './render-progress';
import { SceneProgress, useLiveScenes } from './scene-progress';
import { readNow, SettingsLink } from './script-review';

export function FirstReviewView() {
  const contentId = useSearchParams()?.get('id') ?? '';
  const known = UUID.test(contentId);
  return (
    <>
      <h1 className={heading}>1차 확인</h1>
      {known ? <Loaded key={contentId} contentId={contentId} /> : <p>콘텐츠를 찾을 수 없습니다. 주소를 확인하세요</p>}
      <Link href={known ? `/contents/view?id=${contentId}` : '/channels'} className={button}>{known ? '콘텐츠로 돌아가기' : '채널 목록'}</Link>
    </>
  );
}

function Loaded({ contentId }: { contentId: string }) {
  const { user } = useSession();
  const [sending, setSending] = useState(false);
  const query = {
    queryKey: ['first-review', user.userId, contentId],
    queryFn: ({ signal }: { signal: AbortSignal }) => readFirstReview(contentId, signal),
  };
  // 응답을 기다리는 동안은 읽지 않아 내 승인을 남의 변경으로 보이지 않는다
  const { data, dataUpdatedAt, error, isFetchedAfterMount, refetch } = useQuery({
    ...query,
    enabled: ({ state }) => !sending && !denied(state.error),
    gcTime: 0,
    // 읽을 때마다 다른 객체여야 보낸 뒤에 읽은 것인지 안다
    structuralSharing: false,
  });
  function onSending(next: boolean) {
    setSending(next);
    // 결과와 관계없이 지금 상태를 읽는다
    if (!next) void refetch();
  }
  if (denied(error)) return <p role="alert">콘텐츠를 볼 수 없습니다</p>;
  if (data && isFetchedAfterMount) {
    return <Review read={data} readAt={dataUpdatedAt} query={query} failed={error !== null} sending={sending} onSending={onSending} refresh={() => refetch()} />;
  }
  return error ? (
    <ErrorNotice error={error}><button type="button" className={button} onClick={() => void refetch()}>다시 시도</button></ErrorNotice>
  ) : <p role="status">확인할 내용을 불러오는 중입니다</p>;
}

/** 초점을 둔 것이 사라지면 그것을 담았던 구역 가운데 남은 가장 가까운 곳으로 옮긴다. */
function useKeptFocus() {
  const kept = useRef<HTMLElement[]>([]);
  useEffect(() => {
    const [focused, ...homes] = kept.current;
    if (!focused || focused.isConnected) return;
    kept.current = [];
    recoverFocus(homes.find(({ isConnected }) => isConnected), null, { preventScroll: true });
  });
  return {
    onFocus: ({ target }: FocusEvent<HTMLElement>) => {
      kept.current = [target];
      for (let at = target.parentElement; at; at = at.parentElement) if (at.tabIndex === -1 && at.hasAttribute('tabindex')) kept.current.push(at);
    },
    // 창만 떠난 것이면 초점은 그대로다
    onBlur: ({ target }: FocusEvent<HTMLElement>) => {
      if (document.activeElement !== target) kept.current = [];
    },
  };
}

/** 장면의 영상과 앱 음성은 하나씩만 울린다. */
const playAlone = ({ target, currentTarget }: SyntheticEvent<HTMLElement>) =>
  currentTarget.querySelectorAll<HTMLMediaElement>('audio, video').forEach((media) => media !== target && media.pause());

/** 마지막으로 보낸 승인. read 는 보낼 때 알던 것이라, 화면의 것이 이와 다르면 그 뒤에 다시 읽었다는 뜻이다. */
type Sent =
  /** replayed 면 응답을 잃은 앞의 요청에 저장된 답일 수 있다. */
  | { state: 'done'; read: Read; result: AcceptedProduction; replayed: boolean; settled: boolean }
  /** before 는 보내기 전에 알던 마지막 합성 작업이다. */
  | { state: 'lost'; read: Read; before: string | null; settled: boolean };
/** 확인한 뒤 보내지 않은 까닭. at 은 그때 읽은 내용과 막힌 상태이고, 달라지면 지난 까닭이라 지운다. */
type Unsent = { why: keyof typeof UNSENT; read: Read; at: string | null };
/** after 는 거절된 뒤 처음 다시 읽은 내용과 접수 여부다. 그 뒤에 또 바뀌면 지난 이유라 지운다. */
type Refusal = { error: ApiError; read: Read; after: string | null };

const bodyOf = ({ topic, evidence, script, production, productionSettingsVersion, lastScriptDecisionId }: FirstReview): FirstApproval => ({
  topicHash: topic.subjectHash,
  researchRevision: evidence.subjectVersion,
  evidenceHash: evidence.subjectHash,
  revisionNo: script.subjectVersion,
  scriptHash: script.subjectHash,
  productionHash: production.subjectHash,
  productionSettingsVersion,
  // null 은 결정이 없는 것을 봤다는 뜻이라 빼지 않는다
  lastScriptDecisionId,
});

const UNSENT = {
  CHANGED: '확인하는 사이 내용이 바뀌어 승인을 보내지 않았습니다.',
  ACCEPTED: '확인하는 사이 접수된 제작이 생겨 승인을 보내지 않았습니다.',
  BLOCKED: '확인하는 사이 승인할 수 없게 되어 보내지 않았습니다.',
  REDONE: '확인하는 사이 합성 작업이 새로 생겨 승인을 보내지 않았습니다.',
};

const DOUBTS = {
  UNREAD: '이 대본의 마지막 결정을 읽지 못해 승인할 수 없습니다. 다시 읽으세요.',
  MISMATCH: '이 대본의 마지막 결정이 승인 이력과 맞지 않아 승인할 수 없습니다. 읽는 사이 결정했을 수 있으니 다시 읽으세요.',
  PLAN_UNREAD: '들려줄 앱 음성을 읽지 못했습니다. 다시 읽으세요.',
  PLAN_MISMATCH: '읽은 앱 음성이 이 제작의 음성과 맞지 않아 들려주지 못합니다. 읽는 사이 바뀌었을 수 있으니 다시 읽으세요.',
};

/** 응답을 잃은 뒤 새 작업이 보인다. 이때부터는 같은 요청으로 다시 보내지 않는다. */
const foundNew = (sent: Sent | null, last: ReturnType<typeof lastJobOf>) => sent?.state === 'lost' && !sent.settled && !!last && last !== sent.before;

/** 앞에서 보낸 승인이 어떻게 됐는지. 말할 것이 없으면 null 이다. */
function resultOf(sent: Sent | null, read: Read, failed: boolean) {
  if (!sent) return null;
  const last = lastJobOf(read);
  const reread = read !== sent.read;
  if (sent.state === 'done') {
    const { productionNo, finished, jobId } = sent.result;
    if (!sent.replayed && reread && last && last !== jobId) return null;
    const current = read.target?.review.currentProduction;
    const ended = reread && current && jobId === lastJobOf(sent.read) && standingOf(read) === 'STOPPED' ? (scenesOf(current) ?? []).filter(isEnded) : [];
    if (ended.length > 0) {
      const held = ended.filter(mayBeHeld);
      return `제작 ${productionNo}번을 그대로 두었고 새로 만든 작업은 없습니다. ` +
        (sent.replayed ? '앞에서 보낸 승인의 답을 다시 받은 것일 수 있습니다. 다시 승인하면 새 요청으로 보냅니다.'
          : held.length > 0 ? `${sceneNames(held)}에 받을 수 있는 결과가 남아 있으면 그렇습니다. 채널의 OWNER가 그 작업을 다시 내야 이어집니다.`
          // 서버는 합성이 기다리는 취소된 작업을 그대로 두지 않는다
          : `${sceneNames(ended)}의 영상은 이미 만들어 합성이 기다리지 않습니다. 나머지 장면이 끝나면 저절로 이어지므로 다시 접수하지 않아도 됩니다.`);
    }
    // 새로 접수한 것인지 진행 중이던 제작을 돌려준 것인지는 응답으로 가를 수 없다
    return (finished ? `제작 ${productionNo}번의 완성본이 이미 있어 새로 만들지 않았습니다.` : `제작 ${productionNo}번이 접수돼 있습니다.`) +
      (sent.replayed ? ' 앞에서 보낸 승인의 결과일 수 있으니 지금 상태는 합성 작업에서 확인하세요.' : '') +
      (reread ? '' : failed ? ' 지금 상태는 읽지 못했습니다.' : ' 지금 상태를 다시 읽고 있습니다.');
  }
  if (!reread && !failed) return '응답을 받지 못했습니다. 접수됐는지 다시 읽고 있습니다.';
  if (!reread || last === undefined) return '응답을 받지 못했고 합성 작업도 읽지 못해, 접수됐는지 알 수 없습니다.';
  if (last === sent.before && acceptedOf(read)) {
    return '응답을 받지 못했지만 다시 읽어 보니 앞에서 접수한 제작이 진행 중이거나 완성돼 있습니다. 보낸 승인이 접수됐는지는 알 수 없습니다.';
  }
  if (last === sent.before) return '응답을 받지 못했습니다. 다시 읽어 보니 새로 접수된 제작은 아직 보이지 않습니다.';
  return '응답을 받지 못했지만 다시 읽어 보니 새로 접수된 제작이 있습니다. 보낸 승인으로 접수됐는지, 다른 사람이 접수했는지는 알 수 없습니다.';
}

type Props = {
  read: Read;
  readAt: number;
  query: { queryKey: unknown[]; queryFn: (context: { signal: AbortSignal }) => Promise<Read> };
  /** 마지막으로 다시 읽은 것이 실패했다. */
  failed: boolean;
  sending: boolean;
  onSending: (sending: boolean) => void;
  refresh: () => Promise<unknown>;
};

function Review({ read, readAt, query, failed, sending, onSending, refresh }: Props) {
  const client = useQueryClient();
  const { user } = useSession();
  const { content, target, refusal, render } = read;
  const { contentId, state, topic } = content;
  const { readOnly, archived, channel } = useContentArchive(content);
  const [seen, setSeen] = useState<Seen | null>(null);
  const [clips, setClips] = useState<Clips>({});
  const [sent, setSent] = useState<Sent | null>(null);
  const [unsent, setUnsent] = useState<Unsent | null>(null);
  const [refused, setRefused] = useState<Refusal | null>(null);
  // 응답이 역할을 주지 않아 거절된 뒤에야 안다
  const [forbidden, setForbidden] = useState(false);
  // 거절되면 확인 단계를 닫아, 지금 내용을 보고 처음부터 확인받는다
  const [round, setRound] = useState(0);
  const [asked, setAsked] = useState(false);
  /** 확인 단계를 열 때 알던 마지막 합성 작업. */
  const jobAtOpen = useRef<ReturnType<typeof lastJobOf>>(null);
  /** 본문마다 쓴 멱등 키와 그때 알던 합성 작업. lost 면 응답을 잃어 서버에 저장된 답이 있을 수 있다. */
  const keys = useRef(new Map<string, { key: string; before: string | null; lost: boolean }>());

  const now = target && seenOf(content, target);
  const id = now ? JSON.stringify(now) : '';
  const accepted = acceptedOf(read);
  const lastJob = lastJobOf(read);
  const mine = sent?.state === 'done' && !sent.settled && read !== sent.read;
  if (now) {
    const next = !seen ? now : withDecision(accepted || mine ? withAccepted(seen, now) : seen, now, target.review);
    if (JSON.stringify(next) !== JSON.stringify(seen)) setSeen(next);
    if (mine) setSent({ ...sent, settled: true });
  }
  if (sent?.state === 'lost' && foundNew(sent, lastJob)) {
    // 같은 요청으로 다시 보낸다고 안내한 확인 단계를 닫는다
    setSent({ ...sent, settled: true });
    setRound((last) => last + 1);
  }
  const review = target?.review;
  const judged = JSON.stringify([id, review?.acceptanceEnabled]);
  if (refused && refused.after === null && read !== refused.read) setRefused({ ...refused, after: judged });
  else if (refused && refused.after !== null && refused.after !== judged) setRefused(null);

  const changes = now && seen ? changesOf(seen, now) : [];
  // 저장한 뒤 아직 앞의 조회면 같은 것을 다시 누르게 하지 않는다
  const behind = sent?.state === 'done' && read === sent.read;
  const unplayable = review?.scenes.filter((scene) => clips[clipKey(scene)]?.broken && !clips[clipKey(scene)]?.vouched) ?? [];
  const unwatched = review?.scenes.filter((scene) => {
    const { played, vouched } = clips[clipKey(scene)] ?? {};
    return scene.assetId && changes.includes(clipOf(scene.sceneNo)) && !played && !vouched;
  }) ?? [];
  const onClip = (key: string, clip: Clip) => setClips((all) => ({ ...all, [key]: { ...all[key], ...clip } }));
  const voices = target ? voicesOf(target) : [];
  const player = useVoicePlayer(voices, clips, onClip);
  // 서버는 음성이 모두 있으면 접수한다. 사람이 듣지 않은 음성을 승인하지 않게 화면이 막는다
  const { unheard } = player;
  const doubt = target && doubtOf(target);
  const ready = !!review && review.acceptanceEnabled && !doubt && !readOnly && !forbidden && !accepted && !behind &&
    changes.length + review.problems.length + unplayable.length + unheard.length === 0;
  const here = JSON.stringify([id, accepted, ready]);
  if (unsent && unsent.at === null && read === unsent.read) setUnsent({ ...unsent, at: here });
  else if (unsent && unsent.at !== null && unsent.at !== here) setUnsent(null);
  const isReady = useRef(ready);
  useEffect(() => void (isReady.current = ready));
  const focus = useKeptFocus();
  const scenes = useLiveScenes(read, readAt, sending, () => void refresh());
  const live = useLiveRender(render, sending || scenes.waits, () => void refresh());
  const current = scenes.read.target?.review.currentProduction;
  const made = (current && scenesOf(current)) ?? [];
  const held = made.filter(mayBeHeld);
  useEffect(() => {
    // 다른 화면이 진행 자리로 이었을 때 그 자리는 이제야 생긴다
    if (window.location.hash === '#approval') recoverFocus(document.getElementById('approval'), null);
  }, []);

  async function readTarget() {
    await readNow(client, query);
    const latest = client.getQueryData<Read>(query.queryKey)!;
    const last = lastJobOf(latest);
    const same = latest.target && seen && changesOf(seen, seenOf(latest.content, latest.target)).length === 0;
    const why = acceptedOf(latest) || foundNew(sent, last) ? 'ACCEPTED' : latest.target && !same ? 'CHANGED'
      : !latest.target?.review.acceptanceEnabled || doubtOf(latest.target) || unheardOf(voicesOf(latest.target), clips).length > 0 || !isReady.current ? 'BLOCKED' : last !== jobAtOpen.current ? 'REDONE' : null;
    if (!why) return id;
    // 알린 뒤에 다시 누르면 새 작업을 보고 누른 것이다
    jobAtOpen.current = last;
    setUnsent({ why, read: latest, at: null });
    return '';
  }

  async function send(token: string) {
    // 사람이 본 값을 보낸다. 보내기 직전에 읽은 것은 견주기만 했다
    const body = bodyOf(review!);
    const bodyId = JSON.stringify(body);
    const latest = client.getQueryData<Read>(query.queryKey) ?? read;
    const known = lastJobOf(latest) ?? null;
    const used = keys.current.get(bodyId);
    // 그 뒤에 새 작업이 생겼으면 앞의 요청이 접수됐을 수 있다. 같은 키로 보내면 그때의 응답만 다시 받는다
    const retried = used?.before === known ? used : null;
    const attempt = retried ?? { key: newKey(), before: known, lost: false };
    keys.current.set(bodyId, attempt);
    onSending(true);
    setUnsent(null);
    setRefused(null);
    setSent((last) => (last?.state === 'lost' ? last : null));
    try {
      const result = await approveFirstReview(contentId, body, token, attempt.key);
      keys.current.clear();
      // 합성 작업이 하나도 없었으면 앞의 요청은 접수되지 않았다
      setSent({ state: 'done', read: latest, result, replayed: attempt.lost && known !== null, settled: false });
    } catch (failure) {
      const { outcomeUnknown, status, code } = failure as ApiError;
      if (outcomeUnknown) {
        attempt.lost = true;
        setSent({ state: 'lost', read: latest, before: attempt.before, settled: false });
      } else if (code === 'IDEMPOTENCY_CONFLICT') keys.current.clear();
      // 같은 키를 지금 판정해 거절했으니 앞의 요청도 접수되지 않았다. 그 밖의 거절은 앞의 요청이 어떻게 됐는지 말해 주지 않는다
      else if (retried && (status === 409 || status === 422)) {
        attempt.lost = false;
        setSent(null);
      }
      throw failure;
    } finally {
      onSending(false);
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

  const result = sending ? null : resultOf(sent, read, failed);
  const jobId = sent?.state === 'done' && (behind || !lastJob) ? sent.result.jobId : lastJob;
  const mark = (name: string) => changes.includes(name) && <span className={dangerBadge}>바뀜</span>;
  const moved = changes.length > 0 && !accepted && !behind;
  const shut = !!review && !accepted && !behind && !review.acceptanceEnabled;
  const blocked = shut || !!doubt || (!!review && review.problems.length > 0);
  const generated = review ? generatedOf(review) : [];
  // 더 앞의 까닭이 있으면 듣는 것만으로 풀리지 않는다
  const listen = !blocked && unheard.length > 0;
  const relisten = listen && changes.includes(VOICE);
  const researchHref = `/topics/research?id=${topic.topicId}&content=${contentId}`;
  return (
    <div className="flex flex-col gap-5 wrap-anywhere" {...focus} onPlayCapture={playAlone}>
      <p className="text-sm text-muted">콘텐츠의 상태는 ‘{STATES[state]?.name ?? state}’입니다.</p>
      {review && (
        <p>
          {accepted ? '이미 접수된 제작이 있습니다.' : blocked ? '지금은 승인할 수 없습니다.' : moved ? '앞에서 본 것과 달라진 내용이 있습니다.' : '아래 내용을 모두 확인한 뒤 맨 아래에서 승인합니다.'}{' '}
          <a href="#approval" className={openFile}>{accepted ? '접수된 제작으로 가기' : blocked ? '이유 보기' : '승인으로 가기'}</a>
        </p>
      )}
      <Part title="주제" approvalId={review?.topic.approvalId} changed={mark(TOPIC)}>
        <p className="text-base font-semibold">{review?.topic.title ?? topic.title} {mark(TITLE)}</p>
        {review && (
          <>
            <h3 className="font-medium">설명 {mark(BRIEF)}</h3>
            <p className="whitespace-pre-wrap">{review.topic.brief ?? '적지 않았습니다.'}</p>
            <p className="text-sm text-muted">주제의 승인은 제목과 설명을 함께 묶습니다.</p>
          </>
        )}
      </Part>
      {refusal && <NotReviewable content={content} error={refusal} researchHref={researchHref} />}
      {!refusal && !target && (
        <div role="alert" className={alertBox}>
          <p className="font-semibold">지금은 승인할 수 있는지 알 수 없습니다.</p>
          <p>서버의 응답에 승인할 때 쓰는 값이 없거나, 읽는 사이 대본이 바뀌었습니다. 조금 뒤 다시 읽으세요.</p>
        </div>
      )}
      {target && review && (
        <>
          <Part title="근거" approvalId={review.evidence.approvalId} changed={mark(EVIDENCE)}>
            <p>승인된 조사 회차 {review.evidence.subjectVersion}번</p>
            <Link href={researchHref} className={button}>근거 확인하기</Link>
          </Part>
          <Part title="대본" approvalId={review.script.approvalId} changed={mark(SCRIPT) || mark(DECISION)}>
            <p className="font-semibold">{target.revision.title}</p>
            <Meta items={[
              `버전 ${review.script.subjectVersion}`, `장면 ${review.scenes.length}개`,
              `목표 ${seconds(target.revision.scenes.reduce((sum, { durationMs }) => sum + durationMs, 0))}`,
            ]} />
            {!review.script.approvalId && (doubt === 'UNREAD' || doubt === 'MISMATCH' ? <p>이 버전에 앞서 내린 결정을 확인하지 못했습니다.</p>
              : <LastDecision last={target.decision} hash={review.script.subjectHash} />)}
          </Part>
          <Part title="제작" approvalId={review.production.approvalId} changed={mark(SETTINGS) || mark(VOICE)}>
            <Facts facts={[
              ['음성 방식', VOICES[review.voiceSource] ?? review.voiceSource],
              ['자막 모양 ID', review.captionPresetId],
              ['설정 버전', review.productionSettingsVersion],
            ]} />
            <p className="text-sm text-muted">
              {review.script.approvalId ? '대본을 승인할 때 고정한 제작 설정입니다.' : '지금의 제작 설정입니다. 승인하면 대본과 함께 고정됩니다.'}
            </p>
            <ReviewScenes target={target} contentId={contentId} accepted={!!accepted} changes={changes} clips={clips} onClip={onClip} barred={player.voices.length > 0}>
              {(sceneId) => <VoiceLines voices={voices.filter((voice) => voice.sceneId === sceneId)} clips={clips} player={player} />}
            </ReviewScenes>
            <VoiceBar player={player} clips={clips} />
          </Part>
          {!accepted && (
            <section aria-labelledby="limits" className={section}>
              <h2 id="limits" className={sectionHeading}>한도와 비용</h2>
              <p>
                {generated.length > 0 ? '앱이 만들 장면은 시험용 공급사를 불러 만듭니다. 유료 공급사는 부르지 않습니다. 시험용 계정의 한도가 모자라면 그 장면의 작업이 멈춥니다. 얼마나 쓸지는 서버가 알려 주지 않습니다.'
                  : `이 접수로 시작하는 합성은 연결한 영상${review.voiceSource === 'APP_SPEECH' ? '과 앱이 이미 만든 음성' : ''}만 쓰고 외부 공급사를 부르지 않습니다. 공급사의 한도와 비용을 쓰지 않습니다.`}
              </p>
              {generated.length > 0 && (user.admin ? <Link href="/quotas" className={button}>공급사 계정과 한도 보기</Link> : <p>공급사 계정과 한도는 관리자만 볼 수 있습니다.</p>)}
              {state === 'ASSETS_PENDING' && review.script.approvalId && (
                <Link href={`/contents/view?id=${contentId}`} className={button}>콘텐츠 화면에서 제작 계획 미리보기</Link>
              )}
            </section>
          )}
          <Hashes review={review} />
        </>
      )}

      <section id="approval" tabIndex={-1} aria-labelledby="approval-title" aria-describedby="approval-result" className={`${section} scroll-mt-4`}>
        <div>
          <h2 id="approval-title" className={sectionHeading}>{accepted ? '접수된 제작' : '승인'}</h2>
          {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
          <div id="approval-result" role="status" className="*:mt-3">
            {result && <p>{result}</p>}
            {(unsent || moved) && (
              <p className="rounded-lg bg-surface p-4">
                {[unsent && UNSENT[unsent.why], moved && `앞에서 본 것과 다릅니다. 바뀐 것: ${changes.join(', ')}.${doubt ? '' : ' 위의 새 내용을 확인하세요.'}`].filter(Boolean).join(' ')}
              </p>
            )}
            {asked ? <p>지금 상태를 다시 읽고 있습니다.</p>
              : shut ? <p>이 환경은 지금 접수를 받지 않아 승인할 수 없습니다. 서버 관리자가 켠 뒤 다시 읽으세요.</p>
              : doubt && <p>{DOUBTS[doubt]}{doubt.startsWith('PLAN') && !accepted && ' 그 전에는 승인할 수 없습니다.'}</p>}
          </div>
        </div>
        {refused && <Refused error={refused.error} reread={refused.after !== null && !doubt} failed={failed || !!doubt} review={review} />}
        {!behind && render === undefined && <p>합성 작업을 읽지 못해 합성의 상태나 멈춘 이유를 보일 수 없습니다.</p>}
        {failed && <p>지금 상태를 다시 읽지 못했습니다. 이 화면은 앞에서 읽은 내용입니다.</p>}
        {!sending && (failed || (!behind && (!target || shut || doubt || render === undefined))) && (
          <button type="button" className={`${button} aria-disabled:opacity-60`} aria-disabled={asked} onClick={() => void reread()}>다시 읽기</button>
        )}
        {live.ended && !behind && <p>{failed ? '작업이 끝나거나 멈췄지만 결과를 읽지 못했습니다. ‘다시 읽기’를 누르세요. 아래는 그 전의 상태입니다.' : '작업이 끝나거나 멈춰 결과를 읽고 있습니다.'}</p>}
        {scenes.moved && !behind && <p>{failed ? '진행이 바뀌었지만 전체를 다시 읽지 못했습니다. ‘다시 읽기’를 누르세요.' : '진행이 바뀌어 전체를 다시 읽고 있습니다.'}</p>}
        {live.job && !behind && <RenderProgress job={live.job} read={scenes.read} stale={live.unread || scenes.unread} archived={archived || channel.archived} />}
        {!live.job && scenes.unread && !behind && <p>장면의 진행을 다시 읽지 못했습니다. 아래는 앞에서 읽은 것입니다.</p>}
        {!behind && <SceneProgress read={scenes.read} />}
        {accepted && !behind && !live.ended && !scenes.moved && (
          <p>{accepted === 'FINISHED' ? '지금 다시 접수할 것은 없습니다.' : `끝나거나 멈출 때까지 다시 접수할 것은 없습니다.${live.job ? ' 바뀐 상태는 이 화면에 저절로 보입니다.' : ''}`}</p>
        )}
        {accepted === 'MOVING' && !behind && review!.problems.length > 0 && (
          <p>지금은 앱이 만드는 장면을 새로 접수할 수 없지만, 이미 접수한 제작은 그대로 이어집니다. 그 장면에 영상을 연결하면 이 제작을 쓰지 못합니다.</p>
        )}
        {!accepted && !behind && !blocked && current && (made.length === 0 ? <p>다시 접수하면 새 작업이 생깁니다.</p>
          : !continues(review!) ? <p>다시 접수하면 새 제작이 됩니다. 앞의 제작에서 앱이 만든 그림과 영상은 쓰지 않습니다.</p> : (
            <p>
              다시 접수하면 결과가 없는 장면만 새로 만들고, 이미 만든 그림과 영상은 다시 만들지 않습니다.{' '}
              {held.length > 0 && `그 뒤에도 ${sceneNames(held)}의 작업이 그대로면 받을 수 있는 결과가 남은 것입니다. 그때는 채널의 OWNER가 그 작업을 다시 내야 하고, 이 관리 화면에는 그 버튼이 아직 없습니다. `}
              영상을 직접 연결하거나 대본을 고치면 새 제작이 되어, 앱이 만든 것을 쓰지 않습니다.
            </p>
          ))}
        {jobId && <Link href={`/jobs/view?id=${jobId}`} className={button}>합성 작업 보기</Link>}
        {review && !accepted && review.problems.length > 0 && <Problems content={content} review={review} unvoiced={voices.some(({ audio }) => !audio)} researchHref={researchHref} />}
        {review && !accepted && !behind && generated.length > 0 && review.problems.length === 0 && (continues(review) ? (
          <p>
            앱이 만드는 장면은 시험용 영상이라, 완성본을 공개할 수 없고 2차 확인에서 승인할 수 없습니다. 공개할 영상은 직접 연결해야 합니다.{' '}
            <Link href={`/scene-videos?id=${contentId}`} className={openFile}>장면 영상 만들기</Link>
          </p>
        ) : (
          <div className="flex flex-col items-start gap-2 rounded-lg border border-line p-4">
            <h3 className="font-semibold">접수하면 앱이 장면 {generated.length}개의 그림과 영상을 만듭니다 {mark(GENERATED)}</h3>
            <SceneLinks scenes={generated} />
            <ul className="list-disc space-y-1 pl-5">
              <li>그 장면의 이미지 프롬프트로 그림을 만들고, 그 그림과 영상 프롬프트로 영상을 만듭니다. 위의 장면에서 프롬프트를 확인하세요.</li>
              <li>공급사가 실패로 끝내면 한 제작에서 장면마다 한 번만 스스로 다시 만듭니다.</li>
              <li>만든 그림과 영상은 접수하기 전에 볼 수 없습니다. 완성본을 2차 확인에서 봅니다.</li>
              <li>지금은 시험용 공급사만 씁니다. 시험용 영상이 든 완성본은 공개할 수 없어 2차 확인에서 승인할 수 없습니다.</li>
            </ul>
            <p>공개할 영상은 그 장면에 직접 연결해야 합니다.</p>
            <Link href={`/scene-videos?id=${contentId}`} className={button}>장면 영상 만들기</Link>
          </div>
        ))}
        {review && !accepted && !behind && (
          <>
            {readOnly && (
              <p role="status">
                {channel.loading ? '채널 상태를 확인하고 있습니다.' : archived || channel.archived
                  ? `보관한 ${channel.archived ? '채널' : '콘텐츠'}입니다. 복원하기 전에는 승인할 수 없습니다.` : '채널 상태를 확인할 수 없어 승인할 수 없습니다.'}
              </p>
            )}
            {forbidden && (
              <p>
                1차 확인은 근거와 대본을 모두 승인할 수 있는 REVIEWER 이상만 접수할 수 있습니다. 채널 관리자에게 권한을 요청하고, 권한을 받은 뒤 이 화면을
                새로 여세요.
              </p>
            )}
            {(relisten || (listen && !readOnly && !forbidden)) && <Unheard unheard={unheard} clips={clips} relisten={relisten} />}
            {unplayable.length > 0 && (
              <p>
                재생하지 못한 영상이 있어 승인할 수 없습니다. 다시 열거나, 다른 방법으로 확인했다고 그 장면에 표시하세요. <SceneLinks scenes={unplayable} />
              </p>
            )}
            {moved && !doubt && (
              <div className="flex flex-col gap-2">
                {unwatched.length > 0 && (
                  <p id="unwatched">바뀐 영상을 재생해야 확인했다고 표시할 수 있습니다. <SceneLinks scenes={unwatched} /></p>
                )}
                <label className="flex min-h-11 items-center gap-3">
                  <input
                    type="checkbox"
                    className="size-5 shrink-0"
                    checked={false}
                    disabled={unwatched.length > 0 || relisten}
                    aria-describedby={[unwatched.length > 0 && 'unwatched', relisten && 'unheard'].filter(Boolean).join(' ') || undefined}
                    onChange={() => {
                      setSeen(now);
                      setUnsent(null);
                      setRefused(null);
                    }}
                  />
                  바뀐 내용을 모두 확인했습니다. 표시해야 승인할 수 있습니다.
                </label>
              </div>
            )}
          </>
        )}
        {/* 막히면 없앤다. 감추기만 하면 풀릴 때 확인 단계가 저절로 다시 열린다. 보내는 동안 없애면 다시 생긴 것이 한 번 더 보낼 수 있다 */}
        {review && (ready || sending) && (
          <ConfirmedAction
            key={round}
            label="1차 확인 승인하고 제작 시작"
            target={id}
            alwaysRead
            readTarget={readTarget}
            send={send}
            onOpen={() => {
              setUnsent(null);
              jobAtOpen.current = lastJob;
            }}
            onSuccess={() => undefined}
            onError={onError}
            hint={({ outcomeUnknown, status }) => (
              <>
                {outcomeUnknown && <p>자동으로 다시 보내지 않습니다. 같은 내용으로 다시 누르면 같은 요청으로 보내, 앞의 승인이 접수됐으면 그 결과를 받습니다.</p>}
                {status === 404 && <p>이번 요청으로 저장된 것은 없습니다. 이 화면이 그대로 보이면 서버를 새 버전으로 바꾸는 중일 수 있습니다. 잠시 뒤 다시 누르세요.</p>}
              </>
            )}
          >
            <Confirmation review={review} read={read} />
          </ConfirmedAction>
        )}
      </section>
    </div>
  );
}

type PartProps = { title: string; approvalId: string | null | undefined; changed: ReactNode; children: ReactNode };

function Part({ title, approvalId, changed, children }: PartProps) {
  return (
    <section aria-label={title} className={section}>
      <div className="flex flex-wrap items-center gap-2">
        <h2 className={sectionHeading}>{title}</h2>
        {approvalId !== undefined && <span className={badge}>{approvalId ? '이미 승인됨' : '이번에 함께 승인'}</span>}
        {changed}
      </div>
      {children}
    </section>
  );
}

/** 접수하면서 대본도 승인하는 사람에게 앞의 결정을 보인다. 보인 것의 ID 를 접수와 함께 보낸다. */
function LastDecision({ last, hash }: { last: ScriptDecision | null | undefined; hash: string }) {
  if (!last) return <p className="text-sm text-muted">이 버전에는 아직 승인이나 반려가 없습니다.</p>;
  const rejected = last.decision === 'REJECT';
  const name = rejected ? '반려' : '승인';
  return (
    <>
      <p>
        이 버전은 {localTime(last.decidedAt)}에 {name}됐습니다.{' '}
        {!rejected ? '그 승인은 지금 쓸 수 없어 이번에 다시 승인합니다.'
          : `그 뒤 ${last.subjectHash === hash ? '고치지 않고 다시 검수를 요청했습니다.' : '다시 검수를 요청했고, 글은 그대로지만 주장 연결이나 근거 승인이 바뀌었습니다.'}${last.notes ? ' 메모를 확인하세요.' : ''}`}
      </p>
      {(rejected || last.notes) && <p className="whitespace-pre-wrap">{name} 메모: {last.notes ?? '없음'}</p>}
    </>
  );
}

/** 들을 줄이 많을 수 있어 먼저 들을 줄 하나로만 잇는다. */
function Unheard({ unheard, clips, relisten }: { unheard: Voice[]; clips: Clips; relisten: boolean }) {
  const broken = unheard.filter(({ key }) => clips[key]?.broken);
  const first = broken[0] ?? unheard[0]!;
  return (
    <p id="unheard">
      앱 음성을 모두 끝까지 들어야 {relisten ? '바뀐 내용을 확인했다고 표시할' : '승인할'} 수 있습니다.{' '}
      {broken.length > 0 ? `재생하지 못한 줄이 ${broken.length}개입니다. 다시 열어 들으세요.` : `남은 줄이 ${unheard.length}개입니다.`}{' '}
      <a href={`#line-${first.lineNo}`} className={openFile}>{first.name}</a>
    </p>
  );
}

const SceneLinks = ({ scenes }: { scenes: FirstReview['scenes'] }) => (
  <span className="flex flex-wrap gap-x-4">
    {scenes.map(({ sceneNo }) => <a key={sceneNo} href={`#scene-${sceneNo}`} className={openFile}>장면 {sceneNo}</a>)}
  </span>
);

const namesOf = ({ topic, evidence, script, production }: FirstReview, approved: boolean) =>
  Object.entries({ 주제: topic, 근거: evidence, 대본: script, 제작: production })
    .filter(([, { approvalId }]) => (approvalId !== null) === approved).map(([name]) => name).join(', ');

function Confirmation({ review, read }: { review: FirstReview; read: Read }) {
  const { script, productionSettingsVersion, voiceSource, captionPresetId, scenes, currentProduction } = review;
  const generated = generatedOf(review);
  const again = generated.length > 0 && continues(review);
  // 완성본이 있는 제작을 이어 쓰지 않으면 서버가 제작의 승인만 새로 적는다
  const renewed = standingOf(read) === 'RETURNED' && currentProduction!.finished ? '제작을 다시 승인하고 완성본을 새로 만듭니다' : '없음';
  return (
    <>
      {generated.length > 0 && (
        <p>
          장면 {scenes.length}개 가운데 {generated.length}개({sceneNames(generated)})는 앱이 시험용 공급사로 그림과 영상을 만듭니다.
          {again && ' 이미 만든 것은 다시 만들지 않습니다.'} 장면을 모두 만든 뒤에 합성을 시작합니다.
        </p>
      )}
      <p>{generated.length === 0 && '위의 내용으로 완성본 합성을 시작합니다. '}장면 {scenes.length}개의 영상을 이어 붙입니다.{voiceSource === 'APP_SPEECH' && ' 영상의 소리 대신 위에서 들은 앱 음성을 씁니다.'}</p>
      <Facts facts={[['이번에 승인', namesOf(review, false) || renewed], ['이미 승인됨', namesOf(review, true)]]} />
      <ul className="list-disc space-y-1 pl-5 text-sm">
        {script.approvalId === null && (
          <li>
            대본에 제작 설정 버전 {productionSettingsVersion}번(음성 방식 {VOICES[voiceSource] ?? voiceSource}, 자막 모양 {captionPresetId})이 고정됩니다.
            나중에 바꾼 제작 설정은 이 승인에 적용되지 않습니다.
          </li>
        )}
        {currentProduction && (
          <li>
            {again ? '앞의 합성 작업은 취소되고 새 합성 작업이 생깁니다. 만들고 있는 장면의 작업은 그대로 이어집니다. 서버가 새로 만들 것이 없다고 보면 지금 제작을 그대로 둡니다.'
              : '끝나지 않은 앞의 작업이 있으면 취소되고 새 합성 작업이 생깁니다.'}
          </li>
        )}
        <li>완성본은 2차 확인을 따로 받습니다. 이 승인으로 올리거나 공개하지 않습니다.</li>
      </ul>
    </>
  );
}

/** 확인할 대상을 받지 못한 까닭. 상태의 거절은 콘텐츠의 상태로 말한다. */
function NotReviewable({ content: { contentId, state, currentRevision }, error, researchHref }: { content: Content; error: ApiError; researchHref: string }) {
  const { name } = STATES[state] ?? { name: state };
  const before = ['DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY'].includes(state);
  return (
    <div role="alert" className={alertBox}>
      <p className="font-semibold">지금은 1차 확인을 할 수 없습니다.</p>
      {error.code === 'APPROVAL_STALE' ? (
        <>
          <p>
            유효한 근거 승인이 없습니다. 아직 승인하지 않았거나, 새 조사 회차가 생겼거나, 사실 주장의 검토 기한이 지났거나, 검토한 원문이 바뀌었을 수 있습니다.
            근거를 먼저 승인하세요.
          </p>
          <Link href={researchHref} className={button}>근거 승인하러 가기</Link>
        </>
      ) : error.code !== 'CONTENT_STATE_CONFLICT' ? <p>{error.message}</p>
        : !currentRevision ? <p>아직 대본이 없습니다.</p>
        : before ? (
          <>
            <p>콘텐츠가 ‘{name}’ 상태라 대본이 검수를 기다리지 않습니다. 대본을 다 썼으면 콘텐츠 화면의 대본 아래에서 검수를 요청하세요.</p>
            <Link href={`/contents/view?id=${contentId}`} className={button}>콘텐츠 화면에서 대본 검수 요청하기</Link>
          </>
        )
        : FIRST_REVIEW.includes(state) ? <p>읽는 사이 콘텐츠의 상태가 바뀌었습니다. 다시 읽으세요.</p>
        : ['BLOCKED', 'CANCELLED', 'CORRECTION_REQUIRED'].includes(state) ? <p>콘텐츠가 ‘{name}’ 상태입니다.</p>
        : <p>콘텐츠가 ‘{name}’ 상태입니다. 최종 승인을 지나 1차 확인을 다시 할 수 없습니다.</p>}
    </div>
  );
}

type ProblemsProps = { content: Content; review: FirstReview; unvoiced: boolean; researchHref: string };

/** 이유의 글은 서버가 준 그대로다. 문장을 읽어 가르지 않고, 있을 수 있는 이유의 할 일을 함께 둔다. */
function Problems({ content: { contentId, channelId }, review, unvoiced, researchHref }: ProblemsProps) {
  const { problems, voiceSource, script, narrationTrackId } = review;
  const whole = problems.some(({ sceneNo }) => sceneNo === null);
  const inScenes = problems.some(({ sceneNo }) => sceneNo !== null);
  const unplanned = voiceSource === 'APP_SPEECH' && narrationTrackId === null;
  return (
    <div className={alertBox}>
      <p className="font-semibold text-danger">지금은 승인할 수 없습니다. 이유 {problems.length}개</p>
      <ul className="w-full divide-y divide-line">
        {problems.map(({ sceneNo, reason }, index) => (
          <li key={index} className="py-2">
            {sceneNo === null ? <span className="font-medium">제작 전체</span> : <a href={`#scene-${sceneNo}`} className={openFile}>장면 {sceneNo}</a>}
            <p>{reason}</p>
          </li>
        ))}
      </ul>
      {/* 음성을 만든 적이 없으면 제작 전체의 이유로 온다 */}
      {((unplanned && whole) || unvoiced) && (
        <>
          {!script.approvalId && (
            <>
              <p>앱 음성은 승인한 대본으로 만듭니다. 콘텐츠 화면에서 대본을 먼저 승인하세요.</p>
              <Link href={`/contents/view?id=${contentId}`} className={button}>콘텐츠 화면에서 대본 승인하기</Link>
            </>
          )}
          <p>
            앱 음성을 만드는 화면은 아직 없습니다. 장면 영상의 목소리를 쓰려면 제작 설정에서 ‘{VOICES.SCENE_VIDEO}’로 바꾸세요.
            {script.approvalId && ' 이미 승인한 대본에는 앞의 설정이 고정돼 있어, 바꾼 뒤 콘텐츠 화면에서 대본을 다시 승인해야 합니다.'}
          </p>
          <SettingsLink channelId={channelId} />
        </>
      )}
      {unplanned && inScenes && script.approvalId && (
        <>
          <p>줄의 글이나 읽는 문구가 이유이면 대본이나 발음 사전을 고치세요.</p>
          <Link href={`/channels/pronunciation?id=${channelId}`} target="_blank" rel="noopener" className={button}>발음 사전 열기 (새 창)</Link>
        </>
      )}
      {inScenes && (
        <>
          {blocksOnlyNew(review) && <p>앞의 접수에서 앱이 만들던 장면입니다. 서버가 장면 만들기를 꺼 두었으면, 서버 관리자가 다시 켠 뒤에도 접수할 수 있습니다.</p>}
          <p>영상이 이유이면 장면 영상 만들기에서 연결하{voiceSource === 'APP_SPEECH' ? '세요' : '고 목소리를 확인하세요'}.</p>
          <Link href={`/scene-videos?id=${contentId}`} className={button}>장면 영상 만들기</Link>
        </>
      )}
      {whole && (
        <>
          <p>주제가 이유이면 근거 화면에서 주제를 확인하세요. 보류하거나 반려한 주제를 되돌리는 기능은 아직 없습니다.</p>
          <Link href={researchHref} className={button}>주제와 근거 확인하기</Link>
        </>
      )}
      <p>자막, 장면의 수나 길이가 이유이면 대본을 고쳐야 합니다. 고치면 새 버전이 되어 검수 전으로 돌아가므로, 콘텐츠 화면에서 검수를 다시 요청해야 합니다.</p>
      <a href={`/contents/edit?id=${contentId}`} className={button}>대본 고치기</a>
    </div>
  );
}

type RefusedProps = { error: ApiError; reread: boolean; failed: boolean; review: FirstReview | undefined };

function Refused({ error, reread, failed, review }: RefusedProps) {
  const { status, code, message, traceId, details } = error;
  const next = reread ? '다시 읽은 내용을 확인하세요.' : failed ? '지금 상태는 읽지 못했습니다. 다시 읽은 뒤 확인하세요.' : '지금 상태를 다시 읽고 있습니다.';
  return (
    <ErrorNotice error={code && traceId ? new ApiError(status, { code, message, traceId, details: [] }) : error}>
      <p>이번 승인으로 저장된 것은 없습니다.</p>
      {code === 'APPROVAL_STALE' && <p>확인한 뒤 내용이 바뀌었거나, 보지 못한 대본 결정이 생겼거나, 유효한 근거 승인이 없습니다. {next}</p>}
      {code === 'CONTENT_STATE_CONFLICT' && <p>콘텐츠의 상태가 바뀌었거나, 콘텐츠나 채널을 보관했습니다. {next}</p>}
      {code === 'JOB_STATE_CONFLICT' && (!reread || !review ? <p>제작을 멈췄거나 접수가 꺼져 지금은 접수할 수 없습니다. {next}</p>
        // 접수가 꺼졌으면 위의 안내가 까닭이다
        : review.acceptanceEnabled && <p>관리자가 제작을 멈춰 두어 지금은 접수할 수 없습니다. 관리자가 제작을 다시 시작한 뒤 승인하세요.</p>)}
      {code === 'IDEMPOTENCY_CONFLICT' && <p>같은 요청 번호로 다른 내용을 보낸 기록이 있습니다. 다시 확인하고 누르면 새 요청으로 보냅니다.</p>}
      {status === 422 && (review && review.problems.length > 0 ? <p>아래의 승인할 수 없는 이유를 확인하세요.</p> : (
        <>
          <p>이대로는 완성본을 만들 수 없습니다. {next}</p>
          <ul className="list-disc pl-5">
            {details.map(({ path, reason }) => {
              const sceneNo = /^\/?scenes\/(\d+)$/.exec(path)?.[1];
              return <li key={path}>{sceneNo ? `장면 ${sceneNo}` : path.endsWith('providerAccount') ? '공급사 계정' : '제작 전체'} · {reason}</li>;
            })}
          </ul>
        </>
      ))}
    </ErrorNotice>
  );
}

function Hashes({ review: { topic, evidence, script, production } }: { review: FirstReview }) {
  return (
    <details className="text-sm text-muted">
      <summary className="min-h-11 cursor-pointer content-center underline">승인이 묶이는 해시 4개</summary>
      <Facts facts={Object.entries({ 주제: topic, 근거: evidence, 대본: script, 제작: production }).map(([name, { subjectHash }]) => (
        [name, <code key={name} className="break-all">{subjectHash}</code>]))} />
    </details>
  );
}
