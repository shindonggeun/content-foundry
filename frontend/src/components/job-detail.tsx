'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState } from 'react';
import { newKey } from '@/api/client';
import { actionLabels, blockReason, denied, getJob, jobActions, submitJob, type Job, type JobAction } from '@/api/jobs';
import { lastJobOf, MOVING, readFirstReview } from '@/jobs/first-review-data';
import { jobName, statuses, useProgress } from '@/jobs/progress';
import { RenderProgress } from '@/jobs/render-progress';
import { SceneProgress, useLiveScenes } from '@/jobs/scene-progress';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { recoverFocus } from './focus';
import { Facts } from './sound-parts';
import { button, heading, row, rows, sectionHeading } from './styles';

export function JobDetail() {
  const id = useSearchParams()?.get('id') ?? '';
  return UUID.test(id) ? <Loaded key={id} id={id} /> : <p>작업 주소를 확인하세요</p>;
}

function actionTarget(job: Job, action: JobAction) {
  return `${job.jobId}/${action}/${job.status}/${job.dispatchGeneration}/${job.updatedAt}`;
}

function Loaded({ id }: { id: string }) {
  const { user } = useSession();
  const [readOnly, setReadOnly] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [notSent, setNotSent] = useState(false);
  const [before, setBefore] = useState<Job>();
  const keys = useRef<Partial<Record<JobAction, { target: string; value: string }>>>({});
  const { data: job, error, refetch } = useQuery({
    queryKey: ['job', user.userId, id],
    queryFn: ({ signal }) => getJob(id, signal),
    enabled: (query) => !blocked && !denied(query.state.error),
    gcTime: 0,
    // 채널 작업은 진행 스트림이 없다. 콘텐츠 작업도 연결 장애 동안 조회로 복구한다.
    refetchInterval: 3000,
  });
  const hidden = blocked || denied(error);
  const snapshot = useProgress(hidden ? null : job?.contentId ?? null, refetch, setBlocked);
  if (hidden) return <p role="alert">작업을 볼 수 없습니다</p>;
  if (!job) return error ? <ErrorNotice error={error} /> : <p role="status">작업을 불러오는 중입니다</p>;

  const { status, attempts, lastErrorCode, nextRunAt, contentId, dispatchGeneration } = job;
  return (
    <>
      <h1 className={heading + ' break-words'}>{jobName(job)}</h1>
      {error && <ErrorNotice error={error} />}
      <Facts facts={[
        ['상태', statuses[status]], ['접수', localTime(job.createdAt)], ['마지막 변경', localTime(job.updatedAt)],
        ['실행 명령', dispatchGeneration], ['작업 ID', id],
      ]} />
      {job.type === 'RENDER_FINAL' && contentId ? <Render job={job} contentId={contentId} stale={error !== null} version={snapshot?.version} /> : (
        <>
          {lastErrorCode && lastErrorCode !== 'PRODUCTION_HELD' && <p className="break-all text-danger">오류 · {lastErrorCode}</p>}
          {lastErrorCode === 'APPROVAL_STALE' && <p>승인이 유효하지 않습니다. 현재 대본을 다시 검수하세요.</p>}
          {nextRunAt && (lastErrorCode === 'PRODUCTION_HELD'
            // 정지한 동안은 이 시각이 지나도 실행하지 않는다
            ? <p>자동 제작을 정지해 기다리는 작업입니다. 정지를 풀면 1분쯤 안에 이어서 실행합니다.</p>
            : <p>자동 재시도 예정 · {localTime(nextRunAt)}</p>)}
        </>
      )}
      {notSent && <p role="alert">실행 조건을 다시 확인하지 못했거나 조건이 바뀌어 요청을 보내지 않았습니다.</p>}
      {before && <p role="alert">요청 당시 {statuses[before.status]} (명령 {before.dispatchGeneration}) → 현재 {statuses[status]} (명령 {dispatchGeneration})</p>}
      {jobActions.map(action => {
        const reason = blockReason(job, action);
        const label = actionLabels[action];
        if (reason) return <p key={action} className="text-sm text-muted">{label} 불가 · {reason}</p>;
        const target = actionTarget(job, action);
        return <ConfirmedAction
          key={action}
          label={'작업 ' + label}
          target={target}
          available={!readOnly && !error}
          send={async (token) => {
            // 확인창을 열거나 재인증한 뒤 권한·보관 상태만 바뀌어도 이전 확인으로 보내지 않는다.
            setNotSent(false);
            const latest = await refetch({ throwOnError: true }).catch(() => null);
            const current = latest?.data;
            if (!current || blockReason(current, action) || actionTarget(current, action) !== target) return null;
            const previous = keys.current[action];
            const key = previous?.target === target ? previous : { target, value: newKey() };
            keys.current[action] = key;
            return submitJob(`jobs/${id}/${action}`, token, key.value);
          }}
          onSuccess={(result) => {
            if (!result) return setNotSent(true);
            setBefore(undefined);
            void refetch();
          }}
          onError={(reason) => {
            if (reason.code === 'CHANNEL_ACCESS_DENIED') setReadOnly(true);
            else if (denied(reason)) return setBlocked(true);
            if (reason.status === 409) setBefore(job);
            if (!reason.outcomeUnknown) delete keys.current[action];
            void refetch().finally(() => setReadOnly(false));
          }}
        >
          <p>{action === 'retry' ? '실패한 작업을 다시 실행합니다.' : '진행 중인 결과는 버립니다. 이미 보낸 외부 요청은 취소되지 않을 수 있습니다.'}</p>
        </ConfirmedAction>;
      })}
      <h2 className={sectionHeading}>시도 이력 · {attempts.length}회</h2>
      <ol className={rows}>
        {attempts.map((attempt) => (
          <li key={attempt.attemptNo} className={row + ' break-all'}>
            <strong>{attempt.attemptNo}차 · {attempt.outcome ?? '실행 중'}</strong>
            <p>{localTime(attempt.startedAt)} ~ {attempt.endedAt && localTime(attempt.endedAt)}</p>
            {attempt.errorCode && <p className="text-danger">{attempt.errorCode}</p>}
          </li>
        ))}
      </ol>
      {job.type === 'SCENE_ASSET' && <Link href={`/contents/first-review?id=${contentId}#approval`} className={button}>1차 확인에서 장면의 진행 보기</Link>}
      {contentId && <Link href={`/contents/view?id=${contentId}`} className={button}>콘텐츠와 대본 검수</Link>}
      <Link href={`/channels/jobs?id=${job.channelId}`} className={button}>이 채널의 작업</Link>
    </>
  );
}

/** 완성본이 있는지, 뒤에 새 작업이 있는지는 작업의 응답에 없다. 여러 번 묻지 않게 작업의 상태나 콘텐츠의 버전이 바뀔 때만 읽는다. */
function Render({ job, contentId, stale, version }: { job: Job; contentId: string; stale: boolean; version: number | undefined }) {
  const { user } = useSession();
  const root = useRef<HTMLDivElement>(null);
  const { data, dataUpdatedAt, error, isPending, isPlaceholderData, refetch } = useQuery({
    queryKey: ['render-fit', user.userId, job.jobId, job.status, job.dispatchGeneration],
    queryFn: ({ signal }) => readFirstReview(contentId, signal),
    enabled: ({ state }) => !denied(state.error),
    gcTime: 0,
    placeholderData: (last) => last,
  });
  const behind = !!data && !isPlaceholderData && version !== undefined && version > data.content.version;
  useEffect(() => {
    if (behind) void refetch();
  }, [behind, version, refetch]);
  // 진행 중에는 앞에서 읽은 것을 두어 할 일이 사라졌다 나타나지 않게 한다. 끝났으면 앞의 것으로 말하지 않는다
  const reading = isPending || (isPlaceholderData && !MOVING.includes(job.status));
  const latest = !reading && !!data && lastJobOf(data) === job.jobId;
  const { read, unread } = useLiveScenes(reading ? undefined : data ?? null, dataUpdatedAt, !latest, () => void refetch());
  const failed = latest && error;
  return (
    <div ref={root} tabIndex={-1} className="flex flex-col gap-5">
      {failed && (
        <ErrorNotice error={failed}>
          <p>1차 확인의 내용을 다시 읽지 못했습니다. 아래는 앞에서 읽은 상태입니다.</p>
          <button type="button" className={button}
            onClick={() => void refetch().then((result) => !result.error && recoverFocus(root.current, root.current, { preventScroll: true }))}>
            다시 읽기
          </button>
        </ErrorNotice>
      )}
      <RenderProgress job={job} read={read} stale={stale || (unread && !failed)} onJobPage />
      {latest && <SceneProgress read={read!} />}
    </div>
  );
}
