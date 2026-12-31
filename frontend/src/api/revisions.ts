import { postJson, request } from './client';
import { getRevision } from './contents';
import { getContent, type Content } from './conversations';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Edit = Schemas['ContentEdit'];
export type NarrationPlan = Schemas['NarrationPlan'];

export const getNarrationPlan = (revisionId: string, signal: AbortSignal) =>
  request<NarrationPlan>(`/api/v1/revisions/${revisionId}/narration-plan`, { signal });

export async function readScript(id: string, signal: AbortSignal) {
  const content = await getContent(id, signal);
  const revision = content.currentRevision && await getRevision(id, content.currentRevision.revisionNo, signal);
  return { content, revision };
}

export function listHistory(id: string, cursor: string | null, signal: AbortSignal) {
  const query = cursor === null ? '' : '?' + new URLSearchParams({ cursor });
  return request<Schemas['ContentHistoryPage']>(`/api/v1/contents/${id}/history${query}`, { signal });
}

// 상세의 version이 강한 ETag다. 대본 번호는 승인만 바뀌었을 때 그대로다.
export function editContent(base: Pick<Content, 'contentId' | 'version'>, body: Edit, csrf: string) {
  return request<Content>(`/api/v1/contents/${base.contentId}`, {
    ...postJson(body, { 'X-CSRF-Token': csrf, 'If-Match': `"${base.version}"` }),
    method: 'PATCH',
  });
}
