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
import {
  dayOf,
  DECISIONS,
  lengthErrors,
  recordOf,
  recordTime,
  rightsBody,
  rightsDraft,
  sameRights,
  type RightsDraft,
} from '@/sounds/track';
import { ConfirmStep, settle, useConfirmStep } from './confirm-step';
import { EvidencePicker, useEvidence } from './evidence-picker';
import { localTime } from './file-parts';
import { RightsNotice, type Notice } from './rights-notice';
import { Choices, RightsDisclaimer, type Fact } from './sound-parts';
import { input, primaryButton } from './styles';
import { TextField } from './text-field';

type Body = AudioTrackRightsCreate;
type Errors = Partial<Record<keyof RightsDraft, string[]>>;

const LIMITS = { licenseName: 100, source: 500, attributionText: 300, note: 500 };

type Props = { track: AudioTrack; queryKey: string[]; now: number; onRecorded: () => void };

/** 권리 기록은 더해질 뿐 고치거나 지울 수 없다. 자동으로 다시 보내지 않고, 결과를 모르면 먼저 다시 읽는다. */
export function RightsForm({ track, queryKey, now, onRecorded }: Props) {
  const { trackId, channelId } = track;
  const id = useId();
  const client = useQueryClient();
  const { user, csrfToken } = useSession();
  const { body, setBody, notice, setNotice, busy, once, heading } = useConfirmStep<Body, Notice>();
  const [draft, setDraft] = useState(() => rightsDraft(track.rights));
  /** 사람이 보고 판단한 마지막 기록. 보내기 직전의 기록과 다르면 보내지 않는다. */
  const [base, setBase] = useState(() => recordOf(track));
  /** 틀린 칸의 이유. 그 뒤 고친 칸에는 보이지 않는다. */
  const [wrong, setWrong] = useState<{ draft: RightsDraft; errors: Errors } | null>(null);
  const idempotencyKey = useRef<string | null>(null);
  /** 응답을 잃은 요청이 있다. 뒤늦게 기록될 수 있다. */
  const lost = useRef(false);
  const form = useRef<HTMLFormElement>(null);
  const evidence = useEvidence(channelId, track.rights?.evidenceAssetId ?? null);

  const read = useMutation({ mutationFn: () => getAudioTrack(trackId) });
  const send = useMutation({
    mutationFn: ({ key, body }: { key: string; body: Body }) => confirmAudioTrackRights(trackId, body, csrfToken, key),
  });

  /** 늦게 끝난 조회나 앞 기록의 응답이 더 새로운 기록을 덮지 않게 한다. */
  async function show(next: AudioTrack) {
    await client.cancelQueries({ queryKey });
    client.setQueryData<AudioTrack>(queryKey, (now) =>
      now && recordTime(recordOf(now)) > recordTime(recordOf(next)) ? now : next,
    );
  }

  async function readAgain() {
    const latest = await settle(read.mutateAsync());
    if (latest.value) await show(latest.value);
    return latest;
  }

  function recorded() {
    void client.invalidateQueries({ queryKey: ['audio-tracks'] });
    onRecorded();
  }

  /** 새 기록을 보인 뒤 입력부터 다시 확인받는다. */
  function reconsider(latest: AudioTrack, next: Notice) {
    setBase(recordOf(latest));
    setBody(null);
    setNotice(next);
  }

  const isMine = ({ rights }: AudioTrack, body: Body) => sameRights(rights, body) && rights?.confirmedBy === user.userId;

  /** 보낸 요청의 응답을 잃었다. 다시 보내지 않고 기록을 읽어 견준다. */
  async function check(body: Body, error: ApiError) {
    const { value: latest } = await readAgain();
    if (!latest) return setNotice({ is: 'unknown', error });
    if (recordOf(latest) === base) return setNotice({ is: 'absent', error });
    if (isMine(latest, body)) return recorded();
    reconsider(latest, { is: 'other', error, record: latest.rights });
  }

  async function record(body: Body) {
    setNotice(null);
    const before = await readAgain();
    if (before.error) return setNotice({ is: 'unread', error: before.error });
    if (recordOf(before.value) !== base) {
      // 앞서 응답을 잃은 요청이 그 사이 기록됐다
      if (lost.current && isMine(before.value, body)) return recorded();
      return reconsider(before.value, { is: 'changed', record: before.value.rights });
    }

    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    idempotencyKey.current ??= newKey();
    const { value: saved, error } = await settle(send.mutateAsync({ key: idempotencyKey.current, body }));
    if (saved) {
      idempotencyKey.current = null;
      lost.current = false;
      await show(saved);
      // 같은 키의 앞 요청이 이미 기록됐으면 서버는 그때의 응답을 다시 준다. 새로 기록된 것이 아니다
      if (recordTime(recordOf(saved)) <= recordTime(base)) {
        return reconsider(before.value, { is: 'replayed', record: before.value.rights });
      }
      return recorded();
    }
    if (error.outcomeUnknown) {
      lost.current = true;
      return check(body, error);
    }
    if (error.code === 'IDEMPOTENCY_CONFLICT') {
      idempotencyKey.current = null;
      lost.current = false;
      const { value: latest } = await readAgain();
      return reconsider(latest ?? before.value, { is: 'conflict', error, record: latest?.rights });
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
  // 고른 이미지를 목록에서 지웠으면 고르지 않은 것이다
  const chosen = evidence.find(({ assetId }) => assetId === draft.evidenceAssetId);

  function review(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const errors: Errors = { note: lengthErrors(draft.note, LIMITS.note) };
    if (cleared) {
      for (const name of ['licenseName', 'source', 'attributionText'] as const) {
        errors[name] = lengthErrors(draft[name], LIMITS[name]);
      }
      if (!chosen) errors.evidenceAssetId = ['증빙 이미지를 고르세요'];
    }
    if (Object.values(errors).some((reasons) => reasons.length > 0)) {
      flushSync(() => setWrong({ draft, errors }));
      const first = form.current?.querySelector<HTMLElement>('[aria-invalid=true]');
      return (first?.matches('[role=radiogroup]') ? first.querySelector('input') : first)?.focus();
    }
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
          ['증빙', chosen?.label],
        ] as Fact[])
      : []),
    ['메모', body.note ?? '없음'],
  ];

  return (
    <section className="flex flex-col gap-4">
      <h2 ref={heading} tabIndex={-1} className="text-lg font-semibold">
        {body ? '이 내용으로 기록할까요?' : '권리 기록하기'}
      </h2>
      <RightsNotice
        notice={notice}
        busy={busy}
        onCheck={() => body && notice?.is === 'unknown' && void once(() => check(body, notice.error))}
      />

      {body && (
        <ConfirmStep
          facts={facts(body)}
          action="기록"
          busy={busy}
          locked={notice?.is === 'unknown'}
          onBack={() => {
            setNotice(null);
            setBody(null);
          }}
          onConfirm={() => void once(() => record(body))}
        >
          {body.evidenceAssetId && <EvidencePreview key={body.evidenceAssetId} assetId={body.evidenceAssetId} />}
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

function EvidencePreview({ assetId }: { assetId: string }) {
  const [broken, setBroken] = useState(false);
  if (broken) return <p role="alert">증빙 이미지를 불러오지 못했습니다. 맞는 이미지인지 확인하지 못했습니다.</p>;
  return (
    // next/image 는 쿠키 없이 서버에서 다시 받아 캐시에 남긴다
    // eslint-disable-next-line @next/next/no-img-element
    <img
      src={assetContentPath(assetId)}
      alt="고른 증빙 이미지"
      className="max-h-[50dvh] w-full rounded-lg object-contain"
      onError={() => setBroken(true)}
    />
  );
}
