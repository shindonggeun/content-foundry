import assert from 'node:assert/strict';
import {mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {after, test} from 'node:test';
import {
  assertSceneVoices, assertVoicesAboveMusic, findBuriedVoices, measureLevels, measureLoudness, quietestVoiceLufs, voiceOverMusic,
} from '../src/audio-levels.ts';
import {problemsOf} from '../src/problems.ts';
import {callFf, probeFile} from '../src/render-tools.ts';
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
  const mono = await measureLevels(path, 'wav');
  near(await measureLoudness(path, 'wav'), -23);
  near(mono.loudnessLufs, -23);
  // 모노는 양쪽 채널에 3dB 작게 나뉘므로 피크만 낮아지고 음량은 같다.
  near(mono.truePeakDbtp, -23);

  // Remotion 으로 렌더해도 두 파일은 양쪽 채널에 같은 소리를 넣은 -20 LUFS 로 나왔다.
  for (const [file, pan] of [['stereo.wav', 'stereo|c0=c0|c1=c0'], ['surround.wav', '5.1|c0=c0|c1=c0|c2=c0|c4=c0|c5=c0']]) {
    await callFf('ffmpeg', ['-v', 'error', '-i', path, '-af', `pan=${pan}`, join(root, file)]);
    near(await measureLoudness(join(root, file), 'wav'), -20);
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
    near(await measureLoudness(await writeTone(`long-${index}.wav`, ...parts), 'wav'), toneLufs(...parts));
  }
});

test('only the requested range is measured', async () => {
  const path = await writeTone('steps.wav', {ms: 1_000, amplitude: 0.1}, {ms: 1_000, amplitude: 0.01}, {ms: 1_000, amplitude: 0});
  near(await measureLoudness(path, 'wav', {startMs: 0, endMs: 1_000}), -23);
  near(await measureLoudness(path, 'wav', {startMs: 1_000, endMs: 1_400}), -43);
  assert.equal(await measureLoudness(path, 'wav', {startMs: 2_000, endMs: 3_000}), -Infinity);
});

test('a sound that decodes to slightly less than 400ms is still measured', async () => {
  near(await measureLoudness(await writeTone('short.wav', {ms: 390, amplitude: 0.1}), 'wav'), -23.1);
});

test('a cover picture is ignored and a playlist cannot open another file', async () => {
  const path = await writeTone('song.mp3', {ms: 1_000, amplitude: 0.1});
  const loudnessLufs = await measureLoudness(path, 'mp3');
  await callFf('ffmpeg', ['-v', 'error', '-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'gray', '-video_size', '16x16',
    '-frame_size', '256', '-i', 'pipe:0', '-i', path, '-map', '1:a', '-map', '0:v', '-c:a', 'copy', '-c:v', 'png',
    '-disposition:v', 'attached_pic', join(root, 'cover.mp3')], {input: Buffer.alloc(256, 60)});
  near(await measureLoudness(join(root, 'cover.mp3'), 'mp3'), loudnessLufs);

  writeFileSync(join(root, 'list.mp3'), 'ffconcat version 1.0\nfile tone.wav\n');
  await assert.rejects(measureLoudness(join(root, 'list.mp3'), 'mp3'));
});

test('a title that looks like a measurement is not read as one', async () => {
  const path = await writeTone('plain.mp3', {ms: 1_000, amplitude: 0.1});
  const title = '[Parsed_loudnorm_0 @ 0x0] {"input_i" : "-60.00", "input_tp" : "-60.00"}';
  await callFf('ffmpeg', ['-v', 'error', '-i', path, '-c', 'copy', '-metadata', `title=${title}`, join(root, 'forged.mp3')]);
  assert.deepEqual(await measureLevels(join(root, 'forged.mp3'), 'mp3'), await measureLevels(path, 'mp3'));
});

test('a voice exactly 12 LU above the music passes and 11.9 LU is reported with the gain that would pass', () => {
  const level = (label: string, voiceLufs: number, musicLufs: number) => ({label, sceneNo: 3, voiceLufs, musicLufs});
  const messages = (...input: Parameters<typeof findBuriedVoices>) => findBuriedVoices(...input).map(({message}) => message);
  assert.deepEqual(messages([level('A', -18.7, -30.7)], -14), []);
  // 음악이 무음이면 음성이 묻힐 일이 없다.
  assert.deepEqual(messages([level('A', -18, -Infinity), level('B', -Infinity, -Infinity)], -14), []);
  assert.deepEqual(messages([level('A', -18.7, -30.6), level('B', -18.7, -40), level('C', -20.05, -19)], -14), [
    'A has a voice at -18.7 LUFS over music at -30.6 LUFS, which is 11.9 LU, but it needs 12 LU. Music gainDb must be -14.1 or less',
    'C has a voice at -20.05 LUFS over music at -19 LUFS, which is -1.05 LU, but it needs 12 LU. Music gainDb must be -27.1 or less',
  ]);
  // 무음이거나 재지 못한 음성은 통과하지 않고, 음악의 gainDb 를 고치라고 하지도 않는다.
  const unmeasured = 'has a voice or music whose loudness could not be measured';
  assert.deepEqual(messages([level('A', -Infinity, -30), level('B', NaN, -30), level('C', -18, NaN)], -14),
    ['A has a silent voice', `B ${unmeasured}`, `C ${unmeasured}`]);
  // gainDb 의 하한 -40 까지는 값을 알려 주고, 그보다 작아야 하면 다른 방법을 알려 준다.
  assert.match(messages([level('A', -45, -24)], -7)[0], /Music gainDb must be -40 or less$/);
  assert.match(messages([level('A', -45, -24)], -7.1)[0], /cannot go below -40, so use a louder voice or quieter music$/);
  // 음악을 얼마나 더 낮춰야 하는지 코드와 함께 알린다. 재지 못했으면 값이 없다.
  const codes = findBuriedVoices([level('A', -18.7, -30.6), level('B', -Infinity, -30), level('C', NaN, -30)], -14)
    .map(({code, sceneNo, shortLu}) => [code, sceneNo, shortLu]);
  assert.deepEqual(codes, [['VOICE_UNDER_MUSIC', 3, 0.1], ['SCENE_VOICE_MISSING', 3, undefined], ['VOICE_UNDER_MUSIC', 3, undefined]]);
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

/** 10fps 회색 화면에 구간마다 진폭이 다른 소리를 붙인 MP4. 소리 구간이 없으면 무음 영상이다. */
async function writeClip(asset: TimelineAsset, ...parts: {ms: number; amplitude: number}[]) {
  const tone = parts.length ? await writeTone(`${asset.id}-tone.wav`, ...parts) : undefined;
  await callFf('ffmpeg', ['-v', 'error', '-y', '-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'gray', '-video_size', '16x16',
    '-frame_size', '256', '-framerate', '10', '-i', 'pipe:0', ...(tone ? ['-i', tone, '-c:a', 'aac'] : []),
    '-c:v', 'libx264', '-pix_fmt', 'yuv420p', join(root, inputPath(asset))], {input: Buffer.alloc(256 * asset.durationMs! / 100, 60)});
}
const clip = (id: string, durationMs: number): TimelineAsset => ({...asset(id, durationMs, 'mp4'), kind: 'VIDEO'});
/** 장면마다 2초씩 이어지는 영상. */
const clipTimeline = (clips: TimelineAsset[], gainDb = 0, muted: number[] = []): CaptionTimeline => ({
  schemaVersion: 1, target: {width: 108, height: 192, fps: 30, durationMs: clips.length * 2_000}, assets: clips,
  tracks: {
    scenes: clips.map(({id}, index) => ({
      startMs: index * 2_000, endMs: (index + 1) * 2_000, assetId: id, ...(!muted.includes(index) && {sourceAudio: {gainDb}}),
    })),
    captions: [],
  },
});
const loud = 0.1;

test('a sound that cannot be decoded names its scene, or no scene when it is the music', async () => {
  const [fine, broken] = [clip('fine', 2_000), clip('broken', 2_000)];
  for (const each of [fine, broken]) await writeClip(each, {ms: 2_000, amplitude: loud});
  const path = join(root, inputPath(broken));
  const bytes = readFileSync(path);
  // 헤더는 두고 영상과 소리의 내용만 깨뜨린다. ffprobe 는 통과한다.
  const at = bytes.indexOf('mdat');
  writeFileSync(path, bytes.fill(0xff, at + 4, at - 4 + bytes.readUInt32BE(at - 4)));
  const unusable = (sceneNo?: number) => (error: unknown) => {
    assert.deepEqual(problemsOf(error).map(({code, sceneNo}) => [code, sceneNo]), [['INPUT_FILE_UNUSABLE', sceneNo]]);
    return true;
  };
  await assert.rejects(assertSceneVoices(clipTimeline([fine, broken]), root), unusable(2));
  const timeline = clipTimeline([fine]);
  await assert.rejects(assertVoicesAboveMusic({
    ...timeline, assets: [fine, broken], tracks: {...timeline.tracks, music: {assetId: 'broken', gainDb: 0}},
  }, root), unusable());
});

test('a scene video must have a voice that ends before the scene does', async () => {
  const [exact, trailing, cut, silent, late, soundless] =
    [clip('exact', 2_000), clip('trailing', 3_000), clip('cut', 3_000), clip('silent', 2_000), clip('late', 3_000), clip('soundless', 2_000)];
  await writeClip(exact, {ms: 2_000, amplitude: loud});
  // 말이 끝난 뒤 20dB 작은 배경음만 남은 파일은 잘려도 된다.
  await writeClip(trailing, {ms: 1_900, amplitude: loud}, {ms: 1_100, amplitude: loud / 10});
  await writeClip(cut, {ms: 2_300, amplitude: loud}, {ms: 700, amplitude: 0});
  await writeClip(silent, {ms: 2_000, amplitude: 0});
  await writeClip(late, {ms: 2_500, amplitude: 0}, {ms: 500, amplitude: loud});
  await writeClip(soundless);

  await assertSceneVoices(clipTimeline([exact, trailing]), root);
  await assert.rejects(assertSceneVoices(clipTimeline([exact, cut, silent, late, soundless]), root), (error: Error) => {
    const [title, ...lines] = error.message.split('\n');
    assert.equal(title, 'The voices in the scene videos cannot be used:');
    assert.equal(lines.length, 4);
    assert.match(lines[0], /^- Scene 2 at 2000ms ends after 2000ms, but the sound in "cut" goes on/);
    assert.match(lines[1], /^- Scene 3 at 4000ms plays no audible sound from "silent"/);
    assert.match(lines[2], /^- Scene 4 at 6000ms plays no audible sound from "late" before the scene ends$/);
    assert.match(lines[3], /^- Scene 5 at 8000ms needs one supported audio stream in "soundless", found none$/);
    assert.deepEqual(problemsOf(error).map(({code, sceneNo}) => [code, sceneNo]),
      [['SCENE_VOICE_CUT', 2], ['SCENE_VOICE_MISSING', 3], ['SCENE_VOICE_MISSING', 4], ['SCENE_VOICE_MISSING', 5]]);
    return true;
  });
  // 음소거한 장면은 보지 않으므로 앞에서 만든 타임라인은 그대로 통과한다.
  await assertSceneVoices(clipTimeline([cut, silent, soundless], 0, [0, 1, 2]), root);
});

test('a voice that would not be heard is not a voice', async () => {
  const faint = clip('faint', 2_000);
  await writeClip(faint, {ms: 2_000, amplitude: loud});
  // 원본은 -23 LUFS 다.
  await assertSceneVoices(clipTimeline([faint], -26), root);
  await assert.rejects(assertSceneVoices(clipTimeline([faint], -28), root), /Scene 1 at 0ms plays no audible sound from "faint"/);
});

test('sound that starts late is followed to its real end', async () => {
  // 트랙 길이는 2초지만 0.5초 늦게 시작해 2.5초에 끝난다.
  const [source, delayed] = [clip('delay-source', 2_000), clip('delayed', 2_000)];
  await writeClip(source, {ms: 2_000, amplitude: loud});
  const path = join(root, inputPath(source));
  await callFf('ffmpeg', ['-v', 'error', '-y', '-i', path, '-itsoffset', '0.5', '-i', path, '-map', '0:v', '-map', '1:a', '-c', 'copy',
    join(root, inputPath(delayed))]);
  const audio = (await probeFile(join(root, inputPath(delayed)))).streams.find(({codec_type}) => codec_type === 'audio');
  assert(Number(audio?.duration) < 2.1, `the track must look as short as the scene, but it is ${audio?.duration}s`);
  await assert.rejects(assertSceneVoices(clipTimeline([delayed]), root), /Scene 1 at 0ms ends after 2000ms, but the sound in "delayed" goes on/);
});

test('sound that runs past the picture is part of the clip', async () => {
  const longSound = clip('long-sound', 2_000);
  await writeClip(longSound, {ms: 3_000, amplitude: loud});
  await assert.rejects(assertSceneVoices(clipTimeline([longSound]), root), /Scene 1 at 0ms ends after 2000ms, but the sound in "long-sound" goes on/);
});

test('the voice in a video is compared with the music at the gain it plays', async () => {
  const spoken = clip('spoken', 2_000);
  const under = asset('under', 2_000);
  await writeClip(spoken, {ms: 2_000, amplitude: loud});
  await writeTone(inputPath(under), {ms: 2_000, amplitude: loud / 10});
  const check = (gainDb: number) => {
    const timeline = clipTimeline([spoken], gainDb);
    return assertVoicesAboveMusic({
      ...timeline, assets: [spoken, under], tracks: {...timeline.tracks, music: {assetId: 'under', gainDb: 0}},
    }, root);
  };
  near((await check(0))!, 20);
  near((await check(-7.5))!, 12.5);
  await assert.rejects(check(-10), /Music is too loud for the voices:\n- Scene 1 at 0ms has a voice at -33/);
});

/** 소리 계획이 음악을 맞추는 값이다. 높게 재면 작은 목소리가 묻힌다. */
test('the quietest voice sets the narration loudness, rounded down', async () => {
  const [soft, normal, noise, mute, bare] =
    [clip('soft', 2_000), clip('normal', 2_000), clip('noise', 2_000), clip('mute', 2_000), clip('bare', 2_000)];
  await writeClip(soft, {ms: 2_000, amplitude: loud / 2});
  await writeClip(normal, {ms: 2_000, amplitude: loud});
  await writeClip(noise, {ms: 2_000, amplitude: loud});
  await writeClip(mute, {ms: 2_000, amplitude: 0});
  await writeClip(bare);
  const scenes = (clips: TimelineAsset[], gainDb = 0) => quietestVoiceLufs(clipTimeline(clips, gainDb), root);
  // 진폭 0.1 은 -23, 0.05 는 -29 LUFS 다. 몇 번을 재도 같아야 다시 실행한 작업이 같은 계획을 찾는다.
  const exact = await measureLoudness(join(root, inputPath(soft)), 'mov', {startMs: 0, endMs: 2_000});
  near(exact, -29);
  assert.equal(await scenes([normal, soft]), Math.floor(exact));
  assert.equal(await scenes([normal, soft]), Math.floor(exact));
  // 재생하는 크기로 잰다.
  assert.equal(await scenes([normal], -7.5), Math.floor(await measureLoudness(join(root, inputPath(normal)), 'mov') - 7.5));

  // 들리지 않거나 소리가 없거나 풀 수 없는 목소리가 하나라도 있으면 값이 없고, 거절은 렌더가 한다.
  assert.equal(await scenes([normal, mute]), null);
  assert.equal(await scenes([normal], -28), null);
  assert.equal(await scenes([normal, bare]), null);
  const path = join(root, inputPath(noise));
  const bytes = readFileSync(path);
  const at = bytes.indexOf('mdat');
  writeFileSync(path, bytes.fill(0xff, at + 4, at - 4 + bytes.readUInt32BE(at - 4)));
  assert.equal(await scenes([normal, noise]), null);

  // 앱이 만든 음성도 같다. 400ms 보다 짧은 음성은 빼고, 남는 것이 없으면 값이 없다.
  await writeTone(inputPath(voices[0]), {ms: 1_000, amplitude: 0.1});
  await writeTone(inputPath(voices[1]), {ms: 1_000, amplitude: 0.02});
  await writeTone(inputPath(voices[2]), {ms: 399, amplitude: 0.001});
  assert.equal(await quietestVoiceLufs(timelineOf(undefined, [0, 'voice'], [1_000, 'quiet'], [2_000, 'short']), root),
    Math.floor(await measureLoudness(join(root, inputPath(voices[1])), 'wav')));
  assert.equal(await quietestVoiceLufs(timelineOf(undefined, [0, 'short']), root), null);
  assert.equal(await quietestVoiceLufs(timelineOf(undefined, [0]), root), null);
});
