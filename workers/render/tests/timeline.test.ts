import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {captionAt, frameAt, validateTimeline, type CaptionTimeline} from '../src/timeline.ts';

const fixture: CaptionTimeline = JSON.parse(
  readFileSync(new URL('../src/spike-timeline.json', import.meta.url), 'utf8'),
);

test('Korean captions follow half-open frame boundaries', () => {
  validateTimeline(fixture);
  assert.equal(frameAt(201, 30), 7);
  assert.equal(captionAt(fixture, 5), undefined);
  assert.equal(captionAt(fixture, 6)?.text, '한글 자막 렌더링');
  assert.equal(captionAt(fixture, 65)?.text, '한글 자막 렌더링');
  assert.equal(captionAt(fixture, 66)?.text, '화면과 자막은\n별도 트랙입니다');
  assert.equal(captionAt(fixture, 144), undefined);
});

test('overlap and decomposed Korean text fail validation', () => {
  const [first, second] = fixture.tracks.captions;
  assert.throws(() => validateTimeline({
    ...fixture, tracks: {captions: [first, {...second, startMs: 2_199}]},
  }), /timing/);
  assert.throws(() => validateTimeline({
    ...fixture, tracks: {captions: [{...first, text: first.text.normalize('NFD')}]},
  }), /NFC/);
});
