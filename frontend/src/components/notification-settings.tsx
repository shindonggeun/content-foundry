'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type ChangeEvent, type FormEvent } from 'react';
import type { ApiError } from '@/api/client';
import {
  clearQuietHours,
  getNotificationSettings,
  setMuted,
  setQuietHours,
  type NotificationKind,
  type NotificationSettings,
  type QuietHours,
} from '@/api/notifications';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { NOTIFICATION_KINDS } from './notification-view';
import { PushDevices } from './push-devices';
import { button, heading, primaryButton } from './styles';
import { TextField } from './text-field';

const KEY = 'notification-settings';
const KINDS = Object.keys(NOTIFICATION_KINDS) as NotificationKind[];

function useSettings(refetchOnMount: boolean) {
  const { user } = useSession();
  const queryKey = [KEY, user.userId];
  const query = useQuery({ queryKey, queryFn: ({ signal }) => getNotificationSettings(signal), refetchOnMount });
  return { queryKey, ...query };
}

export function NotificationSettingsScreen() {
  const { data, error, refetch } = useSettings(true);

  return (
    <>
      <h1 className={heading}>알림 설정</h1>
      <p>아래 설정은 푸시에만 적용합니다. 알림은 끈 종류여도 서버에 남습니다. 알림 목록 화면은 아직 없습니다.</p>
      <PushDevices />
      {!data && !error && <p role="status">알림 설정을 불러오는 중입니다</p>}
      {error && (
        <ErrorNotice error={error}>
          {data && <p>설정을 다시 읽지 못했습니다. 보이는 값이 저장된 값과 다를 수 있습니다.</p>}
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 시도
          </button>
        </ErrorNotice>
      )}
      {data && <MutedKinds loaded={data} />}
      {data && <QuietHoursForm loaded={data} />}
    </>
  );
}

/** 두 구역의 변경은 누른 순서대로 하나씩 보내고(scope), 그 구역의 마지막 것이 끝나면 서버 값을 다시 읽는다. */
function useSettingsChange(loaded: NotificationSettings, section: 'kinds' | 'quiet') {
  const client = useQueryClient();
  // 부모가 준 값만 보면 바꾼 직후 한 번은 앞의 값을 그린다. 부모가 방금 읽었으므로 또 읽지는 않는다
  const { queryKey, data: latest = loaded } = useSettings(false);
  const mutationKey = [KEY, section];
  const isLast = () => client.isMutating({ mutationKey }) === 1;
  return {
    client,
    queryKey,
    latest,
    isLast,
    options: {
      mutationKey,
      scope: { id: KEY },
      onSettled: async () => {
        if (isLast()) await client.invalidateQueries({ queryKey });
      },
    },
  };
}

function MutedKinds({ loaded }: { loaded: NotificationSettings }) {
  const { client, queryKey, latest, isLast, options } = useSettingsChange(loaded, 'kinds');
  // 누른 값. 보낸 것이 모두 끝나 서버 값을 다시 읽을 때까지 보인다
  const [pressed, setPressed] = useState<Partial<Record<NotificationKind, boolean>>>({});
  // 연달아 눌렀을 때 뒤의 성공이 앞의 실패를 가리지 않는다
  const [failure, setFailure] = useState<ApiError | null>(null);
  const change = useMutation({
    ...options,
    mutationFn: ({ kind, receive }: { kind: NotificationKind; receive: boolean }) =>
      setMuted(kind, !receive, currentCsrfToken(client)),
    onSuccess: (_, { kind, receive }) => {
      // 다시 읽지 못해도 저장한 값을 보인다
      client.setQueryData<NotificationSettings>(queryKey, (settings) => {
        const others = settings?.mutedKinds.filter((muted) => muted !== kind) ?? [];
        return settings && { ...settings, mutedKinds: receive ? others : [...others, kind] };
      });
    },
    onError: (error) => setFailure(error),
    onSettled: async () => {
      await options.onSettled();
      // 다시 읽는 사이 또 눌렀으면 그 값을 남긴다
      if (isLast()) setPressed({});
    },
  });

  function press(kind: NotificationKind, receive: boolean) {
    setPressed((others) => ({ ...others, [kind]: receive }));
    setFailure(null);
    change.mutate({ kind, receive });
  }

  return (
    <section aria-labelledby="kinds" className="flex flex-col gap-2 rounded-lg border border-line bg-panel p-4">
      <h2 id="kinds" className="font-semibold">
        푸시로 받을 종류
      </h2>
      <p className="text-sm text-muted">바꾸면 바로 저장됩니다. 등록한 모든 기기에 적용됩니다.</p>
      {KINDS.map((kind) => (
        <label key={kind} className="flex min-h-11 items-center gap-3">
          {/* 저장하는 동안에도 disabled 로 두지 않는다. 키보드 초점을 잃는다 */}
          <input
            type="checkbox"
            className="size-5 shrink-0"
            checked={pressed[kind] ?? !latest.mutedKinds.includes(kind)}
            onChange={({ target }) => press(kind, target.checked)}
          />
          {NOTIFICATION_KINDS[kind]}
        </label>
      ))}
      <p role="status" className="text-sm text-muted">
        {change.isPending ? '저장하는 중' : change.isSuccess && !failure ? '저장했습니다' : ''}
      </p>
      {failure && (
        <ErrorNotice error={failure}>
          <p>바꾸지 못한 종류가 있을 수 있습니다. 지금 표시를 확인하고 다시 누르세요.</p>
        </ErrorNotice>
      )}
    </section>
  );
}

const describe = ({ start, end, zoneId }: QuietHours) => `${start}부터 ${end}까지 (${zoneId})`;

function QuietHoursForm({ loaded }: { loaded: NotificationSettings }) {
  const { client, queryKey, latest, options } = useSettingsChange(loaded, 'quiet');
  const saved = latest.quietHours;
  // 고치기 시작하면 다시 읽은 값이 와도 그대로 둔다. 고치지 않았으면 null 이고 저장된 값을 보인다
  const [draft, setDraft] = useState<QuietHours | null>(null);
  const title = useRef<HTMLHeadingElement>(null);
  const values = draft ?? saved ?? { start: '', end: '', zoneId: Intl.DateTimeFormat().resolvedOptions().timeZone };

  /** null 은 조용한 시간을 없앤다. */
  const save = useMutation({
    ...options,
    mutationFn: (next: QuietHours | null) =>
      next ? setQuietHours(next, currentCsrfToken(client)) : clearQuietHours(currentCsrfToken(client)).then(() => null),
    onSuccess: (quietHours) => {
      client.setQueryData<NotificationSettings>(queryKey, (settings) => settings && { ...settings, quietHours });
      setDraft(null);
      // 없애기 버튼은 사라진다
      if (quietHours === null) title.current?.focus();
    },
  });
  const busy = save.isPending;

  const field = (name: keyof QuietHours) => ({
    name,
    value: values[name],
    onChange: ({ target }: ChangeEvent<HTMLInputElement>) => setDraft({ ...values, [name]: target.value }),
    required: true,
    // disabled 로 두면 Enter 로 저장한 뒤 초점을 잃는다
    readOnly: busy,
    // 거절된 뒤 고친 칸에는 앞 이유를 남기지 않는다
    errors: (save.error?.details ?? [])
      .filter(({ path }) => path === `/${name}` && save.variables?.[name] === values[name])
      .map(({ reason }) => reason),
  });

  function submit(event: FormEvent) {
    event.preventDefault();
    if (!busy) save.mutate(values);
  }

  return (
    <section aria-labelledby="quiet" className="flex flex-col gap-4 rounded-lg border border-line bg-panel p-4">
      <h2 ref={title} id="quiet" tabIndex={-1} className="font-semibold">
        조용한 시간
      </h2>
      <p role="status">{saved ? describe(saved) : '정하지 않았습니다'}</p>
      <ul className="list-disc pl-5 text-sm">
        <li>이 시간의 푸시는 끝나는 시각으로 미룹니다. 일이 생긴 지 24시간이 넘으면 보내지 않습니다.</li>
        <li>시작이 끝보다 늦으면 자정을 넘깁니다.</li>
        <li>바꾸거나 없애도 이미 미룬 푸시는 전에 정한 시각에 나갑니다. 그때도 조용한 시간이면 다시 미룹니다.</li>
      </ul>
      <form method="post" onSubmit={submit} className="flex flex-col gap-4">
        <TextField label="시작" type="time" {...field('start')} />
        <TextField label="끝" type="time" {...field('end')} />
        <TextField label="시간대" hint="예: Asia/Seoul" maxLength={80} {...field('zoneId')} />
        <div className="flex flex-wrap gap-2">
          <button type="submit" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={busy}>
            {busy ? '보내는 중' : '조용한 시간 저장'}
          </button>
          {saved && (
            <button
              type="button"
              className={`${button} aria-disabled:opacity-60`}
              aria-disabled={busy}
              onClick={() => !busy && save.mutate(null)}
            >
              조용한 시간 없애기
            </button>
          )}
        </div>
      </form>
      {save.isSuccess && !draft && <p role="status">{save.data ? '저장했습니다' : '조용한 시간을 없앴습니다'}</p>}
      {save.error && (
        <ErrorNotice error={save.error}>
          {save.error.outcomeUnknown && <p>처리됐는지 알 수 없습니다. 위의 지금 값을 확인하고 다시 누르세요.</p>}
        </ErrorNotice>
      )}
    </section>
  );
}
