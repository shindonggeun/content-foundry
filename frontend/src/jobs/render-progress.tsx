import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useEffectEvent, useState } from 'react';
import { blockReason, denied, getJob, type Job } from '@/api/jobs';
import { localTime } from '@/components/file-parts';
import { Meta } from '@/components/meta';
import { button } from '@/components/styles';
import { FINAL_APPROVED, STATES } from '@/contents/states';
import { useSession } from '@/session/auth-gate';
import { acceptedOf, continues, isEnded, isMade, lastJobOf, MOVING, needsClip, sceneNames, scenesOf, standingOf, type Read } from './first-review-data';
import { statuses } from './progress';

/** REVIEW 는 승인할 수 없는 이유를 먼저 보는 것이고, SCENE 과 FILE 은 장면 영상을 바꿔야 하는 것이다. ask 는 재시도하기 전에 관리자가 볼 것이다. */
type Reason = { why: string; todo: 'REACCEPT' | 'REVIEW' | 'REPORT' | 'SCENE' | 'FILE' | 'RETRY'; ask?: string };

/** 합성 작업의 오류 코드. 뜻은 서버의 FinalRenderHandler, VideoRenders, ProductionStop 과 작업의 공통 코드에서 왔다. */
export const RENDER_REASONS: Record<string, Reason> = {
  APPROVAL_STALE: {
    why: '접수할 때의 대본 승인이 유효하지 않습니다. 대본을 새로 저장했거나 승인을 바꿨을 때, 또는 새 조사 회차나 원문 변경, 지난 검토 기한으로 근거의 승인이 무효가 됐을 때 그렇습니다.',
    todo: 'REACCEPT',
  },
  PRODUCTION_SUPERSEDED: {
    why: '새로 접수한 것이 있거나, 접수한 뒤 주제, 근거, 제작의 승인이나 장면 영상이 바뀌어 이 제작을 더 만들지 않습니다.', todo: 'REACCEPT',
  },
  RENDER_PRODUCTION_INVALID: { why: '작업이 가리키는 제작을 찾지 못했습니다. 앱의 결함일 수 있습니다.', todo: 'REPORT' },
  TIMELINE_REJECTED: { why: '대본과 연결한 장면 영상으로 완성본의 배치를 만들 수 없습니다.', todo: 'REVIEW' },
  RENDER_INPUT_REJECTED: {
    why: '장면 영상이나 자막이 조건에 맞지 않아 합성하기 전에 거절됐습니다. 영상이 장면보다 짧거나, 목소리가 없거나 잘리거나, 자막이 넘칠 때 그렇습니다. 앱의 결함일 수도 있습니다.',
    todo: 'SCENE',
  },
  RENDER_CHECK_FAILED: {
    why: '만든 영상이 검사를 통과하지 못해 저장하지 않았습니다. 소리가 없거나 너무 크거나, 검은 화면이 길거나, 자막이 넘칠 때 그렇습니다. 앱의 결함일 수도 있습니다.',
    todo: 'SCENE',
  },
  RENDER_INPUT_CORRUPTED: { why: '저장소의 장면 영상이 없어졌거나 저장할 때와 다릅니다.', todo: 'FILE' },
  RENDER_TIMEOUT: { why: '합성이 제한 시간 안에 끝나지 않았습니다.', todo: 'RETRY', ask: '합성하는 서버의 부하를' },
  RENDER_MEMORY_EXCEEDED: { why: '합성이 메모리 한도를 넘었습니다.', todo: 'RETRY', ask: '합성하는 서버의 메모리를' },
  RENDER_DISK_FULL: { why: '합성하는 서버의 디스크 공간이 모자라거나 작업 폴더에 쓰지 못했습니다.', todo: 'RETRY', ask: '합성하는 서버의 디스크를' },
  RENDER_STORAGE_UNAVAILABLE: { why: '파일 저장소에서 읽거나 저장하지 못했습니다.', todo: 'RETRY', ask: '파일 저장소를' },
  RENDER_DATABASE_UNAVAILABLE: { why: '데이터베이스에서 장면 영상의 기록을 읽지 못했습니다.', todo: 'RETRY' },
  RENDER_NOT_SAVED: { why: '만든 영상을 저장소에 올렸지만 완성본으로 적지 못했습니다. 다시 실행하면 올린 영상을 씁니다.', todo: 'RETRY' },
  RENDER_STORED_BY_ANOTHER_RUN: { why: '다른 실행과 저장이 겹쳐 완성본을 저장하지 못했습니다.', todo: 'RETRY' },
  RENDER_FAILED: { why: '합성이 끝까지 되지 않았습니다. 자세한 이유는 작업에 남지 않습니다.', todo: 'RETRY', ask: 'worker의 로그를' },
  UNCLASSIFIED_ERROR: { why: '서버가 분류하지 못한 오류로 멈췄습니다.', todo: 'RETRY', ask: 'worker의 로그를' },
  LEASE_EXPIRED: { why: 'worker가 도중에 멈췄거나 연결이 끊겨 결과를 적지 못했습니다.', todo: 'RETRY', ask: 'worker가 떠 있는지와 로그를' },
};

/** 자동 제작을 정지해 시작하지 않은 작업의 코드. 오류가 아니다. */
export const HELD = 'PRODUCTION_HELD';

/** 작업이 지금 내용의 것인지. 지금 제작의 값은 그 제작의 마지막 작업에만 쓴다. 1차 확인을 읽을 수 없으면 유효한지 단정하지 않는다. */
function fitOf(job: Job, read: Read | null) {
  if (!read) return 'UNKNOWN';
  const last = lastJobOf(read);
  if (last && last !== job.jobId) return 'NEWER';
  // 제작은 대본의 버전에 묶여, 새 버전이 되면 1차 확인을 읽을 수 없어도 앞의 제작을 쓸 수 없다
  if (read.content.currentRevision?.revisionId !== job.revisionId) return 'STALE';
  return standingOf(read) ?? 'UNKNOWN';
}

type Props = {
  job: Job;
  /** 1차 확인에서 읽은 것. undefined 면 읽는 중이고 null 이면 읽지 못했다. */
  read: Read | null | undefined;
  /** 작업의 지금 상태를 읽지 못했다. */
  stale: boolean;
  /** 채널이나 콘텐츠를 보관했다. */
  archived?: boolean;
  onJobPage?: boolean;
};

/** 합성 작업의 상태, 멈춘 이유와 할 일. 완성됐는지는 작업의 상태보다 제작에 완성본이 있는지로 말한다. */
export function RenderProgress(props: Props) {
  const { job, read, stale, onJobPage = false } = props;
  const { status, lastErrorCode, attempts, contentId } = job;
  const fit = read === undefined ? null : fitOf(job, read);
  // 끝난 작업은 콘텐츠를 읽기 전에 완성본이 있는지, 지난 제작인지 단정하지 않는다
  const loading = read === undefined && !MOVING.includes(status);
  const current = read?.target?.review.currentProduction;
  const made = !loading && (status === 'SUCCEEDED' || (current?.jobId === job.jobId && current.finished));
  const attempt = attempts.at(-1);
  const waitsAgain = status === 'READY' && attempt !== undefined;
  // 실행 중이거나 취소된 작업의 코드는 앞 시도의 것이다
  const code = !made && lastErrorCode !== HELD && (['FAILED', 'BLOCKED', 'RETRY_WAIT'].includes(status) || waitsAgain) ? lastErrorCode : null;
  const { title, lines, scenes } = explain(props, fit, made, loading);
  const watchable = made && isLatest(job, read);
  // 1차 확인 화면은 같은 안내를 승인 자리에 보인다
  const closed = onJobPage && isOff(read) && fit !== 'NEWER' && !acceptedOf(read!);
  const name = statuses[status] ?? status;
  return (
    <div className="flex flex-col items-start gap-2 rounded-lg border border-line p-4 wrap-anywhere">
      {stale && <p className="text-danger">작업의 지금 상태를 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.</p>}
      {/* 상태가 바뀔 때만 글이 바뀌어 한 번만 낭독된다 */}
      <p role="status" className="font-semibold">
        {title ?? (made ? (fit === 'NEWER' ? '앞 제작의 완성본이 있습니다' : '완성본이 있습니다') : `합성 작업 · ${loading ? '결과 확인 중' : name}`)}
      </p>
      <Meta items={[
        (title || made) && !onJobPage && status !== 'SUCCEEDED' && fit !== 'FINISHED' && `작업 상태 ${name}`,
        `접수 ${localTime(job.createdAt)}`,
        status === 'RUNNING' && attempt && `${attempt.attemptNo}번째 시도`,
        status === 'RUNNING' && attempt && `시작 ${localTime(attempt.startedAt)}`,
        waitsAgain && `다시 기다리기 시작 ${localTime(job.updatedAt)}`,
        code && `오류 코드 ${code}`,
        // 관리자가 로그에서 찾을 때 쓴다. 작업 화면은 따로 보인다
        !onJobPage && !made && !MOVING.includes(status) && `작업 ID ${job.jobId}`,
      ]} />
      {lines.map((line) => line && <p key={line}>{line}</p>)}
      {closed && <p>이 환경은 지금 접수를 받지 않아 다시 접수할 수 없습니다. 서버 관리자가 켠 뒤에 할 수 있습니다.</p>}
      {watchable && <Link href={`/contents/final-review?id=${contentId}`} className={button}>2차 확인 열기</Link>}
      {scenes && <Link href={`/scene-videos?id=${contentId}`} className={button}>장면 영상 만들기</Link>}
      {fit === 'NEWER' && <Link href={`/jobs/view?id=${lastJobOf(read!)}`} className={button}>새 합성 작업 보기</Link>}
      {onJobPage && contentId && <Link href={`/contents/first-review?id=${contentId}#approval`} className={button}>1차 확인 열기</Link>}
    </div>
  );
}

const REVOICED = '접수한 뒤 앱 음성이나 발음 사전이 바뀌어, 지금 확인할 음성은 앞의 제작과 다릅니다.';

/** 이 환경이 접수를 받지 않는다. 읽지 못했으면 모르므로 false 다. */
const isOff = (read: Read | null | undefined) => read?.target?.review.acceptanceEnabled === false;

/** 지금 제작의 작업인지. 2차 확인 화면은 지금 제작의 완성본만 보인다. */
const isLatest = (job: Job, read: Read | null | undefined): read is Read =>
  !!read && lastJobOf(read) === job.jobId && read.content.currentRevision?.revisionId === job.revisionId;

type Explained = { title?: string; lines: (string | false)[]; scenes?: boolean };

function explain({ job, read, archived, onJobPage }: Props, fit: ReturnType<typeof fitOf> | null, made: boolean, loading: boolean): Explained {
  const { status, lastErrorCode, nextRunAt } = job;
  const moving = MOVING.includes(status);
  const stopped = status === 'FAILED' || status === 'BLOCKED';
  const reason = lastErrorCode !== null && Object.hasOwn(RENDER_REASONS, lastErrorCode) ? RENDER_REASONS[lastErrorCode]! : null;
  const why = reason?.why ?? (lastErrorCode === null ? '멈춘 이유가 적혀 있지 않습니다.' : `이 화면이 모르는 이유입니다: ${lastErrorCode}`);
  if (loading) return { lines: [stopped && why, '완성본이 있는지와 지금 할 일을 확인하고 있습니다.'] };

  const here = onJobPage ? '1차 확인에서' : '이 화면에서';
  const retryBlock = job.actions?.retry?.reasonCode;
  const shut = (archived || !!read?.content.archivedAt || retryBlock === 'TARGET_ARCHIVED') && '보관한 채널이나 콘텐츠입니다. 다시 시작하려면 먼저 복원하세요.';
  const off = isOff(read);
  const review = read?.target?.review;
  const scenes = (review?.currentProduction && scenesOf(review.currentProduction)) ?? [];
  const clipless = review && continues(review) ? scenes.filter(needsClip) : [];
  /** 바로 접수할 수 없으면 먼저 할 일을 말한다. 접수가 꺼진 것은 따로 알리므로 비운다. */
  const again = (when = '') => shut ||
    (!read ? '1차 확인에서 지금 상태를 먼저 확인하세요.'
      : read.refusal?.code === 'APPROVAL_STALE' ? '유효한 근거 승인이 없어 지금은 접수할 수 없습니다. 근거부터 다시 승인하세요.'
      : !review || review.problems.length > 0 ? `지금은 접수할 수 없습니다. ${here} 막힌 이유를 보고 먼저 해결하세요.`
      : off ? ''
      : clipless.length > 0 ? `그대로 다시 접수하면 ${sceneNames(clipless)}의 만든 파일을 쓸 수 없어 거절됩니다. 먼저 그 장면에 영상을 직접 연결하세요.` : `${when}${here} 지금 내용을 확인하고 다시 접수하세요.`);

  if (fit === 'NEWER') {
    return { lines: [
      stopped && why,
      made && '이 작업의 완성본은 앞 제작의 것이고, 지금 제작의 것이 아닙니다.',
      `이 작업 뒤에 새로 접수한 합성 작업이 있습니다.${status === 'FAILED' ? ' 이 작업은 재시도해도 완성본을 새로 만들지 않고 물러납니다.' : ''}`,
    ] };
  }
  const replaced = fit === 'STALE' || fit === 'RETURNED';
  if (replaced && (made || moving)) {
    // 완성본이 없으면 다시 접수할 때 같은 제작을 잇는다. 앞의 합성 작업만 쓰지 않는다
    return { title: fit === 'STALE' || made ? '앞의 제작을 쓸 수 없습니다' : '앞의 합성 작업을 쓸 수 없습니다', lines: [
      fit === 'STALE' ? '접수한 뒤 내용이나 승인이 바뀌어 앞의 제작은 쓸 수 없습니다.'
        : `접수한 뒤 콘텐츠가 ‘${STATES.ASSETS_PENDING.name}’으로 돌아와 앞의 ${made ? '제작을' : '합성 작업을'} 잇지 않습니다. 장면 영상을 바꿨다가 되돌렸${made ? '거나 완성본을 반려했' : ''}을 때 그렇습니다.`,
      made ? '이미 만든 완성본은 지금 승인에 쓰지 않습니다.' : '지금 작업은 완성본을 저장하지 않습니다. 합성이 끝날 때까지 진행 중으로 보일 수 있습니다.',
      again(),
    ] };
  }
  if (made) {
    const approved = isLatest(job, read) && FINAL_APPROVED.includes(read.content.state);
    return { lines: [
      approved ? '완성본을 승인한 콘텐츠입니다. 승인이 아직 유효한지는 2차 확인에서 보세요.' : `${fit === 'UNKNOWN' ? '지금 내용으로 만든 것인지는 확인하지 못했습니다.' : fit === 'REVOICED' ? `${REVOICED} 이 완성본은 앞에서 확인한 음성으로 만들었습니다.`
        : '완성본이 있고 2차 확인을 기다립니다.'}`,
      !moving && status !== 'SUCCEEDED' && '작업은 완성본을 저장한 뒤에 멈췄습니다. 재시도할 필요가 없습니다.',
      fit === 'REVOICED' && again('지금 음성으로 만들려면 '),
    ] };
  }
  if (moving) {
    const doubt = fit === 'BLOCKED'
      ? `접수한 뒤 승인할 수 없는 이유가 생겼습니다. 이 작업은 완성본을 저장하지 않고 멈출 수 있습니다. ${again()}`
      : fit === 'REVOICED' ? `${REVOICED} 이 작업은 앞에서 확인한 음성으로 완성본을 만듭니다. ${again('지금 음성으로 만들려면 ')}`
      : fit === 'UNKNOWN' && `지금 내용으로 접수한 것인지 확인하지 못했습니다. 아니면 완성본을 저장하지 않고 멈춥니다. ${read?.refusal ? again() : ''}`;
    switch (status) {
      case 'RUNNING': return { lines: [doubt, '완성본을 만들고 있습니다. 얼마나 남았는지는 서버가 알려 주지 않습니다.'] };
      case 'RETRY_WAIT': return { lines: [doubt, ...(lastErrorCode === HELD
        // 정지한 동안은 다음 실행 시각이 지나도 실행하지 않는다
        ? ['자동 제작을 정지해 기다리는 작업입니다. 정지를 풀면 1분쯤 안에 이어서 실행합니다.']
        : [
            `직전 시도가 멈췄습니다. ${why}`,
            `${nextRunAt ? `${localTime(nextRunAt)}에 ` : ''}자동으로 다시 실행합니다.${doubt ? '' : ' 지금 할 일은 없습니다.'} 그 시각이 한참 지나도 그대로면 서버 관리자에게 알려 주세요.`,
          ])] };
      case 'READY': return { lines: [
        doubt, job.attempts.length > 0 && lastErrorCode !== null && lastErrorCode !== HELD && `직전 시도가 멈췄습니다. ${why}`,
        '합성을 맡은 worker가 아직 이 작업을 받지 않았습니다. 다른 작업을 하고 있으면 끝날 때까지 기다립니다.',
        '오래 그대로면 서버 관리자에게 합성을 맡은 worker가 떠 있는지, 제작을 멈춰 두었는지 확인해 달라고 하세요.',
      ] };
      default: {
        const ended = scenes.filter(isEnded);
        const left = scenes.filter((scene) => !isMade(scene));
        if (scenes.length === 0) return { lines: [doubt, '먼저 끝나야 하는 작업을 기다립니다.'] };
        if (ended.length === 0) {
          return { lines: [doubt, left.length > 0 ? `${sceneNames(left)}의 영상 작업이 끝나면 합성을 시작합니다.` : '장면의 작업이 모두 끝나 합성이 시작되기를 기다립니다.'] };
        }
        return { scenes: clipless.length > 0, lines: [
          // 이미 만든 뒤에 취소된 것이면 기다리지 않을 수 있어 단정하지 않는다
          doubt, `${sceneNames(ended)}의 작업이 멈춰 합성을 시작하지 못할 수 있습니다.`, !doubt && again(),
        ] };
      }
    }
  }
  if (!stopped && status !== 'CANCELLED') return { lines: ['합성 작업에서는 쓰지 않는 상태입니다. 서버 관리자에게 작업 ID와 이 상태를 알려 주세요.'] };
  const cause = stopped ? why : '사람이 취소했거나 다시 접수하면서 취소됐습니다.';
  // 작업이 멈췄어도 완성본은 있을 수 있다. 모르면 다시 하라고 재촉하지 않는다
  if (fit === 'UNKNOWN') return { lines: [cause, `이 작업의 완성본이 이미 있는지 확인하지 못했습니다. ${again()}`] };
  if (!stopped) return { lines: [`${cause} 이 작업은 완성본을 만들지 않습니다.`, again('완성본이 필요하면 ')] };
  if (replaced || fit === 'BLOCKED') return { lines: [why, `지금 내용으로는 이 작업을 이어서 할 수 없습니다.${status === 'FAILED' ? ' 재시도하지 마세요.' : ''}`, again()] };
  if (fit === 'REVOICED') return { lines: [why, `${REVOICED}${status === 'FAILED' ? ' 재시도하면 앞에서 확인한 음성으로 만듭니다.' : ''}`, again()] };
  if (shut) return { lines: [why, shut] };
  switch (reason?.todo) {
    case 'REACCEPT': return { lines: [why, again()] };
    case 'REVIEW': return { lines: [
      why, `${here} 막힌 이유가 보이면 ${off ? '해결하세요' : '해결한 뒤 다시 접수하세요'}. 보이지 않으면 서버 관리자에게 작업 ID를 알려 주세요.${
        off ? '' : ' 그대로 다시 접수하면 같은 이유로 멈출 수 있습니다.'}`,
    ] };
    case 'REPORT': return { lines: [why, `서버 관리자에게 작업 ID를 알려 주세요. ${again()}`] };
    case 'SCENE': return { scenes: true, lines: [
      why, '어느 장면이 왜 거절됐는지는 작업에 남지 않고 worker의 로그에만 있습니다. 서버 관리자에게 작업 ID로 찾아 달라고 하세요.',
      `그 장면의 영상을 ${off ? '바꾸세요' : `바꾼 뒤 ${here} 다시 접수하세요`}. 그대로 다시 하면 같은 이유로 멈춥니다.`,
      '자막이 이유이면 대본을 고쳐야 합니다. 고치면 새 버전이 되어 검수 전으로 돌아갑니다. 검수를 다시 요청하고 1차 확인을 다시 받아야 하며, 장면 영상도 다시 연결해야 할 수 있습니다.',
    ] };
    case 'FILE': return { scenes: true, lines: [
      why, '어느 장면인지는 작업에 남지 않습니다. 서버 관리자에게 저장소의 파일을 확인해 달라고 하세요.',
      `그 장면의 영상을 다시 올려 ${off ? '연결하세요' : `연결한 뒤 ${here} 다시 접수하세요`}. 그대로 다시 하면 같은 이유로 멈춥니다.`,
    ] };
    case 'RETRY': {
      const { ask } = reason;
      const block = blockReason(job, 'retry');
      return { lines: [
        why,
        `자동 재시도를 다 썼습니다. ${ask ? `서버 관리자에게 ${ask} 확인해 달라고 한 뒤 ` : '잠시 뒤 '}${
          !block ? `${onJobPage ? '아래에서' : '합성 작업 화면에서'} 재시도하세요.`
            : retryBlock === 'CHANNEL_ACCESS_DENIED' ? 'EDITOR 이상인 사람에게 재시도를 요청하세요. 지금 역할로는 재시도할 수 없습니다.'
            : `다시 확인하세요. 지금은 재시도할 수 없습니다. ${block}`}`,
        !ask && '다시 실패하면 서버 관리자에게 worker의 로그를 확인해 달라고 하세요.',
        `그사이 승인한 내용이 바뀌었으면 재시도해도 멈춥니다.${off ? '' : ` 그때는 ${here} 다시 접수하세요.`}`,
      ] };
    }
    default: return { lines: [why, '무엇을 해야 하는지는 알 수 없습니다. 서버 관리자에게 작업 ID와 오류 코드를 알려 주세요.'] };
  }
}

/**
 * 진행 중인 작업 하나만 다시 읽는다. 1차 확인 전체는 요청이 여러 개라, 작업이 끝나거나 멈췄을 때 refresh 로 한 번 읽는다.
 * 화면이 감춰진 동안이나 끝난 것을 안 뒤에는 묻지 않는다. ended 면 끝났지만 아직 전체를 다시 읽지 못했다. 그동안은 앞의 상태를 보인다.
 */
export function useLiveRender(render: Job | null | undefined, paused: boolean, refresh: () => void) {
  const { user } = useSession();
  const moving = !!render && MOVING.includes(render.status);
  const isLater = (job: Job) => !!render && Date.parse(job.updatedAt) >= Date.parse(render.updatedAt);
  const isEnd = (job: Job | undefined) => !!job && isLater(job) && !MOVING.includes(job.status);
  const { data, error } = useQuery({
    queryKey: ['job', user.userId, render?.jobId],
    queryFn: ({ signal }) => getJob(render!.jobId, signal),
    enabled: ({ state }) => moving && !paused && !denied(state.error),
    gcTime: 0,
    refetchInterval: ({ state }) => (isEnd(state.data) ? false : 5000),
  });
  const latest = moving && data && isLater(data) ? data : null;
  const ended = moving && isEnd(data);
  // 끝난 것을 안 뒤 전체를 읽을 때까지 처음 읽은 상태로 돌아가지 않는다
  const [shown, setShown] = useState<Job | null>(null);
  if (latest && !ended && latest !== shown) setShown(latest);
  const gone = moving && denied(error);
  // 승인을 보내는 동안은 읽지 않는다. 응답을 받으면 화면이 전체를 다시 읽는다
  const reread = useEffectEvent(() => {
    if (!paused) refresh();
  });
  useEffect(() => {
    if (ended || gone) reread();
  }, [ended, gone]);
  return { job: !ended ? latest ?? render : shown?.jobId === render.jobId && isLater(shown) ? shown : render, ended, unread: moving && error !== null };
}
