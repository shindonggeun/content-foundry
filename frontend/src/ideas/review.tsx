import { useIsMutating, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useState } from 'react';
import { ApiError, newKey, postJson, request } from '@/api/client';
import { getResearch } from '@/api/research';
import type { components } from '@/api/schema.gen';
import { UUID } from '@/components/asset-view';
import { statuses } from '@/jobs/progress';
import { decide, getCandidate, type Candidate, type Decision } from '@/api/topics';
import { ErrorNotice } from '@/components/error-notice';
import { badge, button, primaryButton, sectionHeading } from '@/components/styles';
import { useRequestKey } from '@/prompts/request-key';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { Breakdown, Score, states } from './candidate';

function version(c: Candidate) {
  return JSON.stringify([c.channelId, c.candidateId, c.status, c.topicId, c.updatedAt]);
}

export type ResearchState = {
  topicId: string;
  runId?: string;
  retry?: { subjectVersion: number; key: string };
};

type Props = {
  writing: boolean; channel: string; id: string; close: () => void; reuse: (text: string) => void;
  run?: ResearchState;
  onResearch: (state: ResearchState) => void;
};

export function Review({ writing, channel, id, close, reuse, run, onResearch }: Props) {
  const { user } = useSession();
  const client = useQueryClient();
  const keyFor = useRequestKey();
  const [confirm, setConfirm] = useState('');
  const [changed, setChanged] = useState(false);
  const panel = useRef<HTMLElement>(null);
  const key = ['ideas', user.userId, channel];
  const detail = useQuery({
    queryKey: [...key, 'detail', id],
    queryFn: ({ signal }) => getCandidate(id, signal),
  });
  const change = useMutation({
    mutationFn: (action: Decision) => decide(id, action, currentCsrfToken(client), keyFor([action, detail.data?.candidate.updatedAt])),
    onSettled: () => client.invalidateQueries({ queryKey: key }),
  });
  useEffect(() => {
    panel.current?.focus();
  }, []);
  const data = detail.data;
  const candidate = data?.candidate;
  async function reject() {
    setConfirm('');
    const current = await detail.refetch();
    if (!panel.current || current.error || !current.data) return;
    if (version(current.data.candidate) !== confirm) {
      setChanged(true);
      void client.invalidateQueries({ queryKey: [...key, 'list'] });
      return;
    }
    change.mutate('reject');
  }
  const actions = () => {
    if (detail.error) return <ErrorNotice error={detail.error}>
      <button className={button} onClick={() => void detail.refetch()}>다시 확인</button>
    </ErrorNotice>;
    if (!data || !candidate || !detail.isFetchedAfterMount) return <p role="status">후보를 확인하고 있습니다.</p>;
    if (candidate.channelId !== channel || candidate.candidateId !== id ||
        (change.data && (change.data.channelId !== channel || change.data.candidateId !== id))) {
      return <p role="alert">이 채널의 후보를 확인할 수 없습니다.</p>;
    }
    const { status, topicId, question, memo, score } = candidate;
    const busy = change.isPending || detail.isFetching;
    return <>
      <div className="flex flex-wrap items-center gap-2" aria-live="polite">
        <span className={badge}>{states[status]}</span><Score score={score} />
      </div>
      <h3 className={sectionHeading}>{question}</h3>
      {memo && <p className="whitespace-pre-wrap">{memo}</p>}
      <Breakdown {...data} />
      {change.error && <ErrorNotice error={change.error} />}
      {status === 'SELECTED' && <p className="text-sm text-muted">이 후보로 주제가 만들어졌습니다. 주제 승인은 별도입니다.</p>}
      {status === 'REJECTED' && topicId && <p>주제와 함께 제외되어 보류로 되돌릴 수 없습니다.</p>}
      {topicId && <Link href={`/topics/research?id=${topicId}&candidate=${id}`} className={button}>근거 확인</Link>}
      {status === 'SELECTED' && topicId && UUID.test(topicId) && <Research key={topicId}
        scope={[user.userId, channel, id, topicId]} disabled={busy || !!confirm}
        state={run?.topicId === topicId ? run : { topicId }} onResearch={onResearch} />}
      {changed && <p role="alert">후보 상태가 바뀌어 제외하지 않았습니다. 다시 확인하세요.</p>}
      {confirm !== version(candidate) && <div className="flex flex-wrap gap-2 border-t border-line pt-4">
        {(status === 'OPEN' || status === 'HOLD') &&
          <button className={primaryButton} disabled={busy} onClick={() => change.mutate('select')}>선택</button>}
        {(status === 'OPEN' || (status === 'REJECTED' && !topicId)) &&
          <button className={button} disabled={busy} onClick={() => change.mutate('hold')}>
            {status === 'OPEN' ? '보류' : '보류로 복원'}
          </button>}
        {status !== 'REJECTED' && <button className={button + ' text-danger'} disabled={busy} onClick={() => { setChanged(false); setConfirm(version(candidate)); }}>제외</button>}
        <button className={button} disabled={writing} onClick={() => reuse([question, memo].filter(Boolean).join('\n'))}>메모로 가져오기</button>
      </div>}
      {confirm === version(candidate) && <div className="space-y-2 rounded-lg bg-danger-soft p-3">
        <p>{status === 'SELECTED' ? '주제도 함께 제외되며 되돌릴 수 없습니다. 콘텐츠가 있으면 제외할 수 없습니다.' :
          '같은 질문이 다시 들어와도 제외 상태를 유지합니다.'}</p>
        <div className="flex gap-2">
          <button className={button} disabled={busy} onClick={() => setConfirm('')}>취소</button>
          <button className={button + ' text-danger'} disabled={busy}
            onClick={() => { void reject(); }}>제외 확정</button>
        </div>
      </div>}
    </>;
  };
  return <section ref={panel} tabIndex={-1} aria-label="후보 상세"
    className="min-w-0 scroll-mt-4 space-y-4 rounded-xl border border-line p-4 wrap-anywhere sm:p-6">
    <div className="flex items-center justify-between">
      <h2 className="font-semibold text-accent">후보 상세</h2>
      <button className="min-h-11 min-w-11 text-sm text-muted underline" onClick={close}>닫기</button>
    </div>
    {actions()}
  </section>;
}

type Schema = components['schemas'];
type Run = Schema['ResearchRun'];
const stages: Record<string, string> = {
  COLLECT: '원문 수집', VERIFY: '주장 검증', REWRITE: '다시 쓰기', DRAFT: '초안 작성', DONE: '마무리',
};
const finished = (run: Run) => ['SUCCEEDED', 'FAILED', 'CANCELLED'].includes(run.status);

async function findRun(topicId: string, runId: string, signal: AbortSignal) {
  const path = `/api/v1/topics/${topicId}/research-runs`;
  let cursor: string | null = null;
  do {
    const query = cursor === null ? '' : '?' + new URLSearchParams({ cursor });
    const page: Schema['ResearchRunPage'] = await request(path + query, { signal });
    const run = page.items.find(item => item.runId === runId);
    if (run) return run;
    cursor = page.nextCursor;
  } while (cursor !== null && !signal.aborted);
  return null;
}

function Research({ scope, state, disabled, onResearch }: Pick<Props, 'onResearch'> & {
  scope: string[]; state: ResearchState; disabled: boolean;
}) {
  const { topicId, runId } = state;
  const client = useQueryClient();
  const mutationKey = ['start-research', ...scope];
  const pending = useIsMutating({ mutationKey }) > 0;
  const reading = useRef<AbortController | null>(null);
  useEffect(() => () => reading.current?.abort(), []);

  const start = useMutation({
    mutationKey,
    mutationFn: async () => {
      // 응답이 유실되면 새 회차로 요청하지 않고 같은 접수의 결과를 확인한다.
      let attempt = state.retry;
      if (!attempt) {
        const controller = new AbortController();
        reading.current = controller;
        const latest = await getResearch(topicId, null, controller.signal);
        if (controller.signal.aborted || latest.topicId !== topicId || latest.latestRevision === undefined) {
          throw new ApiError(null, null);
        }
        attempt = { subjectVersion: latest.latestRevision ?? 0, key: newKey() };
        onResearch({ ...state, retry: attempt });
      }
      const { subjectVersion, key } = attempt;
      const body: Schema['ResearchJobCreate'] = { subjectVersion };
      const accepted = await request<Schema['JobAccepted']>(`/api/v1/topics/${topicId}/research-jobs`,
        postJson(body, { 'X-CSRF-Token': currentCsrfToken(client), 'Idempotency-Key': key }));
      if (!UUID.test(accepted.jobId)) throw new ApiError(null, null);
      return accepted.jobId;
    },
    onSuccess: jobId => onResearch({ topicId, runId: jobId }),
    onError: error => {
      if (!error.outcomeUnknown) onResearch({ topicId, runId });
    },
  });
  const progress = useQuery({
    queryKey: ['research-run', ...scope, runId],
    queryFn: ({ signal }) => findRun(topicId, runId!, signal),
    enabled: !!runId,
    gcTime: 0,
    retry: false,
    refetchInterval: ({ state }) => state.error || (state.data && finished(state.data)) ? false : 3000,
  });
  const run = progress.data;
  return <section aria-label="조사 진행 상황" className="space-y-2 rounded-lg bg-surface p-3">
    {runId && (progress.error ? <ErrorNotice error={progress.error}>조사 상태를 읽지 못했습니다.</ErrorNotice> :
      <p role="status">{run ? <>
        조사 {run.status === 'SUCCEEDED' && run.outcome === 'HELD' ? '보류' : statuses[run.status]}
        {run.status !== 'SUCCEEDED' && run.outcome === 'HELD' && ' · 결과 보류'}
        {run.stage !== 'DONE' && stages[run.stage] && ` · ${stages[run.stage]}`}
        {run.researchRevision != null && ` · ${run.researchRevision}회차 저장`}
      </> : '조사 접수 · 진행 상황을 확인하고 있습니다.'}</p>)}
    {start.error && <ErrorNotice error={start.error} />}
    {runId && (progress.error || !run || !finished(run)) ?
      <button className={button} disabled={progress.isFetching} onClick={() => void progress.refetch()}>조사 상태 새로고침</button> :
      <button className={primaryButton} disabled={disabled || pending} onClick={() => start.mutate()}>
        {pending ? '조사 접수 중…' : state.retry ? '조사 접수 다시 확인' : runId ? '다시 조사 시작' : '조사 시작'}
      </button>}
  </section>;
}
