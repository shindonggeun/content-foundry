import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {existsSync, mkdirSync, mkdtempSync, readFileSync, rmSync, symlinkSync, truncateSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {after, before, test} from 'node:test';
import {problemsOf} from '../src/problems.ts';
import {assertVideosFillScenes, prepareInputs} from '../src/render-inputs.ts';
import {callFf, probeFile} from '../src/render-tools.ts';
import {inputPath, type AssetKind, type CaptionTimeline, type TimelineAsset} from '../src/timeline.ts';

const root = mkdtempSync(join(tmpdir(), 'render-inputs-'));
const inputDir = join(root, 'input');
const publicDir = join(root, 'public');
const pathOf = (file: string) => join(inputDir, file);

before(async () => {
  mkdirSync(inputDir);
  const [width, height] = [16, 16];
  const frames = ['-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'gray', '-video_size', `${width}x${height}`,
    '-frame_size', String(width * height), '-framerate', '10', '-i', 'pipe:0'];
  const samples = ['-f', 's16le', '-ar', '48000', '-ac', '1', '-i', 'pipe:0'];
  const make = (input: string[], bytes: number, ...output: string[]) =>
    callFf('ffmpeg', ['-v', 'error', ...input, ...output], {input: Buffer.alloc(bytes, 60)});
  await make(frames, width * height, '-frames:v', '1', '-update', '1', pathOf('picture.png'));
  await make(frames, width * height * 10, '-c:v', 'libx264', '-pix_fmt', 'yuv420p', pathOf('clip.mp4'));
  await make(samples, 96_000, pathOf('voice.wav'));
  await callFf('ffmpeg', ['-v', 'error', '-i', pathOf('clip.mp4'), '-f', 'lavfi', '-i', 'sine=duration=1.12', '-c:v', 'copy',
    '-c:a', 'aac', pathOf('voiced.mp4')]);
  await make(samples, 96_000, '-c:a', 'aac', pathOf('sound-only.mp4'));
  await make(samples, 96_000, '-c:a', 'aac', '-f', 'mp4', pathOf('voice.m4a'));
  await make(samples, 96_000, '-c:a', 'libmp3lame', pathOf('voice.mp3'));
  await make(frames, width * height, '-frames:v', '1', '-update', '1', '-pix_fmt', 'yuvj420p', pathOf('photo.jpg'));
  await make(frames, width * height, '-frames:v', '1', '-update', '1', '-vf', 'scale=8194:2', pathOf('wide.png'));
});
after(() => rmSync(root, {recursive: true}));

function assetFor(kind: AssetKind, file: string, change: Partial<TimelineAsset> = {}): TimelineAsset {
  const sha256 = createHash('sha256').update(readFileSync(pathOf(file))).digest('hex');
  return {
    id: 'sample', kind, file, sha256, rightsStatus: 'NOT_PUBLISHABLE',
    ...(kind !== 'IMAGE' && {durationMs: 1_000}), ...change,
  };
}
const prepare = (...assets: TimelineAsset[]) => prepareInputs(assets, inputDir, publicDir);

test('verified bytes are copied and recorded with their measured length', async () => {
  const assets = [
    assetFor('IMAGE', 'picture.png'), assetFor('VIDEO', 'clip.mp4', {durationMs: 1_002}), assetFor('AUDIO', 'voice.wav'),
  ];
  const inputs = await prepare(...assets);
  assert.deepEqual(inputs.map(({kind, durationMs}) => [kind, durationMs]), [['IMAGE', null], ['VIDEO', 1_000], ['AUDIO', 1_000]]);
  for (const [index, asset] of assets.entries()) {
    const bytes = readFileSync(pathOf(asset.file));
    assert(bytes.equals(readFileSync(join(publicDir, inputPath(asset)))));
    assert.deepEqual(
      [inputs[index].file, inputs[index].sha256, inputs[index].bytes], [asset.file, asset.sha256, bytes.byteLength],
    );
  }
});

test('a file with another hash is rejected and not copied', async () => {
  const asset = assetFor('IMAGE', 'picture.png', {sha256: 'a'.repeat(64)});
  await assert.rejects(prepare(asset), /"sample" file picture\.png SHA-256 is [0-9a-f]{64}, expected a{64}/);
  assert(!existsSync(join(publicDir, inputPath(asset))));
});

test('a length that differs from the timeline is rejected with both values', async () => {
  await assert.rejects(prepare(assetFor('AUDIO', 'voice.wav', {durationMs: 1_003})),
    /voice\.wav is 1000ms, but the timeline says 1003ms \(tolerance 2ms\)/);
  await assert.rejects(prepare(assetFor('VIDEO', 'clip.mp4', {durationMs: 997})), /clip\.mp4 is 1000ms, .* 997ms/);
});

test('a video whose sound outlasts the picture may state either length, and the picture must fill the scene', async () => {
  const {format} = await probeFile(pathOf('voiced.mp4'), 'mov');
  const wholeMs = Math.ceil(Number(format.duration) * 1_000);
  assert(wholeMs >= 1_120);
  const [inputs] = await Promise.all([wholeMs, 1_000].map((durationMs) => prepare(assetFor('VIDEO', 'voiced.mp4', {durationMs}))));
  assert.equal(inputs[0].durationMs, 1_000);
  await assert.rejects(prepare(assetFor('VIDEO', 'voiced.mp4', {durationMs: 1_060})), /is 1000ms, .* 1060ms/);

  const timeline = (endMs: number, transitionMs = 0) => ({tracks: {captions: [], scenes: [
    {startMs: 0, endMs, assetId: 'sample'},
    {startMs: endMs, endMs: endMs + 500, assetId: 'sample', transition: {type: 'crossfade', durationMs: transitionMs}},
  ]}}) as unknown as CaptionTimeline;
  assertVideosFillScenes(timeline(1_000), inputs);
  assert.throws(() => assertVideosFillScenes(timeline(1_100), inputs), /Scene 1 at 0ms needs 1100ms .* ends at 1000ms/);
  assert.throws(() => assertVideosFillScenes(timeline(900, 200), inputs), (error: Error) => {
    assert.match(error.message, /Scene 1 at 0ms needs 1100ms/);
    assert.deepEqual(problemsOf(error).map(({code, sceneNo}) => [code, sceneNo]), [['SCENE_VIDEO_SHORT', 1]]);
    return true;
  });
});

test('an unusable file names the first scene that uses it', async () => {
  const changed = {...assetFor('IMAGE', 'picture.png'), id: 'changed', sha256: '0'.repeat(64)};
  const scenesOf = (assetId: string) => [{startMs: 0, endMs: 500, assetId: 'other'}, {startMs: 500, endMs: 1_000, assetId}];
  const captions = [{startMs: 600, endMs: 900, text: '자막', voiceAssetId: 'changed'}];
  // 장면의 영상, 자막의 내레이션, 장면이 없는 음악 순서다.
  for (const [tracks, sceneNo] of [
    [{scenes: scenesOf('changed')}, 2], [{scenes: scenesOf('other'), captions}, 2], [{scenes: scenesOf('other')}, undefined],
  ] as const) {
    await assert.rejects(prepareInputs([changed], inputDir, publicDir, tracks), (error) => {
      assert.deepEqual(problemsOf(error).map(({code, sceneNo}) => [code, sceneNo]), [['INPUT_FILE_UNUSABLE', sceneNo]]);
      return true;
    });
  }
});

test('the other accepted formats pass with the length read by ffprobe', async () => {
  await prepare(assetFor('IMAGE', 'photo.jpg'));
  for (const file of ['voice.m4a', 'voice.mp3']) {
    const {streams: [stream]} = await probeFile(pathOf(file));
    await prepare(assetFor('AUDIO', file, {durationMs: Math.ceil(Number(stream.duration) * 1_000)}));
  }
});

test('files that are too large to decode safely are rejected', async () => {
  await assert.rejects(prepare(assetFor('IMAGE', 'wide.png')), /wide\.png is 8194x2, the limit is 8192px per side/);
  const picture = assetFor('IMAGE', 'picture.png');
  writeFileSync(pathOf('huge.png'), '');
  truncateSync(pathOf('huge.png'), 64 * 1_024 ** 2 + 1);
  await assert.rejects(prepare({...picture, file: 'huge.png'}), /huge\.png is 67108865 bytes, the limit for IMAGE is 67108864/);
});

test('animated pictures and playlists in front of a sound are rejected', async () => {
  const picture = readFileSync(pathOf('picture.png'));
  const chunk = Buffer.concat([Buffer.from([0, 0, 0, 8]), Buffer.from('acTL'), Buffer.alloc(12)]);
  // 서명(8바이트)과 IHDR(25바이트) 뒤에 넣는다.
  writeFileSync(pathOf('animated.png'), Buffer.concat([picture.subarray(0, 33), chunk, picture.subarray(33)]));
  await assert.rejects(prepare(assetFor('IMAGE', 'animated.png')), /animated\.png is an animated PNG/);
  writeFileSync(pathOf('list.mp3'),
    Buffer.concat([Buffer.from('ffconcat version 1.0\nfile voice.wav\n#'), readFileSync(pathOf('voice.mp3'))]));
  await assert.rejects(prepare(assetFor('AUDIO', 'list.mp3')), /list\.mp3 does not start with MP3 data/);
});

test('contents that do not match the kind are rejected', async () => {
  await assert.rejects(prepare(assetFor('VIDEO', 'sound-only.mp4')), /no supported VIDEO stream, found audio aac/);
  writeFileSync(pathOf('text.png'), 'not a picture');
  await assert.rejects(prepare(assetFor('IMAGE', 'text.png')), /text\.png .*(not a readable IMAGE|no supported IMAGE stream)/);
  // 재생 목록으로 다른 파일을 열게 하는 입력도 확장자의 형식으로만 읽는다.
  writeFileSync(pathOf('playlist.mp4'), `#EXTM3U\n#EXT-X-TARGETDURATION:1\n#EXTINF:1,\n${pathOf('clip.mp4')}\n#EXT-X-ENDLIST\n`);
  await assert.rejects(prepare(assetFor('VIDEO', 'playlist.mp4')), /playlist\.mp4 is not a readable VIDEO/);
});

test('missing files, folders and links out of the input folder are rejected', async (t) => {
  const picture = assetFor('IMAGE', 'picture.png');
  await assert.rejects(prepare({...picture, file: 'missing.png'}), /missing\.png could not be read/);
  mkdirSync(pathOf('folder.png'));
  await assert.rejects(prepare({...picture, file: 'folder.png'}), /folder\.png is not a regular file/);

  writeFileSync(join(root, 'outside.png'), readFileSync(pathOf('picture.png')));
  try {
    symlinkSync(join(root, 'outside.png'), pathOf('outside-link.png'));
    symlinkSync(pathOf('picture.png'), pathOf('inside-link.png'));
  } catch {
    t.skip('Symbolic links are not available');
    return;
  }
  await assert.rejects(prepare({...picture, file: 'outside-link.png'}), /outside-link\.png points outside the input folder/);
  await prepare({...picture, file: 'inside-link.png'});
});
