import { describe, expect, it } from 'vitest';
import { missingOutlineFields, parseProductionOutline } from '@/prompts/production-outline';

describe('제작안 미리보기', () => {
  it('제목 후보와 공통 지침을 분리하고 11개 장면의 순서와 79초 계획을 가져온다', () => {
    const durations = [8, 5, 5, 6, 8, 6, 9, 9, 9, 7, 7];
    const narrations = durations.map((_, index) => '합성 문장 ' + (index + 1) + '.\n  이어지는 문장입니다.');
    const timecode = (seconds: number) =>
      String(Math.floor(seconds / 60)).padStart(2, '0') + ':' + String(seconds % 60).padStart(2, '0');
    let elapsed = 0;
    const scenes = durations.map((duration, index) => {
      const start = timecode(elapsed);
      elapsed += duration;
      return [
        '### SCENE ' + String(index + 1).padStart(2, '0') + ' | ' + start + '~' + timecode(elapsed) + ' | 장면 제목',
        '**[나레이션]**',
        narrations[index],
        '- **영상:** 화면 설명',
        '[강조 자막]: 강조 문구',
        '#### 효과음 및 전환',
        '전환 설명',
      ].join('\n');
    });

    const result = parseProductionOutline([
      '## 제목 후보',
      '1. **제목 하나**',
      '- 제목 둘',
      '## 공통 제작 지침',
      '- 9:16 · 1080×1920 · 30fps',
      '- 자료 화면 사용',
      '',
      '---',
      ...scenes,
    ].join('\n'));
    expect(result?.titles).toEqual(['제목 하나', '제목 둘']);
    expect(result?.guidance).toBe('- 9:16 · 1080×1920 · 30fps\n- 자료 화면 사용');
    expect(result?.scenes.map(scene => scene.number)).toEqual(durations.map((_, index) => String(index + 1).padStart(2, '0')));
    expect(result?.scenes.map(scene => scene.durationMs)).toEqual(durations.map(duration => duration * 1000));
    expect(result?.scenes.reduce((total, scene) => total + (scene.durationMs ?? 0), 0)).toBe(79000);
    expect(result?.scenes.map(scene => scene.narration)).toEqual(narrations);
    expect(result?.scenes[0]).toMatchObject({
      title: '장면 제목',
      range: '00:00~00:08',
      video: '화면 설명',
      emphasis: '강조 문구',
      effects: '전환 설명',
      warnings: [],
    });
  });

  it('내레이션 블록의 줄바꿈, 들여쓰기와 문장부호를 보존하고 낭독 시간을 추정한다', () => {
    const result = parseProductionOutline([
      '### SCENE 07 | 01:02 ~ 01:10',
      '**내레이션**： 첫 문장.',
      '',
      '  둘째 문장!  ',
      '',
      '영상: 대화는 이 부분에서 빠집니다.',
    ].join('\r\n'));
    expect(result?.scenes[0]).toMatchObject({
      durationMs: 8000,
      narration: '첫 문장.\r\n\r\n  둘째 문장!  ',
      readingSeconds: 2.4,
      video: '대화는 이 부분에서 빠집니다.',
    });
  });

  it('잘못된 시간, 누락, 중복 번호와 겹침을 알리고 붙여넣은 순서를 유지한다', () => {
    const result = parseProductionOutline([
      '### SCENE 05 | 00:06~00:09',
      '내레이션: 첫 문장',
      '### SCENE 02 | 00:00~00:08',
      '내레이션: 둘째 문장',
      '### SCENE 5 | 00:08~00:10',
      '영상: 오직 영상',
      '### SCENE 03 | 00:10~',
      '### SCENE 04',
      '### SCENE 01 | 00:11~00:10',
      '### SCENE 06 | 00:10~00:11',
      '내레이션: 끝',
    ].join('\n'));
    const invalidTime = '장면 시간 범위가 없거나 올바르지 않습니다.';
    const missingNarration = '내레이션이 없습니다.';
    const duplicate = '장면 번호가 중복됩니다.';
    const overlap = '다른 장면과 시간 범위가 겹칩니다.';
    expect(result?.scenes.map(scene => scene.number)).toEqual(['05', '02', '5', '03', '04', '01', '06']);
    expect(result?.scenes.map(scene => scene.durationMs)).toEqual([3000, 8000, 2000, null, null, null, 1000]);
    expect(result?.scenes.map(scene => scene.warnings)).toEqual([
      [duplicate, overlap],
      [overlap],
      [duplicate, missingNarration, overlap],
      [invalidTime, missingNarration],
      [invalidTime, missingNarration],
      [invalidTime, missingNarration],
      [],
    ]);
    expect(result?.scenes[2].narration).toBe('');
  });

  it('Markdown 표제 없이도 구간을 읽고 별도 효과 지시를 낭독에서 뺀다', () => {
    const result = parseProductionOutline('SCENE 01 | 00:00~00:08\n나레이션: 문장\n효과음: 물결\n전환: 암전');
    expect(result?.scenes[0]).toMatchObject({ durationMs: 8000, narration: '문장', effects: '물결\n암전' });
  });

  it('처음과 끝의 공통 지침에서 사용한 내레이션·영상 항목은 장면에 들어가지 않는다', () => {
    const result = parseProductionOutline([
      '## 공통 제작 지침', '- 영상: 세로로 제작',
      '### SCENE 01 | 00:00~00:08', '내레이션: 첫 장면.',
      '## 공통 제작 지침', '- 내레이션: 끝 어미는 부드럽게.',
    ].join('\n'));
    expect(result?.guidance).toBe('- 영상: 세로로 제작\n- 내레이션: 끝 어미는 부드럽게.');
    expect(result?.scenes[0]).toMatchObject({ narration: '첫 장면.', video: '' });
  });

  const structured = JSON.stringify({
    title: '구조화된 답변',
    scenes: [{ durationMs: 5000, narration: '### SCENE 01 | 00:00~00:05\n내레이션: 합성', caption: '합성' }],
  }, null, 2);

  it.each([
    '제목과 일반 대본입니다.',
    '**[도입]**\n일반 대본입니다.',
    '### SCENE 01\n일반 대본입니다.',
    '### SCENE 01 | 도입\n일반 대본입니다.',
    '# 밤하늘 관측\n### SCENE 01 | 00:00~00:08\n달을 바라봅니다.',
    structured,
    ['~~~json', structured, '~~~'].join('\n'),
    ['예시입니다.', '~~~json', '{"example": "', '### SCENE 01 | 00:00~00:08', '나레이션: 합성', '"}', '~~~'].join('\n'),
  ])('일반 대본과 구조화된 응답을 제작안으로 처리하지 않는다 (%#)', (source) => {
    expect(parseProductionOutline(source)).toBeNull();
  });
});

it('누락된 시간과 내레이션은 원문 장면별로 구분하고 앞뒤 낭독문을 그대로 둔다', () => {
  const source = [
    '### SCENE 01 | 00:00~00:08', '내레이션: 시작',
    '### **SCENE 03** | 2차 관측', '나레이션: 시간만 빠진 문장',
    '### SCENE 04 | 00:13~00:19', '영상: 이 문장을 읽지 않는다',
    '### SCENE 05 | | 관측 마무리', '내레이션:   ', '강조 자막: 강조',
    '### SCENE 07 | 00:24~00:30', '나레이션: 끝',
  ].join('\r\n');
  const scenes = parseProductionOutline(source)!.scenes;
  expect(scenes.map(s => s.number)).toEqual(['01', '03', '04', '05', '07']);
  expect(scenes.map(s => s.durationMs)).toEqual([8000, null, 6000, null, 6000]);
  expect(scenes.map(s => s.narration)).toEqual(['시작', '시간만 빠진 문장', '', '', '끝']);
  expect(scenes.map(missingOutlineFields)).toEqual([[], ['시간 구간'], ['내레이션'], ['시간 구간', '내레이션'], []]);
  expect(scenes[1].title).toBe('2차 관측');
  expect(scenes[3].title).toBe('관측 마무리');
});
