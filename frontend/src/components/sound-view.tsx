'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState } from 'react';
import { confirmAudioTrackRights, getAudioTrack, type AudioTrack } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { recordOf, rightsBody, rightsDraft } from '@/sounds/track';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { RightsForm } from './rights-form';
import {
  Facts,
  openFile,
  RightsBadge,
  RightsDisclaimer,
  RightsFacts,
  seconds,
  SOUND_NAMES,
  traitFacts,
} from './sound-parts';
import { button, heading, sectionHeading } from './styles';
import { useChannelName } from './use-channels';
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
  const client = useQueryClient();
  const queryKey = ['audio-track', user.userId, trackId];
  const { data: track, error, refetch } = useQuery({
    queryKey,
    queryFn: ({ signal }) => getAudioTrack(trackId, signal),
  });
  // 조회와 같은 곳에 둔다. 아래에 두면 기록한 직후 새로 여는 폼이 한 번은 앞의 기록을 받아 그것을 기준으로 삼는다
  const [recorded, setRecorded] = useState<Recorded>({ count: 0, record: null });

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
          onRecorded={(saved) => {
            void client.invalidateQueries({ queryKey: ['audio-tracks'] });
            client.removeQueries({ queryKey: ['asset', user.userId, saved.assetId] });
            setRecorded(({ count }) => ({ count: count + 1, record: recordOf(saved) }));
          }}
        />
      )}
      <Link href={track ? `/channels/sounds?id=${track.channelId}` : '/channels'} className={button}>
        {track ? '이 채널의 음악과 효과음' : '채널 목록'}
      </Link>
    </>
  );
}

/** 이 화면에서 기록한 횟수와 마지막으로 남긴 기록. 기록할 때마다 폼을 새로 연다. */
type Recorded = { count: number; record: string | null };

type DetailsProps = {
  track: AudioTrack;
  queryKey: string[];
  recorded: Recorded;
  onRecorded: (saved: AudioTrack) => void;
};

function Details({ track, queryKey, recorded, onRecorded }: DetailsProps) {
  const nameOfChannel = useChannelName(track.channelId);
  const now = useNow();
  const title = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (recorded.count > 0) title.current?.focus();
  }, [recorded.count]);

  return (
    <>
      <Facts
        facts={[
          ...traitFacts(track),
          ['길이', seconds(track.durationMs)],
          ['채널', nameOfChannel],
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
        <h2 ref={title} tabIndex={-1} className={sectionHeading}>
          마지막 권리 기록
        </h2>
        {/* 그 뒤 다른 사람이 남긴 기록을 내가 한 것으로 읽지 않게 한다 */}
        {recorded.count > 0 && recorded.record === recordOf(track) && (
          <p key={recorded.count} role="status">
            기록했습니다
          </p>
        )}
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
      <RightsForm
        key={recorded.count}
        target={{
          id: track.trackId,
          channelId: track.channelId,
          queryKey,
          read: () => getAudioTrack(track.trackId),
          send: (body, csrfToken, key) => confirmAudioTrackRights(track.trackId, body, csrfToken, key),
          toDraft: rightsDraft,
          toBody: rightsBody,
          names: SOUND_NAMES,
          sourceHint: '받은 곳의 주소나 이름. 500자까지',
          evidenceNote: `${track.title} 이용 조건`,
          warningOf: (decision) => (decision === 'NOT_PUBLISHABLE' ? '이 소리를 쓴 영상도 공개할 수 없게 됩니다.' : null),
        }}
        saved={track}
        now={now}
        onRecorded={onRecorded}
      />
    </>
  );
}
