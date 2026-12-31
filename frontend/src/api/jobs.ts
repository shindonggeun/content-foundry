import { request, type ApiError } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Job = Schemas['Job'];
export type Snapshot = Schemas['ContentSnapshotEvent'];

export function listJobs(channelId: string, cursor: string | null, signal: AbortSignal, contentId?: string) {
  const query = new URLSearchParams({ ...(contentId && { contentId }), ...(cursor !== null && { cursor }) }).toString();
  return request<Schemas['JobPage']>(`/api/v1/channels/${channelId}/jobs${query && `?${query}`}`, { signal });
}

/** 이 콘텐츠의 가장 최근 합성 작업. 최근에 만든 것부터 오므로 처음 나온 것이다. */
export async function latestRender(channelId: string, contentId: string, signal: AbortSignal): Promise<Job | null> {
  let cursor: string | null = null;
  do {
    const page: Schemas['JobPage'] = await listJobs(channelId, cursor, signal, contentId);
    const found = page.items.find(({ type }) => type === 'RENDER_FINAL');
    if (found) return found;
    cursor = page.nextCursor;
  } while (cursor !== null);
  return null;
}

export const getJob = (id: string, signal: AbortSignal) =>
  request<Job>(`/api/v1/jobs/${id}`, { signal });

export function submitJob(path: string, token: string, key: string) {
  return request<Schemas['JobAccepted']>(`/api/v1/${path}`, {
    method: 'POST',
    headers: { 'X-CSRF-Token': token, 'Idempotency-Key': key },
  });
}

export function denied(error: ApiError | null) {
  return error?.status === 401 || error?.status === 404 ||
    (error?.status === 403 && error.code !== 'CSRF_TOKEN_INVALID' && error.code !== 'RECENT_MFA_REQUIRED');
}

const blockReasons: Record<Schemas['JobActionBlockReason'], string> = {
  CHANNEL_ACCESS_DENIED: '작업을 제어할 권한이 없습니다.',
  NEEDS_RECONCILIATION: '먼저 외부 요청의 결과를 대조해야 합니다.',
  JOB_STATE_CONFLICT: '현재 작업 상태에서는 실행할 수 없습니다.',
  TARGET_ARCHIVED: '채널 또는 콘텐츠가 보관되었습니다.',
};

export const jobActions = ['retry', 'cancel'] as const;
export type JobAction = typeof jobActions[number];
export const actionLabels = { retry: '재시도', cancel: '취소' };

// 누락되거나 모순된 응답은 상태나 작업 종류로 추정하지 않는다.
export function blockReason(job: Job, action: JobAction): string | null {
  const decision = job.actions?.[action];
  if (decision?.allowed === true && decision.reasonCode === null) return null;
  return decision?.reasonCode && Object.hasOwn(blockReasons, decision.reasonCode)
    ? blockReasons[decision.reasonCode] : '실행 가능 여부를 확인할 수 없습니다.';
}
