import assert from 'node:assert/strict';
import {createHash} from 'node:crypto';
import {test} from 'node:test';
import {resolveTimeline} from '../src/sound-plan.ts';

const id = '01234567-89ab-cdef-0123-456789abcdef';
const image = {id: 'scene', kind: 'IMAGE', file: 'scene.png', sha256: 'a'.repeat(64), rightsStatus: 'CLEARED'};
const audio = (id: string, durationMs: number) => ({...image, id, kind: 'AUDIO', file: id + '.wav', durationMs});
const base = {
  schemaVersion: 1, target: {width: 1080, height: 1920, fps: 30, durationMs: 2000},
  assets: [image, audio('voice', 2000)],
  tracks: {
    scenes: [{startMs: 0, endMs: 2000, assetId: 'scene'}],
    captions: [{startMs: 0, endMs: 2000, text: '소리 검사', voiceAssetId: 'voice'}],
  },
};
const music = {assetId: 'song', startMs: 0, durationMs: 3000, gainDb: -17};
const effect = {assetId: 'hit', startMs: 300, durationMs: 200, gainDb: -12};
const plan = {id, music, effects: [effect, {...effect, startMs: 1300}]};
const assets = [...base.assets, audio('song', 3000), audio('hit', 200)];
const json = JSON.stringify({...base, assets});
const hash = (text: string) => createHash('sha256').update(text).digest('hex');

test('the report identifies the plan and hashes the timeline with all repeated cues', () => {
  const result = resolveTimeline(json, plan);
  assert.equal(result.soundPlanId, id);
  assert.deepEqual(result.timeline.tracks.music, {assetId: 'song', gainDb: -17});
  assert.deepEqual(result.timeline.tracks.soundEffects, [
    {assetId: 'hit', startMs: 300, gainDb: -12}, {assetId: 'hit', startMs: 1300, gainDb: -12},
  ]);
  assert.equal(result.timelineSha256, hash(JSON.stringify(result.timeline)));
  assert.notEqual(result.timelineSha256, hash(json));
});

test('a silent plan keeps narration and its ID, legacy input retains its byte hash', () => {
  const original = JSON.stringify(base, null, 2);
  assert.deepEqual(resolveTimeline(original), {timeline: base, timelineSha256: hash(original)});
  const silent = resolveTimeline(original, {id, music: null, effects: []});
  assert.equal(silent.soundPlanId, id);
  assert.deepEqual(silent.timeline, base);
});

test('reject ambiguous, unusable and inconsistent sound plans before encoding', () => {
  const applied = resolveTimeline(json, plan).timeline;
  assert.throws(() => resolveTimeline(JSON.stringify(applied), plan), /preselected/);
  assert.throws(() => resolveTimeline(json, {...plan, id: ''}), /plan ID/);
  assert.throws(() => resolveTimeline(json, {...plan, music: {...music, startMs: 1}}), /start at zero/);
  assert.throws(() => resolveTimeline(json, {...plan, music: {...music, durationMs: 2000}}), /duration/);
  assert.throws(() => resolveTimeline(json, {...plan, effects: [effect, effect]}), /starts before/);
  assert.throws(() => resolveTimeline(json, {...plan, music: {...music, gainDb: 1}}), /schema/);
  const revoked = assets.map(a => a.id === 'hit' ? {...a, rightsStatus: 'NOT_PUBLISHABLE'} : a);
  assert.throws(() => resolveTimeline(JSON.stringify({...base, assets: revoked}), plan), /CLEARED/);
});
