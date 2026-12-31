import type { ContentState, Revision } from '@/api/contents';
import type { Edit } from '@/api/revisions';

// ContentState.afterNewRevision과 같은 순서. 서버가 권한과 상태를 다시 검사한다.
export function editPolicy(state: ContentState) {
  switch (state) {
    case 'DRAFT': case 'RESEARCH_READY': case 'CLAIMS_VERIFIED': case 'SCRIPT_READY':
      return 'draft';
    case 'AWAITING_SCRIPT_REVIEW': case 'ASSETS_PENDING': case 'RENDER_READY':
    case 'RENDERING': case 'REVIEW_REQUIRED': case 'APPROVED':
      return 'review';
    default:
      return 'readonly';
  }
}

export const fields = [
  ['narration', '내레이션', 1000],
  ['caption', '자막', 500],
  ['imagePrompt', '이미지 프롬프트', 2000],
  ['videoPrompt', '영상 프롬프트', 2000],
] as const;

export const blankScene = () => ({ durationMs: 5000, narration: '', caption: '', imagePrompt: null, videoPrompt: null });

export function scriptOf(revision: Revision): Edit {
  return {
    title: revision.title,
    scenes: revision.scenes.map(({ durationMs, narration, caption, imagePrompt, videoPrompt }) =>
      ({ durationMs, narration, caption, imagePrompt, videoPrompt })),
  };
}

export function normalized(draft: Edit): Edit {
  return {
    title: draft.title.normalize(),
    scenes: draft.scenes.map(s => ({
      durationMs: s.durationMs,
      narration: s.narration.normalize(),
      caption: s.caption.normalize(),
      imagePrompt: s.imagePrompt?.normalize() || null,
      videoPrompt: s.videoPrompt?.normalize() || null,
    })),
  };
}

export function validation(body: Edit) {
  const errors: string[] = [];
  function check(value: string, label: string, max: number) {
    if (!value.trim()) errors.push(`${label}을(를) 입력하세요.`);
    else if ([...value].length > max) errors.push(`${label}은(는) ${max}자까지 가능합니다.`);
    else if (/[^\P{Cc}\n]|[\u061c\u200e\u200f\u202a-\u202e\u2066-\u2069\u{e0000}-\u{e007f}]/u.test(value))
      errors.push(`${label}에 제어 문자가 있습니다.`);
  }
  check(body.title, '대본 제목', 100);
  body.scenes.forEach((s, i) => {
    for (const [key, label, max] of fields) {
      const text = s[key];
      if (text != null) check(text, `장면 ${i + 1} · ${label}`, max);
    }
    if (!Number.isInteger(s.durationMs) || s.durationMs < 1 || s.durationMs > 60000)
      errors.push(`장면 ${i + 1}의 길이는 0.001~60초(1~60,000밀리초) 사이로 입력하세요.`);
  });
  if (new TextEncoder().encode(JSON.stringify(body)).length > 1048576) errors.push('전체 내용이 1MiB를 넘습니다. 글을 줄여 주세요.');
  return errors;
}
