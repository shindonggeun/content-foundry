import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
import {test} from 'node:test';
import {parseTimeline} from '../src/parse-timeline.ts';

const read = (name: string) =>
  parseTimeline(JSON.parse(readFileSync(new URL(`./fixtures/${name}.json`, import.meta.url), 'utf8')));

// 백엔드의 FinalTimelineTest 가 만든 타임라인이 이 파일들과 같은지 본다.
test('the backend timeline that uses the voices in the scene videos is a valid render input', () => {
  assert.deepEqual(read('final-timeline-clip-voices').tracks.scenes?.map(({sourceAudio}) => sourceAudio?.gainDb), [0, 0]);
});

test('the backend timeline that uses the narration of the app is a valid render input', () => {
  const {scenes, captions} = read('final-timeline-narration').tracks;
  assert.ok(scenes?.every(({sourceAudio}) => sourceAudio === undefined));
  assert.ok(captions.every(({voiceAssetId}) => voiceAssetId));
});
