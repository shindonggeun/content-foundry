import assert from 'node:assert/strict';
import {test} from 'node:test';
import {parseTimeline} from '../src/parse-timeline.ts';
import type {CaptionCue, CaptionTimeline, Scene, SoundEffect, TimelineAsset} from '../src/timeline.ts';

const asset = (id: string, change: Partial<TimelineAsset> = {}): TimelineAsset => ({
  id, kind: 'IMAGE', file: `${id}.png`, sha256: '0'.repeat(64), rightsStatus: 'NOT_PUBLISHABLE', ...change,
});
const audio = (id: string, durationMs: number, change: Partial<TimelineAsset> = {}) =>
  asset(id, {kind: 'AUDIO', file: `${id}.wav`, durationMs, ...change});
const video = (id: string, durationMs: number) => asset(id, {kind: 'VIDEO', file: `${id}.mp4`, durationMs});

const assets = [
  asset('picture'), video('clip', 5_300), asset('ending'),
  audio('voice-1', 2_000), audio('voice-2', 3_000), audio('song', 12_000, {rightsStatus: 'CLEARED'}),
];
const scenes: Scene[] = [
  {startMs: 0, endMs: 4_000, assetId: 'picture', motion: 'zoom-in'},
  {startMs: 4_000, endMs: 9_000, assetId: 'clip', transition: {type: 'crossfade', durationMs: 500}},
  {startMs: 9_000, endMs: 12_000, assetId: 'ending', transition: {type: 'slide-left', durationMs: 300}},
];
const captions: CaptionCue[] = [
  {startMs: 500, endMs: 3_000, text: '첫 장면', voiceAssetId: 'voice-1'},
  {startMs: 5_000, endMs: 8_500, text: '둘째 장면', voiceAssetId: 'voice-2'},
  {startMs: 9_500, endMs: 11_500, text: '음성 없는 장면'},
];
const music = {assetId: 'song', gainDb: -14};
const base: CaptionTimeline = {
  schemaVersion: 1, target: {width: 1080, height: 1920, fps: 30, durationMs: 12_000},
  assets, tracks: {scenes, music, captions},
};

const replace = <T>(items: readonly T[], index: number, change: Partial<T>): T[] =>
  items.map((item, position) => position === index ? {...item, ...change} : item);
const withTracks = (change: Partial<CaptionTimeline['tracks']>) => ({...base, tracks: {...base.tracks, ...change}});
const withScene = (index: number, change: Partial<Scene>) => withTracks({scenes: replace(scenes, index, change)});
const withCaption = (index: number, change: Partial<CaptionCue>) =>
  withTracks({captions: replace(captions, index, change)});
const withAsset = (index: number, change: Partial<TimelineAsset>) => ({...base, assets: replace(assets, index, change)});
const rejects = (input: unknown, message: RegExp) => assert.throws(() => parseTimeline(input), message);

test('scenes, voices and music at their limits are accepted', () => {
  parseTimeline(base);
  // 전환이 장면 전체를 덮고, 음성이 자막과 장면 끝에 정확히 닿고, 말 없는 구간이 꼭 2초다.
  parseTimeline(withTracks({
    scenes: replace(replace(scenes, 2, {transition: {type: 'crossfade', durationMs: 300}}), 1, {
      transition: {type: 'slide-left', durationMs: 2_000},
    }),
    captions: replace(replace(captions, 0, {startMs: 2_000, endMs: 4_000}), 1, {startMs: 6_000, endMs: 9_000}),
  }));
});

test('without music the voices must carry the whole video', () => {
  const withoutMusic = (...cues: CaptionCue[]) => ({...base, assets: assets.slice(0, 5), tracks: {scenes, captions: cues}});
  // 장면마다 보면 짧은 쉼이지만 이어지면 길다.
  rejects(withoutMusic(...captions), /Video without music has no voice for 2500ms from 2500ms to 5000ms, but the limit is 2000ms/);
  const second = {...captions[1], startMs: 4_500, endMs: 8_500};
  rejects(withoutMusic(captions[0], second), /Video without music has no voice for 4500ms from 7500ms to 12000ms/);
  parseTimeline(withoutMusic(captions[0], second, {startMs: 9_000, endMs: 11_000, text: '셋', voiceAssetId: 'voice-1'}));
  rejects({...base, assets: assets.slice(0, 3), tracks: {scenes, captions: []}}, /Scenes need at least one voice or music/);
});

test('a voice pushed past the end of the video by frame rounding is rejected', () => {
  const ending = (startMs: number) => withCaption(2, {startMs, endMs: 12_000, voiceAssetId: 'voice-1'});
  parseTimeline(ending(10_000));
  rejects({...ending(9_999), assets: replace(assets, 3, {durationMs: 2_001})},
    /Caption 3 at 9999ms has a voice that plays until 12001ms, after the video ends at 12000ms/);
});

test('assets, voices and music need scenes', () => {
  const plain = captions[2];
  parseTimeline({...base, assets: undefined, tracks: {captions: [plain]}});
  for (const input of [
    {...base, tracks: {captions: [plain]}},
    {...base, assets: undefined, tracks: {captions: [plain], music}},
    {...base, assets: undefined, tracks: {captions: [captions[0]]}},
    {...base, assets: undefined, tracks: {captions: [plain], soundEffects: [{startMs: 0, assetId: 'whoosh', gainDb: -12}]}},
  ]) rejects(JSON.parse(JSON.stringify(input)), /need tracks\.scenes/);
});

test('asset format rules come from the schema', () => {
  for (const [index, change] of [
    [0, {file: '../picture.png'}], [0, {file: 'https://example.com/a.png'}], [0, {file: 'picture.svg'}],
    [0, {durationMs: 1_000}], [0, {sha256: 'A'.repeat(64)}], [1, {file: 'clip.png'}], [3, {file: 'voice-1.mp4'}],
  ] as const) rejects(withAsset(index, change), /schema: \/assets\/\d/);
  const {durationMs, ...withoutDuration} = assets[1];
  assert.equal(durationMs, 5_300);
  rejects({...base, assets: [assets[0], withoutDuration, ...assets.slice(2)]}, /\/assets\/1 .*durationMs/);
  rejects(withScene(0, {motion: 'spin' as never}), /schema: .*\/motion/);
  rejects(withTracks({music: {assetId: 'song', gainDb: 1}}), /schema: .*\/gainDb/);
  rejects(withTracks({music: {assetId: 'song', gainDb: -41}}), /schema: .*\/gainDb/);
});

test('every referenced asset exists once with the right kind and every asset is used', () => {
  rejects(withScene(0, {assetId: 'missing'}), /Scene 1 at 0ms uses asset "missing", which is not in assets/);
  rejects(withScene(0, {assetId: 'voice-1'}), /Scene 1 at 0ms needs IMAGE or VIDEO, but asset "voice-1" is AUDIO/);
  rejects(withCaption(0, {voiceAssetId: 'picture'}), /Caption 1 at 500ms needs AUDIO, but asset "picture" is IMAGE/);
  rejects(withTracks({music: {assetId: 'clip', gainDb: 0}}), /Music needs AUDIO, but asset "clip" is VIDEO/);
  rejects(withAsset(2, {id: 'picture'}), /Asset id "picture" is listed twice/);
  rejects(withAsset(2, {file: 'picture.png'}), /Asset file "picture\.png" is listed twice/);
  rejects({...base, assets: [...assets, asset('extra')]}, /Asset "extra" is not used/);
});

test('scenes cover the whole video without gaps or overlaps', () => {
  rejects(withScene(0, {startMs: 100}), /Scene 1 at 100ms must start at 0ms/);
  rejects(withScene(1, {startMs: 4_001}), /Scene 2 at 4001ms must start at 4000ms/);
  rejects(withScene(1, {startMs: 3_999}), /Scene 2 at 3999ms must start at 4000ms/);
  rejects(withScene(2, {endMs: 11_999}), /Scenes end at 11999ms, but the video is 12000ms/);
  rejects(withTracks({scenes: [{startMs: 0, endMs: 1, assetId: 'picture'}, ...scenes]}), /Scene 2 at 0ms must start at 1ms/);
  rejects(withTracks({scenes: [
    {startMs: 0, endMs: 1, assetId: 'picture'}, {startMs: 1, endMs: 2, assetId: 'picture'},
  ]}), /Scene 2 at 1ms ends at 2ms, which is less than one frame at 30fps/);
});

test('motion and transitions are only allowed where they can be shown', () => {
  rejects(withScene(1, {motion: 'pan-left'}), /Scene 2 at 4000ms uses motion "pan-left", which only works on IMAGE/);
  rejects(withScene(0, {transition: scenes[1].transition}), /Scene 1 at 0ms has a transition, but no scene comes before it/);
  rejects(withTracks({scenes: [
    ...scenes.slice(0, 2), {...scenes[2], endMs: 9_200, transition: {type: 'crossfade', durationMs: 201}},
  ]}), /Scene 3 at 9000ms has a 201ms transition, but the scene is 200ms/);
  rejects(withTracks({scenes: [
    {startMs: 0, endMs: 1, assetId: 'picture'},
    {startMs: 1, endMs: 12_000, assetId: 'ending', transition: {type: 'crossfade', durationMs: 32}},
  ]}), /Scene 2 at 1ms has a 32ms transition, which is less than one frame at 30fps/);
});

test('a video must cover its scene and the next transition', () => {
  rejects(withAsset(1, {durationMs: 5_299}),
    /Scene 2 at 4000ms needs 5300ms of video \(scene 5000ms \+ next transition 300ms\), but asset "clip" is 5299ms/);
  parseTimeline(withAsset(1, {durationMs: 60_000}));
});

test('voices that do not match their caption or scene are rejected with both lengths', () => {
  rejects(withAsset(3, {durationMs: 2_501}), /Caption 1 at 500ms has a 2501ms voice, but the caption is 2500ms/);
  rejects(withCaption(0, {startMs: 2_001, endMs: 4_500}),
    /Caption 1 at 2001ms has a voice that ends at 4001ms, but scene 1 ends at 4000ms/);
  rejects(withCaption(0, {startMs: 2_001, endMs: 4_001}), /ends at 4001ms, but scene 1 ends at 4000ms/);
});

test('a scene with a voice cannot stay quiet for more than two seconds', () => {
  const quiet = (gap: number, from: number, to: number) =>
    new RegExp(`Scene 2 at 4000ms has no voice for ${gap}ms from ${from}ms to ${to}ms, but the limit is 2000ms`);
  rejects(withCaption(1, {startMs: 6_001, endMs: 9_001}), /ends at 9001ms, but scene 2 ends at 9000ms/);
  const short = (startMs: number, durationMs: number) => ({
    ...withCaption(1, {startMs, endMs: startMs + durationMs}), assets: replace(assets, 4, {durationMs}),
  });
  rejects(short(6_001, 1_000), quiet(2_001, 4_000, 6_001));
  rejects(short(5_000, 1_999), quiet(2_001, 6_999, 9_000));
  parseTimeline(short(5_000, 2_000));
  rejects({
    ...withTracks({captions: [
      captions[0], {startMs: 4_000, endMs: 5_000, text: '하나', voiceAssetId: 'voice-2'},
      {startMs: 7_001, endMs: 8_001, text: '둘', voiceAssetId: 'voice-2'},
    ]}),
    assets: replace(assets, 4, {durationMs: 1_000}),
  }, quiet(2_001, 5_000, 7_001));
});

test('music must be cleared and long enough without looping', () => {
  for (const rightsStatus of ['REVIEW_REQUIRED', 'NOT_PUBLISHABLE'] as const) {
    rejects(withAsset(5, {rightsStatus}), new RegExp(`Music asset "song" is ${rightsStatus}, but music must be CLEARED`));
  }
  rejects(withAsset(5, {durationMs: 11_999}), /Music asset "song" is 11999ms, but the video is 12000ms/);
});

const withEffects = (effects: readonly SoundEffect[], change: Partial<TimelineAsset> = {}): CaptionTimeline => ({
  ...withTracks({soundEffects: effects}),
  assets: [...assets, audio('whoosh', 400, {rightsStatus: 'CLEARED', ...change})],
});
const effectAt = (startMs: number, change: Partial<SoundEffect> = {}): SoundEffect =>
  ({startMs, assetId: 'whoosh', gainDb: -12, ...change});

test('sound effects may touch each other and the end of the video', () => {
  parseTimeline(withEffects([effectAt(0), effectAt(400), effectAt(11_600)]));
  rejects(withEffects([effectAt(4_000), effectAt(4_399)]),
    /Sound effect 2 at 4399ms starts before sound effect 1 ends at 4400ms/);
  rejects(withEffects([effectAt(9_000), effectAt(4_000)]),
    /Sound effect 2 at 4000ms starts before sound effect 1 ends at 9400ms/);
  rejects(withEffects([effectAt(11_601)]), /Sound effect 1 at 11601ms plays until 12034ms, after the video ends at 12000ms/);
});

test('sound effects need a cleared sound that is in assets', () => {
  for (const rightsStatus of ['REVIEW_REQUIRED', 'NOT_PUBLISHABLE'] as const) {
    rejects(withEffects([effectAt(0)], {rightsStatus}),
      new RegExp(`Sound effect asset "whoosh" is ${rightsStatus}, but sound effects must be CLEARED`));
  }
  rejects(withEffects([effectAt(0, {assetId: 'missing'})]), /Sound effect 1 at 0ms uses asset "missing", which is not in assets/);
  rejects(withEffects([effectAt(0, {assetId: 'picture'})]), /Sound effect 1 at 0ms needs AUDIO, but asset "picture" is IMAGE/);
  rejects({...withEffects([]), tracks: base.tracks}, /Asset "whoosh" is not used by any scene, voice, music or sound effect/);
});

test('sound effect format rules come from the schema', () => {
  for (const change of [{gainDb: 0.1}, {gainDb: -41}, {startMs: -1}, {startMs: 0.5}, {assetId: 'A'}, {volume: 1}]) {
    rejects(withEffects([effectAt(0, change)]), /schema: \/tracks\/soundEffects\/0/);
  }
  rejects(withEffects([]), /schema: \/tracks\/soundEffects /);
});

test('sound effects do not fill the time without a voice or music', () => {
  const whoosh = audio('whoosh', 400, {rightsStatus: 'CLEARED'});
  const soundEffects = [effectAt(3_500)];
  rejects({...base, assets: [...assets.slice(0, 3), whoosh], tracks: {scenes, captions: [], soundEffects}},
    /Scenes need at least one voice or music/);
  rejects({...base, assets: [...assets.slice(0, 5), whoosh], tracks: {scenes, captions, soundEffects}},
    /Video without music has no voice for 2500ms from 2500ms to 5000ms/);
});

/** 장면 셋이 모두 영상이고 둘째 장면만 앱 음성을 쓴다. */
const spokenClips = (...sceneChanges: Partial<Scene>[]): CaptionTimeline => {
  const sourceAudio = {gainDb: 0};
  const clips: Scene[] = [
    {startMs: 0, endMs: 4_000, assetId: 'intro', sourceAudio},
    {startMs: 4_000, endMs: 9_000, assetId: 'clip'},
    {startMs: 9_000, endMs: 12_000, assetId: 'outro', sourceAudio},
  ];
  return {
    ...base,
    assets: [video('intro', 4_000), video('clip', 5_300), video('outro', 3_000), assets[4]],
    tracks: {
      scenes: clips.map((scene, index) => JSON.parse(JSON.stringify({...scene, ...sceneChanges[index]}))),
      captions: [{startMs: 0, endMs: 4_000, text: '첫 장면'}, captions[1], {startMs: 9_000, endMs: 12_000, text: '셋째 장면'}],
    },
  };
};

test('a video keeps its own voice only where the timeline asks for it', () => {
  // 앱 음성과 섞어 써도 장면이 다르면 된다. 영상의 목소리는 장면 내내 말하는 것으로 본다.
  parseTimeline(spokenClips());
  const allClips = spokenClips({}, {sourceAudio: {gainDb: -40}});
  parseTimeline({
    ...allClips, assets: allClips.assets!.slice(0, 3),
    tracks: {...allClips.tracks, captions: [{startMs: 0, endMs: 12_000, text: '내내'}]},
  });
  rejects(withScene(0, {sourceAudio: {gainDb: 0}}), /Scene 1 at 0ms uses sourceAudio, which only works on VIDEO/);
  for (const sourceAudio of [{}, {gainDb: 1}, {gainDb: -41}, {gainDb: 0, muted: false}, true]) {
    rejects(withScene(1, {sourceAudio: sourceAudio as never}), /schema: \/tracks\/scenes\/1\/sourceAudio/);
  }
});

test('an app voice never plays over the voice in a video', () => {
  rejects(spokenClips({}, {sourceAudio: {gainDb: 0}}),
    /^Error: Caption 2 at 5000ms has a voice, but scene 2 already uses the voice in its video$/);
  const both = withTracks({
    scenes: [{startMs: 0, endMs: 5_000, assetId: 'clip'}, {startMs: 5_000, endMs: 12_000, assetId: 'long'}]
      .map((scene) => ({...scene, sourceAudio: {gainDb: 0}})),
    captions: captions.slice(0, 2),
  });
  rejects({...both, assets: [...assets, video('long', 7_000)]}, /Caption 1 at 500ms has a voice, [^\n]+\nCaption 2 at 5000ms has a voice, /);
});

test('every scene without a voice is named once a video voice is used', () => {
  const input = spokenClips({sourceAudio: undefined}, {}, {});
  rejects(input, /but these have none:\n- Scene 1 at 0ms$/);
  const {voiceAssetId, ...quiet} = captions[1];
  assert.equal(voiceAssetId, 'voice-2');
  // 음악이 있어도 목소리가 빠진 장면은 받지 않는다.
  rejects({
    ...input, assets: [...input.assets!.slice(0, 3), assets[5]], tracks: {...input.tracks, music, captions: [quiet]},
  }, /but these have none:\n- Scene 1 at 0ms\n- Scene 2 at 4000ms$/);
});
