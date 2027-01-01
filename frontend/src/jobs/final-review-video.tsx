import { useQuery } from '@tanstack/react-query';
import { useRef, type SyntheticEvent } from 'react';
import { assetContentPath, checkAssetContent } from '@/api/client';
import type { FinalReviewVideo } from '@/api/final-review';
import { ErrorNotice } from '@/components/error-notice';
import { localTime, StorageHint } from '@/components/file-parts';
import { Facts, seconds } from '@/components/sound-parts';
import { button, section, sectionHeading } from '@/components/styles';
import { useSession } from '@/session/auth-gate';

/** 완성본 파일마다 이 화면에서 있었던 일. */
export type Clip = {
  /** 재생하지 못했다. */
  broken?: boolean;
  /** 재생하지 못한 뒤 물어보니 파일은 받을 수 있다. */
  obtainable?: boolean;
  /** 끝까지 재생했다. */
  watched?: boolean;
  /** 재생하지 못하는 동안 사람이 다른 방법으로 봤다고 표시했다. 다시 열리면 지운다. */
  vouched?: boolean;
};

/** 완성본을 확인한 것으로 치는지. 파일도 받을 수 없으면 다른 방법으로 볼 수도 없다. */
export const isChecked = ({ obtainable, watched, vouched }: Clip) => !!watched || !!(obtainable && vouched);

/** 브라우저가 재생을 시작하고 끝낸 시각은 조금씩 어긋난다. */
const SLACK_SECONDS = 0.5;

/** 처음부터 끝까지 건너뛴 곳 없이 재생했는지. 끝으로 옮기기만 해도 ended 가 오므로 재생한 구간을 본다. */
function playedThrough({ played, duration }: HTMLVideoElement) {
  let at = 0;
  for (let index = 0; index < played.length && played.start(index) <= at + SLACK_SECONDS; index++) at = played.end(index);
  return at >= duration - SLACK_SECONDS;
}

type Props = { video: FinalReviewVideo; clip: Clip; onClip: (clip: Clip) => void };

export function FinalVideo({ video: { assetId, productionNo, revisionNo, durationMs, createdAt }, clip, onClip }: Props) {
  const { broken, obtainable, watched, vouched } = clip;
  const { user } = useSession();
  const player = useRef<HTMLVideoElement>(null);
  const path = assetContentPath(assetId);
  // 미디어 요소는 실패한 까닭을 알려 주지 않아, 실패한 뒤에 파일을 받을 수 있는지 묻는다
  const check = useQuery({
    queryKey: ['asset-content', user.userId, assetId], queryFn: ({ signal }) => checkAssetContent(assetId, signal), enabled: false,
  });
  const checking = check.isPending || check.isFetching;
  const onPlayed = ({ currentTarget }: SyntheticEvent<HTMLVideoElement>) => {
    if (!watched && playedThrough(currentTarget)) onClip({ watched: true });
  };
  return (
    <section id="final-video" tabIndex={-1} aria-labelledby="final-video-title" className={`${section} scroll-mt-4`}>
      <h2 id="final-video-title" className={sectionHeading}>완성본</h2>
      <p>소리를 켜고 처음부터 끝까지 보세요. 자막, 목소리와 음악이 맞는지도 확인하세요.</p>
      <div className="flex flex-col gap-4 sm:grid sm:grid-cols-[20rem_minmax(0,1fr)] sm:items-start sm:gap-6">
        <div className="flex min-w-0 flex-col gap-3">
          <video
            ref={player}
            src={path}
            aria-label="완성본 영상"
            controls
            playsInline
            preload="metadata"
            className={`w-full max-w-80 rounded-lg bg-black object-contain ${broken ? 'h-28' : 'aspect-[9/16]'}`}
            // 다시 열렸으면 여기서 보면 된다
            onLoadedMetadata={() => onClip({ broken: false, vouched: false })}
            onTimeUpdate={onPlayed}
            onEnded={onPlayed}
            onError={() => {
              onClip({ broken: true });
              void check.refetch().then(({ isSuccess }) => onClip({ obtainable: isSuccess }));
            }}
          />
          {/* 글과 함께 나타나면 낭독되지 않을 수 있어 비어 있어도 둔다 */}
          <p role="status">{watched && '완성본을 끝까지 재생했습니다.'}</p>
          {broken && (
            <div className="flex flex-col items-start gap-2 rounded-lg border border-line p-4">
              <p role="status">
                완성본을 재생하지 못했습니다.{' '}
                {checking ? '까닭을 확인하고 있습니다.' : obtainable && '파일은 받을 수 있습니다. 이 브라우저가 재생하지 못하는 형식일 수 있습니다.'}
              </p>
              {!checking && check.error && <ErrorNotice error={check.error}><StorageHint error={check.error} /></ErrorNotice>}
              <div className="flex flex-wrap gap-2">
                <button type="button" className={button} onClick={() => player.current?.load()}>다시 열기</button>
                {/* download 가 있으면 503 이 와도 화면이 오류 본문으로 바뀌지 않는다 */}
                {obtainable && <a href={`${path}?download`} download className={button}>내려받기</a>}
              </div>
              {obtainable && (
                <label className="flex min-h-11 items-center gap-3">
                  <input type="checkbox" className="size-5 shrink-0" checked={vouched ?? false}
                    onChange={({ target }) => onClip({ vouched: target.checked })} />
                  이 완성본을 내려받거나 다른 방법으로 끝까지 확인했습니다.
                </label>
              )}
            </div>
          )}
        </div>
        <Facts facts={[['제작', `${productionNo}번`], ['대본', `버전 ${revisionNo}`], ['길이', seconds(durationMs)], ['만든 시각', localTime(createdAt)]]} />
      </div>
    </section>
  );
}
