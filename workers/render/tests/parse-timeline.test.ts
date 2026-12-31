import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {parseTimeline} from '../src/parse-timeline.ts';
import {validateTimeline, type CaptionTimeline} from '../src/timeline.ts';

const fixture: CaptionTimeline = JSON.parse(
  readFileSync(new URL('../src/spike-timeline.json', import.meta.url), 'utf8'),
);
const withText = (text: string): CaptionTimeline => ({
  ...fixture, tracks: {captions: [{startMs: 0, endMs: 1_000, text}]},
});
const withTarget = (target: Partial<CaptionTimeline['target']>): CaptionTimeline => ({
  ...fixture, target: {...fixture.target, ...target},
});

test('schema and code accept the same captions', () => {
  for (const text of ['가', '가'.repeat(22), `${'가'.repeat(22)}\n${'나'.repeat(22)}`, '😀'.repeat(22)]) {
    validateTimeline(withText(text));
    assert.equal(parseTimeline(withText(text)).tracks.captions[0].text, text);
  }
});

test('schema and code reject the same captions and targets', () => {
  const invalid = [
    ...['', ' ', '가'.repeat(23), '가\n', '\n가', '가\n \n나', '가\n나\n다'].map(withText),
    ...[{width: 1079}, {height: 0}, {fps: 121}, {fps: 29.97}, {durationMs: 60_001}].map(withTarget),
  ];
  for (const input of invalid) {
    assert.throws(() => validateTimeline(input), JSON.stringify(input));
    assert.throws(() => parseTimeline(input), /schema/, JSON.stringify(input));
  }
});

test('malformed input is rejected with the failing path', () => {
  assert.throws(() => parseTimeline(null), /schema/);
  assert.throws(() => parseTimeline({...fixture, tracks: {}}), /\/tracks .*captions/);
  assert.throws(() => parseTimeline({...fixture, script: 'x'}), /schema/);
});

test('rules outside the schema still apply', () => {
  const [first, second] = fixture.tracks.captions;
  const captions = (...cues: CaptionTimeline['tracks']['captions']) => ({...fixture, tracks: {captions: cues}});
  assert.throws(() => parseTimeline(captions(first, {...second, startMs: 2_199})), /Caption 2 at 2199ms overlaps caption 1/);
  assert.throws(() => parseTimeline(captions({...second, endMs: 5_001})), /Caption 1 at 2200ms ends at 5001ms, after the video/);
  assert.throws(() => parseTimeline(captions({...first, startMs: 201, endMs: 202})), /Caption 1 at 201ms .* less than one frame/);
  assert.throws(() => parseTimeline(captions({...first, text: first.text.normalize('NFD')})), /NFC|schema/);
});

test('caption preset ID is optional and must be a registry-style ID', () => {
  assert.equal(parseTimeline(fixture).captionPresetId, undefined);
  for (const captionPresetId of ['default', 'test-outline', 'a1', 'a'.repeat(64)]) {
    assert.equal(parseTimeline({...fixture, captionPresetId}).captionPresetId, captionPresetId);
  }
  for (const captionPresetId of ['', 'Default', 'a_b', '-a', 'a-', '../a', 'a\n', 'a'.repeat(65), null, 1]) {
    assert.throws(() => parseTimeline({...fixture, captionPresetId}), /\/captionPresetId/, String(captionPresetId));
  }
});
