import { postJson, request } from './client';
import type { Content } from './conversations';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type ContentState = Schemas['ContentState'];
export type Topic = Schemas['Topic'];
export type TopicCreate = Schemas['TopicCreate'];
export type Revision = Schemas['Revision'];
export type Scene = Schemas['Scene'];

/** 최근에 만든 것부터 온다. 상태는 하나만 거를 수 있다. */
export function listContentsIn(
  channelId: string,
  { state, cursor, archived, q }: { state: ContentState | null; cursor: string | null; archived?: boolean; q?: string },
  signal: AbortSignal,
) {
  const query = new URLSearchParams({
    ...(state && { state }),
    ...(archived && { archived: 'true' }),
    ...(q?.trim() && { q: q.trim() }),
    ...(cursor !== null && { cursor }),
  }).toString();
  return request<Schemas['ContentPage']>(`/api/v1/channels/${channelId}/contents${query && `?${query}`}`, { signal });
}

export const getRevision = (contentId: string, revisionNo: number, signal: AbortSignal) =>
  request<Revision>(`/api/v1/contents/${contentId}/revisions/${revisionNo}`, { signal });

export const createTopic = (channelId: string, body: TopicCreate, csrfToken: string, idempotencyKey: string) =>
  request<Topic>(
    `/api/v1/channels/${channelId}/topics`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

/** 본문은 없다. */
export const createContent = (topicId: string, csrfToken: string, idempotencyKey: string) =>
  request<Content>(`/api/v1/topics/${topicId}/contents`, {
    method: 'POST',
    headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey },
  });

export const setContentArchived = (id: string, archived: boolean, csrf: string) =>
  request<void>(`/api/v1/contents/${id}/archive`, {
    method: archived ? 'PUT' : 'DELETE',
    headers: { 'X-CSRF-Token': csrf },
  });

/** 답변 단위의 열람 이력이다. 문장별 주장이나 검증 결과를 제공하지 않는다. */
export type RevisionSource = Schemas['RevisionSource'];
export type PageRead = Schemas['WebPageRead'];

export async function readSourcePages(source: RevisionSource, signal: AbortSignal) {
  const conversation = encodeURIComponent(source.conversationId);
  const message = encodeURIComponent(source.messageId);
  const { reads } = await request<Schemas['WebActivity']>(
    `/api/v1/conversations/${conversation}/messages/${message}/web-activity`,
    { signal, cache: 'no-store' },
  );
  return reads;
}
