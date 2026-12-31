import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {copyFile, mkdir, readFile, rename, rm, writeFile} from 'node:fs/promises';
import {availableParallelism} from 'node:os';
import {join} from 'node:path';
import {performance} from 'node:perf_hooks';
import {bundle} from '@remotion/bundler';
import {openBrowser, renderMedia, renderStill, selectComposition} from '@remotion/renderer';
import {VERSION} from 'remotion/version';
import {assertSceneVoices, assertVoicesAboveMusic, quietestVoiceLufs} from './audio-levels.ts';
import {resolveCaptionStyle} from './caption-style.ts';
import {resolveTimeline, type RenderSoundPlan} from './sound-plan.ts';
import {isEnvironmentFailure, problemsOf, type Problem} from './problems.ts';
import {findRenderProblems, measureRender} from './render-checks.ts';
import {assertVideosFillScenes, prepareInputs} from './render-inputs.ts';
import {browserOptions, captionProps, createStage, fontFile, removeStage, workerDir} from './render-tools.ts';
import {SCENE_EFFECTS_VERSION} from './scene-motion.ts';
import type {SceneVideoProps} from './scene-video.tsx';
import {sceneNoAt} from './timeline.ts';

/** 같은 입력으로 다시 해도 같은 거절. INPUT 은 인코딩하기 전, CHECK 는 만든 영상의 자동 검사다. */
export class RenderRejectedError extends Error {
  readonly stage: 'INPUT' | 'CHECK';
  readonly problems: readonly Problem[];

  constructor(stage: 'INPUT' | 'CHECK', message: string, problems: readonly Problem[], options?: ErrorOptions) {
    super(message, options);
    this.stage = stage;
    this.problems = problems;
  }
}

/** 입력을 검사하다 난 오류를 거절로 바꾼다. 다시 하면 될 수 있는 오류는 그대로 둔다. */
export async function rejecting<T>(check: () => T | Promise<T>): Promise<T> {
  try {
    return await check();
  } catch (cause) {
    if (isEnvironmentFailure(cause)) throw cause;
    throw new RenderRejectedError('INPUT', cause instanceof Error ? cause.message : String(cause), problemsOf(cause), {cause});
  }
}

/** 소리 계획의 narrationLufs 를 잰다. 파일은 렌더와 같은 검사를 거친다. 번들과 브라우저는 띄우지 않는다. */
export async function measureVoices(
  outputDir: string, {timelineJson, inputDir}: Pick<RenderRequest, 'timelineJson' | 'inputDir'>,
): Promise<{narrationLufs: number | null}> {
  const stage = await createStage(outputDir);
  try {
    return await rejecting(async () => {
      const {timeline} = resolveTimeline(timelineJson);
      if (!timeline.assets) throw new Error('Timeline has no scenes to measure');
      await prepareInputs(timeline.assets, inputDir, stage, timeline.tracks);
      return {narrationLufs: await quietestVoiceLufs(timeline, stage)};
    });
  } finally {
    await removeStage(stage, outputDir);
  }
}

/** 여러 렌더가 같이 쓰는 번들과 브라우저. */
export type RenderSession = Awaited<ReturnType<typeof openSession>>;

async function openSession(outputDir: string, stage: string) {
  const emptyPublicDir = join(stage, 'public');
  await mkdir(emptyPublicDir);
  const started = performance.now();
  // 입력과 폰트는 렌더마다 다르므로 번들을 만든 뒤 publicDir 에 넣는다.
  const serveUrl = await bundle({
    entryPoint: join(workerDir, 'src/root.tsx'), outDir: join(stage, 'bundle'), publicDir: emptyPublicDir,
  });
  const publicDir = join(serveUrl, 'public');
  await mkdir(publicDir, {recursive: true});
  const bundleMilliseconds = Math.round(performance.now() - started);
  const options = browserOptions();
  const browser = await openBrowser('chrome', options);
  return {outputDir, stage, publicDir, bundleMilliseconds, browser, shared: {serveUrl, puppeteerInstance: browser, ...options}};
}

/** 번들과 브라우저를 한 번 준비해 넘기고, 끝나면 중간 파일까지 정리한다. */
export async function withRenderSession<T>(
  outputDir: string, use: (session: RenderSession) => Promise<T>,
): Promise<T> {
  const stage = await createStage(outputDir);
  let session: RenderSession | undefined;
  try {
    session = await openSession(outputDir, stage);
    return await use(session);
  } finally {
    await session?.browser.close({silent: true});
    await removeStage(stage, outputDir);
  }
}

/** 타임라인과 입력 파일을 모두 확인하고 렌더할 준비를 한다. 거절할 입력은 여기서 멈춘다. */
async function prepareTimeline(
  {publicDir, shared}: RenderSession, {timelineJson, inputDir, soundPlan}: Omit<RenderRequest, 'name'>,
) {
  const {timeline, identity, style, inputs, voiceOverMusicLu} = await rejecting(async () => {
    const {timeline, ...identity} = resolveTimeline(timelineJson, soundPlan);
    if (!timeline.assets || !timeline.tracks.scenes) throw new Error('Timeline has no scenes to render');
    const style = resolveCaptionStyle(timeline);
    const inputs = await prepareInputs(timeline.assets, inputDir, publicDir, timeline.tracks);
    assertVideosFillScenes(timeline, inputs);
    await assertSceneVoices(timeline, publicDir);
    const voiceOverMusicLu = await assertVoicesAboveMusic(timeline, publicDir);
    return {timeline, identity, style, inputs, voiceOverMusicLu};
  });
  await writeFile(join(publicDir, fontFile(style.font)), style.bytes);
  const inputProps: SceneVideoProps = captionProps(timeline, style);
  const composition = await selectComposition({...shared, id: 'SceneVideo', inputProps}).catch((cause: Error) => {
    // 자막 크기는 브라우저에서만 잴 수 있다. 그 밖의 실패는 브라우저의 문제일 수 있어 거절로 보지 않는다.
    const [overflow, startMs] = /Caption \d+ at (\d+)ms does not fit preset [^\n]*/.exec(cause.message) ?? [];
    if (!overflow) throw cause;
    const sceneNo = sceneNoAt(timeline.tracks.scenes!, Number(startMs));
    throw new RenderRejectedError('INPUT', overflow, [{code: 'CAPTION_OVERFLOW', sceneNo, message: overflow}], {cause});
  });
  const {captionBoxes} = composition.props as SceneVideoProps;
  return {timeline, identity, style, inputs, voiceOverMusicLu, inputProps, composition, captionBoxes: captionBoxes!};
}

export interface RenderRequest {
  readonly timelineJson: string;
  readonly soundPlan?: RenderSoundPlan;
  /** 타임라인의 assets[].file 이 있는 폴더. */
  readonly inputDir: string;
  /** 결과 파일 이름. <name>.mp4 와 <name>.json 을 만든다. */
  readonly name: string;
  /** 앞 실행이 같은 입력으로 만든 MP4. 인코딩하지 않고 검사와 기록만 다시 한다. 화면이 입력과 같은지는 보지 않는다. */
  readonly existing?: string;
  /** 프레임을 그리는 탭 수의 상한. 코어보다 많이 열지 않는다. 메모리는 이 수를 따라 는다. */
  readonly tabs?: number;
}

/** 자동 검사를 모두 통과한 MP4 와 기록만 결과 폴더에 옮긴다. */
export async function renderTimeline(session: RenderSession, {name, existing, tabs, ...request}: RenderRequest) {
  assert.match(name, /^[a-z0-9]+(-[a-z0-9]+)*$/, 'Render name must be a plain file name');
  const started = performance.now();
  const {timeline, identity, style, inputs, voiceOverMusicLu, inputProps, composition, captionBoxes} =
    await prepareTimeline(session, request);
  const inputMilliseconds = Math.round(performance.now() - started);

  const draft = join(session.stage, `${name}.mp4`);
  const encodeStarted = performance.now();
  if (existing) {
    await copyFile(existing, draft);
  } else {
    await renderMedia({
      ...session.shared, composition, inputProps,
      // JPEG 프레임의 전체 범위가 출력에 남지 않도록 BT.709 제한 범위로 변환한다.
      colorSpace: 'bt709', pixelFormat: 'yuv420p',
      codec: 'h264', audioCodec: 'aac', enforceAudioTrack: true, outputLocation: draft,
      // Remotion 은 코어보다 큰 수를 거절한다.
      concurrency: tabs ? Math.min(tabs, availableParallelism()) : '100%',
    });
  }
  const encodeMilliseconds = Math.round(performance.now() - encodeStarted);

  const checkStarted = performance.now();
  const measured = await measureRender(draft, timeline, captionBoxes);
  const problems = findRenderProblems(timeline, style.preset, measured);
  if (problems.length) {
    const messages = problems.map(({message}) => message).join('\n- ');
    throw new RenderRejectedError('CHECK', `Render "${name}" failed its checks:\n- ${messages}`, problems);
  }
  const checkMilliseconds = Math.round(performance.now() - checkStarted);

  const video = await readFile(draft);
  const {loudnessLufs, truePeakDbtp, longestSilenceMs, longestBlackMs} = measured;
  const report = {
    ...timeline.target, frames: measured.frames,
    ...identity,
    inputs,
    // true 면 아래의 버전은 영상을 만든 것이 아니라 이번에 검사한 실행기의 것이다.
    reused: existing !== undefined,
    sceneEffectsVersion: SCENE_EFFECTS_VERSION,
    captionPreset: {id: style.preset.id, version: style.preset.version},
    captionFont: {id: style.font.id, sha256: style.font.sha256},
    remotionVersion: VERSION,
    durationSeconds: measured.durationMs / 1_000,
    videoCodec: measured.videoCodec, audioCodec: measured.audioCodec, audioSampleRate: measured.audioSampleRate,
    checks: {voiceOverMusicLu, loudnessLufs, truePeakDbtp, longestSilenceMs, longestBlackMs, captionBoxes},
    sha256: createHash('sha256').update(video).digest('hex'),
    inputMilliseconds, encodeMilliseconds, checkMilliseconds,
    totalMilliseconds: Math.round(performance.now() - started),
    bytes: video.byteLength,
  };
  const reportDraft = join(session.stage, `${name}.json`);
  await writeFile(reportDraft, JSON.stringify(report, null, 2) + '\n');
  // 기록이 있으면 그 영상도 다 옮겨진 것이다. 이전 기록이 새 영상 옆에 남지 않게 먼저 지운다.
  await rm(join(session.outputDir, `${name}.json`), {force: true});
  await rename(draft, join(session.outputDir, `${name}.mp4`));
  await rename(reportDraft, join(session.outputDir, `${name}.json`));
  return report;
}

/** 영상을 만들지 않고 고른 프레임만 PNG 로 그린다. */
export async function renderFrames(
  session: RenderSession, request: Omit<RenderRequest, 'name'>, frames: readonly number[],
): Promise<Buffer[]> {
  const {inputProps, composition} = await prepareTimeline(session, request);
  const images: Buffer[] = [];
  for (const frame of frames) {
    const {buffer} = await renderStill({...session.shared, composition, inputProps, frame, imageFormat: 'png'});
    images.push(buffer!);
  }
  return images;
}
