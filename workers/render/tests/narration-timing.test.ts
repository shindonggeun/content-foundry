import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {parseTimeline} from '../src/parse-timeline.ts';

// 백엔드의 NarrationTimingTest 가 줄 음성 길이로 계산한 시각이 이 파일과 같은지 본다.
test('narration timed by the backend is a valid render input', () => {
  const file = new URL('./fixtures/narration-timing.json', import.meta.url);
  assert.equal(parseTimeline(JSON.parse(readFileSync(file, 'utf8'))).tracks.captions.length, 3);
});
