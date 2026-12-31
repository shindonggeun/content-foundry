import { expect, it } from 'vitest';
import type { VideoToolInfo } from '@/api/video-tools';
import { commonLines, descriptionProblems, oneLine, readDescriptions, spokenProblem } from '@/video-tools/outline-descriptions';

it.each([
  '푸른 바다 위의 위성 1호를 따라 카메라가 이동한다.', "Slow pan (left), it's bright!", '첫 줄\n둘째 줄',
  '한글'.normalize('NFD'), '가'.repeat(2000), '',
])('서버가 받는 설명은 통과한다: %.20s', text => {
  expect(descriptionProblems(text)).toEqual([]);
});

it.each([
  ['색: 남색 × 금빛 × 흰색', /쓸 수 없는 글자.*: ×/], ['"빛"', /쓸 수 없는 글자.*"/], ['3.5배로 확대', /마침표 뒤를 띄우지/], ['하늘...', /말줄임표/], ['별\u200b', /보이지 않는 글자\(U\+200B\)/],
  ['example.org 화면', /마침표 뒤를 띄우지/], ['비밀번호 입력 화면', /인증 정보.*비밀번호/], ['API key 화면', /인증 정보.*API key/],
  ['하늘 --- 바다', /---/], ['가'.repeat(2001), /2000자/],
])('서버가 거절하는 설명은 이유를 알린다: %.20s', (text, reason) => {
  expect(descriptionProblems(text).join('\n')).toMatch(reason);
});

it('공통 지침은 저장할 수 있는 줄만 쓰고 뺀 줄을 알린다', () => {
  expect(commonLines('9:16 · 1080×1920 · 30fps\n- 남색과 금빛을 사용한다\n\n위성은  동일하게')).toEqual({
    usable: ['남색과 금빛을 사용한다', '위성은 동일하게'],
    omitted: [{ line: '9:16 · 1080×1920 · 30fps', reason: expect.stringMatching(/쓸 수 없는 글자.*×/) }],
  });
  const long = commonLines(['가'.repeat(900), '나'.repeat(200), '짧은 줄', '토큰을 가운데에'].join('\n'));
  expect(long.usable).toEqual(['가'.repeat(900), '짧은 줄']);
  expect(long.omitted.map(({ reason }) => reason)).toEqual([expect.stringMatching(/1000자까지만/), expect.stringMatching(/인증 정보.*토큰/)]);
  expect(oneLine(' 첫 줄\r\n 둘째\t줄 ')).toBe('첫 줄 둘째 줄');
});

const muse: VideoToolInfo = { tool: 'MUSE', name: 'Muse', manual: true, enabled: true, openUrl: 'https://www.meta.ai/',
  minDurationMs: 4000, maxDurationMs: 30000, aspectRatios: ['9:16'] };
const said = (narration: string, durationMs = 5000) =>
  spokenProblem({ sceneId: 's', seq: 1, durationMs, narration, caption: '', imagePrompt: null, videoPrompt: null }, [muse]);

it('설명을 저장해도 서버가 프롬프트를 만들지 않을 장면을 미리 알린다', () => {
  expect(said('정확도는 3.5%입니다. 왜 그럴까요?')).toBeNull();
  expect(said('가 '.repeat(50))).toBeNull();
  expect(said('가'.repeat(51))).toMatch(/51자라.*50자까지/);
  expect(said('짧은 장면', 3000)).toMatch(/^Muse 지원 길이/);
  for (const text of ['Node.js 로 만든다', '하늘 --- 바다', 'a@b', '한글.kr']) expect(said(text)).toMatch(/주소나 인증 정보/);
});

it('보관한 설명이 깨졌으면 버린다', () => {
  expect(readDescriptions('{"0:하나":"바다","1:둘":3}')).toEqual({ '0:하나': '바다' });
  for (const text of ['', '{', 'null', '[]', '"글"']) expect(readDescriptions(text)).toEqual({});
});
