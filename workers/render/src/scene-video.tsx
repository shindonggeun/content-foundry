import {useEffect, useState} from 'react';
import {
  AbsoluteFill,
  Html5Audio,
  Img,
  OffthreadVideo,
  Sequence,
  staticFile,
  useCurrentFrame,
  useDelayRender,
  type CalculateMetadataFunction,
} from 'remotion';
import {assertCaptionsFit, Caption, loadCaptionFont, type CaptionFontFile} from './caption.tsx';
import type {CaptionBox, CaptionPreset} from './caption-style.ts';
import {
  motionProgress,
  motionTransform,
  sceneFrames,
  transitionLayer,
  transitionProgress,
  type SceneFrames,
} from './scene-motion.ts';
import {
  captionAt,
  frameAt,
  inputPath,
  validateTimeline,
  type CaptionTimeline,
  type TimelineAsset,
} from './timeline.ts';

export type SceneVideoProps = {
  readonly timeline: CaptionTimeline;
  readonly preset: CaptionPreset;
  readonly font: CaptionFontFile;
  /** calculateMetadata 가 자막 순서대로 채운다. 렌더 뒤 검사와 기록에 쓴다. */
  readonly captionBoxes?: readonly CaptionBox[];
};

const volumeOf = (gainDb: number) => 10 ** (gainDb / 20);
const cover = {width: '100%', height: '100%', objectFit: 'cover'} as const;

function SceneLayer({placement, asset}: {readonly placement: SceneFrames; readonly asset: TimelineAsset}) {
  const frame = useCurrentFrame();
  const {motion, transition} = placement.scene;
  const layer = transition && transitionLayer(transition.type, transitionProgress(frame, placement));
  const image = motionTransform(motion, motionProgress(frame, placement));
  const src = staticFile(inputPath(asset));
  return (
    // 확대한 그림이 옆으로 들어오는 동안 앞 장면을 미리 덮지 않게 자른다.
    <AbsoluteFill style={{
      overflow: 'hidden', background: '#000000',
      ...(layer && {opacity: layer.opacity, transform: `translateX(${layer.xPercent}%)`}),
    }}>
      {asset.kind === 'VIDEO'
        ? <OffthreadVideo muted src={src} style={cover} />
        : <Img src={src} style={{
          ...cover, transform: `translate(${image.xPercent}%, ${image.yPercent}%) scale(${image.scale})`,
        }} />}
    </AbsoluteFill>
  );
}

export function SceneVideo({timeline, preset, font}: SceneVideoProps) {
  const {target: {fps}, tracks: {music, soundEffects, captions}} = timeline;
  const cue = captionAt(timeline, useCurrentFrame());
  const {delayRender, continueRender, cancelRender} = useDelayRender();
  const [fontHandle] = useState(() => delayRender('Load registered caption font'));

  useEffect(() => {
    loadCaptionFont(font).then(() => continueRender(fontHandle)).catch(cancelRender);
  }, [cancelRender, continueRender, font, fontHandle]);

  const assetOf = (assetId: string) => timeline.assets!.find(({id}) => id === assetId)!;
  return (
    <AbsoluteFill style={{background: '#000000'}}>
      {sceneFrames(timeline).map((placement) => (
        <Sequence key={placement.from} from={placement.from} durationInFrames={placement.frames}>
          <SceneLayer placement={placement} asset={assetOf(placement.scene.assetId)} />
        </Sequence>
      ))}
      {timeline.tracks.scenes?.map(({startMs, endMs, assetId, sourceAudio}) => {
        if (!sourceAudio) return null;
        const from = frameAt(startMs, fps);
        // 다음 장면이 덮는 동안에는 화면만 이어지고 소리는 장면과 함께 끝난다.
        return (
          <Sequence key={`scene-voice-${startMs}`} from={from} durationInFrames={frameAt(endMs, fps) - from}>
            <Html5Audio src={staticFile(inputPath(assetOf(assetId)))} volume={volumeOf(sourceAudio.gainDb)} />
          </Sequence>
        );
      })}
      {cue && <Caption preset={preset} font={font} text={cue.text} />}
      {captions.map(({startMs, voiceAssetId}) => {
        if (!voiceAssetId) return null;
        const voice = assetOf(voiceAssetId);
        return (
          <Sequence key={startMs} from={frameAt(startMs, fps)} durationInFrames={frameAt(voice.durationMs!, fps)}>
            <Html5Audio src={staticFile(inputPath(voice))} />
          </Sequence>
        );
      })}
      {music && <Html5Audio src={staticFile(inputPath(assetOf(music.assetId)))} volume={volumeOf(music.gainDb)} />}
      {soundEffects?.map(({startMs, assetId, gainDb}, index) => {
        const effect = assetOf(assetId);
        return (
          <Sequence
            key={`effect-${index}`} from={frameAt(startMs, fps)} durationInFrames={frameAt(effect.durationMs!, fps)}
          >
            <Html5Audio src={staticFile(inputPath(effect))} volume={volumeOf(gainDb)} />
          </Sequence>
        );
      })}
    </AbsoluteFill>
  );
}

export const sceneVideoMetadata: CalculateMetadataFunction<SceneVideoProps> = async ({props}) => {
  const {timeline, preset, font} = props;
  validateTimeline(timeline);
  await loadCaptionFont(font);
  const captionBoxes = assertCaptionsFit(timeline, {preset, font});
  const {width, height, fps, durationMs} = timeline.target;
  return {
    width, height, fps, durationInFrames: frameAt(durationMs, fps),
    props: {...props, captionBoxes},
  };
};
