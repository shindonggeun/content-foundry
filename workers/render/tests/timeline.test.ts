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

test('caption timing that cannot be rendered names the caption and the reason', () => {
  const [first, second] = fixture.tracks.captions;
  const {durationMs} = fixture.target;
  const cases: [CaptionTimeline['tracks']['captions'], RegExp][] = [
    [[first, {...second, startMs: first.endMs - 1}], /^Caption 2 at 2199ms overlaps caption 1, which ends at 2200ms$/],
    [[second, first], /^Caption 2 at 200ms is out of order: caption 1 starts at 2200ms$/],
    [[first, {...second, endMs: durationMs + 1}], /^Caption 2 at 2200ms ends at 5001ms, after the video ends at 5000ms$/],
    [[{...first, endMs: first.startMs}], /^Caption 1 at 200ms ends at 200ms, which is less than one frame at 30fps$/],
    [[{...first, startMs: -1}], /^Caption 1 at -1ms must use whole milliseconds from 0$/],
    [[{...first, startMs: 0.5}], /^Caption 1 at 0.5ms must use whole milliseconds from 0$/],
    [[{...first, text: first.text.normalize('NFD')}], /^Caption 1 at 200ms must use NFC text/],
    [[first, {...second, text: '가'.repeat(23)}], /^Caption 2 at 2200ms must use NFC text and fit one or two lines of 22/],
  ];
  for (const [captions, message] of cases) {
    assert.throws(() => validateTimeline({...fixture, tracks: {captions}}), {message});
  }
  validateTimeline({...fixture, tracks: {captions: [first, {...second, startMs: first.endMs, endMs: durationMs}]}});
});
