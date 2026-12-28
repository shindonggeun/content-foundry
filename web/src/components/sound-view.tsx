'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState } from 'react';
import { getAudioTrack, type AudioTrack } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { RightsForm } from './rights-form';
import { Facts, openFile, RightsBadge, RightsDisclaimer, RightsFacts, seconds, traitFacts } from './sound-parts';
import { button, heading } from './styles';
import { useSlug } from './use-channels';
import { useNow } from './use-now';

export function SoundView() {
  const trackId = useSearchParams()?.get('id') ?? '';
  if (UUID.test(trackId)) return <Sound key={trackId} trackId={trackId} />;
  return (
    <>
      <h1 className={heading}>음악과 효과음</h1>
      <p>소리를 찾을 수 없습니다. 주소를 확인하세요</p>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Sound({ trackId }: { trackId: string }) {
  const { user } = useSession();
  const queryKey = ['audio-track', user.userId, trackId];
  const { data: track, error, refetch } = useQuery({
    queryKey,
    queryFn: ({ signal }) => getAudioTrack(trackId, signal),
  });
  // 조회와 같은 곳에 둔다. 아래에 두면 기록한 직후 새로 여는 폼이 한 번은 앞의 기록을 받아 그것을 기준으로 삼는다
  const [recorded, setRecorded] = useState(0);

  return (
    <>
      <h1 className={`${heading} break-words`}>{track?.title ?? '음악과 효과음'}</h1>
      {error && (
        <ErrorNotice error={error}>
          {track && <p>최신 내용을 읽지 못해 앞서 읽은 내용을 보이고 있습니다.</p>}
          {error.status !== 404 && (
            <button type="button" className={button} onClick={() => void refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {!track && !error && <p role="status">소리를 불러오는 중입니다</p>}
      {track && (
        <Details
          track={track}
          queryKey={queryKey}
          recorded={recorded}
          onRecorded={() => setRecorded((count) => count + 1)}
        />
      )}
      <Link href={track ? `/channels/sounds?id=${track.channelId}` : '/channels'} className={button}>
        {track ? '이 채널의 음악과 효과음' : '채널 목록'}
      </Link>
    </>
  );
}

type DetailsProps = {
  track: AudioTrack;
  queryKey: string[];
  /** 이 화면에서 기록한 횟수. 기록할 때마다 폼을 새로 연다. */
  recorded: number;
  onRecorded: () => void;
};

function Details({ track, queryKey, recorded, onRecorded }: DetailsProps) {
  const slug = useSlug(track.channelId);
  const now = useNow();
  const title = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (recorded > 0) title.current?.focus();
  }, [recorded]);

  return (
    <>
      <Facts
        facts={[
          ...traitFacts(track),
          ['길이', seconds(track.durationMs)],
          ['채널', slug],
          ['등록', localTime(track.createdAt)],
          [
            '파일',
            <Link key="file" href={`/files/view?id=${track.assetId}`} className={openFile}>
              파일 열기
            </Link>,
          ],
        ]}
      />
      <section className="flex flex-col gap-4">
        <h2 ref={title} tabIndex={-1} className="text-lg font-semibold">
          마지막 권리 기록
        </h2>
        {recorded > 0 && <p role="status">기록했습니다</p>}
        <p>
          <RightsBadge rights={track.rights} now={now} />
        </p>
        {track.rights && (
          <>
            <RightsFacts rights={track.rights} />
            <p className="text-sm text-muted">그 앞의 기록이 있으면 서버에 남아 있지만 아직 이 화면에서 볼 수 없습니다.</p>
          </>
        )}
        <RightsDisclaimer />
      </section>
      <RightsForm key={recorded} track={track} queryKey={queryKey} now={now} onRecorded={onRecorded} />
    </>
  );
}
