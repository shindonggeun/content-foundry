import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useId, useLayoutEffect, useRef, useState, type FormEvent, type ReactNode } from 'react';
import { flushSync } from 'react-dom';
import { assetContentPath, newKey, type ApiError } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { attemptsOf } from '@/sounds/attempts';
import {
  dayOf,
  DECISIONS,
  recordOf,
  recordTime,
  sameRights,
  textErrors,
  type RightsBody,
  type RightsDraft,
  type RightsRecord,
} from '@/sounds/track';
import { ConfirmStep, settle, useConfirmStep } from './confirm-step';
import { EvidencePicker, useEvidence, type Evidence } from './evidence-picker';
import { useLibraryImages } from './library-images';
import { localTime } from './file-parts';
import { RightsNotice, type Notice } from './rights-notice';
import { Choices, RightsDisclaimer, type Fact, type RightsNames } from './sound-parts';
import { button, input, primaryButton, sectionHeading } from './styles';
import { TextField } from './text-field';

type Errors = Partial<Record<keyof RightsDraft, string[]>>;
type Recorded = { rights: RightsRecord | null };

const LIMITS = { toolName: 100, licenseName: 100, source: 500, attributionText: 300, note: 500 };

const PICKED = '앞서 고른 증빙 이미지';

/** 권리를 기록하는 대상. 소리와 가져온 영상이 다른 것은 모두 여기에 둔다. */
export type RightsTarget<T extends Recorded> = {
  id: string;
  channelId: string;
  /** 읽은 대상을 두는 조회. */
  queryKey: string[];
  read: () => Promise<T>;
  send: (body: RightsBody, csrfToken: string, idempotencyKey: string) => Promise<T>;
  toDraft: (last: RightsRecord | null) => RightsDraft;
  /** last 는 사람이 보고 판단한 마지막 기록이다. */
  toBody: (draft: RightsDraft, last: RightsRecord | null) => RightsBody;
  names: RightsNames;
  sourceHint: string;
  evidenceNote: string;
  /** 누르기 전에 알릴 결과. 알릴 것이 없으면 null 이다. */
  warningOf: (decision: string, last: RightsRecord | null) => string | null;
  video?: VideoRules;
};

/** 가져온 영상에만 있는 것. */
type VideoRules = {
  withdrawing: string;
  /** 사용 가능으로 기록할 때마다 사람이 직접 켜는 확인. */
  statement: string;
  /** 다른 영상의 기록으로 칸을 채운다. */
  copier: (props: { filled: boolean; onCopy: (values: Partial<RightsDraft>) => void }) => ReactNode;
  /** 내 역할로는 기록할 수 없거나, 권한이 없다는 답을 받았다. */
  denied: boolean;
  deny: () => void;
  /** 권한을 받았을 수 있다. 역할도 다시 읽는다. */
  reopen: () => void;
  rechecking: boolean;
};

type Props<T extends Recorded> = { target: RightsTarget<T>; saved: T; now: number; onRecorded: (saved: T) => void };

/** 권리 기록은 더해질 뿐 고치거나 지울 수 없다. 자동으로 다시 보내지 않고, 결과를 모르면 먼저 다시 읽는다. */
export function RightsForm<T extends Recorded>({ target, saved: current, now, onRecorded }: Props<T>) {
  const { channelId, queryKey, names, video } = target;
  const id = useId();
  const client = useQueryClient();
  const { user, csrfToken } = useSession();
  const attempts = attemptsOf(client);
  const attemptId = `${user.userId}/${target.id}`;
  /** 앞서 이 화면을 떠날 때 결과를 몰랐던 요청. 그 내용의 확인 단계부터 다시 연다. */
  const [left] = useState(() => {
    const attempt = attempts.get(attemptId);
    return attempt?.unsettled ? attempt : null;
  });
  const { body, setBody, notice, setNotice, busy, once, heading } = useConfirmStep<RightsBody, Notice>(
    left && { body: left.body, notice: { is: 'left' } },
  );
  const [draft, setDraft] = useState(() => left?.draft ?? target.toDraft(current.rights));
  /** 사람이 보고 판단한 마지막 기록. 보내기 직전의 기록과 다르면 보내지 않는다. */
  const [base, setBase] = useState(() => (left ? left.base : current.rights));
  /** 틀린 칸의 이유. 그 뒤 고친 칸에는 보이지 않는다. */
  const [wrong, setWrong] = useState<{ draft: RightsDraft; errors: Errors } | null>(null);
  /** 이미지를 골라 놓고 올리지 않았거나 아직 올리는 중에 확인 단계로 왔다. */
  const [unsentImage, setUnsentImage] = useState(false);
  const [seenEvidence, setSeenEvidence] = useState<string | null>(null);
  const [stated, setStated] = useState(false);
  const [reopened, setReopened] = useState(false);
  /** 다른 영상의 기록에서 불러온 증빙. */
  const [copied, setCopied] = useState<Evidence[]>([]);
  const form = useRef<HTMLFormElement>(null);
  /** 초점이 이 폼 안에 있다. */
  const focused = useRef(false);
  const { options: recent, uploading } = useEvidence(channelId, current.rights?.evidenceAssetId ?? null);
  const library = useLibraryImages(channelId);
  const evidence = video ? withPicked([...recent, ...library.images, ...copied], draft.evidenceAssetId) : recent;

  const read = useMutation({ mutationFn: target.read });
  const send = useMutation({
    mutationFn: ({ key, body }: { key: string; body: RightsBody }) => target.send(body, csrfToken, key),
  });

  /** 늦게 끝난 조회가 새 기록을 덮지 않게 한다. */
  async function show(next: T) {
    await client.cancelQueries({ queryKey });
    client.setQueryData<T>(queryKey, next);
  }

  async function readAgain() {
    const latest = await settle(read.mutateAsync());
    if (latest.value) await show(latest.value);
    return latest;
  }

  function recorded(saved: T) {
    attempts.delete(attemptId);
    // 파일 화면으로 돌아갔을 때 앞 판정을 잠깐이라도 보이지 않는다
    client.removeQueries({ queryKey: ['assets'] });
    onRecorded(saved);
  }

  /** 새 기록을 보인 뒤 입력부터 다시 확인받는다. */
  function reconsider(latest: T | null, next: Notice) {
    if (latest) setBase(latest.rights);
    setBody(null);
    setNotice(next);
  }

  const isMine = ({ rights }: T, body: RightsBody) => sameRights(rights, body) && rights?.confirmedBy === user.userId;

  /** 보낸 요청의 응답을 잃었다. 다시 보내지 않고 기록을 읽어 견준다. */
  async function check(body: RightsBody, error: ApiError | null) {
    const { value: latest } = await readAgain();
    if (!latest) return setNotice(error ? { is: 'unknown', error } : { is: 'left' });
    const attempt = attempts.get(attemptId);
    if (recordOf(latest) === recordOf({ rights: attempt ? attempt.base : base })) {
      if (!video?.denied) return setNotice({ is: 'absent', error });
      // 다시 보낼 수 없으니 확인할 것도 없다
      attempts.delete(attemptId);
      setBody(null);
      return setNotice({ is: 'refused', error: null });
    }
    if (isMine(latest, body)) return recorded(latest);
    reconsider(latest, { is: 'other', error, record: latest.rights });
  }

  /** 거두기는 서버가 앞의 기록과 견주지 않고, 같은 키로 다시 보내면 새로 기록하지 않고 처음 답을 준다. */
  const resendable = (body: RightsBody) => Boolean(video) && body.decision === 'NOT_PUBLISHABLE';

  async function record(body: RightsBody) {
    setNotice(null);
    // 거두기는 앞의 기록을 읽지 못했거나 그 사이 바뀌었어도 막지 않는다
    const always = resendable(body);
    const { value: before, error: unread } = await readAgain();
    if (unread && !always) return setNotice({ is: 'unread', error: unread });
    const earlier = attempts.get(attemptId);
    if (before && recordOf(before) !== recordOf({ rights: base })) {
      // 앞서 응답을 잃은 요청이 그 사이 기록됐다
      if (earlier?.unsettled && isMine(before, body)) return recorded(before);
      if (!always) return reconsider(before, { is: 'changed', record: before.rights });
    }
    // 읽지 못했으면 지금까지 본 것 가운데 가장 나중 것이다
    const known = earlier && recordTime(earlier.base) > recordTime(base) ? earlier.base : base;
    const seen = before ? before.rights : known;

    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    const idempotencyKey = earlier?.idempotencyKey ?? newKey();
    attempts.set(attemptId, { idempotencyKey, body, draft, base: seen, unsettled: true });
    const { value: saved, error } = await settle(send.mutateAsync({ key: idempotencyKey, body }));
    if (error === null) {
      // 같은 키의 앞 요청이 이미 기록됐으면 서버는 그때의 응답을 다시 준다. 그 뒤의 기록이 있는지 다시 본다
      const old = recordTime(saved.rights) < recordTime(seen);
      if (old || (unread && earlier?.unsettled)) {
        const { value: latest, error: unchecked } = await readAgain();
        if (unchecked && !old) return setNotice({ is: 'unknown', error: unchecked });
        attempts.delete(attemptId);
        if (latest && recordOf(latest) === recordOf(saved)) return recorded(latest);
        return reconsider(latest ?? before, { is: 'replayed', record: latest?.rights });
      }
      await show(saved);
      return recorded(saved);
    }
    if (error.outcomeUnknown) return check(body, error);
    if (error.code === 'IDEMPOTENCY_CONFLICT') {
      attempts.delete(attemptId);
      const { value: latest } = await readAgain();
      return reconsider(latest ?? before, { is: 'conflict', error, record: latest?.rights });
    }
    if (error.code === 'CHANNEL_ACCESS_DENIED' && video) {
      video.deny();
      if (earlier?.unsettled) {
        // 앞서 보낸 것은 기록됐을 수 있다. 폼을 닫기 전에 그것부터 확인하게 한다
        attempts.set(attemptId, earlier);
        setBody(earlier.body);
        return setNotice({ is: 'left' });
      }
    }
    // 이 요청은 거절됐지만 같은 키로 앞서 보낸 것의 결과는 여전히 모를 수 있다
    attempts.set(attemptId, { idempotencyKey, body, draft, base: seen, unsettled: earlier?.unsettled ?? false });
    if (error.code === 'APPROVAL_STALE') {
      const { value: latest } = await readAgain();
      if (latest && earlier?.unsettled && isMine(latest, body)) return recorded(latest);
      return reconsider(latest, { is: 'stale', error, record: latest?.rights });
    }
    // 세션 문제는 그대로 다시 누르면 된다. 나머지는 고칠 수 있게 입력으로 돌아간다
    if (error.status !== 401 && error.code !== 'CSRF_TOKEN_INVALID') {
      const errors: Errors = {};
      for (const { path, reason } of error.details) {
        const name = (path === '/expiresAt' ? 'lastDay' : path.slice(1)) as keyof RightsDraft;
        (errors[name] ??= []).push(reason);
      }
      setWrong({ draft, errors });
      setBody(null);
    }
    setNotice({ is: 'refused', error });
  }

  const cleared = draft.decision === 'CLEARED';
  // 다른 사람이 새로 기록하면 앞 기록의 증빙이 선택지에서 빠진다. 그러면 고르지 않은 것이다
  const chosen = evidence.find(({ assetId }) => assetId === draft.evidenceAssetId);

  function review(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const errors: Errors = {};
    if (cleared) {
      for (const name of ['toolName', 'licenseName', 'source', 'attributionText'] as const) {
        errors[name] = textErrors(draft[name] ?? '', LIMITS[name]);
      }
      if (!chosen) errors.evidenceAssetId = ['증빙 이미지를 고르세요'];
    }
    errors.note = textErrors(draft.note, LIMITS.note);
    const first = Object.entries(errors).find(([, reasons]) => reasons.length > 0)?.[0];
    const image = form.current?.querySelector<HTMLInputElement>('input[type=file]');
    if (first) {
      flushSync(() => setWrong({ draft, errors }));
      // 고를 증빙이 하나도 없으면 올릴 이미지를 고르는 칸으로 간다
      return (form.current?.querySelector<HTMLElement>(`[name=${first}]`) ?? image)?.focus();
    }
    setUnsentImage(uploading || Boolean(image?.files?.length));
    setSeenEvidence(null);
    setNotice(null);
    setStated(false);
    setBody(target.toBody(draft, base));
  }

  function onCopy(values: Partial<RightsDraft>) {
    const { evidenceAssetId } = values;
    // 다른 기록을 또 불러와도 앞서 불러온 증빙은 고를 수 있다
    if (evidenceAssetId) setCopied((before) => [...before, { assetId: evidenceAssetId, label: '불러온 기록의 증빙 이미지' }]);
    setDraft((before) => ({ ...before, ...values }));
  }

  const set = (name: keyof RightsDraft) => (value: string) => setDraft({ ...draft, [name]: value });
  const field = (name: keyof RightsDraft) => ({
    name,
    value: draft[name] ?? '',
    errors: wrong && wrong.draft[name] === draft[name] ? (wrong.errors[name] ?? []) : [],
  });
  const text = (name: keyof RightsDraft) => ({
    ...field(name),
    onChange: ({ target }: { target: HTMLInputElement }) => set(name)(target.value),
  });
  const visible = { title: '공백이 아닌 글자', pattern: '.*\\S.*' };
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const note = field('note');

  // 사용 가능이던 것을 사용 불가로 바꾸면 앞의 확인을 거두는 것이다
  const decisions =
    video && base?.decision === 'CLEARED' ? { ...DECISIONS, NOT_PUBLISHABLE: video.withdrawing } : DECISIONS;
  const locked = notice?.is === 'unknown' || notice?.is === 'left';
  // 결과를 모르는 요청이 있으면 그 확인을 먼저 할 수 있게 닫지 않는다
  const closed = Boolean(video?.denied) && !locked && !busy;
  useLayoutEffect(() => {
    // 역할이 늦게 오거나 낮아져 쓰던 칸이 사라졌다. 폼 밖을 보고 있었으면 옮기지 않는다
    if (closed && focused.current) heading.current?.focus();
  }, [closed, heading]);
  const needsStatement = Boolean(video) && body?.decision === 'CLEARED';

  const facts = (body: RightsBody): Fact[] => [
    ['판정', decisions[body.decision]],
    ...(body.decision === 'CLEARED'
      ? ([
          ...(names.toolName ? [[names.toolName, body.toolName]] : []),
          [names.licenseName, body.licenseName],
          [names.source, body.source],
          ['설명란 표시 문구', body.attributionText ?? '적지 않음'],
          ['만료', body.expiresAt ? `${localTime(body.expiresAt)}부터 만료로 봅니다 (${zone})` : '기한 없음'],
          ['증빙', evidence.find(({ assetId }) => assetId === body.evidenceAssetId)?.label ?? (video ? PICKED : body.evidenceAssetId)],
        ] as Fact[])
      : []),
    ['메모', body.note ?? '없음'],
  ];

  return (
    <section
      className="flex flex-col gap-4"
      onFocus={() => (focused.current = true)}
      onBlur={() => (focused.current = false)}
    >
      <h2 ref={heading} tabIndex={-1} className={sectionHeading}>
        {body && !closed ? '이 내용으로 기록할까요?' : '권리 기록하기'}
      </h2>
      <RightsNotice
        // 폼을 닫았으면 다시 누르라고 하지 않는다
        notice={closed && notice?.is === 'absent' ? null : notice}
        names={names}
        busy={busy}
        onCheck={() => body && void once(() => check(body, notice?.is === 'unknown' ? notice.error : null))}
        onResend={body && resendable(body) && !video?.denied ? () => void once(() => record(body)) : undefined}
      />

      {/* 늘 있어야 역할이 늦게 와 폼이 닫힌 것을 화면 낭독기가 읽는다 */}
      {video && (
        <div role="status" className="flex flex-col gap-2 empty:hidden">
          {video.denied && (
            <p className="font-semibold">
              이 채널의 권리를 기록할 권한이 없습니다. REVIEWER 이상만 기록할 수 있습니다. 채널 관리자에게 권한을 요청하세요.
            </p>
          )}
          {closed && reopened && (
            <p>{video.rechecking ? '권한을 다시 확인하는 중입니다' : '다시 확인했지만 아직 권한이 없습니다'}</p>
          )}
        </div>
      )}
      {video && closed && (
        <button
          type="button"
          className={button}
          onClick={() => {
            video.reopen();
            setReopened(true);
            setNotice(null);
            heading.current?.focus();
          }}
        >
          권한을 받았으면 다시 열기
        </button>
      )}

      {body && !closed && (
        <ConfirmStep
          facts={facts(body)}
          action="기록"
          busy={busy}
          locked={locked}
          ready={(!body.evidenceAssetId || seenEvidence === body.evidenceAssetId) && (!needsStatement || stated)}
          onBack={() => {
            setNotice(null);
            setBody(null);
          }}
          onConfirm={() => void once(() => record(body))}
        >
          {body.evidenceAssetId && (
            <EvidencePreview
              key={body.evidenceAssetId}
              assetId={body.evidenceAssetId}
              onSeen={() => setSeenEvidence(body.evidenceAssetId ?? null)}
            />
          )}
          {body.evidenceAssetId && seenEvidence !== body.evidenceAssetId && (
            <p className="text-sm text-muted">증빙 이미지가 보인 뒤에 기록할 수 있습니다.</p>
          )}
          {body.evidenceAssetId && unsentImage && (
            <p className="font-semibold text-danger">
              올리지 않았거나 올리는 중인 이미지가 있습니다. 위의 이미지가 쓸 증빙이 맞는지 확인하세요.
            </p>
          )}
          <Warning text={target.warningOf(body.decision, base)} />
          <RightsDisclaimer />
          <p className="font-semibold">기록한 내용은 고치거나 지울 수 없습니다. 바꾸려면 새 기록을 더해야 합니다.</p>
          {needsStatement && !locked && (
            <>
              <label className="flex min-h-11 items-center gap-3 font-medium">
                <input
                  type="checkbox"
                  checked={stated}
                  onChange={({ target }) => setStated(target.checked)}
                  className="size-5 shrink-0 accent-accent"
                />
                <span className="min-w-0 break-words">{video?.statement}</span>
              </label>
              {!stated && <p className="text-sm text-muted">위의 확인을 직접 켠 뒤에 기록할 수 있습니다.</p>}
            </>
          )}
        </ConfirmStep>
      )}

      {/* 지우지 않고 숨겨, 고치기로 돌아오면 입력과 올리던 이미지가 남아 있게 한다 */}
      <div hidden={body !== null || closed} className="flex flex-col gap-4">
        <p className="text-sm text-muted">권리 기록은 이 채널의 REVIEWER 이상만 할 수 있습니다.</p>
        <form ref={form} method="post" onSubmit={review} className="flex flex-col gap-4">
          <Choices
            {...field('decision')}
            onChange={set('decision')}
            legend="판정"
            options={Object.entries(decisions).map(([value, label]) => ({ value, label }))}
            required
          />
          <Warning text={target.warningOf(draft.decision, base)} />
          {cleared && (
            <>
              {/* 확인 단계에서는 걷어, 늦게 온 응답이 이미 확인한 내용의 입력을 바꾸지 않게 한다 */}
              {body === null && video?.copier({
                filled: [draft.toolName, draft.licenseName, draft.source, draft.attributionText, draft.evidenceAssetId, draft.lastDay].some(Boolean),
                onCopy,
              })}
              {names.toolName && (
                <TextField {...text('toolName')} {...visible} label={names.toolName} hint="영상을 만든 서비스나 프로그램. 100자까지" required />
              )}
              <TextField {...text('licenseName')} {...visible} label={names.licenseName} hint="100자까지" required />
              <TextField {...text('source')} {...visible} label={names.source} hint={target.sourceHint} required />
              <TextField
                {...text('attributionText')}
                label="설명란 표시 문구"
                hint="영상 설명란에 적어야 하는 문구. 표시 의무가 없으면 비웁니다. 300자까지"
              />
              <EvidencePicker
                {...field('evidenceAssetId')}
                value={chosen?.assetId ?? ''}
                onChange={set('evidenceAssetId')}
                channelId={channelId}
                defaultNote={target.evidenceNote}
                options={evidence}
                {...(video && {
                  hint: '이용 조건을 본 화면을 찍은 이미지입니다. 여기에서 올리거나 이 채널에 가져온 이미지에서 고릅니다',
                  more: library.more,
                })}
              />
              <TextField
                {...text('lastDay')}
                label="쓸 수 있는 마지막 날"
                hint={`기한이 없으면 비웁니다. 이 기기의 시간대(${zone})로 다음 날 0시부터 만료로 봅니다`}
                type="date"
                min={dayOf(now)}
                max="9999-12-30"
              />
            </>
          )}
          {draft.decision !== '' && (
            <div className="flex flex-col gap-1">
              <label htmlFor={`${id}-note`} className="font-medium">
                메모
              </label>
              <textarea
                id={`${id}-note`}
                name="note"
                rows={3}
                value={note.value}
                onChange={({ target }) => set('note')(target.value)}
                className={`${input} py-2`}
                aria-invalid={note.errors.length > 0}
                aria-describedby={`${id}-note-hint ${id}-note-errors`}
              />
              <p id={`${id}-note-hint`} className="text-sm text-muted">
                500자까지. 없으면 비웁니다
              </p>
              <p id={`${id}-note-errors`} className="text-sm break-words text-danger empty:hidden">
                {note.errors.join(' ')}
              </p>
            </div>
          )}
          <button type="submit" className={primaryButton}>
            내용 확인
          </button>
        </form>
      </div>
    </section>
  );
}

function Warning({ text }: { text: string | null }) {
  return text && <p className="font-semibold text-danger">{text}</p>;
}

/** 겹치는 이미지는 앞의 이름으로 한 번만 보인다. 고른 증빙은 목록에서 빠져도 다시 찾지 않게 남긴다. */
function withPicked(options: Evidence[], picked: string): Evidence[] {
  const all = picked ? [...options, { assetId: picked, label: PICKED }] : options;
  return all.filter(({ assetId }, index) => all.findIndex((other) => other.assetId === assetId) === index);
}

function EvidencePreview({ assetId, onSeen }: { assetId: string; onSeen: () => void }) {
  const [broken, setBroken] = useState(false);
  if (broken) {
    return (
      <div role="alert" className="flex flex-col items-start gap-2">
        <p>증빙 이미지를 불러오지 못했습니다. 맞는 이미지인지 확인하지 못했습니다.</p>
        <button type="button" className={button} onClick={() => setBroken(false)}>
          다시 불러오기
        </button>
      </div>
    );
  }
  return (
    // next/image 는 쿠키 없이 서버에서 다시 받아 캐시에 남긴다
    // eslint-disable-next-line @next/next/no-img-element
    <img
      src={assetContentPath(assetId)}
      alt="고른 증빙 이미지"
      className="max-h-[50dvh] w-full rounded-lg object-contain"
      onLoad={onSeen}
      onError={() => setBroken(true)}
    />
  );
}
