export interface CaptionCue {
  readonly startMs: number;
  readonly endMs: number;
  readonly text: string;
  /** 이 자막을 읽은 음성. startMs 에 재생을 시작한다. */
  readonly voiceAssetId?: string;
}

export type AssetKind = 'IMAGE' | 'VIDEO' | 'AUDIO';

export interface TimelineAsset {
  readonly id: string;
  readonly kind: AssetKind;
  readonly file: string;
  readonly sha256: string;
  /** VIDEO 와 AUDIO 에만 있다. */
  readonly durationMs?: number;
  readonly rightsStatus: 'REVIEW_REQUIRED' | 'CLEARED' | 'NOT_PUBLISHABLE';
}

export type SceneMotion = 'zoom-in' | 'zoom-out' | 'pan-left' | 'pan-right' | 'pan-up' | 'pan-down';

export interface SceneTransition {
  readonly type: 'crossfade' | 'slide-left';
  readonly durationMs: number;
}

export interface Scene {
  readonly startMs: number;
  readonly endMs: number;
  readonly assetId: string;
  readonly motion?: SceneMotion;
  readonly transition?: SceneTransition;
  /** 장면 영상에 든 목소리를 쓴다. 없으면 음소거한다. */
  readonly sourceAudio?: {readonly gainDb: number};
}

export interface SoundEffect {
  readonly startMs: number;
  readonly assetId: string;
  readonly gainDb: number;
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
  readonly assets?: readonly TimelineAsset[];
  readonly tracks: {
    readonly scenes?: readonly Scene[];
    readonly music?: {readonly assetId: string; readonly gainDb: number};
    readonly soundEffects?: readonly SoundEffect[];
    readonly captions: readonly CaptionCue[];
  };
}

/** 음성이 있는 장면과 음악이 없는 영상에서 말없이 이어질 수 있는 최대 시간. */
const MAX_VOICE_GAP_MS = 2_000;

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

  let previousStart = 0;
  let previousEnd = 0;
  timeline.tracks.captions.forEach(({startMs, endMs, text}, index) => {
    const label = `Caption ${index + 1} at ${startMs}ms`;
    if (![startMs, endMs].every(Number.isSafeInteger) || startMs < 0) {
      throw new Error(`${label} must use whole milliseconds from 0`);
    }
    if (startMs < previousStart) {
      throw new Error(`${label} is out of order: caption ${index} starts at ${previousStart}ms`);
    }
    if (startMs < previousEnd) {
      throw new Error(`${label} overlaps caption ${index}, which ends at ${previousEnd}ms`);
    }
    if (endMs > durationMs) {
      throw new Error(`${label} ends at ${endMs}ms, after the video ends at ${durationMs}ms`);
    }
    if (frameAt(endMs, fps) <= frameAt(startMs, fps)) {
      throw new Error(`${label} ends at ${endMs}ms, which is less than one frame at ${fps}fps`);
    }
    if (
      text.normalize('NFC') !== text ||
      text.split('\n').length > 2 ||
      text.split('\n').some((line) => !line.trim() || [...line].length > 22)
    ) {
      throw new Error(`${label} must use NFC text and fit one or two lines of 22 characters`);
    }
    previousStart = startMs;
    previousEnd = endMs;
  });
  validateScenes(timeline);
}

function validateScenes({target, assets, tracks: {scenes, music, soundEffects, captions}}: CaptionTimeline): void {
  if (!scenes) {
    if (assets || music || soundEffects || captions.some((cue) => cue.voiceAssetId)) {
      throw new Error('Assets, voices, music and sound effects need tracks.scenes');
    }
    return;
  }

  const registered = assets ?? [];
  for (const key of ['id', 'file'] as const) {
    const values = registered.map((asset) => asset[key]);
    const duplicate = values.find((value, index) => values.indexOf(value) !== index);
    if (duplicate) throw new Error(`Asset ${key} "${duplicate}" is listed twice`);
  }
  const used = new Set<TimelineAsset>();
  const assetFor = (user: string, assetId: string, ...kinds: AssetKind[]) => {
    const asset = registered.find(({id}) => id === assetId);
    if (!asset) throw new Error(`${user} uses asset "${assetId}", which is not in assets`);
    if (!kinds.includes(asset.kind)) {
      throw new Error(`${user} needs ${kinds.join(' or ')}, but asset "${assetId}" is ${asset.kind}`);
    }
    used.add(asset);
    return {...asset, durationMs: asset.durationMs ?? 0};
  };

  const {fps, durationMs} = target;
  let previousEnd = 0;
  scenes.forEach(({startMs, endMs, assetId, motion, transition, sourceAudio}, index) => {
    const label = `Scene ${index + 1} at ${startMs}ms`;
    const asset = assetFor(label, assetId, 'IMAGE', 'VIDEO');
    if (startMs !== previousEnd) {
      throw new Error(`${label} must start at ${previousEnd}ms, without a gap or overlap`);
    }
    if (frameAt(endMs, fps) <= frameAt(startMs, fps)) {
      throw new Error(`${label} ends at ${endMs}ms, which is less than one frame at ${fps}fps`);
    }
    const sceneMs = endMs - startMs;
    if (motion && asset.kind !== 'IMAGE') {
      throw new Error(`${label} uses motion "${motion}", which only works on IMAGE`);
    }
    if (sourceAudio && asset.kind !== 'VIDEO') {
      throw new Error(`${label} uses sourceAudio, which only works on VIDEO`);
    }
    if (transition) {
      if (index === 0) throw new Error(`${label} has a transition, but no scene comes before it`);
      if (transition.durationMs > sceneMs) {
        throw new Error(`${label} has a ${transition.durationMs}ms transition, but the scene is ${sceneMs}ms`);
      }
      if (frameAt(startMs + transition.durationMs, fps) <= frameAt(startMs, fps)) {
        throw new Error(`${label} has a ${transition.durationMs}ms transition, which is less than one frame at ${fps}fps`);
      }
    }
    // 다음 장면이 덮는 동안에도 영상이 움직여야 한다. 모자란 영상을 반복하거나 멈춰서 채우지 않는다.
    const overlapMs = scenes[index + 1]?.transition?.durationMs ?? 0;
    if (asset.kind === 'VIDEO' && asset.durationMs < sceneMs + overlapMs) {
      throw new Error(
        `${label} needs ${sceneMs + overlapMs}ms of video (scene ${sceneMs}ms + next transition ${overlapMs}ms), ` +
        `but asset "${assetId}" is ${asset.durationMs}ms`,
      );
    }
    previousEnd = endMs;
  });
  if (previousEnd !== durationMs) {
    throw new Error(`Scenes end at ${previousEnd}ms, but the video is ${durationMs}ms`);
  }

  // 재생은 프레임에 맞춰 최대 1프레임 늦게 시작하므로 영상 끝에서 잘릴 수 있다.
  const assertPlaysToEnd = (sound: string, startMs: number, soundMs: number) => {
    if (frameAt(startMs, fps) + soundMs * fps / 1_000 > frameAt(durationMs, fps)) {
      const playedEnd = Math.ceil(frameAt(startMs, fps) * 1_000 / fps + soundMs);
      throw new Error(`${sound} plays until ${playedEnd}ms, after the video ends at ${durationMs}ms`);
    }
  };
  const doubled: string[] = [];
  const captionVoices = captions.flatMap(({startMs, endMs, voiceAssetId}, index) => {
    if (!voiceAssetId) return [];
    const label = `Caption ${index + 1} at ${startMs}ms`;
    const voiceMs = assetFor(label, voiceAssetId, 'AUDIO').durationMs;
    if (voiceMs > endMs - startMs) {
      throw new Error(`${label} has a ${voiceMs}ms voice, but the caption is ${endMs - startMs}ms`);
    }
    const sceneIndex = scenes.findIndex((scene) => startMs < scene.endMs);
    if (scenes[sceneIndex].sourceAudio) {
      doubled.push(`${label} has a voice, but scene ${sceneIndex + 1} already uses the voice in its video`);
      return [];
    }
    const voiceEnd = startMs + voiceMs;
    if (voiceEnd > scenes[sceneIndex].endMs) {
      throw new Error(
        `${label} has a voice that ends at ${voiceEnd}ms, ` +
        `but scene ${sceneIndex + 1} ends at ${scenes[sceneIndex].endMs}ms`,
      );
    }
    assertPlaysToEnd(`${label} has a voice that`, startMs, voiceMs);
    return [{sceneIndex, startMs, endMs: voiceEnd}];
  });
  if (doubled.length) throw new Error(doubled.join('\n'));
  // 목소리가 영상의 어디에 있는지는 파일을 재 봐야 안다. 여기서는 장면 내내 말하는 것으로 본다.
  const sceneVoices = scenes.flatMap(({startMs, endMs, sourceAudio}, sceneIndex) =>
    sourceAudio ? [{sceneIndex, startMs, endMs}] : []);
  const voices = [...captionVoices, ...sceneVoices].sort((first, second) => first.startMs - second.startMs);
  if (sceneVoices.length) {
    const silent = scenes.flatMap(({startMs}, index) =>
      voices.some(({sceneIndex}) => sceneIndex === index) ? [] : [`- Scene ${index + 1} at ${startMs}ms`]);
    if (silent.length) {
      throw new Error(`Every scene needs a voice when a scene uses sourceAudio, but these have none:\n${silent.join('\n')}`);
    }
  }
  const assertSpoken = (label: string, range: {startMs: number; endMs: number}, spoken: typeof voices) => {
    let quietFrom = range.startMs;
    for (const {startMs, endMs} of [...spoken, {startMs: range.endMs, endMs: range.endMs}]) {
      if (startMs - quietFrom > MAX_VOICE_GAP_MS) {
        throw new Error(
          `${label} has no voice for ${startMs - quietFrom}ms ` +
          `from ${quietFrom}ms to ${startMs}ms, but the limit is ${MAX_VOICE_GAP_MS}ms`,
        );
      }
      quietFrom = endMs;
    }
  };
  scenes.forEach((scene, index) => {
    const spoken = voices.filter(({sceneIndex}) => sceneIndex === index);
    if (spoken.length) assertSpoken(`Scene ${index + 1} at ${scene.startMs}ms`, scene, spoken);
  });

  if (!music) {
    if (!voices.length) throw new Error('Scenes need at least one voice or music');
    // 장면마다 짧은 쉼이라도 이어지면 소리 없는 구간이 길어진다.
    assertSpoken('Video without music', {startMs: 0, endMs: durationMs}, voices);
  } else {
    const asset = assetFor('Music', music.assetId, 'AUDIO');
    if (asset.rightsStatus !== 'CLEARED') {
      throw new Error(`Music asset "${asset.id}" is ${asset.rightsStatus}, but music must be CLEARED`);
    }
    if (asset.durationMs < durationMs) {
      throw new Error(`Music asset "${asset.id}" is ${asset.durationMs}ms, but the video is ${durationMs}ms`);
    }
  }
  let effectEnd = 0;
  soundEffects?.forEach(({startMs, assetId}, index) => {
    const label = `Sound effect ${index + 1} at ${startMs}ms`;
    const asset = assetFor(label, assetId, 'AUDIO');
    if (asset.rightsStatus !== 'CLEARED') {
      throw new Error(`Sound effect asset "${asset.id}" is ${asset.rightsStatus}, but sound effects must be CLEARED`);
    }
    if (startMs < effectEnd) {
      throw new Error(`${label} starts before sound effect ${index} ends at ${effectEnd}ms`);
    }
    effectEnd = startMs + asset.durationMs;
    assertPlaysToEnd(label, startMs, asset.durationMs);
  });
  // 결과 기록에 남는 입력이 실제로 영상에 쓰인 파일과 같게 한다.
  const unused = registered.find((asset) => !used.has(asset));
  if (unused) throw new Error(`Asset "${unused.id}" is not used by any scene, voice, music or sound effect`);
}

/** [startMs] 에 나오는 장면의 번호. 1부터 세고, 없으면 undefined 다. */
export const sceneNoAt = (scenes: readonly Scene[], startMs: number): number | undefined =>
  scenes.findIndex(({endMs}) => startMs < endMs) + 1 || undefined;

/** 해시를 확인한 입력 파일을 두는 publicDir 안의 경로. */
export function inputPath({sha256, file}: TimelineAsset): string {
  return `inputs/${sha256}${file.slice(file.lastIndexOf('.'))}`;
}
