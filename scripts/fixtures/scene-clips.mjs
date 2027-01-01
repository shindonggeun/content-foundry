// 합성 대본의 장면마다 목소리 같은 소리가 든 영상을 만든다. 장면 1 은 바꿔 끼울 영상도 하나 더 만든다.
//   node scene-clips.mjs <빈 폴더>
import {readFile} from 'node:fs/promises';
import {join} from 'node:path';
import {speechLikeVoice, sunriseClip} from '../../workers/render/scripts/sample-media.mjs';

const directory = process.argv[2];
const {scenes} = JSON.parse(await readFile(new URL('./draft.json', import.meta.url), 'utf8'));
// 이어 붙였을 때 말이 없는 구간이 3초를 넘으면 렌더가 거절한다.
const leads = [2_500, 1_500];
const clips = [
  ...scenes.map((scene, index) => ({...scene, name: `clip-${index + 1}`, leadMs: leads[index]})),
  {...scenes[0], name: 'clip-other', leadMs: 2_000},
];
for (const {name, durationMs, narration, leadMs} of clips) {
  await sunriseClip(join(directory, `${name}.mp4`), durationMs, speechLikeVoice(narration, {leadMs, clipMs: durationMs}).wav);
}
