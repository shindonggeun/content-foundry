import type { ProductionOutline } from '@/prompts/production-outline';
import { safePrompt } from './clip-planning';

type Scene = ProductionOutline['scenes'][number];

// 장면 번호는 중복될 수 있어 목록에서 선택한 장면 자체를 받는다.
export function outlineSceneGuidance(common: string, scene: Pick<Scene, 'video' | 'emphasis' | 'effects' | 'durationMs'>) {
  const visual = scene.video.trim();
  const post = { emphasis: scene.emphasis.trim(), effects: scene.effects.trim() };
  if (!visual) return { prompts: null, post };

  const context = [
    common.trim() && '전체 제작안 공통 지침\n' + common.trim(),
    '선택 장면의 연출\n' + visual,
  ].filter(Boolean).join('\n\n');
  const timing = scene.durationMs === null
    ? '이 장면의 계획 시간을 확인한다.'
    : `이 장면의 계획 시간은 ${scene.durationMs / 1000}초다.`;
  const motion = '대상의 동작과 카메라의 방향, 속도를 장면 지시에 맞추고 형태와 색감을 유지한다. 글자와 로고는 넣지 않는다.';
  return {
    prompts: {
      image: [
        context,
        '첫 순간을 정지 이미지 한 장으로 구성한다. 주요 대상과 배경을 구분하고 자막 공간을 비워 둔다.',
        '참조 이미지가 있으면 같은 대상의 형태와 색상을 유지한다. 글자와 로고는 넣지 않는다.',
      ].join('\n'),
      fromImage: [context, timing, '준비한 이미지를 시작 프레임으로 사용해 첫 구도에서 움직임을 이어 간다.', motion].join('\n'),
      direct: [context, timing, '장면 설명에 따라 첫 화면의 구도와 배경을 잡는다.', motion].join('\n'),
    },
    post,
  };
}

export function canCopyOutlinePrompt(text: string) {
  // 제작안의 해상도 표기, 직접 넣은 소수 초와 줄바꿈만 검사할 때 정규화한다. 복사할 본문은 그대로 둔다.
  return safePrompt(text.replaceAll('1080×1920', '세로').replace(/(이 장면의 계획 시간은 \d+)\.(\d{1,3}초다)/gu, '$1$2')
    .replace(/\r\n?/g, '\n'));
}
