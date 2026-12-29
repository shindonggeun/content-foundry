'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import {
  createAudioTrack,
  getAsset,
  listAudioTracks,
  newKey,
  type ApiError,
  type Asset,
  type AudioTrack,
  type AudioTrackCreate,
} from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { EFFECT_MAX_MS, PURPOSES, textErrors, tidy, TRACK_KINDS } from '@/sounds/track';
import { UUID } from './asset-view';
import { ConfirmStep, settle, useConfirmStep } from './confirm-step';
import { ErrorNotice } from './error-notice';
import { fileSize } from './file-parts';
import { Choices, Facts, seconds, traitFacts, type Fact } from './sound-parts';
import { button, heading, primaryButton, sectionHeading } from './styles';
import { TextField } from './text-field';

type Draft = Record<'kind' | 'title' | 'mood' | 'loudnessLufs' | 'bpm' | 'effectPurpose', string>;
type Notice =
  | { is: 'refused' | 'absent' | 'unknown'; error: ApiError }
  | { is: 'registered'; track: AudioTrack; how: keyof typeof REGISTERED };

const REGISTERED = {
  sent: '등록했습니다. 상세 화면을 여는 중입니다',
  found: '응답을 받지 못해 목록에서 확인했습니다. 등록된 값은 상세에서 확인하세요',
  already: '앞서 등록한 파일입니다. 이번에 적은 내용은 등록되지 않았습니다. 등록된 값은 상세에서 확인하세요',
  conflict: '앞서 보낸 내용으로 등록됐습니다. 고친 내용은 등록되지 않았습니다. 등록된 값은 상세에서 확인하세요',
};

const EMPTY: Draft = { kind: '', title: '', mood: '', loudnessLufs: '', bpm: '', effectPurpose: '' };

/** 종류에 맞지 않는 필드는 보내지 않는다. */
function toBody(assetId: string, draft: Draft): AudioTrackCreate {
  const title = tidy(draft.title);
  if (draft.kind === 'EFFECT') {
    return { assetId, kind: 'EFFECT', title, effectPurpose: draft.effectPurpose as AudioTrackCreate['effectPurpose'] };
  }
  return {
    assetId,
    kind: 'MUSIC',
    title,
    mood: draft.mood,
    loudnessLufs: Number(draft.loudnessLufs),
    ...(draft.bpm && { bpm: Number(draft.bpm) }),
  };
}

export function SoundRegister() {
  const assetId = useSearchParams()?.get('asset') ?? '';
  return (
    <>
      <h1 className={heading}>음악·효과음 등록</h1>
      {UUID.test(assetId) ? (
        <Source key={assetId} assetId={assetId} />
      ) : (
        <>
          <p>파일을 찾을 수 없습니다. 주소를 확인하세요</p>
          <Link href="/files" className={button}>
            파일 가져오기
          </Link>
        </>
      )}
    </>
  );
}

function Source({ assetId }: { assetId: string }) {
  const { user } = useSession();
  const { data: asset, error, refetch } = useQuery({
    queryKey: ['asset', user.userId, assetId],
    queryFn: ({ signal }) => getAsset(assetId, signal),
    refetchOnWindowFocus: false,
  });

  if (!asset) {
    return error ? (
      <ErrorNotice error={error}>
        {error.status !== 404 && (
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 시도
          </button>
        )}
      </ErrorNotice>
    ) : (
      <p role="status">파일을 불러오는 중입니다</p>
    );
  }
  return (
    <>
      {asset.kind !== 'AUDIO' ? (
        <p>음성 파일만 음악이나 효과음으로 등록할 수 있습니다</p>
      ) : asset.status !== 'READY' ? (
        <p>확정한 파일만 등록할 수 있습니다</p>
      ) : (
        <RegisterForm asset={asset} />
      )}
      <Link href={`/channels/sounds?id=${asset.channelId}`} className={button}>
        이 채널의 음악과 효과음
      </Link>
      <Link href={`/files/view?id=${assetId}`} className={button}>
        파일 보기
      </Link>
    </>
  );
}

function RegisterForm({ asset }: { asset: Asset }) {
  const { assetId, channelId, durationMs } = asset;
  const client = useQueryClient();
  const router = useRouter();
  const { user, csrfToken } = useSession();
  const { body, setBody, notice, setNotice, busy, once, heading: title } = useConfirmStep<AudioTrackCreate, Notice>();
  const [draft, setDraft] = useState(EMPTY);
  /** 틀린 칸의 이유. 그 뒤 고친 칸에는 보이지 않는다. */
  const [wrong, setWrong] = useState<{ draft: Draft; errors: Record<string, string[]> } | null>(null);
  const idempotencyKey = useRef<string | null>(null);
  const form = useRef<HTMLFormElement>(null);

  const send = useMutation({
    mutationFn: ({ key, body }: { key: string; body: AudioTrackCreate }) => createAudioTrack(channelId, body, csrfToken, key),
  });
  const search = useMutation({ mutationFn: () => listAudioTracks(channelId) });

  function registered(track: AudioTrack, how: keyof typeof REGISTERED) {
    idempotencyKey.current = null;
    client.setQueryData(['audio-track', user.userId, track.trackId], track);
    void client.invalidateQueries({ queryKey: ['audio-tracks'] });
    setNotice({ is: 'registered', track, how });
  }

  /** 다시 보내지 않고 목록에서 찾는다. 최근에 등록한 것부터 오고 파일 하나는 한 번만 등록된다. */
  async function find(error: ApiError) {
    const listed = await settle(search.mutateAsync());
    if (listed.error) return setNotice({ is: 'unknown', error });
    const track = listed.value.items.find((item) => item.assetId === assetId);
    if (track) registered(track, error.code === 'IDEMPOTENCY_CONFLICT' ? 'conflict' : 'found');
    else setNotice({ is: 'absent', error });
  }

  async function register(body: AudioTrackCreate) {
    setNotice(null);
    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    idempotencyKey.current ??= newKey();
    const { value: track, error } = await settle(send.mutateAsync({ key: idempotencyKey.current, body }));
    if (track) {
      registered(track, 'sent');
      // 뒤로 갔을 때 이미 등록한 파일의 폼이 다시 열리지 않게 한다
      return router.replace(`/sounds/view?id=${track.trackId}`);
    }
    if (error.outcomeUnknown) return find(error);
    if (error.code === 'IDEMPOTENCY_CONFLICT') {
      idempotencyKey.current = null;
      return find(error);
    }
    // 이미 등록한 파일이면 그 소리로 안내한다
    if (error.details.some(({ path }) => path === '/assetId')) {
      const { value: listed } = await settle(search.mutateAsync());
      const existing = listed?.items.find((item) => item.assetId === assetId);
      if (existing) return registered(existing, 'already');
    }
    // 세션 문제는 그대로 다시 누르면 된다. 나머지는 고칠 수 있게 입력으로 돌아간다
    if (error.status !== 401 && error.code !== 'CSRF_TOKEN_INVALID') {
      const errors: Record<string, string[]> = {};
      for (const { path, reason } of error.details) (errors[path.slice(1)] ??= []).push(reason);
      setWrong({ draft, errors });
      setBody(null);
    }
    setNotice({ is: 'refused', error });
  }

  function review(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    const errors = { title: textErrors(draft.title, 100) };
    if (errors.title.length > 0) {
      flushSync(() => setWrong({ draft, errors }));
      return form.current?.querySelector<HTMLElement>('[aria-invalid=true]')?.focus();
    }
    setNotice(null);
    setBody(toBody(assetId, draft));
  }

  const field = (name: keyof Draft) => ({
    name,
    value: draft[name],
    errors: wrong?.draft[name] === draft[name] ? (wrong.errors[name] ?? []) : [],
  });
  const text = (name: keyof Draft) => ({
    ...field(name),
    onChange: ({ target }: { target: HTMLInputElement }) => setDraft({ ...draft, [name]: target.value }),
  });
  const choice = (name: keyof Draft) => ({
    ...field(name),
    onChange: (value: string) => setDraft({ ...draft, [name]: value }),
  });
  const tooLong = durationMs !== null && durationMs > EFFECT_MAX_MS;
  const file: Fact[] = [
    ['파일', `${asset.mediaType}, ${fileSize(asset.sizeBytes)}`],
    ...(durationMs === null ? [] : ([['길이', seconds(durationMs)]] as Fact[])),
    ['출처 메모', asset.sourceNote ?? '없음'],
  ];

  if (notice?.is === 'registered') {
    return (
      <section className="flex flex-col gap-4">
        <h2 ref={title} tabIndex={-1} className={sectionHeading}>
          이 파일은 등록돼 있습니다
        </h2>
        <p role="status">
          {REGISTERED[notice.how]}
        </p>
        <Link href={`/sounds/view?id=${notice.track.trackId}`} className={primaryButton}>
          {notice.track.title} 상세
        </Link>
      </section>
    );
  }
  const conflict = notice?.error.code === 'IDEMPOTENCY_CONFLICT';
  return (
    <section className="flex flex-col gap-4">
      <h2 ref={title} tabIndex={-1} className={sectionHeading}>
        {body ? '이 내용으로 등록할까요?' : '등록할 내용'}
      </h2>
      {notice && (
        <ErrorNotice error={notice.error}>
          {conflict && <p>고친 내용은 등록되지 않았습니다.</p>}
          {notice.is === 'absent' && (
            <p>
              {conflict
                ? '최근에 등록한 소리에서 이 파일을 찾지 못했습니다. 채널의 목록을 확인하세요.'
                : '목록을 다시 읽어 보니 아직 등록되지 않았습니다. 그대로 다시 누르면 중복 없이 등록합니다.'}
            </p>
          )}
          {notice.is === 'unknown' && (
            <>
              <p>
                {!conflict && '등록됐는지 알 수 없습니다. '}
                목록을 다시 읽지 못했습니다. 다시 보내지 말고 확인하세요.
              </p>
              <button
                type="button"
                className={`${button} aria-disabled:opacity-60`}
                aria-disabled={busy}
                onClick={() => void once(() => find(notice.error))}
              >
                {busy ? '확인하는 중' : '다시 확인'}
              </button>
            </>
          )}
          {notice.is === 'refused' && notice.error.code === 'CHANNEL_ACCESS_DENIED' && (
            <p>등록은 이 채널의 EDITOR 이상만 할 수 있습니다.</p>
          )}
          {notice.is === 'refused' && <p>보낸 내용은 등록되지 않았습니다. 입력은 그대로 있습니다.</p>}
        </ErrorNotice>
      )}

      {body && (
        <ConfirmStep
          facts={[['제목', body.title], ...traitFacts(body), ...file]}
          action="등록"
          busy={busy}
          locked={notice?.is === 'unknown'}
          onBack={() => {
            setNotice(null);
            setBody(null);
          }}
          onConfirm={() => void once(() => register(body))}
        >
          <p className="font-semibold">등록한 값은 고칠 수 없습니다. 틀리면 파일을 새로 가져와 다시 등록해야 합니다.</p>
          <p className="text-sm text-muted">
            틀린 소리를 이미 사용 가능으로 기록했으면 그 소리에 사용 불가도 기록해야 영상에 더 쓰이지 않습니다. 그러면 그
            소리를 쓴 영상도 공개할 수 없게 됩니다.
          </p>
        </ConfirmStep>
      )}

      {/* 지우지 않고 숨겨, 고치기로 돌아오면 입력이 남아 있게 한다 */}
      <div hidden={body !== null} className="flex flex-col gap-4">
        <p className="text-sm text-muted">
          등록은 이 채널의 EDITOR 이상만 할 수 있습니다. 파일 하나는 한 번만 등록하고, 등록한 값은 고칠 수 없습니다.
        </p>
        <Facts facts={file} />
        <form ref={form} method="post" onSubmit={review} className="flex flex-col gap-4">
          <Choices
            {...choice('kind')}
            legend="종류"
            options={[
              { value: 'MUSIC', label: TRACK_KINDS.MUSIC },
              { value: 'EFFECT', label: TRACK_KINDS.EFFECT, disabled: tooLong },
            ]}
            hint={
              tooLong && durationMs !== null
                ? `효과음은 5초까지라 고를 수 없습니다. 이 파일은 ${seconds(durationMs)}입니다`
                : '효과음은 5초까지입니다'
            }
            required
          />
          <TextField
            {...text('title')}
            label="제목"
            hint="목록에서 알아볼 이름. 100자까지"
            title="공백이 아닌 글자"
            pattern=".*\S.*"
            required
          />
          {draft.kind === 'MUSIC' && (
            <>
              <TextField
                {...text('mood')}
                label="분위기"
                hint="영문 소문자와 숫자, 사이의 하이픈. 32자까지. 음악을 고를 때 글자 그대로 비교합니다"
                title="영문 소문자와 숫자, 사이의 하이픈"
                pattern="[a-z0-9]+(-[a-z0-9]+)*"
                maxLength={32}
                required
              />
              <TextField
                {...text('loudnessLufs')}
                label="통합 음량(LUFS)"
                hint="-70~0. 저장소에서 npm --prefix workers/render run measure-audio -- <파일> 로 잰 값을 적습니다. 소수점은 올립니다(-14.6 이면 -14)"
                type="number"
                min={-70}
                max={0}
                step={1}
                required
              />
              <TextField {...text('bpm')} label="빠르기(BPM)" hint="20~300. 모르면 비웁니다" type="number" min={20} max={300} step={1} />
            </>
          )}
          {draft.kind === 'EFFECT' && (
            <Choices
              {...choice('effectPurpose')}
              legend="쓰는 자리"
              options={Object.entries(PURPOSES).map(([value, label]) => ({ value, label }))}
              required
            />
          )}
          <button type="submit" className={primaryButton}>
            내용 확인
          </button>
        </form>
      </div>
    </section>
  );
}
