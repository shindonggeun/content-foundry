import {frameAt, type CaptionTimeline, type Scene, type SceneMotion, type SceneTransition} from './timeline.ts';

/** 움직임이나 전환의 모양을 바꾸면 올린다. 결과 기록에 남는다. */
export const SCENE_EFFECTS_VERSION = 1;

const ZOOM = 1.12;
// 확대해서 생긴 여유는 한쪽에 6% 다. 반올림으로 가장자리가 드러나지 않게 조금 덜 움직인다.
const PAN_PERCENT = 5.5;

/** 화면 크기 대비 이동(%)과 배율. translate 를 먼저 쓰고 scale 을 쓴다. */
export interface ImageTransform {
  readonly scale: number;
  readonly xPercent: number;
  readonly yPercent: number;
}

/** pan 의 방향은 시선이 움직이는 쪽이고 그림은 반대로 흐른다. progress 는 0~1 이다. */
export function motionTransform(motion: SceneMotion | undefined, progress: number): ImageTransform {
  const zoom = (ZOOM - 1) * progress;
  const pan = PAN_PERCENT * (1 - 2 * progress);
  switch (motion) {
    case undefined: return {scale: 1, xPercent: 0, yPercent: 0};
    case 'zoom-in': return {scale: 1 + zoom, xPercent: 0, yPercent: 0};
    case 'zoom-out': return {scale: ZOOM - zoom, xPercent: 0, yPercent: 0};
    case 'pan-right': return {scale: ZOOM, xPercent: pan, yPercent: 0};
    case 'pan-left': return {scale: ZOOM, xPercent: -pan, yPercent: 0};
    case 'pan-down': return {scale: ZOOM, xPercent: 0, yPercent: pan};
    case 'pan-up': return {scale: ZOOM, xPercent: 0, yPercent: -pan};
  }
}

/** 앞 장면 위에 겹치는 새 장면의 모습. */
export function transitionLayer(
  type: SceneTransition['type'], progress: number,
): {opacity: number; xPercent: number} {
  return type === 'crossfade'
    ? {opacity: progress, xPercent: 0}
    : {opacity: 1, xPercent: 100 * (1 - progress)};
}

export interface SceneFrames {
  readonly scene: Scene;
  readonly from: number;
  /** 다음 장면의 전환이 덮는 동안까지 포함한다. */
  readonly frames: number;
  readonly transitionFrames: number;
}

export function sceneFrames({target: {fps}, tracks: {scenes = []}}: CaptionTimeline): SceneFrames[] {
  const transitionEnd = (scene: Scene) => frameAt(scene.startMs + (scene.transition?.durationMs ?? 0), fps);
  return scenes.map((scene, index) => {
    const from = frameAt(scene.startMs, fps);
    const next = scenes[index + 1];
    return {
      scene, from,
      frames: (next ? transitionEnd(next) : frameAt(scene.endMs, fps)) - from,
      transitionFrames: transitionEnd(scene) - from,
    };
  });
}

/** 장면의 첫 프레임이 0, 마지막 프레임이 1 이다. */
export function motionProgress(frame: number, {frames}: SceneFrames): number {
  return frames > 1 ? frame / (frames - 1) : 0;
}

/** 전환하는 프레임은 모두 0 과 1 사이라서 1프레임짜리 전환도 보인다. 전환이 끝나면 1 이다. */
export function transitionProgress(frame: number, {transitionFrames}: SceneFrames): number {
  return Math.min(1, (frame + 1) / (transitionFrames + 1));
}
