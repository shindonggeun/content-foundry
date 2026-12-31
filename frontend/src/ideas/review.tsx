import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useEffect, useRef, useState } from 'react';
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

type Props = { writing: boolean; channel: string; id: string; close: () => void; reuse: (text: string) => void };

export function Review({ writing, channel, id, close, reuse }: Props) {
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
