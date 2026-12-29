'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useRef, useState } from 'react';
import { newKey } from '@/api/client';
import { denied, getJob, submitJob, type Job } from '@/api/jobs';
import { jobName, statuses, useProgress } from '@/jobs/progress';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { Facts } from './sound-parts';
import { button, heading, row, rows, sectionHeading } from './styles';

export function JobDetail() {
  const id = useSearchParams()?.get('id') ?? '';
  return UUID.test(id) ? <Loaded key={id} id={id} /> : <p>작업 주소를 확인하세요</p>;
}

function Loaded({ id }: { id: string }) {
  const { user } = useSession();
  const [readOnly, setReadOnly] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const [before, setBefore] = useState<Job>();
  const key = useRef<{ target: string; value: string } | null>(null);
  const { data: job, error, refetch } = useQuery({
    queryKey: ['job', user.userId, id],
    queryFn: ({ signal }) => getJob(id, signal),
    enabled: (query) => !blocked && !denied(query.state.error),
    gcTime: 0,
    // 채널 작업은 진행 스트림이 없다. 콘텐츠 작업도 연결 장애 동안 조회로 복구한다.
    refetchInterval: 3000,
  });
  const hidden = blocked || denied(error);
  useProgress(hidden ? null : job?.contentId ?? null, refetch, setBlocked);
  if (hidden) return <p role="alert">작업을 볼 수 없습니다</p>;
  if (!job) return error ? <ErrorNotice error={error} /> : <p role="status">작업을 불러오는 중입니다</p>;

  const { status, attempts, lastErrorCode, nextRunAt, contentId, dispatchGeneration } = job;
  // 현재 계약에서 외부 효과가 없다고 확인된 종류만 재시도한다.
  const retry = status === 'FAILED' && job.type === 'DISCOVERY_RUN';
  const cancel = !['SUCCEEDED', 'FAILED', 'CANCELLED', 'NEEDS_RECONCILIATION'].includes(status);
  const target = `${status}/${dispatchGeneration}/${job.updatedAt}`;
  return (
    <>
      <h1 className={heading + ' break-words'}>{jobName(job)}</h1>
      {error && <ErrorNotice error={error} />}
      <Facts facts={[
        ['상태', statuses[status]], ['접수', localTime(job.createdAt)], ['마지막 변경', localTime(job.updatedAt)],
        ['실행 명령', dispatchGeneration], ['작업 ID', id],
      ]} />
      {lastErrorCode && <p className="break-all text-danger">오류 · {lastErrorCode}</p>}
      {lastErrorCode === 'APPROVAL_STALE' && <p>승인이 유효하지 않습니다. 현재 대본을 다시 검수하세요.</p>}
      {nextRunAt && <p>자동 재시도 예정 · {localTime(nextRunAt)}</p>}
      {status === 'NEEDS_RECONCILIATION' && <p>결과를 확인하기 전에는 재시도하거나 취소할 수 없습니다.</p>}
      {before && <p role="alert">요청 당시 {statuses[before.status]} (명령 {before.dispatchGeneration}) → 현재 {statuses[status]} (명령 {dispatchGeneration})</p>}
      <ConfirmedAction
        label={retry ? '작업 재시도' : '작업 취소'}
        target={target}
        available={!readOnly && !error && (retry || cancel)}
        send={(token) => {
          if (key.current?.target !== target) key.current = { target, value: newKey() };
          return submitJob(`jobs/${id}/${retry ? 'retry' : 'cancel'}`, token, key.current.value);
        }}
        onSuccess={() => {
          setBefore(undefined);
          void refetch();
        }}
        onError={(reason) => {
          if (reason.code === 'CHANNEL_ACCESS_DENIED') setReadOnly(true);
          else if (denied(reason)) return setBlocked(true);
          if (reason.status === 409) setBefore(job);
          if (!reason.outcomeUnknown) key.current = null;
          void refetch();
        }}
      >
        <p>{retry ? '실패한 작업을 다시 실행합니다.' : '진행 중인 결과는 버립니다. 이미 보낸 외부 요청은 취소되지 않을 수 있습니다.'}</p>
      </ConfirmedAction>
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
      {contentId && <Link href={`/contents/view?id=${contentId}`} className={button}>콘텐츠와 대본 검수</Link>}
      <Link href={`/channels/jobs?id=${job.channelId}`} className={button}>이 채널의 작업</Link>
    </>
  );
}
