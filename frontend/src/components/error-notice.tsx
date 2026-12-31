import type { ReactNode } from 'react';
import type { ApiError, ErrorCode } from '@/api/client';
import { alertBox } from './styles';

// 계약에 코드가 늘면 여기서 타입 검사가 실패한다
const TITLES: Record<ErrorCode, string> = {
  AUTHENTICATION_REQUIRED: '로그인하지 못했습니다',
  MFA_REQUIRED: '2단계 인증이 필요합니다',
  CSRF_TOKEN_INVALID: '세션이 바뀌었습니다. 다시 눌러 주세요',
  CHANNEL_ACCESS_DENIED: '권한이 없습니다',
  RECENT_MFA_REQUIRED: '2단계 인증을 다시 해야 합니다',
  RESOURCE_NOT_FOUND: '찾을 수 없습니다',
  VALIDATION_FAILED: '입력 형식을 확인하세요',
  UNPROCESSABLE_REQUEST: '쓸 수 없는 값이 있습니다',
  VERSION_CONFLICT: '다른 곳에서 먼저 바꿨습니다',
  APPROVAL_STALE: '검수를 다시 해야 합니다',
  IDEMPOTENCY_CONFLICT: '앞서 보낸 요청이 이미 처리됐습니다',
  JOB_STATE_CONFLICT: '작업 상태가 맞지 않습니다',
  ASSET_STATE_CONFLICT: '파일 상태가 맞지 않습니다',
  TOPIC_CANDIDATE_STATE_CONFLICT: '소재 상태가 맞지 않습니다',
  CONTENT_STATE_CONFLICT: '지금은 콘텐츠를 바꿀 수 없습니다',
  ANSWER_IN_PROGRESS: '지금은 새 답변을 만들 수 없습니다',
  RANGE_NOT_SATISFIABLE: '파일에 없는 구간입니다',
  MFA_STATE_CONFLICT: '2단계 인증 상태가 맞지 않습니다',
  TOO_MANY_ATTEMPTS: '시도가 많아 잠시 막혔습니다. 조금 뒤 다시 해 주세요',
  PROVIDER_LIMIT_REACHED: 'GPT 사용 한도에 닿았습니다',
  INTERNAL_ERROR: '서버가 처리하지 못했습니다',
  STORAGE_UNAVAILABLE: '파일 저장소를 쓸 수 없습니다',
};

export function ErrorNotice({ error, children }: { error: ApiError; children?: ReactNode }) {
  const { status, code, message, traceId, details } = error;
  return (
    <div role="alert" className={alertBox}>
      <p className="font-semibold text-danger">{code === null ? 'API 에 연결하지 못했습니다' : (TITLES[code] ?? code)}</p>
      <p>{message}</p>
      {details.length > 0 && (
        <ul className="list-disc pl-5">
          {details.map(({ path, reason }, index) => (
            <li key={index}>
              <code>{path}</code> {reason}
            </li>
          ))}
        </ul>
      )}
      {children}
      <details className="text-sm text-muted">
        <summary className="min-h-11 cursor-pointer content-center underline">오류 정보</summary>
        <p>
          {status === null ? '응답 없음' : `HTTP ${status}`}
          {code !== null && ` · ${code}`}
        </p>
        <p className="break-all">
          traceId {traceId === null ? '없음' : <code className="select-all">{traceId}</code>}
        </p>
      </details>
    </div>
  );
}
