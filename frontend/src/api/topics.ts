import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schema = components['schemas'];
export type Candidate = Schema['TopicCandidate'];
export type Detail = Schema['TopicCandidateDetail'];
export type Decision = 'select' | 'hold' | 'reject';

const candidates = (channel: string) => `/api/v1/channels/${channel}/topic-candidates`;
const item = (id: string) => `/api/v1/topic-candidates/${id}`;
const headers = (csrf: string, key: string) => ({ 'X-CSRF-Token': csrf, 'Idempotency-Key': key });

export function listCandidates(channel: string, status: Candidate['status'] | '', cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ ...(status && { status }), ...(cursor !== null && { cursor }) }).toString();
  return request<Schema['TopicCandidatePage']>(candidates(channel) + (query ? '?' + query : ''), { signal });
}

export const getCandidate = (id: string, signal: AbortSignal) => request<Detail>(item(id), { signal });

export function addIdea(channel: string, text: string, csrf: string, key: string) {
  const [question, ...lines] = text.trim().split(/\r?\n/);
  const body: Schema['TopicCandidateCreate'] = { kind: 'IDEA', question: question.trim(), memo: lines.join('\n').trim() || null };
  return request<Schema['AddedTopicCandidate']>(candidates(channel), postJson(body, headers(csrf, key)));
}

export const decide = (id: string, action: Decision, csrf: string, key: string) =>
  request<Candidate>(`${item(id)}/${action}`, { method: 'POST', headers: headers(csrf, key) });

export function importCandidates(channel: string, csv: string, csrf: string, key: string) {
  const body: Schema['TopicCandidateImport'] = { csv };
  return request<Schema['ImportedTopicCandidates']>(candidates(channel) + '/import', postJson(body, headers(csrf, key)));
}
