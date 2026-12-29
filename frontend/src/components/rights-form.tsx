import { useMutation, useQueryClient } from '@tanstack/react-query';
import { useId, useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import {
  assetContentPath,
  confirmAudioTrackRights,
  getAudioTrack,
  newKey,
  type ApiError,
  type AudioTrack,
  type AudioTrackRightsCreate,
} from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { attemptsOf } from '@/sounds/attempts';
import {
  dayOf,
  DECISIONS,
  recordOf,
  recordTime,
  rightsBody,
  rightsDraft,
  sameRights,
  textErrors,
  type RightsDraft,
} from '@/sounds/track';
import { ConfirmStep, settle, useConfirmStep } from './confirm-step';
import { EvidencePicker, useEvidence } from './evidence-picker';
import { localTime } from './file-parts';
import { RightsNotice, type Notice } from './rights-notice';
import { Choices, RightsDisclaimer, type Fact } from './sound-parts';
import { button, input, primaryButton, sectionHeading } from './styles';
import { TextField } from './text-field';

type Body = AudioTrackRightsCreate;
type Errors = Partial<Record<keyof RightsDraft, string[]>>;

const LIMITS = { licenseName: 100, source: 500, attributionText: 300, note: 500 };

type Props = { track: AudioTrack; queryKey: string[]; now: number; onRecorded: (record: string | null) => void };

/** 권리 기록은 더해질 뿐 고치거나 지울 수 없다. 자동으로 다시 보내지 않고, 결과를 모르면 먼저 다시 읽는다. */
export function RightsForm({ track, queryKey, now, onRecorded }: Props) {
  const { trackId, channelId } = track;
  const id = useId();
  const client = useQueryClient();
  const { user, csrfToken } = useSession();
  const attempts = attemptsOf(client);
  const attemptId = `${user.userId}/${trackId}`;
  /** 앞서 이 화면을 떠날 때 결과를 몰랐던 요청. 그 내용의 확인 단계부터 다시 연다. */
  const [left] = useState(() => {
    const attempt = attempts.get(attemptId);
    return attempt?.unsettled ? attempt : null;
  });
  const { body, setBody, notice, setNotice, busy, once, heading } = useConfirmStep<Body, Notice>(
    left && { body: left.body, notice: { is: 'left' } },
  );
  const [draft, setDraft] = useState(() => left?.draft ?? rightsDraft(track.rights));
  /** 사람이 보고 판단한 마지막 기록. 보내기 직전의 기록과 다르면 보내지 않는다. */
  const [base, setBase] = useState(() => (left ? left.base : recordOf(track)));
  /** 틀린 칸의 이유. 그 뒤 고친 칸에는 보이지 않는다. */
  const [wrong, setWrong] = useState<{ draft: RightsDraft; errors: Errors } | null>(null);
  /** 이미지를 골라 놓고 올리지 않았거나 아직 올리는 중에 확인 단계로 왔다. */
  const [unsentImage, setUnsentImage] = useState(false);
  const [seenEvidence, setSeenEvidence] = useState<string | null>(null);
  const form = useRef<HTMLFormElement>(null);
  const { options: evidence, uploading } = useEvidence(channelId, track.rights?.evidenceAssetId ?? null);

  const read = useMutation({ mutationFn: () => getAudioTrack(trackId) });
  const send = useMutation({
    mutationFn: ({ key, body }: { key: string; body: Body }) => confirmAudioTrackRights(trackId, body, csrfToken, key),
  });

  /** 늦게 끝난 조회가 새 기록을 덮지 않게 한다. */
  async function show(next: AudioTrack) {
    await client.cancelQueries({ queryKey });
    client.setQueryData<AudioTrack>(queryKey, next);
  }

  async function readAgain() {
    const latest = await settle(read.mutateAsync());
    if (latest.value) await show(latest.value);
    return latest;
  }

  function recorded(saved: AudioTrack) {
    attempts.delete(attemptId);
    void client.invalidateQueries({ queryKey: ['audio-tracks'] });
    // 파일 화면으로 돌아갔을 때 앞 판정을 잠깐이라도 보이지 않는다
    client.removeQueries({ queryKey: ['assets'] });
    client.removeQueries({ queryKey: ['asset', user.userId, saved.assetId] });
    onRecorded(recordOf(saved));
  }

  /** 새 기록을 보인 뒤 입력부터 다시 확인받는다. */
  function reconsider(latest: AudioTrack, next: Notice) {
    setBase(recordOf(latest));
    setBody(null);
    setNotice(next);
  }

  const isMine = ({ rights }: AudioTrack, body: Body) => sameRights(rights, body) && rights?.confirmedBy === user.userId;

  /** 보낸 요청의 응답을 잃었다. 다시 보내지 않고 기록을 읽어 견준다. */
  async function check(body: Body, error: ApiError | null) {
    const { value: latest } = await readAgain();
    if (!latest) return setNotice(error ? { is: 'unknown', error } : { is: 'left' });
    if (recordOf(latest) === base) return setNotice({ is: 'absent', error });
    if (isMine(latest, body)) return recorded(latest);
    reconsider(latest, { is: 'other', error, record: latest.rights });
  }

  async function record(body: Body) {
    setNotice(null);
    const before = await readAgain();
    if (before.error) return setNotice({ is: 'unread', error: before.error });
    if (recordOf(before.value) !== base) {
      // 앞서 응답을 잃은 요청이 그 사이 기록됐다
      if (attempts.get(attemptId)?.unsettled && isMine(before.value, body)) return recorded(before.value);
      return reconsider(before.value, { is: 'changed', record: before.value.rights });
    }

    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    const earlier = attempts.get(attemptId);
    const idempotencyKey = earlier?.idempotencyKey ?? newKey();
    attempts.set(attemptId, { idempotencyKey, body, draft, base, unsettled: true });
    const { value: saved, error } = await settle(send.mutateAsync({ key: idempotencyKey, body }));
    if (saved) {
      // 같은 키의 앞 요청이 이미 기록됐으면 서버는 그때의 응답을 다시 준다. 그 뒤의 기록이 있는지 다시 본다
      if (recordTime(recordOf(saved)) < recordTime(base)) {
        attempts.delete(attemptId);
        const { value: latest } = await readAgain();
        if (latest && recordOf(latest) === recordOf(saved)) return recorded(latest);
        return reconsider(latest ?? before.value, { is: 'replayed', record: latest?.rights });
      }
      await show(saved);
      return recorded(saved);
    }
    if (error.outcomeUnknown) return check(body, error);
    if (error.code === 'IDEMPOTENCY_CONFLICT') {
      attempts.delete(attemptId);
      const { value: latest } = await readAgain();
      return reconsider(latest ?? before.value, { is: 'conflict', error, record: latest?.rights });
    }
    // 이 요청은 거절됐지만 같은 키로 앞서 보낸 것의 결과는 여전히 모를 수 있다
    attempts.set(attemptId, { idempotencyKey, body, draft, base, unsettled: earlier?.unsettled ?? false });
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
      for (const name of ['licenseName', 'source', 'attributionText'] as const) {
        errors[name] = textErrors(draft[name], LIMITS[name]);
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
    setBody(rightsBody(draft));
  }

  const set = (name: keyof RightsDraft) => (value: string) => setDraft({ ...draft, [name]: value });
  const field = (name: keyof RightsDraft) => ({
    name,
    value: draft[name],
    errors: wrong?.draft[name] === draft[name] ? (wrong.errors[name] ?? []) : [],
  });
  const text = (name: keyof RightsDraft) => ({
    ...field(name),
    onChange: ({ target }: { target: HTMLInputElement }) => set(name)(target.value),
  });
  const visible = { title: '공백이 아닌 글자', pattern: '.*\\S.*' };
  const zone = Intl.DateTimeFormat().resolvedOptions().timeZone;
  const note = field('note');

  const facts = (body: Body): Fact[] => [
    ['판정', DECISIONS[body.decision]],
    ...(body.decision === 'CLEARED'
      ? ([
          ['라이선스 이름', body.licenseName],
          ['출처', body.source],
          ['설명란 표시 문구', body.attributionText ?? '적지 않음'],
          ['만료', body.expiresAt ? `${localTime(body.expiresAt)}부터 만료로 봅니다 (${zone})` : '기한 없음'],
          ['증빙', chosen?.label ?? body.evidenceAssetId],
        ] as Fact[])
      : []),
    ['메모', body.note ?? '없음'],
  ];

  return (
    <section className="flex flex-col gap-4">
      <h2 ref={heading} tabIndex={-1} className={sectionHeading}>
        {body ? '이 내용으로 기록할까요?' : '권리 기록하기'}
      </h2>
      <RightsNotice
        notice={notice}
        busy={busy}
        onCheck={() => body && void once(() => check(body, notice?.is === 'unknown' ? notice.error : null))}
      />

      {body && (
        <ConfirmStep
          facts={facts(body)}
          action="기록"
          busy={busy}
          locked={notice?.is === 'unknown' || notice?.is === 'left'}
          ready={!body.evidenceAssetId || seenEvidence === body.evidenceAssetId}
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
          {body.decision === 'NOT_PUBLISHABLE' && <BlockedWarning />}
          <RightsDisclaimer />
          <p className="font-semibold">기록한 내용은 고치거나 지울 수 없습니다. 바꾸려면 새 기록을 더해야 합니다.</p>
        </ConfirmStep>
      )}

      {/* 지우지 않고 숨겨, 고치기로 돌아오면 입력과 올리던 이미지가 남아 있게 한다 */}
      <div hidden={body !== null} className="flex flex-col gap-4">
        <p className="text-sm text-muted">권리 기록은 이 채널의 REVIEWER 이상만 할 수 있습니다.</p>
        <form ref={form} method="post" onSubmit={review} className="flex flex-col gap-4">
          <Choices
            {...field('decision')}
            onChange={set('decision')}
            legend="판정"
            options={Object.entries(DECISIONS).map(([value, label]) => ({ value, label }))}
            required
          />
          {draft.decision === 'NOT_PUBLISHABLE' && <BlockedWarning />}
          {cleared && (
            <>
              <TextField {...text('licenseName')} {...visible} label="라이선스 이름" hint="100자까지" required />
              <TextField {...text('source')} {...visible} label="출처" hint="받은 곳의 주소나 이름. 500자까지" required />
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
                defaultNote={`${track.title} 이용 조건`}
                options={evidence}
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

function BlockedWarning() {
  return <p className="font-semibold text-danger">이 소리를 쓴 영상도 공개할 수 없게 됩니다.</p>;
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
