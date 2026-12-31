import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import { recordObservation, type ObservationCreate, type QuotaPool } from '@/api/budgets';
import { newKey, type ApiError } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { recoverFocus, StepHeading } from '@/components/focus';
import { button, primaryButton } from '@/components/styles';
import { TextField } from '@/components/text-field';
import { currentCsrfToken } from '@/session/session';
import { amount, decimal, exactTime, localInput, observedAtProblem, unitName } from './pool';

const EMPTY = { providerRemaining: '', observedAt: '' };
type Field = keyof typeof EMPTY;

type Props = {
  accountId: string;
  pool: QuotaPool;
  describedBy: string;
  /** 이 기기의 시계가 틀려도 맞는, 서버의 지금. */
  serverNow: () => number;
  reload: () => Promise<void>;
  /** 권한을 잃었다. 앞서 읽은 값을 감춘다. */
  deny: (error: ApiError) => void;
};

export function ObservationForm({ accountId, pool, describedBy, serverNow, reload, deny }: Props) {
  const client = useQueryClient();
  const [open, setOpen] = useState(false);
  const [draft, setDraft] = useState(EMPTY);
  const [wrong, setWrong] = useState<Partial<Record<Field, string>>>({});
  // 같은 내용은 몇 번을 눌러도 같은 요청이고, 고친 내용은 새 요청이다
  const keys = useRef<Record<string, string>>({});
  const lost = useRef<ObservationCreate | null>(null);
  const sending = useRef(false);
  const root = useRef<HTMLDivElement>(null);
  const opener = useRef<HTMLButtonElement>(null);

  const send = useMutation({
    mutationFn: (body: ObservationCreate) =>
      recordObservation(accountId, body, currentCsrfToken(client), (keys.current[JSON.stringify(body)] ??= newKey())),
    onSuccess: async () => {
      lost.current = null;
      await reload();
      close();
    },
    onError: (error, body) => {
      if (error.code === 'CHANNEL_ACCESS_DENIED') return deny(error);
      if (error.outcomeUnknown) lost.current = body;
      else if (error.code === 'UNPROCESSABLE_REQUEST') {
        if (lost.current === body) lost.current = null;
        const reasonFor = (name: Field) => error.details.find(({ path }) => path === `/${name}`)?.reason;
        setWrong({ providerRemaining: reasonFor('providerRemaining'), observedAt: reasonFor('observedAt') });
      }
      void reload();
    },
    onSettled: () => void (sending.current = false),
  });

  function close() {
    flushSync(() => {
      setOpen(false);
      setDraft(EMPTY);
      setWrong({});
    });
    recoverFocus(opener.current, root.current);
  }

  function edit(name: Field, value: string) {
    setDraft((now) => ({ ...now, [name]: value }));
    setWrong((now) => ({ ...now, [name]: undefined }));
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending.current) return;
    const form = event.currentTarget;
    const remaining = decimal(draft.providerRemaining);
    const seenAt = Date.parse(draft.observedAt);
    // 응답을 잃은 요청이 처리됐으면 다시 읽은 관측이 이 시각을 막는다. 그대로 다시 보내면 서버가 앞의 결과를 준다
    const before = lost.current;
    if (before?.providerRemaining === remaining && Date.parse(before.observedAt) === seenAt) return post(before);

    const problems = {
      providerRemaining: draft.providerRemaining.trim() === '' ? '남은 양을 적으세요. 남은 것이 없으면 0 을 적습니다.' :
        remaining === null ? '쉼표 없이 정수 12자리, 소수 9자리까지 적으세요.' : undefined,
      observedAt: Number.isNaN(seenAt) ? '날짜와 시각을 모두 적으세요.' : observedAtProblem(pool, seenAt, serverNow()),
    };
    if (remaining === null || problems.observedAt) {
      send.reset();
      flushSync(() => setWrong(problems));
      return form.querySelector<HTMLElement>('[aria-invalid="true"]')?.focus();
    }
    post({ poolId: pool.id, providerRemaining: remaining, observedAt: new Date(seenAt).toISOString() });
  }

  function post(body: ObservationCreate) {
    sending.current = true;
    setWrong({});
    send.mutate(body);
  }

  const field = (name: Field) => ({
    name,
    value: draft[name],
    readOnly: send.isPending,
    errors: wrong[name] ? [wrong[name]] : [],
    onChange: ({ target }: { target: HTMLInputElement }) => edit(name, target.value),
  });

  return (
    <div ref={root} className="flex flex-col gap-3">
      {!open && (
        <button ref={opener} type="button" className={button} aria-describedby={describedBy} onClick={() => {
          send.reset();
          setOpen(true);
        }}>
          남은 양 적기
        </button>
      )}
      {open && (
        <form noValidate onSubmit={submit} aria-label="남은 양 적기" aria-describedby={describedBy} className="flex min-w-0 flex-col gap-4 rounded-lg border border-line p-4">
          <StepHeading as="h3">공급사 화면에서 본 남은 양</StepHeading>
          <TextField {...field('providerRemaining')} label={`남은 양 (${unitName(pool.unit)})`} inputMode="decimal"
            hint="공급사 화면에 보인 값을 그대로 적습니다. 앱 밖에서 쓴 양도 이미 빠져 있습니다. 상한과 막힘은 바뀌지 않습니다." />
          <TextField {...field('observedAt')} label="확인한 시각" type="datetime-local" step={1}
            hint={`그 값을 본 시각입니다. 이 기기의 시간대(${Intl.DateTimeFormat().resolvedOptions().timeZone})로 적고, 24시간이 지나면 다시 확인해야 합니다.`} />
          <div className="flex flex-col gap-1">
            <button type="button" className={button} aria-disabled={send.isPending}
              onClick={() => send.isPending || edit('observedAt', localInput(serverNow()))}>
              지금 시각 넣기
            </button>
            <p className="text-sm text-muted">방금 본 값일 때만 쓰세요.</p>
          </div>
          <div className="flex flex-wrap gap-2">
            {/* disabled 로 두면 누른 뒤 초점을 잃는다. 겹친 누름은 submit 이 막는다 */}
            <button type="submit" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={send.isPending}>
              {send.isPending ? '보내는 중' : '적기'}
            </button>
            <button type="button" className={button} disabled={send.isPending} onClick={() => {
              close();
              send.reset();
            }}>
              취소
            </button>
          </div>
          {send.error && (
            <ErrorNotice error={send.error}>
              {send.error.outcomeUnknown && <p>적혔는지 알 수 없습니다. 고치지 않고 다시 누르면 두 번 적지 않고 앞의 결과를 확인합니다.</p>}
              {send.error.details.some(({ path }) => path === '/poolId') && <p>이 한도에는 더 적을 수 없습니다. 다시 읽은 기간을 확인하세요.</p>}
            </ErrorNotice>
          )}
        </form>
      )}
      {!open && send.isSuccess && (
        <p role="status">
          {send.data.poolId !== send.variables.poolId && '앞의 기간이 끝나 새 기간을 열어 '}
          적었습니다. 남은 양 {amount(send.data.providerRemaining, pool.unit)}, 확인한 시각 {exactTime(send.data.observedAt)}
        </p>
      )}
    </div>
  );
}
