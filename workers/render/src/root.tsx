import {useEffect, useState} from 'react';
import {
  AbsoluteFill,
  Composition,
  Html5Audio,
  interpolate,
  registerRoot,
  staticFile,
  useCurrentFrame,
  useDelayRender,
} from 'remotion';
import {assertCaptionsFit, Caption, loadCaptionFont, type CaptionFontFile} from './caption.tsx';
import type {CaptionPreset} from './caption-style.ts';
import {SceneVideo, sceneVideoMetadata, type SceneVideoProps} from './scene-video.tsx';
import {
  captionAt,
  frameAt,
  validateTimeline,
  type CaptionTimeline,
} from './timeline.ts';

type CaptionVideoProps = {
  readonly timeline: CaptionTimeline;
  readonly preset: CaptionPreset;
  readonly font: CaptionFontFile;
};

function KoreanCaptionSpike({timeline, preset, font}: CaptionVideoProps) {
  const {fps, durationMs} = timeline.target;
  const frame = useCurrentFrame();
  const cue = captionAt(timeline, frame);
  const {delayRender, continueRender, cancelRender} = useDelayRender();
  const [fontHandle] = useState(() => delayRender('Load registered caption font'));

  useEffect(() => {
    loadCaptionFont(font).then(() => continueRender(fontHandle)).catch(cancelRender);
  }, [cancelRender, continueRender, font, fontHandle]);

  const position = interpolate(frame, [0, frameAt(durationMs, fps) - 1], [-135, 135]);
  return (
    <AbsoluteFill style={{background: '#101a2d'}}>
      <AbsoluteFill style={{alignItems: 'center', justifyContent: 'center', top: -220}}>
        <div style={{
          width: 470, height: 470, borderRadius: 88,
          background: 'linear-gradient(145deg, #13c9a3, #2962ee)',
          boxShadow: '0 45px 160px #080d1e',
          transform: `translateX(${position}px) rotate(${position / 11}deg)`,
        }} />
      </AbsoluteFill>
      {cue && <Caption preset={preset} font={font} text={cue.text} />}
      <Html5Audio src={staticFile('timing-fixture.wav')} />
    </AbsoluteFill>
  );
}

registerRoot(() => (
  <>
    <Composition
      id="KoreanCaptionSpike"
      component={KoreanCaptionSpike}
      // 타임라인과 프리셋은 렌더할 때 inputProps 로만 받는다.
      defaultProps={{} as CaptionVideoProps}
      calculateMetadata={async ({props: {timeline, preset, font}}) => {
        validateTimeline(timeline);
        await loadCaptionFont(font);
        assertCaptionsFit(timeline, {preset, font});
        const {width, height, fps, durationMs} = timeline.target;
        return {width, height, fps, durationInFrames: frameAt(durationMs, fps)};
      }}
    />
    <Composition
      id="SceneVideo"
      component={SceneVideo}
      defaultProps={{} as SceneVideoProps}
      calculateMetadata={sceneVideoMetadata}
    />
  </>
));
