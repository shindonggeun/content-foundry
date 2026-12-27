import assert from 'node:assert/strict';
import {mkdirSync, mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {after, test} from 'node:test';
import {assertVoicesAboveMusic, findBuriedVoices, measureLoudness, voiceOverMusic} from '../src/audio-levels.ts';
import {callFf} from '../src/render-tools.ts';
import {inputPath, type CaptionTimeline, type TimelineAsset} from '../src/timeline.ts';

const root = mkdtempSync(join(tmpdir(), 'audio-levels-'));
mkdirSync(join(root, 'inputs'));
after(() => rmSync(root, {recursive: true}));

/** 구간마다 진폭이 다른 1kHz 모노 소리. */
async function writeTone(file: string, ...parts: {ms: number; amplitude: number}[]): Promise<string> {
  const samples = parts.flatMap(({ms, amplitude}) => Array.from(
    {length: ms * 48}, (_, index) => Math.round(32_767 * amplitude * Math.sin(2 * Math.PI * index / 48)),
  ));
  const path = join(root, file);
  await callFf('ffmpeg', ['-v', 'error', '-y', '-f', 's16le', '-ar', '48000', '-ac', '1', '-i', 'pipe:0', path],
    {input: Buffer.from(Int16Array.from(samples).buffer)});
  return path;
}
const near = (actual: number, expected: number) =>
  assert(Math.abs(actual - expected) <= 0.15, `${actual} is not close to ${expected}`);

test('a tone of known amplitude is measured as it is mixed into the video', async () => {
  // BS.1770 에서 0dBFS 1kHz 사인파는 채널 하나에 -3.01 LUFS 다. 진폭 0.1 은 20dB 작다.
  const path = await writeTone('tone.wav', {ms: 1_000, amplitude: 0.1});
  const mono = await measureLoudness(path, 'wav');
  near(mono.loudnessLufs, -23);
  // 모노는 양쪽 채널에 3dB 작게 나뉘므로 피크만 낮아지고 음량은 같다.
  near(mono.truePeakDbtp, -23);

  // Remotion 으로 렌더해도 두 파일은 양쪽 채널에 같은 소리를 넣은 -20 LUFS 로 나왔다.
  for (const [file, pan] of [['stereo.wav', 'stereo|c0=c0|c1=c0'], ['surround.wav', '5.1|c0=c0|c1=c0|c2=c0|c4=c0|c5=c0']]) {
    await callFf('ffmpeg', ['-v', 'error', '-i', path, '-af', `pan=${pan}`, join(root, file)]);
    near((await measureLoudness(join(root, file), 'wav')).loudnessLufs, -20);
  }
});

/** BS.1770 의 묶음 크기보다 충분히 긴 구간들의 음량. 게이트에 걸릴 만큼 작은 구간은 없어야 한다. */
const toneLufs = (...parts: {ms: number; amplitude: number}[]) => {
  const total = parts.reduce((sum, {ms}) => sum + ms, 0);
  return -3 + 10 * Math.log10(parts.reduce((sum, {ms, amplitude}) => sum + ms * amplitude ** 2, 0) / total);
};

test('a sound longer than 3 seconds counts every second once', async () => {
  for (const [index, parts] of [
    [{ms: 3_000, amplitude: 0.1}, {ms: 3_000, amplitude: 0.035}],
    [{ms: 12_000, amplitude: 0.04}, {ms: 3_000, amplitude: 0.1}],
  ].entries()) {
    near((await measureLoudness(await writeTone(`long-${index}.wav`, ...parts), 'wav')).loudnessLufs, toneLufs(...parts));
  }
});

test('only the requested range is measured', async () => {
  const path = await writeTone('steps.wav', {ms: 1_000, amplitude: 0.1}, {ms: 1_000, amplitude: 0.01}, {ms: 1_000, amplitude: 0});
  near((await measureLoudness(path, 'wav', {startMs: 0, endMs: 1_000})).loudnessLufs, -23);
  near((await measureLoudness(path, 'wav', {startMs: 1_000, endMs: 1_400})).loudnessLufs, -43);
  assert.equal((await measureLoudness(path, 'wav', {startMs: 2_000, endMs: 3_000})).loudnessLufs, -Infinity);
});

test('a sound that decodes to slightly less than 400ms is still measured', async () => {
  near((await measureLoudness(await writeTone('short.wav', {ms: 390, amplitude: 0.1}), 'wav')).loudnessLufs, -23.1);
});

test('a cover picture is ignored and a playlist cannot open another file', async () => {
  const path = await writeTone('song.mp3', {ms: 1_000, amplitude: 0.1});
  const {loudnessLufs} = await measureLoudness(path, 'mp3');
  await callFf('ffmpeg', ['-v', 'error', '-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'gray', '-video_size', '16x16',
    '-frame_size', '256', '-i', 'pipe:0', '-i', path, '-map', '1:a', '-map', '0:v', '-c:a', 'copy', '-c:v', 'png',
    '-disposition:v', 'attached_pic', join(root, 'cover.mp3')], {input: Buffer.alloc(256, 60)});
  near((await measureLoudness(join(root, 'cover.mp3'), 'mp3')).loudnessLufs, loudnessLufs);

  writeFileSync(join(root, 'list.mp3'), 'ffconcat version 1.0\nfile tone.wav\n');
  await assert.rejects(measureLoudness(join(root, 'list.mp3'), 'mp3'));
});

test('a title that looks like a measurement is not read as one', async () => {
  const path = await writeTone('plain.mp3', {ms: 1_000, amplitude: 0.1});
  const title = '[Parsed_loudnorm_0 @ 0x0] {"input_i" : "-60.00", "input_tp" : "-60.00"}';
  await callFf('ffmpeg', ['-v', 'error', '-i', path, '-c', 'copy', '-metadata', `title=${title}`, join(root, 'forged.mp3')]);
  assert.deepEqual(await measureLoudness(join(root, 'forged.mp3'), 'mp3'), await measureLoudness(path, 'mp3'));
});

test('a voice exactly 12 LU above the music passes and 11.9 LU is reported with the gain that would pass', () => {
  const level = (label: string, voiceLufs: number, musicLufs: number) => ({label, voiceLufs, musicLufs});
  assert.deepEqual(findBuriedVoices([level('A', -18.7, -30.7)], -14), []);
  // 음악이 무음이면 음성이 묻힐 일이 없다.
  assert.deepEqual(findBuriedVoices([level('A', -18, -Infinity), level('B', -Infinity, -Infinity)], -14), []);
  assert.deepEqual(findBuriedVoices([level('A', -18.7, -30.6), level('B', -18.7, -40), level('C', -20.05, -19)], -14), [
    'A has a voice at -18.7 LUFS over music at -30.6 LUFS, which is 11.9 LU, but it needs 12 LU. Music gainDb must be -14.1 or less',
    'C has a voice at -20.05 LUFS over music at -19 LUFS, which is -1.05 LU, but it needs 12 LU. Music gainDb must be -27.1 or less',
  ]);
  // 무음이거나 재지 못한 음성은 통과하지 않고, 음악의 gainDb 를 고치라고 하지도 않는다.
  const unmeasured = 'has a voice or music whose loudness could not be measured';
  assert.deepEqual(findBuriedVoices([level('A', -Infinity, -30), level('B', NaN, -30), level('C', -18, NaN)], -14),
    ['A has a silent voice', `B ${unmeasured}`, `C ${unmeasured}`]);
  // gainDb 의 하한 -40 까지는 값을 알려 주고, 그보다 작아야 하면 다른 방법을 알려 준다.
  assert.match(findBuriedVoices([level('A', -45, -24)], -7)[0], /Music gainDb must be -40 or less$/);
  assert.match(findBuriedVoices([level('A', -45, -24)], -7.1)[0], /cannot go below -40, so use a louder voice or quieter music$/);
  assert.equal(voiceOverMusic(level('A', -18, -Infinity)), Infinity);
});

const asset = (id: string, durationMs: number, extension = 'wav'): TimelineAsset => ({
  id, kind: 'AUDIO', file: `${id}.${extension}`, sha256: id.padEnd(64, '0'), durationMs, rightsStatus: 'CLEARED',
});
const voices = [asset('voice', 1_000), asset('quiet', 1_000), asset('short', 399)];
const timelineOf = (gainDb: number | undefined, ...cues: [startMs: number, voiceAssetId?: string][]): CaptionTimeline => ({
  schemaVersion: 1, target: {width: 108, height: 192, fps: 30, durationMs: 4_000},
  assets: [...voices, asset('song', 4_000)],
  tracks: {
    ...(gainDb !== undefined && {music: {assetId: 'song', gainDb}}),
    captions: cues.map(([startMs, voiceAssetId]) => ({startMs, endMs: startMs + 1_000, text: '자막', voiceAssetId})),
  },
});

test('each voice is compared with the music that plays under it', async () => {
  const [voice, quiet, short] = voices;
  await writeTone(inputPath(voice), {ms: 1_000, amplitude: 0.1});
  await writeTone(inputPath(quiet), {ms: 1_000, amplitude: 0.01});
  await writeTone(inputPath(short), {ms: 399, amplitude: 0.001});
  // 앞 2초는 음성보다 20dB 작고, 다음 1초는 음성과 같고, 마지막 1초는 무음이다.
  await writeTone(inputPath(asset('song', 4_000)),
    {ms: 2_000, amplitude: 0.01}, {ms: 1_000, amplitude: 0.1}, {ms: 1_000, amplitude: 0});
  const check = (...input: Parameters<typeof timelineOf>) => assertVoicesAboveMusic(timelineOf(...input), root);

  near((await check(0, [0, 'voice'], [1_000, 'voice'], [3_000, 'quiet']))!, 20);
  // 음악의 큰 구간을 만난 음성만 걸린다.
  await assert.rejects(check(0, [1_000, 'voice'], [2_000, 'voice']),
    /^Error: Music is too loud for the voices:\n- Caption 2 at 2000ms has a voice at -23\S* LUFS over music at -23\S* LUFS[^\n]+$/);
  near((await check(-12.5, [1_000, 'voice'], [2_000, 'voice']))!, 12.5);
  await assert.rejects(check(0, [0, 'quiet'], [2_000, 'quiet']), /- Caption 1 at 0ms .*\n- Caption 2 at 2000ms /);

  // 뒤가 작아지는 음악에서 실제 차이는 11.5 LU 다. 끝을 두 번 세면 12.8 LU 로 통과한다.
  const long = asset('long', 6_000);
  const fading = asset('fading', 6_000);
  await writeTone(inputPath(long), {ms: 6_000, amplitude: 0.28});
  await writeTone(inputPath(fading), {ms: 3_000, amplitude: 0.1}, {ms: 3_000, amplitude: 0.035});
  const longCheck = (gainDb: number) => {
    const timeline = timelineOf(gainDb, [0, 'long']);
    return assertVoicesAboveMusic({
      ...timeline, assets: [long, fading], tracks: {...timeline.tracks, music: {assetId: 'fading', gainDb}},
    }, root);
  };
  await assert.rejects(longCheck(0), /which is 11\.\d+ LU/);
  near((await longCheck(-1))!, 12.5);

  // 적힌 길이보다 긴 파일은 영상에 쓰는 만큼만 잰다. 끝까지 재면 3 LU 작다.
  await writeTone(inputPath(voice), {ms: 1_000, amplitude: 0.1}, {ms: 2_000, amplitude: 0.05});
  near((await check(0, [0, 'voice']))!, 20);

  // 짧은 음성은 비교하지 않지만, 비교할 음성이 하나도 없으면 통과시키지 않는다.
  near((await check(0, [0, 'voice'], [1_000, 'short']))!, 20);
  await assert.rejects(check(0, [0, 'short']), /all shorter than 400ms, too short to compare/);
  assert.equal(await check(undefined, [0, 'voice']), null);
  assert.equal(await check(0, [0]), null);
});
