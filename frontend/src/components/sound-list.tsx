'use client';

import { useInfiniteQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useState } from 'react';
import { listAudioTracks, type AudioTrack, type AudioTrackKind } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { needsCheck, PURPOSES, rightsState, TRACK_KINDS } from '@/sounds/track';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { RightsBadge, seconds } from './sound-parts';
import { button, heading } from './styles';
import { useSlug } from './use-channels';
import { useNow } from './use-now';

const FILTERS: [AudioTrackKind | null, string][] = [
  [null, '전체'],
  ['MUSIC', TRACK_KINDS.MUSIC],
  ['EFFECT', TRACK_KINDS.EFFECT],
];

export function SoundList() {
  const channelId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      {UUID.test(channelId) ? (
        <Sounds key={channelId} channelId={channelId} />
      ) : (
        <>
          <h1 className={heading}>음악과 효과음</h1>
          <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Sounds({ channelId }: { channelId: string }) {
  const { user } = useSession();
  const slug = useSlug(channelId);
  const now = useNow();
  const [kind, setKind] = useState<AudioTrackKind | null>(null);
  const sounds = useInfiniteQuery({
    queryKey: ['audio-tracks', user.userId, channelId, kind],
    queryFn: ({ pageParam, signal }) => listAudioTracks(channelId, { kind, cursor: pageParam }, signal),
    initialPageParam: null as string | null,
    getNextPageParam: (last) => last.nextCursor,
  });
  const items = sounds.data?.pages.flatMap((loaded) => loaded.items);
  const toCheck = items?.filter(({ rights }) => needsCheck(rightsState(rights, now))).length ?? 0;

  return (
    <>
      <h1 className={heading}>
        음악과 효과음 <span className="font-normal break-all text-muted">{slug}</span>
      </h1>
      <p className="text-sm text-muted">
        <Link href="/files" className="underline">
          파일 가져오기
        </Link>
        에서 음성 파일을 가져온 뒤 그 파일의 &ldquo;음악·효과음으로 등록&rdquo;을 누르면 여기에 보입니다.
      </p>
      <div role="group" aria-label="종류" className="flex flex-wrap gap-2">
        {FILTERS.map(([value, name]) => (
          <button
            key={name}
            type="button"
            className={`${button} aria-pressed:border-2 aria-pressed:border-accent aria-pressed:font-semibold`}
            aria-pressed={kind === value}
            onClick={() => setKind(value)}
          >
            {name}
          </button>
        ))}
      </div>
      {sounds.isPending && <p role="status">소리를 불러오는 중입니다</p>}
      {items?.length === 0 && <p>{kind === null ? '등록한 소리가 없습니다' : `등록한 ${TRACK_KINDS[kind]}이 없습니다`}</p>}
      {items && items.length > 0 && (
        <>
          <p>
            불러온 {items.length}개 중 권리를 확인할 소리 {toCheck}개
            <span className="block text-sm text-muted">
              기록이 없거나 기한이 지났거나 30일 안에 만료되는 소리입니다.
              {sounds.hasNextPage && ' 아직 불러오지 않은 소리는 세지 않았습니다.'}
            </span>
          </p>
          <ul className="flex flex-col gap-3">
            {items.map((track) => (
              <SoundItem key={track.trackId} track={track} now={now} />
            ))}
          </ul>
        </>
      )}
      {sounds.error && (
        <ErrorNotice error={sounds.error}>
          {!sounds.isFetchNextPageError && sounds.error.status !== 404 && (
            <button type="button" className={button} onClick={() => void sounds.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {sounds.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={sounds.isFetchingNextPage}
          onClick={() => void sounds.fetchNextPage()}
        >
          {sounds.isFetchingNextPage ? '불러오는 중' : '더 보기'}
        </button>
      )}
    </>
  );
}

function SoundItem({ track, now }: { track: AudioTrack; now: number }) {
  const { kind, mood, bpm, loudnessLufs, effectPurpose } = track;
  const traits =
    kind === 'MUSIC'
      ? [mood, bpm !== null && `${bpm} BPM`, `${loudnessLufs} LUFS`]
      : [effectPurpose && PURPOSES[effectPurpose]];
  return (
    <li className="flex flex-col items-start gap-2 rounded-lg border border-line bg-panel p-4">
      <p className="font-semibold break-all">{track.title}</p>
      <p className="text-sm break-words text-muted">
        {[TRACK_KINDS[kind], seconds(track.durationMs), ...traits].filter(Boolean).join(' · ')}
      </p>
      <RightsBadge rights={track.rights} now={now} />
      <Link href={`/sounds/view?id=${track.trackId}`} aria-label={`${track.title} 상세`} className={button}>
        상세
      </Link>
    </li>
  );
}
