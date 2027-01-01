import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useRef, type ReactNode } from 'react';
import { assetContentPath, checkAssetContent } from '@/api/client';
import type { Scene } from '@/api/contents';
import type { FirstReview } from '@/api/first-review';
import { ErrorNotice } from '@/components/error-notice';
import { StorageHint } from '@/components/file-parts';
import { Meta } from '@/components/meta';
import { openFile, seconds } from '@/components/sound-parts';
import { alertBox, button, dangerBadge, rows } from '@/components/styles';
import { useSession } from '@/session/auth-gate';
import { continues, sceneChanged, scenesOf, type Target } from './first-review-data';

type ReviewScene = FirstReview['scenes'][number];
/** 장면에 연결한 영상과 앱 음성의 줄마다 이 화면에서 있었던 일. played 는 영상이면 재생을 시작한 것, 줄이면 끝까지 들은 것이다. broken 은 재생하지 못한 것, vouched 는 사람이 영상을 다른 방법으로 봤다고 표시한 것이다. */
export type Clip = { broken?: boolean; played?: boolean; vouched?: boolean };
export type Clips = Record<string, Clip>;
/** 같은 영상이라도 다른 장면으로 옮기면 그 장면에서 다시 본다. */
export const clipKey = ({ sceneId, assetId }: ReviewScene) => `${sceneId}/${assetId}`;

const TOOLS: Record<string, string> = { MUSE: 'Muse', GOOGLE_FLOW: 'Google Flow' };

type Props = {
  target: Target;
  contentId: string;
  /** 지금 다시 접수할 것이 없다. */
  accepted: boolean;
  changes: string[];
  clips: Clips;
  onClip: (key: string, clip: Clip) => void;
  /** 그 장면에서 앱이 읽는 줄. */
  children: (sceneId: string) => ReactNode;
  /** 화면 아래에 듣기 막대가 붙는다. 초점을 받는 것이 막대에 가리지 않게 한다. */
  barred: boolean;
};

/** 대본의 모든 장면. 승인할 영상을 그 장면의 글 옆에서 재생한다. */
export function ReviewScenes({ target: { review, revision }, contentId, accepted, changes, clips, onClip, children, barred }: Props) {
  // 다시 접수해도 이 제작을 잇는다. 앱이 벌써 만든 장면이 있을 수 있고, 서버가 장면 만들기를 끄면 willGenerate 가 false 다
  const made = accepted || continues(review) ? scenesOf(review.currentProduction!) ?? [] : null;
  return (
    <ol className={`${rows} ${barred ? '[@media(min-height:501px)]:[&_:is(a,button,summary,video,input)]:scroll-mb-64' : ''}`}>
      {review.scenes.map((scene, index) => {
        const { sceneId, sceneNo, assetId, tool, visibleWatermark, voiceChecked, willGenerate } = scene;
        const byApp = willGenerate || !!made?.some((mine) => mine.sceneNo === sceneNo);
        const reasons = accepted ? [] : review.problems.filter((problem) => problem.sceneNo === sceneNo);
        return (
          <li key={sceneId} id={`scene-${sceneNo}`} tabIndex={-1} className="flex scroll-mt-4 flex-col gap-3 py-5 wrap-anywhere">
            <h3 className="flex flex-wrap items-baseline gap-2 font-semibold">
              장면 {sceneNo} <span className="text-sm font-normal text-muted">목표 {seconds(revision.scenes[index]!.durationMs)}</span>
              {sceneChanged(changes, sceneNo) && <span className={dangerBadge}>바뀜</span>}
            </h3>
            <div className="flex flex-col gap-3 sm:grid sm:grid-cols-[13rem_minmax(0,1fr)] sm:gap-5">
              {assetId === null ? (!byApp ? <p>연결한 영상이 없습니다.</p> : made ? <p>앱이 그림을 만들고, 그 그림으로 영상을 만드는 장면입니다.</p> : (
                <div>
                  <p>접수하면 앱이 그림을 만들고, 그 그림으로 이 장면의 영상을 만듭니다.</p>
                  <Link href={`/scene-videos?id=${contentId}`} className={openFile}>영상을 직접 연결하기</Link>
                </div>
              )) : (
                <figure className="flex min-w-0 flex-col gap-2">
                  <SceneClip key={assetId} sceneNo={sceneNo} assetId={assetId} clip={clips[clipKey(scene)] ?? {}} onClip={(clip) => onClip(clipKey(scene), clip)} />
                  <figcaption>
                    <Meta items={[
                      tool === null ? '도구를 모름' : `도구 ${TOOLS[tool] ?? tool}`,
                      visibleWatermark === null ? '워터마크를 모름' : `보이는 워터마크 ${visibleWatermark ? '있음' : '없음'}`,
                      voiceChecked ? '목소리 확인함' : '목소리 확인 안 함',
                    ]} />
                  </figcaption>
                </figure>
              )}
              <SceneText scene={revision.scenes[index]!} open={byApp}>{children(sceneId)}</SceneText>
            </div>
            {reasons.length > 0 && (
              <div className={alertBox}>
                <ul className="list-disc pl-5">{reasons.map(({ reason }) => <li key={reason}>{reason}</li>)}</ul>
                <Link href={`/scene-videos?id=${contentId}`} className={openFile}>{review.voiceSource === 'APP_SPEECH' && '영상이 이유이면 '}장면 영상 만들기에서 고치기</Link>
              </div>
            )}
          </li>
        );
      })}
    </ol>
  );
}

/** open 이면 앱이 프롬프트로 만들 장면이라, 무엇을 만들지 바로 보인다. */
function SceneText({ scene: { narration, caption, imagePrompt, videoPrompt }, open, children }: { scene: Scene; open: boolean; children: ReactNode }) {
  const list = (texts: [string, string | null][]) => (
    <dl className="flex flex-col gap-3">
      {texts.map(([name, text]) => (
        <div key={name}>
          <dt className="text-sm text-muted">{name}</dt>
          <dd className="whitespace-pre-wrap">{text || '없음'}</dd>
        </div>
      ))}
    </dl>
  );
  const prompts: [string, string | null][] = [['이미지 프롬프트', imagePrompt], ['영상 프롬프트', videoPrompt]];
  return (
    <div className="min-w-0">
      {list([['내레이션', narration], ['자막', caption], ...(open ? prompts : [])])}
      {!open && (imagePrompt || videoPrompt) && (
        <details>
          <summary className="min-h-11 cursor-pointer py-3 text-sm text-muted underline">이미지와 영상 프롬프트</summary>
          {list(prompts)}
        </details>
      )}
      {children}
    </div>
  );
}

type ClipProps = { sceneNo: number; assetId: string; clip: Clip; onClip: (clip: Clip) => void };

function SceneClip({ sceneNo, assetId, clip: { broken, vouched }, onClip }: ClipProps) {
  const { user } = useSession();
  const video = useRef<HTMLVideoElement>(null);
  const path = assetContentPath(assetId);
  // 미디어 요소는 실패한 까닭을 알려 주지 않아, 실패한 뒤에 파일을 받을 수 있는지 묻는다
  const check = useQuery({
    queryKey: ['asset-content', user.userId, assetId], queryFn: ({ signal }) => checkAssetContent(assetId, signal), enabled: false,
  });
  const checking = check.isPending || check.isFetching;
  return (
    <>
      <video
        ref={video}
        src={path}
        aria-label={`장면 ${sceneNo} 영상`}
        controls
        playsInline
        preload="metadata"
        className={`w-full rounded-lg bg-black object-contain ${broken ? 'h-28' : 'aspect-[9/16] max-h-96'}`}
        onLoadedMetadata={() => onClip({ broken: false })}
        onPlaying={() => onClip({ played: true })}
        onError={() => {
          onClip({ broken: true });
          void check.refetch();
        }}
      />
      {broken && (
        <div className="flex flex-col items-start gap-2 rounded-lg border border-line p-4">
          <p role="status">
            장면 {sceneNo}의 영상을 재생하지 못했습니다.{' '}
            {checking ? '까닭을 확인하고 있습니다.' : !check.error && '파일은 받을 수 있습니다. 이 브라우저가 재생하지 못하는 형식일 수 있습니다.'}
          </p>
          {!checking && check.error && <ErrorNotice error={check.error}><StorageHint error={check.error} /></ErrorNotice>}
          <div className="flex flex-wrap gap-2">
            <button type="button" className={button} onClick={() => video.current?.load()}>다시 열기</button>
            {/* download 가 있으면 503 이 와도 화면이 오류 본문으로 바뀌지 않는다 */}
            <a href={`${path}?download`} download className={button}>내려받기</a>
          </div>
          <label className="flex min-h-11 items-center gap-3">
            <input type="checkbox" className="size-5 shrink-0" checked={vouched ?? false}
              onChange={({ target }) => onClip({ vouched: target.checked })} />
            장면 {sceneNo}의 이 영상을 내려받거나 다른 방법으로 확인했습니다.
          </label>
        </div>
      )}
    </>
  );
}
