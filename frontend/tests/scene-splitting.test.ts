import { expect, it } from 'vitest';
import { changeFrame, frameOf, preparePaste, readPasteWork, seedPaste, splitFrame, splitScene, splitSuggested } from '@/prompts/paste-script-draft';
import { readingTenths, spliceFrame, suggestedDurationMs, suggestedOffset } from '@/prompts/scene-splitting';

const gps = ['어떻게 길을 찾을까요?', '위성이 시간을 보냅니다. '.repeat(8) + '수신기가 거리를 구합니다.', '위치를 알았습니다.'];

it.each([
  ['# GPS 이야기', '**[도입]**', '**[설명]**', '**[마무리]**'],
  ['**제목:** **GPS 이야기**', '## 도입', '## 설명', '## 마무리'],
  ['제목: GPS 이야기', '[도입]', '[설명]', '[마무리]'],
  ['**제목:** GPS 이야기', '## 도입', '## 설명', '## 마무리'],
  ['**제목: GPS 이야기**', '도입', '설명', '마무리'],
])('GPS 대본에서 제목과 구분을 읽을 문장에서 분리한다 (%s)', (title, ...labels) => {
  const source = [title, ...gps.flatMap((line, i) => [labels[i], line])].join('\r\n\r\n');
  const { edit, markers } = preparePaste(source, '소재');
  expect(edit.title).toBe('GPS 이야기');
  expect(markers?.map(m => m.label)).toEqual(['도입', '설명', '마무리']);
  expect(edit.scenes.map(s => s.narration)).toEqual(gps);
  expect(edit.scenes.map(s => s.caption)).toEqual(gps);
  expect(readingTenths(gps[1])).toBeGreaterThan(readingTenths(gps[0]));
});

it('제목이 없는 대본의 첫 구분이나 문장은 제목으로 쓰지 않는다', () => {
  for (const label of ['**[도입]**', '## 설명', '# [도입]', '# 도입']) {
    const edit = seedPaste(label + '\n첫 문장', '소재');
    expect(edit.title).toBe('소재');
    expect(edit.scenes[0].narration).toBe('첫 문장');
  }
  const body = 'GPS의 [설명] 부분입니다.\n\n단락을 유지합니다.';
  expect(seedPaste(body, '소재')).toMatchObject({ title: '소재', scenes: [{ narration: body }] });
});

it('빈 구분, 코드 예시, 60개 초과는 한 장면으로 보존한다', () => {
  for (const source of ['[도입]\n[설명]\n내용', '[도입]\n내용\n[설명]', '~~~\n[도입]\n내용\n~~~',
    Array.from({ length: 61 }, (_, i) => '[설명]\n' + i).join('\n')]) {
    expect(seedPaste(source, '소재').scenes.map(s => s.narration)).toEqual([source]);
  }
});

it('일반 글의 긴 문단과 문장 사이만 제안하며 나눈 조각을 그대로 이어 원문을 복구한다', () => {
  const paragraph = '시간과 거리의 관계입니다. '.repeat(6);
  for (const boundary of ['\n\n', ' ']) {
    const text = paragraph.trim() + boundary + paragraph;
    const offset = suggestedOffset(text)!;
    expect(offset).toBe(paragraph.trim().length + boundary.length);
    const parts = splitScene(seedPaste(text, '소재').scenes[0], offset)!;
    expect(parts.map(p => p.narration).join('')).toBe(text);
    expect(parts.map(p => p.caption).join('')).toBe(text);
  }
  expect(suggestedOffset('가'.repeat(300))).toBeNull();
  expect(suggestedOffset('짧은 글. 두 문장.')).toBeNull();
  const scene = seedPaste('  가🌏나', '소재').scenes[0];
  for (const index of [0, 1, 4, 6, NaN]) expect(splitScene(scene, index)).toBeNull();
});

it('구조화 필드와 홀수 길이는 변경 전후와 저장소 복원 후에도 일치한다', () => {
  const original = { title: '구조화', scenes: [{
    durationMs: 7001, narration: '**[도입]**\n위성 신호', caption: '[별도 자막]', imagePrompt: '지구', videoPrompt: '회전',
  }] };
  const work = { version: 3, ...preparePaste(JSON.stringify(original), '소재') };
  expect(work.edit).toEqual(original);
  const frame = frameOf(work);
  const parts = splitScene(frame.scenes[0], 11)!;
  const split = changeFrame(work, spliceFrame(frame, 0, 1, parts, [{ label: '' }, { label: '', continuation: true }]), 'structure');
  expect(split.edit.scenes.reduce((sum, s) => sum + s.durationMs, 0)).toBe(7001);
  const restored = readPasteWork(JSON.stringify(split))!;
  const undo = changeFrame(restored, restored.undo![0], 'undo');
  expect(undo.edit).toEqual(original);
  expect(changeFrame(undo, undo.redo![0], 'redo').edit).toEqual(split.edit);
  expect(readPasteWork(JSON.stringify({ ...work, undo: [{}], markers: [1] }))?.edit).toEqual(original);
});

it('단순 대괄호 본문, 들여쓴 코드와 설명이 붙은 표제의 빈 줄을 보존한다', () => {
  for (const text of ['[GPS]\n위치', '    [설명]\n예시', '    장면 2\n예시', '## GPS 원리\n신호\n\n', '장면 1: 설명\n본문\n\n']) {
    expect(seedPaste(text, '소재').scenes.map(scene => scene.narration)).toEqual([text]);
  }
});

it('일반 글의 장면 길이는 예상 낭독 시간을 1~60초 안에서 제안한다', () => {
  expect([suggestedDurationMs(' \n'), suggestedDurationMs('네.'), suggestedDurationMs('가'.repeat(21)), suggestedDurationMs('가'.repeat(400))])
    .toEqual([5000, 1000, 4200, 60000]);
  const { edit } = preparePaste('[도입]\n네.\n[설명]\n위성이 시간을 보냅니다.', '소재');
  expect(edit.scenes.map(scene => scene.durationMs)).toEqual([1000, 2500]);
  // 형식을 읽지 못한 글과 대화 답변 초안은 기본 길이 그대로다.
  expect(preparePaste('{"title":', '소재').edit.scenes[0].durationMs).toBe(5000);
  expect(seedPaste('네.', '소재').scenes[0].durationMs).toBe(5000);
});

it('제안한 길이는 조각마다 다시 제안하고 고친 길이는 합을 지켜 나눈다', () => {
  const [scene] = preparePaste('가'.repeat(30) + '나'.repeat(10), '소재').edit.scenes;
  expect(splitScene(scene, 30, true)!.map(part => part.durationMs)).toEqual([6000, 2000]);
  expect(splitScene(scene, 30)!.map(part => part.durationMs)).toEqual([4000, 4000]);
  expect(splitScene({ ...scene, durationMs: 8001 }, 30, true)!.map(part => part.durationMs)).toEqual([4000, 4001]);
  const [long] = preparePaste('가'.repeat(400), '소재').edit.scenes;
  expect(splitScene(long, 200, true)!.map(part => part.durationMs)).toEqual([40000, 40000]);
});

it('모두 나누기는 글, 별도 자막과 프롬프트, 고친 길이를 잃지 않고 60개에서 멈춘다', () => {
  const text = '위성과 수신기의 거리를 구합니다. '.repeat(20);
  const [scene] = preparePaste(text, '소재').edit.scenes;
  const custom = { ...scene, durationMs: 50001, caption: '별도 자막', imagePrompt: '지구' };
  const result = splitSuggested({ scenes: [custom], markers: [{ label: '설명' }] });
  expect(result.scenes.map(part => part.narration).join('')).toBe(text);
  expect(result.scenes.reduce((sum, part) => sum + part.durationMs, 0)).toBe(50001);
  expect(result.scenes[0]).toMatchObject({ caption: '별도 자막', imagePrompt: '지구' });
  for (const [index, part] of result.scenes.entries()) {
    expect(suggestedOffset(part.narration)).toBeNull();
    if (index) expect(part).toMatchObject({ caption: part.narration, imagePrompt: null });
    if (index) expect(result.markers[index]).toMatchObject({ label: '설명', continuation: true, autoCaption: true });
  }
  expect(result.markers[0].autoCaption).toBeUndefined();

  const many = { scenes: Array.from({ length: 58 }, () => scene), markers: Array.from({ length: 58 }, () => ({ label: '' })) };
  const capped = splitSuggested(many);
  expect(capped.scenes).toHaveLength(60);
  expect(capped.scenes.map(part => part.narration).join('')).toBe(text.repeat(58));
  const blankLength = { scenes: [{ ...scene, durationMs: 0 }], markers: [{ label: '' }] };
  expect(splitSuggested(blankLength)).toBe(blankLength);
});

it('저장한 자막 초안 표시는 참·거짓일 때만 읽는다', () => {
  const work = { version: 1, ...preparePaste('첫 문장 둘째 문장', '소재') };
  const split = changeFrame(work, splitFrame(frameOf(work), 0, 5)!, 'structure');
  const restored = readPasteWork(JSON.stringify(split))!;
  expect(restored.markers?.map(marker => marker.autoCaption)).toEqual([true, true]);
  expect(restored.undo?.[0].markers).toEqual([{ label: '', autoCaption: true }]);
  expect(readPasteWork(JSON.stringify({ ...work, markers: [{ label: '', autoCaption: 'yes' }] }))?.markers).toBeUndefined();
});
