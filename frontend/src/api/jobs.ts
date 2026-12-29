import { request, type ApiError } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Job = Schemas['Job'];
export type Snapshot = Schemas['ContentSnapshotEvent'];

export function listJobs(channelId: string, cursor: string | null, signal: AbortSignal) {
  const query = cursor === null ? '' : '?' + new URLSearchParams({ cursor });
  return request<Schemas['JobPage']>(`/api/v1/channels/${channelId}/jobs${query}`, { signal });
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
