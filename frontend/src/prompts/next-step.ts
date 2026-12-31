import type { ApiError } from '@/api/client';

/** 저장이나 가져오기를 거절한 뒤 할 수 있는 일. 입력이 남아 있다는 안내 뒤에 잇는다. */
export function nextStep({ status, code, outcomeUnknown }: ApiError, action: string) {
  if (code === 'CSRF_TOKEN_INVALID') return `다시 ${action}.`;
  if (status === 400 || status === 422) return `아래 이유를 확인해 내용을 고친 뒤 다시 ${action}.`;
  if (status === 401 || status === 403 || status === 404) return '로그인과 채널 편집 권한을 확인하세요.';
  if (code === 'CONTENT_STATE_CONFLICT') return '콘텐츠 화면에서 현재 상태를 확인하세요.';
  if (outcomeUnknown) return `처리됐는지 확인하지 못했습니다. 내용을 바꾸지 말고 다시 ${action}.`;
  return `아래 이유를 확인하고 다시 ${action}.`;
}
