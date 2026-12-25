import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {performance} from 'node:perf_hooks';
import {bundle} from '@remotion/bundler';
import {openBrowser, renderMedia, renderStill, selectComposition} from '@remotion/renderer';
import {captionRegistry, resolveCaptionStyle} from '../src/caption-style.ts';
import {parseTimeline} from '../src/parse-timeline.ts';
import {browserOptions, captionProps, createStage, fontFile, probeFile, removeStage, workerDir} from '../src/render-tools.ts';
import {encodeWav, SAMPLE_RATE} from './sample-media.mjs';

const output = join(workerDir, 'out');
const fixture = parseTimeline(JSON.parse(await readFile(join(workerDir, 'src/spike-timeline.json'), 'utf8')));

function createTimingFixture() {
  const samples = new Int16Array(fixture.target.durationMs * SAMPLE_RATE / 1_000);
  for (const cue of fixture.tracks.captions) {
    const start = cue.startMs * SAMPLE_RATE / 1_000;
    const length = Math.min(cue.endMs * SAMPLE_RATE / 1_000 - start, SAMPLE_RATE / 5);
    for (let offset = 0; offset < length; offset += 1) {
      const envelope = Math.min(offset, length - offset, 480) / 480;
      const value = Math.sin(offset * 2 * Math.PI * 523 / SAMPLE_RATE) * envelope * 6_000;
      samples[start + offset] = Math.round(value);
    }
  }
  return encodeWav(samples);
}

const options = browserOptions();
const stage = await createStage(output);
const publicDir = join(stage, 'public');
const started = performance.now();
let browser;
try {
  await mkdir(publicDir);
  await writeFile(join(publicDir, 'timing-fixture.wav'), createTimingFixture());
  // 해시를 확인한 바이트만 번들에 넣는다. 자막 글자까지 확인하므로 거절할 입력은 여기서 멈춘다.
  const styles = [];
  for (const {id} of captionRegistry.presets) {
    const style = resolveCaptionStyle({...fixture, captionPresetId: id});
    await writeFile(join(publicDir, fontFile(style.font)), style.bytes);
    styles.push(style);
  }
  const serveUrl = await bundle({
    entryPoint: join(workerDir, 'src/root.tsx'),
    outDir: join(stage, 'bundle'),
    publicDir,
  });
  browser = await openBrowser('chrome', options);
  const shared = {serveUrl, puppeteerInstance: browser, ...options};
  await assertLayoutChecks(shared);
  const setupMilliseconds = performance.now() - started;

  const results = [];
  for (const style of styles) results.push(await renderPreset(shared, style, setupMilliseconds));
  assert.equal(new Set(results.map(({capture}) => capture)).size, results.length, 'Presets must look different');
  // 모든 프리셋이 통과한 뒤에만 결과를 바꾼다.
  for (const {names, reportName, report} of results) {
    for (const name of names) await writeFile(join(output, name), await readFile(join(stage, name)));
    await writeFile(join(output, reportName), JSON.stringify(report, null, 2) + '\n');
    console.log(JSON.stringify(report, null, 2));
  }
} finally {
  await browser?.close({silent: true});
  await removeStage(stage, output);
}

/** 폰트를 못 읽거나 자막이 안전 영역에 들어가지 않으면 렌더를 시작하기 전에 거절돼야 한다. */
async function assertLayoutChecks(shared) {
  const [first, second] = fixture.tracks.captions;
  const select = (input, fontChange) => {
    const timeline = parseTimeline(input);
    const inputProps = captionProps(timeline, resolveCaptionStyle(timeline));
    Object.assign(inputProps.font, fontChange);
    return selectComposition({...shared, id: 'KoreanCaptionSpike', inputProps});
  };
  const withSecondText = (text) => ({...fixture, tracks: {captions: [first, {...second, text}]}});

  // 형식 상한까지 채운 한글은 지금처럼 줄바꿈해서 받는다.
  await select(withSecondText(`${'가'.repeat(22)}\n${'나'.repeat(22)}`));
  await select(withSecondText(`${'가'.repeat(12)}\u3000`));
  await assert.rejects(select(withSecondText('W'.repeat(22))),
    /Caption 2 at 2200ms does not fit preset "default": a line is wider than the box/);
  await assert.rejects(select({...withSecondText('W'.repeat(22)), captionPresetId: 'test-outline'}),
    /Caption 2 at 2200ms does not fit preset "test-outline": a line is wider than the box/);
  await assert.rejects(select({...fixture, target: {...fixture.target, height: 400}}),
    /Caption 1 at 200ms does not fit preset "default": the box leaves the safe area/);
  await assert.rejects(select(fixture, {file: 'missing.ttf'}),
    /Caption font "noto-sans-kr-700" could not be loaded/);
}

async function renderPreset(shared, style, setupMilliseconds) {
  const {preset, font} = style;
  const presetStarted = performance.now();
  const suffix = preset.id === 'default' ? '' : `-${preset.id}`;
  const videoName = `korean-caption-spike${suffix}.mp4`;
  const inputProps = captionProps(parseTimeline({...fixture, captionPresetId: preset.id}), style);
  const composition = await selectComposition({...shared, id: 'KoreanCaptionSpike', inputProps});
  const draft = join(stage, videoName);
  const encodeStarted = performance.now();
  await renderMedia({
    ...shared, composition, inputProps,
    codec: 'h264', audioCodec: 'aac', outputLocation: draft, concurrency: '100%',
  });
  const encodeMilliseconds = Math.round(performance.now() - encodeStarted);
  const video = await readFile(draft);
  const probe = await probeFile(draft);
  const visual = probe.streams.find((stream) => stream.codec_type === 'video');
  const audio = probe.streams.find((stream) => stream.codec_type === 'audio');
  assert.equal(visual?.codec_name, 'h264');
  assert.equal(visual.width, fixture.target.width);
  assert.equal(visual.height, fixture.target.height);
  assert.equal(visual.avg_frame_rate, `${fixture.target.fps}/1`);
  assert.equal(audio?.codec_name, 'aac');
  assert(Math.abs(Number(probe.format.duration) * 1_000 - fixture.target.durationMs) < 50);
  const names = [videoName];
  for (const frame of [30, 90]) {
    const name = `caption-${frame}${suffix}.png`;
    await renderStill({...shared, composition, inputProps, frame, output: join(stage, name)});
    names.push(name);
  }
  const report = {
    ...fixture.target, frames: composition.durationInFrames,
    captionPreset: {id: preset.id, version: preset.version},
    captionFont: {id: font.id, sha256: font.sha256},
    durationSeconds: Number(probe.format.duration),
    videoCodec: visual.codec_name, audioCodec: audio.codec_name, audioSampleRate: Number(audio.sample_rate),
    sha256: createHash('sha256').update(video).digest('hex'),
    encodeMilliseconds,
    totalMilliseconds: Math.round(setupMilliseconds + performance.now() - presetStarted),
    bytes: video.byteLength,
  };
  const capture = createHash('sha256').update(await readFile(join(stage, names[1]))).digest('hex');
  return {names, reportName: `render-report${suffix}.json`, report, capture};
}
