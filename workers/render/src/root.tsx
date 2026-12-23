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
import '@fontsource/noto-sans-kr/700.css';
import fixture from './spike-timeline.json';
import {
  captionAt,
  frameAt,
  validateTimeline,
  type CaptionTimeline,
} from './timeline.ts';

const timeline: CaptionTimeline = {...fixture, schemaVersion: 1};
validateTimeline(timeline);
const {width, height, fps, durationMs} = timeline.target;
const displayText = timeline.tracks.captions.map((cue) => cue.text).join(' ');
const fontFamily = '"Noto Sans KR"';

function KoreanCaptionSpike() {
  const frame = useCurrentFrame();
  const cue = captionAt(timeline, frame);
  const {delayRender, continueRender, cancelRender} = useDelayRender();
  const [fontHandle] = useState(() => delayRender('Load local Korean fixture font'));

  useEffect(() => {
    document.fonts.load(`700 76px ${fontFamily}`, displayText).then((fonts) => {
      if (!fonts.length || fonts.some((font) => font.status !== 'loaded')) {
        throw new Error('Noto Sans KR caption glyphs could not be loaded');
      }
      continueRender(fontHandle);
    }).catch(cancelRender);
  }, [cancelRender, continueRender, fontHandle]);

  const position = interpolate(frame, [0, frameAt(durationMs, fps) - 1], [-135, 135]);
  return (
    <AbsoluteFill style={{background: '#101a2d', color: '#f5fbff'}}>
      <AbsoluteFill style={{alignItems: 'center', justifyContent: 'center', top: -220}}>
        <div style={{
          width: 470, height: 470, borderRadius: 88,
          background: 'linear-gradient(145deg, #13c9a3, #2962ee)',
          boxShadow: '0 45px 160px #080d1e',
          transform: `translateX(${position}px) rotate(${position / 11}deg)`,
        }} />
      </AbsoluteFill>
      {cue && (
        <div style={{
          position: 'absolute', left: 76, right: 76, bottom: 280, padding: '24px 32px',
          background: '#091021', borderRadius: 24, textAlign: 'center',
          fontFamily, fontWeight: 700, fontSize: 76, lineHeight: 1.3,
          whiteSpace: 'pre-line',
        }}>
          {cue.text}
        </div>
      )}
      <Html5Audio src={staticFile('timing-fixture.wav')} />
    </AbsoluteFill>
  );
}

registerRoot(() => (
  <Composition
    id="KoreanCaptionSpike"
    component={KoreanCaptionSpike}
    width={width}
    height={height}
    fps={fps}
    durationInFrames={frameAt(durationMs, fps)}
  />
));
