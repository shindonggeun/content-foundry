import assert from 'node:assert/strict';
import {execFile} from 'node:child_process';
import {createHash} from 'node:crypto';
import {existsSync} from 'node:fs';
import {mkdir, mkdtemp, readFile, realpath, rm, writeFile} from 'node:fs/promises';
import {dirname, join, resolve} from 'node:path';
import {performance} from 'node:perf_hooks';
import {fileURLToPath} from 'node:url';
import {promisify} from 'node:util';
import {bundle} from '@remotion/bundler';
import {renderMedia, renderStill, selectComposition} from '@remotion/renderer';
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
const browser = {browserExecutable, chromeMode: browserExecutable ? 'chrome-for-testing' : 'headless-shell'};

await mkdir(output, {recursive: true});
const stage = await mkdtemp(join(output, '.build-'));
const started = performance.now();
try {
  const publicDir = join(stage, 'public');
  await mkdir(publicDir);
  await writeFile(join(publicDir, 'timing-fixture.wav'), createTimingFixture());
  const serveUrl = await bundle({
    entryPoint: join(worker, 'src/root.tsx'),
    outDir: join(stage, 'bundle'),
    publicDir,
  });
  const inputProps = {};
  const composition = await selectComposition({
    serveUrl, id: 'KoreanCaptionSpike', inputProps, ...browser,
  });
  const draft = join(stage, 'korean-caption-spike.mp4');
  const encodeStarted = performance.now();
  await renderMedia({
    serveUrl, composition, inputProps, ...browser,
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
  for (const frame of [30, 90]) {
    await renderStill({
      serveUrl, composition, inputProps, ...browser, frame,
      output: join(stage, `caption-${frame}.png`),
    });
  }
  const report = {
    ...fixture.target, frames: composition.durationInFrames,
    durationSeconds: Number(probe.format.duration),
    videoCodec: visual.codec_name, audioCodec: audio.codec_name, audioSampleRate: Number(audio.sample_rate),
    sha256: createHash('sha256').update(video).digest('hex'),
    encodeMilliseconds, totalMilliseconds: Math.round(performance.now() - started),
    bytes: video.byteLength,
  };
  for (const name of ['korean-caption-spike.mp4', 'caption-30.png', 'caption-90.png']) {
    await writeFile(join(output, name), await readFile(join(stage, name)));
  }
  await writeFile(join(output, 'render-report.json'), JSON.stringify(report, null, 2) + '\n');
  console.log(JSON.stringify(report, null, 2));
} finally {
  const stagePath = await realpath(stage);
  assert.equal(dirname(stagePath), await realpath(output));
  await rm(stagePath, {recursive: true});
}
