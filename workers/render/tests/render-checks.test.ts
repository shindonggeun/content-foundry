import assert from 'node:assert/strict';
import {mkdtempSync, rmSync, writeFileSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {test} from 'node:test';
import {
  findRenderProblems, GRAY_HEIGHT, GRAY_WIDTH, longestBlackMs, measureRender, parseAudioLog, type RenderMeasurements,
} from '../src/render-checks.ts';
import {callFf} from '../src/render-tools.ts';
import type {CaptionTimeline} from '../src/timeline.ts';

const timeline: CaptionTimeline = {
  schemaVersion: 1, target: {width: 108, height: 192, fps: 30, durationMs: 4_000},
  tracks: {
    music: {assetId: 'song', gainDb: 0},
    captions: [{startMs: 1_000, endMs: 4_000, text: '자막'}],
  },
};
const preset = {safeArea: {topPx: 10, rightPx: 10, bottomPx: 30, leftPx: 10}};
const box = {topPx: 120, rightPx: 98, bottomPx: 162, leftPx: 10};
const passing: RenderMeasurements = {
  width: 108, height: 192, frameRate: '30/1', frames: 120, durationMs: 4_013,
  videoCodec: 'h264', pixelFormat: 'yuv420p', audioCodec: 'aac', audioSampleRate: 48_000,
  loudnessLufs: -18, truePeakDbtp: -1, longestSilenceMs: 3_000, longestBlackMs: 499, captionBoxes: [box],
};
const problemsOf = (change: Partial<RenderMeasurements>, input = timeline) =>
  findRenderProblems(input, preset, {...passing, ...change}).map(({message}) => message);

test('a render at the limits passes', () => {
  assert.deepEqual(problemsOf({}), []);
  assert.deepEqual(problemsOf({captionBoxes: [{...box, topPx: 9.5, bottomPx: 162.5}]}), []);
});

test('each broken measurement is reported with the value and the limit', () => {
  const cases: [Partial<RenderMeasurements>, string][] = [
    [{width: 100}, 'Resolution is 100x192, expected 108x192'],
    [{frameRate: '25/1'}, 'Frame rate is 25/1, expected 30/1'],
    [{frames: 119}, 'Frame count is 119, expected 120'],
    [{durationMs: 4_051}, 'Duration is 4051ms, expected 4000ms (tolerance 50ms)'],
    [{videoCodec: 'hevc'}, 'Video codec is hevc, expected h264'],
    [{pixelFormat: 'yuvj420p'}, 'Pixel format is yuvj420p, expected yuv420p'],
    [{audioCodec: 'mp3'}, 'Audio codec is mp3, expected aac'],
    [{audioSampleRate: 44_100}, 'Audio sample rate is 44100, expected 48000'],
    [{longestSilenceMs: 3_001}, 'Silence lasts 3001ms, the limit is 3000ms'],
    [{loudnessLufs: -50}, 'Loudness is -50 LUFS, too quiet to hear (limit -50 LUFS)'],
    [{loudnessLufs: NaN}, 'Loudness is NaN LUFS, too quiet to hear (limit -50 LUFS)'],
    [{longestSilenceMs: 4_013, truePeakDbtp: -Infinity}, 'The whole video is silent'],
    [{truePeakDbtp: -0.99}, 'True peak is -0.99dBTP, the limit is -1dBTP'],
    [{truePeakDbtp: NaN}, 'True peak is NaNdBTP, the limit is -1dBTP'],
    [{longestBlackMs: 500}, 'Black screen lasts 500ms, the limit is 500ms'],
    [{captionBoxes: []}, 'Measured caption count is 0, expected 1'],
    [{captionBoxes: [{...box, bottomPx: 163}]}, 'Caption 1 at 1000ms leaves the safe area'],
    [{captionBoxes: [{...box, leftPx: 9}]}, 'Caption 1 at 1000ms leaves the safe area'],
    [{durationMs: 3_990}, 'Caption 1 at 1000ms ends at 4000ms, after the video'],
  ];
  for (const [change, problem] of cases) assert.deepEqual(problemsOf(change), [problem]);
});

test('all problems are reported together', () => {
  assert.equal(problemsOf({frames: 1, truePeakDbtp: 0, longestBlackMs: 4_000}).length, 3);
});

test('a length between two frames is compared with the rounded-up video', () => {
  // 실제 렌더에서 나온 길이다. 프레임과 AAC 패킷이 모두 올림돼 적힌 길이보다 50ms 넘게 길다.
  for (const [durationMs, frames, measuredMs] of [[45_067, 1_353, 45_120], [44_535, 1_337, 44_587]]) {
    const input = {...timeline, target: {...timeline.target, durationMs}};
    assert.deepEqual(problemsOf({frames, durationMs: measuredMs}, input), []);
  }
});

test('audio levels are read from the FFmpeg log', () => {
  const log = [
    '[silencedetect @ 0x1] silence_end: 0.5 | silence_duration: 0.5', '[silencedetect @ 0x1] silence_start: 1',
    '[silencedetect @ 0x1] silence_end: 2.7 | silence_duration: 1.700313',
    '[Parsed_loudnorm_2 @ 0x2] ', '{', '\t"input_i" : "-22.60",', '\t"input_tp" : "-17.73",', '}',
  ].join('\n');
  assert.deepEqual(parseAudioLog(log), {loudnessLufs: -22.6, truePeakDbtp: -17.73, longestSilenceMs: 1_700});
  assert.deepEqual(parseAudioLog('[Parsed_loudnorm_0 @ 0x1]\n"input_i" : "-inf",\n"input_tp" : "-inf",'),
    {loudnessLufs: -Infinity, truePeakDbtp: -Infinity, longestSilenceMs: 0});
  assert(Number.isNaN(parseAudioLog('').truePeakDbtp));
});

test('black frames are counted without the caption rows', () => {
  const frameSize = GRAY_WIDTH * GRAY_HEIGHT;
  const gray = Buffer.alloc(frameSize * 120, 128);
  // 0~9 프레임은 검고, 자막이 나오는 60~89 프레임은 자막 줄만 밝다.
  gray.fill(5, 0, frameSize * 10);
  gray.fill(5, frameSize * 60, frameSize * 90);
  for (let frame = 60; frame < 90; frame += 1) {
    gray.fill(200, frameSize * frame + GRAY_WIDTH * 40, frameSize * frame + GRAY_WIDTH * 54);
  }
  assert.equal(longestBlackMs(gray, timeline, [box]), 1_000);
  // 자막 줄을 빼지 않으면 짧은 구간만 남는다.
  assert.equal(longestBlackMs(gray, {...timeline, tracks: {captions: []}}, []), 333);

  // 밝은 점이 2% 를 넘으면 어두운 그림이지 검은 화면이 아니다.
  const dark = Buffer.alloc(frameSize, 5);
  dark.fill(128, 0, Math.ceil(frameSize * 0.02) + 1);
  assert.equal(longestBlackMs(dark, timeline, [box]), 0);
  assert.equal(longestBlackMs(Buffer.alloc(frameSize * 60, 20), timeline, [box]), 0);
});

test('a caption outside the safe area names its scene', () => {
  const scenes = [{startMs: 0, endMs: 1_000, assetId: 'a'}, {startMs: 1_000, endMs: 4_000, assetId: 'b'}];
  const input = {...timeline, tracks: {...timeline.tracks, scenes}};
  const [problem, ...rest] = findRenderProblems(input, preset, {...passing, captionBoxes: [{...box, topPx: 0}]});
  assert.deepEqual([problem.code, problem.sceneNo, rest], ['CAPTION_OVERFLOW', 2, []]);
});

test('a real file with a black, silent second half fails', async () => {
  const directory = mkdtempSync(join(tmpdir(), 'render-checks-'));
  try {
    const {width, height, fps} = timeline.target;
    const seconds = 8;
    const samples = new Int16Array(48_000 * seconds);
    // 앞 절반은 최대 음량이라 음량 초과도 함께 걸린다.
    for (let index = 0; index < samples.length / 2; index += 1) samples[index] = 32_767 * Math.sin(index / 20);
    const sound = join(directory, 'sound.raw');
    const file = join(directory, 'video.mp4');
    writeFileSync(sound, samples);
    const frames = Buffer.alloc(width * height * fps * seconds, 128).fill(0, width * height * fps * seconds / 2);
    await callFf('ffmpeg', [
      '-v', 'error', '-f', 'image2pipe', '-c:v', 'rawvideo', '-pixel_format', 'gray', '-video_size', `${width}x${height}`,
      '-frame_size', String(width * height), '-framerate', String(fps), '-i', 'pipe:0',
      '-f', 's16le', '-ar', '48000', '-ac', '1', '-i', sound,
      '-vf', 'scale=out_range=tv,format=yuv420p', '-c:v', 'libx264', '-c:a', 'aac', file,
    ], {input: frames});
    const input = {...timeline, target: {...timeline.target, durationMs: seconds * 1_000}};
    const measured = await measureRender(file, input, [box]);
    assert.deepEqual([measured.width, measured.height, measured.frames], [width, height, fps * seconds]);
    const found = findRenderProblems(input, preset, measured);
    assert.deepEqual(found.map(({code}) => code), ['VIDEO_SILENT', 'PEAK_TOO_HIGH', 'BLACK_SCREEN']);
    const problems = found.map(({message}) => message);
    assert.equal(problems.length, 3, problems.join('\n'));
    assert.match(problems[0], /^Silence lasts (39|40)\d\dms/);
    assert.match(problems[1], /^True peak is \d+\.\d+dBTP/);
    assert.equal(problems[2], 'Black screen lasts 4000ms, the limit is 500ms');
  } finally {
    rmSync(directory, {recursive: true});
  }
});
