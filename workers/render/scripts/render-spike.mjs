import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync} from 'node:fs';
import {mkdir, mkdtemp, readFile, realpath, rm, writeFile} from 'node:fs/promises';
import {dirname, extname, join, resolve} from 'node:path';
import {performance} from 'node:perf_hooks';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {bundle} from '@remotion/bundler';
import {openBrowser, renderMedia, renderStill, selectComposition} from '@remotion/renderer';
import {captionRegistry, resolveCaptionStyle} from '../src/caption-style.ts';
import {parseTimeline} from '../src/parse-timeline.ts';

const worker = fileURLToPath(new URL('../', import.meta.url));
const output = resolve(worker, 'out');
const fixture = parseTimeline(JSON.parse(await readFile(join(worker, 'src/spike-timeline.json'), 'utf8')));

function createTimingFixture() {
  const rate = 48_000;
  const samples = fixture.target.durationMs * rate / 1_000;
  const wav = Buffer.alloc(44 + samples * 2);
  wav.write('RIFF', 0);
  wav.writeUInt32LE(wav.length - 8, 4);
  wav.write('WAVEfmt ', 8);
  wav.writeUInt32LE(16, 16);
  wav.writeUInt16LE(1, 20);
  wav.writeUInt16LE(1, 22);
  wav.writeUInt32LE(rate, 24);
  wav.writeUInt32LE(rate * 2, 28);
  wav.writeUInt16LE(2, 32);
  wav.writeUInt16LE(16, 34);
  wav.write('data', 36);
  wav.writeUInt32LE(samples * 2, 40);

  for (const cue of fixture.tracks.captions) {
    const start = cue.startMs * rate / 1_000;
    const length = Math.min(cue.endMs * rate / 1_000 - start, rate / 5);
    for (let offset = 0; offset < length; offset += 1) {
      const envelope = Math.min(offset, length - offset, 480) / 480;
      const value = Math.sin(offset * 2 * Math.PI * 523 / rate) * envelope * 6_000;
      wav.writeInt16LE(Math.round(value), 44 + (start + offset) * 2);
    }
  }
  return wav;
}

// 기본은 Remotion 이 버전을 고정한 headless shell 이고 처음 실행할 때 node_modules/.remotion 에 받는다.
// 일반 Chrome 을 지정하면 예전 headless 모드가 없으므로 chrome-for-testing 모드로 띄운다.
const browserExecutable = process.env.REMOTION_BROWSER_EXECUTABLE || undefined;
assert(!browserExecutable || existsSync(browserExecutable), 'REMOTION_BROWSER_EXECUTABLE must point to an existing binary');
const chromeMode = browserExecutable ? 'chrome-for-testing' : 'headless-shell';

await mkdir(output, {recursive: true});
const stage = await mkdtemp(join(output, '.build-'));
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
    entryPoint: join(worker, 'src/root.tsx'),
    outDir: join(stage, 'bundle'),
    publicDir,
  });
  browser = await openBrowser('chrome', {browserExecutable, chromeMode});
  const shared = {serveUrl, puppeteerInstance: browser, browserExecutable, chromeMode};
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
  const stagePath = await realpath(stage);
  assert.equal(dirname(stagePath), await realpath(output));
  await rm(stagePath, {recursive: true});
}

function fontFile(font) {
  return `${font.id}${extname(font.file)}`;
}

function inputPropsFor(timeline, {preset, font}) {
  return {timeline, preset, font: {id: font.id, weight: font.weight, file: fontFile(font)}};
}

/** 폰트를 못 읽거나 자막이 안전 영역에 들어가지 않으면 렌더를 시작하기 전에 거절돼야 한다. */
async function assertLayoutChecks(shared) {
  const [first, second] = fixture.tracks.captions;
  const select = (input, fontChange) => {
    const timeline = parseTimeline(input);
    const inputProps = inputPropsFor(timeline, resolveCaptionStyle(timeline));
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
  const inputProps = inputPropsFor(parseTimeline({...fixture, captionPresetId: preset.id}), style);
  const composition = await selectComposition({...shared, id: 'KoreanCaptionSpike', inputProps});
  const draft = join(stage, videoName);
  const encodeStarted = performance.now();
  await renderMedia({
    ...shared, composition, inputProps,
    codec: 'h264', audioCodec: 'aac', outputLocation: draft, concurrency: 1,
  });
  const encodeMilliseconds = Math.round(performance.now() - encodeStarted);
  const video = await readFile(draft);
  const {stdout} = await promisify(execFile)(process.execPath, [
    join(worker, 'node_modules/@remotion/cli/remotion-cli.js'), 'ffprobe',
    '-v', 'error', '-show_streams', '-show_format', '-of', 'json', draft,
  ]);
  const probe = JSON.parse(stdout);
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
