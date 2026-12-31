import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {mkdir, readFile, writeFile} from 'node:fs/promises';
import {join} from 'node:path';
import {performance} from 'node:perf_hooks';
import {measureLoudness} from '../src/audio-levels.ts';
import {renderFrames, renderTimeline, withRenderSession} from '../src/render-timeline.ts';
import {callFf, workerDir} from '../src/render-tools.ts';
import {frameAt} from '../src/timeline.ts';
import {chimeEffect, chordMusic, shapePicture, speechLikeVoice, sunriseClip, whooshEffect} from './sample-media.mjs';

const output = join(workerDir, 'out');
const target = {width: 1080, height: 1920, fps: 30, durationMs: 45_000};
const sentences = [
  '주소창에 주소를 넣고\n엔터를 누르면', '화면 뒤에서는\n많은 일이 일어납니다',
  '먼저 브라우저는\n서버의 위치를 찾습니다', '외우기 쉬운 이름을\n숫자로 바꾸는 일이죠',
  '이 일을 맡은 것이\nDNS라는 시스템입니다', '전화번호부와\n비슷한 역할을 합니다',
  '위치를 알아내면\n서버와 연결합니다', '서로 인사를 나누고\n암호도 정합니다',
  '이제 브라우저가\n페이지를 요청합니다', '서버는 필요한 파일을\n골라 보내 줍니다',
  '받은 파일은\n작은 조각으로 옵니다', '조각을 모아\n원래 모습으로 맞춥니다',
  '글과 그림을 배치하고\n색을 입히면', '우리가 보는 화면이\n완성됩니다',
  '이 모든 일이\n눈 깜짝할 사이에 끝나죠', '다음에 주소를 누를 때\n한번 떠올려 보세요',
];

const crossfade = {type: 'crossfade', durationMs: 500};
const slideLeft = {type: 'slide-left', durationMs: 400};
const clipMs = 15_000;
/** cues 는 장면에 넣을 문장 수, emphasis 는 강조할 자막의 순서, captures 는 결과 영상에서 뽑을 시각이다. */
const compositions = [
  {
    name: 'scenes-8-images',
    scenes: [
      {durationMs: 5_600, cues: 2, assetId: 'picture-1', motion: 'zoom-in'},
      {durationMs: 5_600, cues: 2, assetId: 'picture-2', motion: 'pan-right', transition: crossfade},
      {durationMs: 5_600, cues: 2, assetId: 'picture-3', motion: 'zoom-out', transition: slideLeft},
      {durationMs: 5_700, cues: 2, assetId: 'picture-4', motion: 'pan-up', transition: crossfade},
      {durationMs: 5_700, cues: 2, assetId: 'picture-5', motion: 'pan-left', transition: slideLeft},
      {durationMs: 5_600, cues: 2, assetId: 'picture-6', motion: 'zoom-in'},
      {durationMs: 5_600, cues: 2, assetId: 'picture-7', motion: 'pan-down', transition: crossfade},
      {durationMs: 5_600, cues: 2, assetId: 'picture-8', motion: 'zoom-out', transition: slideLeft},
    ],
    emphasis: [4, 13],
    captures: {'zoom-start': 0, 'zoom-end': 5_500, crossfade: 5_850, 'slide-left': 11_400},
  },
  {
    name: 'scenes-5-images-video',
    scenes: [
      {durationMs: 6_000, cues: 2, assetId: 'picture-1', motion: 'zoom-in'},
      {durationMs: 6_000, cues: 2, assetId: 'picture-2', motion: 'pan-left', transition: slideLeft},
      {durationMs: clipMs, cues: 6, assetId: 'clip', transition: crossfade},
      {durationMs: 6_000, cues: 2, assetId: 'picture-3', motion: 'pan-down', transition: slideLeft},
      {durationMs: 6_000, cues: 2, assetId: 'picture-4', transition: crossfade},
      {durationMs: 6_000, cues: 2, assetId: 'picture-5', motion: 'zoom-out'},
    ],
    emphasis: [6],
    captures: {'video-start': 12_250, 'video-end': 26_900, 'slide-over-video': 27_200},
  },
];

/** 목소리가 든 영상 셋만 이은 구성. 음악과 앱 음성이 없어 원본 소리가 빠지면 무음 검사에 걸린다. */
const voiceClips = 'scenes-3-voice-clips';
const voiceClipScenes = [
  // 배경음은 전환이 덮는 동안에도 파일에 이어지지만 결과에는 없어야 한다. 다음 장면은 그만큼 늦게 말한다.
  {durationMs: 4_000, gainDb: 0, sound: {ambience: 0.02}},
  {durationMs: 3_800, gainDb: 0, sound: {leadMs: 600}, transition: crossfade},
  {durationMs: 4_200, gainDb: -6, sound: {}, transition: slideLeft},
];

/**
 * 백엔드의 TimelineJsonTest 가 승인한 대본에서 만드는 타임라인. 장면마다 말하기 시작하는 때를 달리해 소리가 바뀌거나 밀리면 드러난다.
 * 말 사이가 3초를 넘으면 완성본의 무음 검사에 걸린다.
 */
const approvedScript = 'final-timeline-clip-voices';
const approvedVoiceLeadMs = [2_000, 500];

// 이름을 주면 그 구성만 렌더한다.
const only = process.argv[2];
const selected = compositions.filter(({name}) => !only || name === only);
const withVoiceClips = !only || only === voiceClips;
const withApprovedScript = !only || only === approvedScript;
assert(selected.length || withVoiceClips || withApprovedScript,
  `Unknown composition "${only}". Use one of: ${[...compositions.map(({name}) => name), voiceClips, approvedScript].join(', ')}`);

/** 음성 사이 간격이 같도록 장면마다 자막을 놓고, 자막은 다음 음성이 시작할 때까지 둔다. 효과음은 전환과 강조할 자막에 맞춘다. */
function buildTimeline({scenes, emphasis}, assets) {
  const assetOf = (assetId) => assets.find(({id}) => id === assetId);
  const captions = [];
  let sceneStart = 0;
  const placed = scenes.map(({durationMs, cues, ...scene}) => {
    const spoken = sentences.slice(captions.length, captions.length + cues)
      .map((text, index) => ({text, voiceAssetId: `voice-${captions.length + index + 1}`}));
    const quietMs = durationMs - spoken.reduce((sum, {voiceAssetId}) => sum + assetOf(voiceAssetId).durationMs, 0);
    const gapMs = Math.floor(quietMs / (cues + 1));
    let startMs = sceneStart + gapMs;
    for (const cue of spoken) {
      const endMs = startMs + assetOf(cue.voiceAssetId).durationMs + gapMs;
      captions.push({startMs, endMs, ...cue});
      startMs = endMs;
    }
    sceneStart += durationMs;
    return {startMs: sceneStart - durationMs, endMs: sceneStart, ...scene};
  });
  const soundEffects = [
    ...placed.filter(({transition}) => transition).map(({startMs}) => ({startMs, assetId: 'whoosh', gainDb: -12})),
    ...emphasis.map((index) => ({startMs: captions[index].startMs, assetId: 'chime', gainDb: -12})),
  ].sort((first, second) => first.startMs - second.startMs);
  const used = new Set(['music', ...[...placed, ...soundEffects].map(({assetId}) => assetId), ...captions.map(({voiceAssetId}) => voiceAssetId)]);
  return {
    schemaVersion: 1, target, assets: assets.filter(({id}) => used.has(id)),
    tracks: {scenes: placed, music: {assetId: 'music', gainDb: -16}, soundEffects, captions},
  };
}

/** 저장소에 큰 파일을 두지 않도록 시험 파일을 코드로 만든다. */
async function createAssets(inputDir) {
  const assets = [];
  const add = async (id, kind, extension, bytes, extra) => {
    const file = `${id}.${extension}`;
    if (bytes) await writeFile(join(inputDir, file), bytes);
    const sha256 = createHash('sha256').update(await readFile(join(inputDir, file))).digest('hex');
    assets.push({id, kind, file, sha256, rightsStatus: 'NOT_PUBLISHABLE', ...extra});
  };
  for (let index = 0; index < 8; index += 1) {
    // 비율이 다른 그림도 화면을 채우는지 보려고 하나는 가로로 만든다.
    const [width, height] = index === 1 ? [1920, 1440] : [target.width, target.height];
    await add(`picture-${index + 1}`, 'IMAGE', 'png', shapePicture(index, width, height));
  }
  for (const [index, sentence] of sentences.entries()) {
    const {wav, durationMs} = speechLikeVoice(sentence);
    await add(`voice-${index + 1}`, 'AUDIO', 'wav', wav, {durationMs});
  }
  await add('music', 'AUDIO', 'wav', chordMusic(target.durationMs), {durationMs: target.durationMs, rightsStatus: 'CLEARED'});
  await add('whoosh', 'AUDIO', 'wav', whooshEffect(400), {durationMs: 400, rightsStatus: 'CLEARED'});
  await add('chime', 'AUDIO', 'wav', chimeEffect(500), {durationMs: 500, rightsStatus: 'CLEARED'});
  // 다음 장면의 전환이 덮는 동안에도 영상이 이어지도록 그만큼 길게 만든다.
  const durationMs = clipMs + slideLeft.durationMs;
  await sunriseClip(join(inputDir, 'clip.mp4'), durationMs);
  await add('clip', 'VIDEO', 'mp4', null, {durationMs});
  return assets;
}

/** 자막은 장면 내내 보여 준다. 영상은 다음 전환이 덮는 만큼 더 길고, 그때는 말이 끝나 있다. */
async function buildVoiceClips(inputDir) {
  const assets = [];
  const scenes = [];
  const captions = [];
  let startMs = 0;
  for (const [index, {durationMs, gainDb, sound, transition}] of voiceClipScenes.entries()) {
    const id = `voice-clip-${index + 1}`;
    const text = sentences[index];
    const clipDurationMs = durationMs + (voiceClipScenes[index + 1]?.transition.durationMs ?? 0);
    await sunriseClip(join(inputDir, `${id}.mp4`), clipDurationMs, speechLikeVoice(text, {...sound, clipMs: clipDurationMs}).wav);
    const sha256 = createHash('sha256').update(await readFile(join(inputDir, `${id}.mp4`))).digest('hex');
    assets.push({id, kind: 'VIDEO', file: `${id}.mp4`, sha256, durationMs: clipDurationMs, rightsStatus: 'NOT_PUBLISHABLE'});
    const endMs = startMs + durationMs;
    scenes.push({startMs, endMs, assetId: id, ...(transition && {transition}), sourceAudio: {gainDb}});
    captions.push({startMs, endMs, text});
    startMs = endMs;
  }
  return {schemaVersion: 1, target: {...target, durationMs: startMs}, assets, tracks: {scenes, captions}};
}

/** 원본의 소리가 잘리거나 다른 장면으로 밀리지 않고 결과에 들어 있는지 잰다. */
async function renderVoiceClips(session, inputDir) {
  const timeline = await buildVoiceClips(inputDir);
  const {assets, tracks: {scenes, captions}} = timeline;
  // 말이 끝나기 전에 장면이 끝나는 입력은 인코딩하기 전에 거절돼야 한다.
  const cut = {
    ...timeline, target: {...timeline.target, durationMs: 1_000}, assets: assets.slice(0, 1),
    tracks: {scenes: [{...scenes[0], endMs: 1_000}], captions: [{...captions[0], endMs: 1_000}]},
  };
  await assert.rejects(renderFrames(session, {timelineJson: JSON.stringify(cut), inputDir}, []),
    /- Scene 1 at 0ms ends after 1000ms, but the sound in "voice-clip-1" goes on/);

  const report = await renderTimeline(session, {timelineJson: JSON.stringify(timeline, null, 2), inputDir, name: voiceClips});
  for (const [index, {startMs, endMs, sourceAudio}] of scenes.entries()) {
    const original = sourceAudio.gainDb + await measureLoudness(join(inputDir, assets[index].file), 'mov', {startMs: 0, endMs: endMs - startMs});
    const rendered = await measureLoudness(join(output, `${voiceClips}.mp4`), 'mov', {startMs, endMs});
    assert(Math.abs(original - rendered) < 1, `Scene ${index + 1} is ${rendered} LUFS, but its clip is ${original} LUFS`);
  }
  const [{endMs}] = scenes;
  const afterCut = await measureLoudness(join(output, `${voiceClips}.mp4`), 'mov', {startMs: endMs + 50, endMs: endMs + crossfade.durationMs});
  assert(afterCut < -50, `The sound of scene 1 goes on at ${afterCut} LUFS while scene 2 covers it`);
  console.log(JSON.stringify(report, null, 2));
}

/** 저장소의 타임라인에서 시험 영상의 해시만 바꾼다. 배치, 문구와 음량은 백엔드가 만든 그대로다. */
async function renderApprovedScript(session, inputDir) {
  const approvedStarted = performance.now();
  const timeline = JSON.parse(await readFile(join(workerDir, 'tests/fixtures', `${approvedScript}.json`), 'utf8'));
  const {assets, tracks: {scenes, captions}} = timeline;
  assert.equal(scenes.length, approvedVoiceLeadMs.length);
  const spoken = [];
  for (const [index, {startMs, endMs, assetId}] of scenes.entries()) {
    const asset = assets.find(({id}) => id === assetId);
    const text = captions.filter((cue) => cue.startMs >= startMs && cue.startMs < endMs).map((cue) => cue.text).join('');
    const leadMs = approvedVoiceLeadMs[index];
    const {wav, durationMs} = speechLikeVoice(text, {leadMs, clipMs: asset.durationMs});
    const path = join(inputDir, asset.file);
    await sunriseClip(path, asset.durationMs, wav);
    asset.sha256 = createHash('sha256').update(await readFile(path)).digest('hex');
    spoken.push({path, leadMs, durationMs});
  }

  const name = approvedScript;
  const report = await renderTimeline(session, {timelineJson: JSON.stringify(timeline, null, 2), inputDir, name});
  const video = join(output, `${name}.mp4`);
  // 말은 원본과 같은 때 같은 크기로 들리고 그 앞뒤는 조용해야 한다.
  for (const [index, {startMs, endMs}] of scenes.entries()) {
    const {path, leadMs, durationMs} = spoken[index];
    const original = await measureLoudness(path, 'mov', {startMs: leadMs, endMs: leadMs + durationMs});
    const [voiceAt, voiceEnd] = [startMs + leadMs, startMs + leadMs + durationMs];
    const rendered = await measureLoudness(video, 'mov', {startMs: voiceAt, endMs: voiceEnd});
    assert(Math.abs(original - rendered) < 1, `The voice of scene ${index + 1} is ${rendered} LUFS, but its clip is ${original} LUFS`);
    for (const range of [{startMs, endMs: voiceAt - 50}, {startMs: voiceEnd + 50, endMs}]) {
      const quiet = await measureLoudness(video, 'mov', range);
      assert(quiet < -50, `Scene ${index + 1} is ${quiet} LUFS from ${range.startMs}ms to ${range.endMs}ms, where its clip is silent`);
    }
  }
  const captionsStarted = performance.now();
  const captionMatch = await assertCaptionsShown(session, {timeline, inputDir, video, boxes: report.checks.captionBoxes});
  console.log(JSON.stringify({
    ...report, captionMatch, captionMilliseconds: since(captionsStarted), approvedMilliseconds: since(approvedStarted),
  }, null, 2));
}

/**
 * MP4 의 모든 프레임에서 어떤 문구가 보이는지 가려, 문구마다 보인 프레임이 타임라인과 같은지 확인한다.
 * 기준은 그 문구 하나만 넣어 따로 그린 화면이다. default 프리셋은 상자가 불투명해 상자 안의 밝은 점이 곧 글자다.
 * 글자를 읽지는 않는다. 기준도 같은 자막 컴포넌트로 그리므로 글자, 줄바꿈, 상자의 자리가 함께 틀리면 찾지 못한다.
 * 상자 밖도 보지 않는다. 한 줄 자막의 상자 위에 다른 자막이 겹쳐 남아도 찾지 못한다.
 */
async function assertCaptionsShown(session, {timeline, inputDir, video, boxes}) {
  const {target: {width, fps, durationMs}, tracks: {captions}} = timeline;
  // 버퍼 한도를 넘지 않게 자막이 놓이는 높이만 잘라 줄여 읽는다.
  const shrink = 4;
  const top = Math.floor(Math.min(...boxes.map(({topPx}) => topPx)) / shrink) * shrink;
  const rows = Math.ceil((Math.max(...boxes.map(({bottomPx}) => bottomPx)) - top) / shrink);
  const columns = width / shrink;
  const lettersOf = async (path) => {
    const {stdout} = await callFf('ffmpeg', [
      '-v', 'error', '-i', path, '-an', '-fps_mode', 'passthrough', '-vf', `crop=${width}:${rows * shrink}:0:${top},scale=${columns}:${rows},format=gray`,
      '-c:v', 'rawvideo', '-f', 'image2pipe', 'pipe:1',
    ], {encoding: 'latin1', stripFinalNewline: false});
    return Buffer.from(stdout, 'latin1');
  };
  /** 상자 안에서 두 화면의 글자가 겹치는 비율. 같으면 1 에 가깝다. */
  const overlap = (box, first, second, at) => {
    let both = 0;
    let either = 0;
    for (let row = Math.ceil((box.topPx - top) / shrink); row < Math.floor((box.bottomPx - top) / shrink); row += 1) {
      for (let column = Math.ceil(box.leftPx / shrink); column < Math.floor(box.rightPx / shrink); column += 1) {
        const pixel = row * columns + column;
        const [left, right] = [first[pixel] > 128, second[at + pixel] > 128];
        if (left && right) both += 1;
        if (left || right) either += 1;
      }
    }
    return either ? both / either : 0;
  };

  const references = [];
  for (const [index, {text}] of captions.entries()) {
    const alone = {...timeline, tracks: {...timeline.tracks, captions: [{startMs: 0, endMs: durationMs, text}]}};
    const [image] = await renderFrames(session, {timelineJson: JSON.stringify(alone), inputDir}, [0]);
    const path = join(inputDir, `caption-${index + 1}.png`);
    await writeFile(path, image);
    references.push(await lettersOf(path));
  }
  const frames = await lettersOf(video);
  const frameSize = columns * rows;
  const shown = [];
  let weakestMatch = 1;
  let closestOther = 0;
  for (let frame = 0; (frame + 1) * frameSize <= frames.length; frame += 1) {
    const scores = references.map((reference, index) => overlap(boxes[index], reference, frames, frame * frameSize));
    const best = scores.indexOf(Math.max(...scores));
    weakestMatch = Math.min(weakestMatch, scores[best]);
    closestOther = Math.max(closestOther, ...scores.filter((_, index) => index !== best));
    const last = shown.at(-1);
    // 글자가 충분히 겹치지 않으면 어느 문구도 아니다.
    const text = scores[best] > 0.8 ? captions[best].text : null;
    if (last?.text === text) last.to = frame + 1;
    else shown.push({text, from: frame, to: frame + 1});
  }
  const expected = captions.map(({startMs, endMs, text}) => ({text, from: frameAt(startMs, fps), to: frameAt(endMs, fps)}));
  assert.deepEqual(shown, expected, 'The captions in the video must match the timeline');
  assert(closestOther < 0.5, `Captions look alike (${closestOther}), so the check cannot tell them apart`);
  return {weakestMatch, closestOther};
}

const started = performance.now();
const since = (from) => Math.round(performance.now() - from);
await withRenderSession(output, async (session) => {
  const sessionMilliseconds = since(started);
  const inputDir = join(session.stage, 'input');
  await mkdir(inputDir);
  if (withVoiceClips) await renderVoiceClips(session, inputDir);
  if (withApprovedScript) await renderApprovedScript(session, inputDir);
  if (!selected.length) return;
  const assetsStarted = performance.now();
  const assets = await createAssets(inputDir);
  const sampleMilliseconds = since(assetsStarted);

  const timelines = selected.map((composition) => JSON.stringify(buildTimeline(composition, assets), null, 2));
  // 음악을 줄이지 않은 입력은 인코딩하기 전에 거절돼야 한다.
  const loud = JSON.parse(timelines.at(-1));
  loud.tracks.music.gainDb = 0;
  await assert.rejects(renderFrames(session, {timelineJson: JSON.stringify(loud), inputDir}, []),
    /Music is too loud for the voices:\n- Caption 1 at \d+ms has a voice at/);

  const repeatStarted = performance.now();
  // 마지막 캡처는 전환 중인 프레임이다.
  const repeatFrame = frameAt(Object.values(selected.at(-1).captures).at(-1), target.fps);
  const [first, second] = await renderFrames(session, {timelineJson: timelines.at(-1), inputDir}, [repeatFrame, repeatFrame]);
  assert(first.equals(second), 'The same frame must render to the same bytes');
  const repeatMilliseconds = since(repeatStarted);

  for (const [index, {name, captures}] of selected.entries()) {
    const report = await renderTimeline(session, {timelineJson: timelines[index], inputDir, name});
    for (const [label, milliseconds] of Object.entries(captures)) {
      await callFf('ffmpeg', [
        '-v', 'error', '-y', '-ss', String(milliseconds / 1_000), '-i', join(output, `${name}.mp4`),
        '-frames:v', '1', '-update', '1', join(output, `${name}-${label}.png`),
      ]);
    }
    console.log(JSON.stringify(report, null, 2));
  }
  console.log(JSON.stringify({
    sessionMilliseconds, sampleMilliseconds, repeatMilliseconds, totalMilliseconds: since(started),
  }));
});
