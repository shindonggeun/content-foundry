'use client';

import { useInfiniteQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useRef, useState } from 'react';
import { channelLabels } from '@/api/channel-names';
import { newKey } from '@/api/client';
import { actionLabels, blockReason, denied, jobActions, listJobs, submitJob } from '@/api/jobs';
import { jobName, statuses } from '@/jobs/progress';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, heading, row, rowLink, rows } from './styles';
import { useChannels, useChannelName } from './use-channels';

export function JobList() {
  const id = useSearchParams()?.get('id');
  if (!id) return <PickChannel />;
  return UUID.test(id) ? <ChannelJobs key={id} id={id} /> : <p>채널 주소를 확인하세요</p>;
}

function PickChannel() {
  const channels = useChannels();
  const items = channels.data?.pages.flatMap((page) => page.items) ?? [];
  return (
    <>
      <h1 className={heading}>채널별 작업</h1>
      {channels.error && <ErrorNotice error={channels.error} />}
      {!channels.error && channelLabels(items).map(({ channel, label }) => (
        <Link className={`${button} max-w-full wrap-anywhere`} key={channel.channelId} href={`/channels/jobs?id=${channel.channelId}`}>
          {label}
        </Link>
      ))}
      {channels.hasNextPage && <button className={button} onClick={() => void channels.fetchNextPage()}>채널 더 보기</button>}
      <Link className={button} href="/channels">채널 목록</Link>
    </>
  );
}

function ChannelJobs({ id }: { id: string }) {
  const { user } = useSession();
  const nameOfChannel = useChannelName(id);
  const router = useRouter();
  const key = useRef<string | null>(null);
  const [readOnly, setReadOnly] = useState(false);
  const [blocked, setBlocked] = useState(false);
  const jobs = useInfiniteQuery({
    queryKey: ['jobs', user.userId, id],
    queryFn: ({ pageParam, signal }) => listJobs(id, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (page) => page.nextCursor,
    enabled: (query) => !blocked && !denied(query.state.error),
    gcTime: 0,
    refetchInterval: 5000,
  });
  const items = jobs.data?.pages.flatMap((page) => page.items);
  if (blocked || denied(jobs.error)) return <p role="alert">채널 작업을 볼 수 없습니다</p>;
  return (
    <>
      <h1 className={heading + ' wrap-anywhere'}>{nameOfChannel} 작업</h1>
      <ConfirmedAction
        label="소재 발굴 시작"
        available={!readOnly && !!items}
        send={(token) => submitJob(`channels/${id}/discovery-runs`, token, key.current ??= newKey())}
        onSuccess={({ jobId }) => router.push(`/jobs/view?id=${jobId}`)}
        onError={(error) => {
          if (!error.outcomeUnknown) key.current = null;
          if (error.code === 'CHANNEL_ACCESS_DENIED') {
            setReadOnly(true);
            void jobs.refetch();
          } else if (denied(error)) setBlocked(true);
          else void jobs.refetch();
        }}
      >
        <p>이 채널의 출처에서 새 소재를 수집합니다.</p>
      </ConfirmedAction>
      {jobs.error && <ErrorNotice error={jobs.error} />}
      {jobs.isPending && <p role="status">작업을 불러오는 중입니다</p>}
      {items?.length === 0 && <p>접수한 작업이 없습니다</p>}
      <ul className={rows}>
        {items?.map((job) => (
          <li className={row} key={job.jobId}>
            <Link className={rowLink} href={`/jobs/view?id=${job.jobId}`}>{jobName(job)} · {statuses[job.status]}</Link>
            <p className="text-sm text-muted">시도 {job.attempts.length}회 · {localTime(job.createdAt)}</p>
            <div className="text-sm text-muted">
              {jobActions.map(action => {
                const reason = blockReason(job, action);
                return <p key={action}>{actionLabels[action]}{reason ? ' 불가 · ' + reason : ' 가능'}</p>;
              })}
            </div>
            {job.lastErrorCode && <p className="break-all text-danger">{job.lastErrorCode}</p>}
          </li>
        ))}
      </ul>
      {jobs.hasNextPage && <button className={button} disabled={jobs.isFetching} onClick={() => void jobs.fetchNextPage()}>작업 더 보기</button>}
      <Link href="/jobs" className={button}>다른 채널 작업</Link>
    </>
  );
}
