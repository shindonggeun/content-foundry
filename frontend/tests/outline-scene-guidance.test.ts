import { expect, it } from 'vitest';
import { parseProductionOutline } from '@/prompts/production-outline';
import { canCopyOutlinePrompt, outlineSceneGuidance } from '@/video-tools/outline-scene-guidance';

const common = '9:16 · 1080×1920 · 30fps · 목표 79초\n남색과 금빛을 사용하고 같은 위성 디자인을 유지한다.';
const durations = [8, 5, 5, 6, 8, 6, 9, 9, 9, 7, 7];
const time = (n: number) => new Date(n * 1000).toISOString().slice(14, 19);
const source = ['## 제목 후보', '지구를 보는 눈', '## 공통 제작 지침', common,
  ...durations.map((duration, index) => {
    const start = durations.slice(0, index).reduce((a, b) => a + b, 0);
    const number = String(index + 1).padStart(2, '0');
    return [
      `### SCENE ${number} | ${time(start)}~${time(start + duration)}`,
      `내레이션: 낭독문 ${number}`, `영상: 위성 ${number}을 따라 카메라가 이동한다.`,
      `강조 자막: 강조 ${number}`, `효과음: 신호음 ${number}`, `전환: 페이드 ${number}`,
    ].join('\n');
  }),
].join('\n');

it('79초 제작안의 모든 경로에서 공통 화면 설정과 선택한 장면의 영상 지시만 사용한다', () => {
  const outline = parseProductionOutline(source)!;
  expect(outline.scenes).toHaveLength(11);
  expect(outline.scenes.reduce((sum, scene) => sum + scene.durationMs!, 0)).toBe(79000);
  for (const scene of outline.scenes) {
    const { prompts, post } = outlineSceneGuidance(outline.guidance, scene);
    expect(prompts?.image).toContain('참조 이미지');
    expect(prompts?.image).toContain('정지 이미지');
    expect(prompts?.fromImage).toContain('시작 프레임');
    expect(prompts?.direct).not.toContain('시작 프레임');
    expect(prompts?.direct).toContain('동작과 카메라');
    for (const video of [prompts?.direct, prompts?.fromImage]) {
      expect(video).toContain(`이 장면의 계획 시간은 ${scene.durationMs! / 1000}초다.`);
    }
    for (const text of Object.values(prompts!)) {
      expect(text).toContain(common);
      expect(text).toContain(scene.video);
      expect(text).not.toMatch(/강조 \d|신호음|페이드|낭독문|지구를 보는 눈/);
      for (const other of outline.scenes) if (other !== scene) expect(text).not.toContain(other.video);
      expect(canCopyOutlinePrompt(text)).toBe(true);
    }
    expect(post).toEqual({ emphasis: '강조 ' + scene.number, effects: `신호음 ${scene.number}\n페이드 ${scene.number}` });
  }
});

it('영상 설명이 비어 있으면 공통 지침만으로 프롬프트를 만들지 않는다', () => {
  expect(outlineSceneGuidance(common, { video: ' ', durationMs: null, emphasis: '달', effects: '' })).toEqual({
    prompts: null, post: { emphasis: '달', effects: '' },
  });
});

it('해상도와 줄바꿈은 허용하되 주소와 인증 정보의 복사는 차단한다', () => {
  expect(canCopyOutlinePrompt(common.replace('\n', '\r\n'))).toBe(true);
  const { prompts } = outlineSceneGuidance(common, { video: '위성', durationMs: 4125, emphasis: '', effects: '' });
  expect(prompts?.direct).toContain('4.125초다');
  expect(canCopyOutlinePrompt(prompts!.direct)).toBe(true);
  expect(canCopyOutlinePrompt(common + '\n192.168.0.1')).toBe(false);
  expect(canCopyOutlinePrompt(common + '\nhttps://example.invalid')).toBe(false);
  expect(canCopyOutlinePrompt(common + '\nBearer token')).toBe(false);
});
