import { expect, it } from 'vitest';
import { scriptOf } from '@/contents/revisions';
import { addHandoff, outlineForRevision, readHandoffs } from '@/prompts/outline-handoff';
import { changeFrame, frameOf, readPasteWork } from '@/prompts/paste-script-draft';
import { revision } from './content-helpers';

const source = '공통 지침: 남색\nSCENE 01 | 00:00~00:04\n영상: 바다\nSCENE 01 | 00:04~00:08\n영상: 산\nSCENE 03\n영상: 달';
function script(...narrations: string[]) {
  const base = revision();
  return { ...base, scenes: narrations.map((narration, i) => ({ ...base.scenes[0], sceneId: 's' + i, seq: i + 1, narration })) };
}
const record = (saved: ReturnType<typeof script>, outlines: number[][], text = '', from = source) =>
  addHandoff(text, from, scriptOf(saved), outlines.map(outline => ({ label: '', outline })));
const videos = (text: string, saved: ReturnType<typeof script>) =>
  outlineForRevision(readHandoffs(text), saved)?.scenes.map(scene => scene.outline.map(item => item.video));

it('저장한 대본과 같으면 장면을 순서대로 잇고 없는 순번은 버린다', () => {
  const saved = script('같은 문장', '같은 문장', '끝');
  const linked = outlineForRevision(readHandoffs(record(saved, [[1], [1, 2], [9]])), saved);
  expect(linked).toMatchObject({ exact: true, guidance: '남색' });
  expect(linked?.scenes.map(scene => [scene.outline.map(item => item.video), scene.split]))
    .toEqual([[['산'], true], [['산', '달'], true], [[], false]]);
});

it('대본이 바뀌면 양쪽에서 하나뿐인 같은 내레이션만 잇는다', () => {
  const text = record(script('\u1100\u1161', '겹침', '겹침', '셋', '빠짐'), [[0], [1], [1], [2], [0]]);
  expect(videos(text, script('셋', '겹침', '\u1100\u1161'.normalize(), '새 문장'))).toEqual([['달'], [], ['바다'], []]);
  expect(videos(record(script('하나', '둘', '셋'), [[0], [1], [2]]), script('하나', '하나', '둘', '셋'))).toEqual([[], [], ['산'], ['달']]);
  expect(outlineForRevision(readHandoffs(text), script('전혀 다른 글'))).toBeNull();
  expect(outlineForRevision(readHandoffs(text), script('전혀 다른 글', '겹침'))).toBeNull();
});

it('순서가 뒤여도 대본이 같은 기록을 먼저 쓴다', () => {
  const first = script('하나', '둘');
  const text = record(script('하나', '다른 둘'), [[2], [2]], record(first, [[0], [1]]));
  expect(videos(text, first)).toEqual([['바다'], ['산']]);
});

it('같은 인사말이 있는 최신 제작안보다 더 많이 맞는 제작안을 잇고, 절반보다 적게 맞으면 잇지 않는다', () => {
  const first = record(script('인사', '가', '나'), [[0], [1], [2]]);
  const text = record(script('인사', '라'), [[2], [2]], first, source.replace('남색', '금색'));
  const saved = { ...script('인사', '가', '나'), title: '고친 제목' };
  expect(outlineForRevision(readHandoffs(text), saved)).toMatchObject({ exact: false, guidance: '남색' });
  expect(videos(text, saved)).toEqual([['바다'], ['산'], ['달']]);
  expect(outlineForRevision(readHandoffs(text), script('인사', '새 글', '다른 글'))).toBeNull();
});

it('최근 기록 세 개만 남기고 같은 대본은 하나로 바꾼다', () => {
  let text = '';
  for (const name of ['하나', '둘', '셋', '넷', '셋']) text = record(script(name), [[0]], text);
  expect(readHandoffs(text).map(item => item.scenes[0].narration)).toEqual(['셋', '넷', '둘']);
});

it('형식이 깨진 기록은 무시한다', () => {
  const [good] = readHandoffs(record(script('하나'), [[0]]));
  for (const bad of [
    null, 1, { ...good, fingerprint: 'x' }, { ...good, source: 1 }, { ...good, scenes: [] }, { ...good, scenes: [null] },
    { ...good, scenes: [{ narration: 1, outline: [0] }] }, { ...good, scenes: [{ narration: '하나' }] },
    { ...good, scenes: [{ narration: '하나', outline: [-1] }] }, { ...good, scenes: [{ narration: '하나', outline: [0.5] }] },
  ]) expect(readHandoffs(JSON.stringify([bad, good]))).toEqual([good]);
  for (const text of ['', '{', 'null', '{}', '"글"']) expect(readHandoffs(text)).toEqual([]);
  expect(outlineForRevision([{ ...good, source: '제작안이 아닌 글' }], script('하나'))).toBeNull();
});

it('장면의 제작안 순번은 실행 취소와 복원 뒤에도 남고 형식이 틀리면 읽지 않는다', () => {
  const scenes = scriptOf(script('하나')).scenes;
  const work = { version: 1, edit: { title: '제목', scenes }, markers: [{ label: '', outline: [0, 2] }] };
  const edited = changeFrame(work, { scenes, markers: [{ label: '' }] }, 'structure');
  const restored = readPasteWork(JSON.stringify(edited))!;
  expect(frameOf(changeFrame(restored, restored.undo![0], 'undo')).markers[0].outline).toEqual([0, 2]);
  for (const outline of [[-1], ['0'], 0, null]) {
    expect(readPasteWork(JSON.stringify({ ...work, markers: [{ label: '', outline }] }))?.markers).toBeUndefined();
  }
});
