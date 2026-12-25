export interface CaptionCue {
  readonly startMs: number;
  readonly endMs: number;
  readonly text: string;
}

export interface RenderTarget {
  readonly width: number;
  readonly height: number;
  readonly fps: number;
  readonly durationMs: number;
}

export interface CaptionTimeline {
  readonly schemaVersion: 1;
  /** 등록된 자막 프리셋 ID. 없으면 default 를 쓴다. */
  readonly captionPresetId?: string;
  readonly target: RenderTarget;
  readonly tracks: {readonly captions: readonly CaptionCue[]};
}

export function frameAt(milliseconds: number, fps: number): number {
  return Math.ceil(milliseconds * fps / 1_000);
}

export function captionAt(
  timeline: CaptionTimeline,
  frame: number,
): CaptionCue | undefined {
  const fps = timeline.target.fps;
  return timeline.tracks.captions.find(
    (cue) => frame >= frameAt(cue.startMs, fps) && frame < frameAt(cue.endMs, fps),
  );
}

export function validateTimeline(timeline: CaptionTimeline): void {
  const {width, height, fps, durationMs} = timeline.target;
  if (
    timeline.schemaVersion !== 1 ||
    ![width, height, fps, durationMs].every(Number.isSafeInteger) ||
    width < 2 || height < 2 || width % 2 !== 0 || height % 2 !== 0 ||
    fps < 1 || fps > 120 || durationMs < 1 || durationMs > 60_000
  ) {
    throw new Error('Invalid render target');
  }

  let previousEnd = 0;
  for (const {startMs, endMs, text} of timeline.tracks.captions) {
    if (
      ![startMs, endMs].every(Number.isSafeInteger) ||
      startMs < previousEnd || endMs > durationMs ||
      frameAt(endMs, fps) <= frameAt(startMs, fps)
    ) {
      throw new Error('Caption timing is invalid or overlapping');
    }
    if (
      text.normalize('NFC') !== text ||
      text.split('\n').length > 2 ||
      text.split('\n').some((line) => !line.trim() || [...line].length > 22)
    ) {
      throw new Error('Caption text must use NFC and fit one or two lines');
    }
    previousEnd = endMs;
  }
}
