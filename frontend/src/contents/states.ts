import type { ContentState } from '@/api/contents';

export const GROUPS = {
  review: '확인할 것',
  active: '진행 중',
  blocked: '멈춤',
  scheduled: '예약됨',
  published: '공개됨',
};
export type Group = keyof typeof GROUPS;

/** 앞 단계부터 적는다. 1차와 2차 확인은 알림과 같은 이름이다. 계약에 상태가 늘면 여기서 타입 검사가 실패한다. group 이 null 이면 전체에서만 보인다. */
export const STATES: Record<ContentState, { name: string; group: Group | null }> = {
  DRAFT: { name: '초안', group: 'active' },
  RESEARCH_READY: { name: '조사 완료', group: 'active' },
  CLAIMS_VERIFIED: { name: '근거 확인됨', group: 'active' },
  SCRIPT_READY: { name: '대본 준비됨', group: 'active' },
  AWAITING_SCRIPT_REVIEW: { name: '1차 확인 대기', group: 'review' },
  ASSETS_PENDING: { name: '파일 준비 중', group: 'active' },
  RENDER_READY: { name: '렌더 준비됨', group: 'active' },
  RENDERING: { name: '렌더 중', group: 'active' },
  REVIEW_REQUIRED: { name: '2차 확인 대기', group: 'review' },
  APPROVED: { name: '최종 승인됨', group: 'active' },
  UPLOAD_PRIVATE_PENDING: { name: '비공개 업로드 대기', group: 'active' },
  PRIVATE_UPLOADED: { name: '비공개로 올림', group: 'active' },
  PUBLISH_APPROVAL_REQUIRED: { name: '공개 승인 대기', group: 'review' },
  SCHEDULED: { name: '예약됨', group: 'scheduled' },
  PUBLISHED: { name: '공개됨', group: 'published' },
  BLOCKED: { name: '멈춤', group: 'blocked' },
  CANCELLED: { name: '취소됨', group: null },
  CORRECTION_REQUIRED: { name: '정정 필요', group: null },
};

/** 1차 확인을 할 수 있는 상태. 서버가 같은 상태에서만 확인할 대상을 준다. */
export const FIRST_REVIEW: ContentState[] = ['AWAITING_SCRIPT_REVIEW', 'ASSETS_PENDING', 'RENDER_READY', 'RENDERING', 'REVIEW_REQUIRED'];

/** 2차 확인에서 완성본을 승인한 뒤의 상태. 권리나 근거가 바뀌어도 상태는 그대로라, 승인이 아직 유효하다는 뜻은 아니다. */
export const FINAL_APPROVED: ContentState[] = [
  'APPROVED', 'UPLOAD_PRIVATE_PENDING', 'PRIVATE_UPLOADED', 'PUBLISH_APPROVAL_REQUIRED', 'SCHEDULED', 'PUBLISHED',
];

/** 장면 영상을 바꿀 수 있는 상태. 업로드를 시작한 뒤와 멈춘 콘텐츠에서는 서버가 받지 않는다. */
export const SCENE_VIDEOS_OPEN: ContentState[] = ['DRAFT', 'RESEARCH_READY', 'CLAIMS_VERIFIED', 'SCRIPT_READY', ...FIRST_REVIEW, 'APPROVED'];

/** 끝에 가까운 상태부터. */
export const statesIn = (group: Group) =>
  (Object.keys(STATES) as ContentState[]).filter((state) => STATES[state].group === group).reverse();
