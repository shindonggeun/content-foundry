import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, readdir, readFile, rename, writeFile} from 'node:fs/promises';
import {isAbsolute, join} from 'node:path';
import {renderMedia, selectComposition} from '@remotion/renderer';
import {resolveCaptionStyle} from '../src/caption-style.ts';
import {parseTimeline} from '../src/parse-timeline.ts';
import {prepareInputs} from '../src/render-inputs.ts';
import {withRenderSession} from '../src/render-timeline.ts';
import {captionProps, fontFile, workerDir} from '../src/render-tools.ts';
import {encodeWav, SAMPLE_RATE, shapePicture} from './sample-media.mjs';

const output = process.argv[2];
assert(process.argv.length === 3 && isAbsolute(output), 'Expected one absolute path for a empty output directory');
assert(process.env.REMOTION_BROWSER_EXECUTABLE, 'Set REMOTION_BROWSER_EXECUTABLE to a local browser');
const draft = JSON.parse(await readFile(join(workerDir, '../../scripts/fixtures/draft.json'), 'utf8'));
const target = {width: 1080, height: 1920, fps: 30, durationMs: draft.scenes.reduce((sum, scene) => sum + scene.durationMs, 0)};

assert.deepEqual(await readdir(output), [], 'Expected an empty output directory');
await withRenderSession(output, async ({stage, publicDir, shared}) => {
  const inputDir = join(stage, 'input');
  await mkdir(inputDir);
  const assets = [];
  const scenes = [];
  const captions = [];
  async function add(id, kind, file, bytes, extra = {}) {
    await writeFile(join(inputDir, file), bytes);
    const sha256 = createHash('sha256').update(bytes).digest('hex');
    assets.push({id, kind, file, sha256, rightsStatus: 'NOT_PUBLISHABLE', ...extra});
  }

  let startMs = 0;
  for (const [index, {durationMs, caption}] of draft.scenes.entries()) {
    const endMs = startMs + durationMs;
    const assetId = `picture-${index + 1}`;
    const voiceAssetId = `voice-${index + 1}`;
    await add(assetId, 'IMAGE', `${assetId}.png`, shapePicture(index, target.width, target.height));
    const silence = encodeWav(new Int16Array(durationMs * SAMPLE_RATE / 1000));
    await add(voiceAssetId, 'AUDIO', `${voiceAssetId}.wav`, silence, {durationMs});
    scenes.push({startMs, endMs, assetId, motion: index === 0 ? 'zoom-in' : 'pan-right'});
    captions.push({startMs, endMs, text: caption, voiceAssetId});
    startMs = endMs;
  }

  const timeline = parseTimeline({schemaVersion: 1, target, assets, tracks: {scenes, captions}});
  const style = resolveCaptionStyle(timeline);
  await prepareInputs(timeline.assets, inputDir, publicDir);
  await writeFile(join(publicDir, fontFile(style.font)), style.bytes);
  const inputProps = captionProps(timeline, style);
  const composition = await selectComposition({...shared, id: 'SceneVideo', inputProps});

  // 무음으로 만든 오프라인 시험 영상이다. 실제 발행용 렌더의 음성 검사는 그대로 둔다.
  const outputLocation = join(stage, 'preview.mp4');
  await renderMedia({
    ...shared, composition, inputProps, outputLocation, concurrency: 2,
    codec: 'h264', colorSpace: 'bt709', pixelFormat: 'yuv420p',
    audioCodec: 'aac', sampleRate: SAMPLE_RATE, enforceAudioTrack: true,
  });
  await rename(outputLocation, join(output, 'preview.mp4'));
});
