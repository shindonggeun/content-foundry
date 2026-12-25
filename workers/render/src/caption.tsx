import {flushSync} from 'react-dom';
import {createRoot} from 'react-dom/client';
import {staticFile} from 'remotion';
import type {CaptionBox, CaptionFont, CaptionPreset} from './caption-style.ts';
import type {CaptionTimeline} from './timeline.ts';

/** file 은 publicDir 안의 파일 이름이다. */
export type CaptionFontFile = Pick<CaptionFont, 'id' | 'weight' | 'file'>;

interface CaptionStyle {
  readonly preset: CaptionPreset;
  readonly font: CaptionFontFile;
}

// 시스템에 설치된 같은 이름의 폰트가 대신 쓰이지 않게 전용 이름을 쓴다.
const familyOf = (font: CaptionFontFile) => `caption-${font.id}`;

export async function loadCaptionFont(font: CaptionFontFile): Promise<void> {
  const face = new FontFace(
    familyOf(font), `url(${JSON.stringify(staticFile(font.file))})`, {weight: String(font.weight)},
  );
  await face.load().catch((cause) => {
    throw new Error(`Caption font "${font.id}" could not be loaded`, {cause});
  });
  document.fonts.add(face);
}

const verticalAlign = {top: 'flex-start', middle: 'center', bottom: 'flex-end'};

/** 안전 영역 폭을 채우는 자막 상자. 렌더와 배치 검사가 같이 쓴다. */
export function Caption({preset, font, text}: CaptionStyle & {readonly text: string}) {
  const {outline, box, safeArea} = preset;
  return (
    <div style={{
      position: 'absolute', display: 'flex', flexDirection: 'column',
      top: safeArea.topPx, right: safeArea.rightPx, bottom: safeArea.bottomPx, left: safeArea.leftPx,
      justifyContent: verticalAlign[preset.position],
    }}>
      <div style={{
        boxSizing: 'border-box', flexShrink: 0, padding: `${box.paddingYPx}px ${box.paddingXPx}px`,
        background: box.background ?? 'transparent', borderRadius: box.radiusPx,
        color: preset.color, textAlign: preset.align, whiteSpace: 'pre-line',
        fontFamily: familyOf(font), fontWeight: font.weight, fontSynthesis: 'none',
        fontSize: preset.fontSizePx, lineHeight: preset.lineHeight,
        // Noto Sans KR 은 calt 로 한글 사이 띄어쓰기를 넓힌다. 처음 확인한 자막 간격을 지키려고 끈다.
        fontFeatureSettings: '"calt" 0',
        // 획은 글자 경계 양쪽으로 그려지므로 두 배로 긋고 안쪽 절반은 글자색으로 덮는다.
        ...(outline && {
          WebkitTextStroke: `${outline.widthPx * 2}px ${outline.color}`, paintOrder: 'stroke fill',
        }),
      }}>
        {text}
      </div>
    </div>
  );
}

/** 폰트를 읽은 뒤 모든 자막을 보이지 않게 그려, 안전 영역을 벗어나는 자막이 있으면 던지고 없으면 상자 위치를 돌려준다. */
export function assertCaptionsFit(timeline: CaptionTimeline, {preset, font}: CaptionStyle): CaptionBox[] {
  const {width, height} = timeline.target;
  const {captions} = timeline.tracks;
  const host = document.createElement('div');
  host.style.visibility = 'hidden';
  document.body.append(host);
  const root = createRoot(host);
  try {
    flushSync(() => root.render(captions.map((cue, index) => (
      <div key={index} style={{position: 'absolute', top: 0, left: 0, width, height}}>
        <Caption preset={preset} font={font} text={cue.text} />
      </div>
    ))));
    return captions.map((cue, index) => {
      const problem = overflowOf(host.children[index], preset);
      if (problem) {
        throw new Error(
          `Caption ${index + 1} at ${cue.startMs}ms does not fit preset "${preset.id}": ${problem}`,
        );
      }
      return boxOf(host.children[index]);
    });
  } finally {
    root.unmount();
    host.remove();
  }
}

function boxOf(frame: Element): CaptionBox {
  const outer = frame.getBoundingClientRect();
  const bounds = frame.firstElementChild!.firstElementChild!.getBoundingClientRect();
  return {
    topPx: bounds.top - outer.top, rightPx: bounds.right - outer.left,
    bottomPx: bounds.bottom - outer.top, leftPx: bounds.left - outer.left,
  };
}

function overflowOf(frame: Element, {box, safeArea}: CaptionPreset): string | undefined {
  const tolerance = 0.5;
  const outer = frame.getBoundingClientRect();
  const element = frame.firstElementChild!.firstElementChild!;
  const bounds = element.getBoundingClientRect();
  if (
    bounds.top < outer.top + safeArea.topPx - tolerance ||
    bounds.right > outer.right - safeArea.rightPx + tolerance ||
    bounds.bottom > outer.bottom - safeArea.bottomPx + tolerance ||
    bounds.left < outer.left + safeArea.leftPx - tolerance
  ) {
    return 'the box leaves the safe area';
  }
  const inner = {left: bounds.left + box.paddingXPx, right: bounds.right - box.paddingXPx};
  // 줄 끝에 걸린 전각 공백은 상자를 넘어도 보이지 않으므로 공백이 아닌 글자만 잰다.
  const text = element.firstChild as Text;
  const words = [...text.data.matchAll(/\S+/g)].flatMap(({0: word, index}) => {
    const range = document.createRange();
    range.setStart(text, index);
    range.setEnd(text, index + word.length);
    return [...range.getClientRects()];
  });
  if (words.some(({left, right}) => left < inner.left - tolerance || right > inner.right + tolerance)) {
    return 'a line is wider than the box';
  }
  return undefined;
}
