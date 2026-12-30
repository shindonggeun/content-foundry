import { postJson, request } from './client';
import type { Conversation, ConversationDetail } from './conversations';
import type { components } from './schema.gen';

export function listCatalog(
  channelId: string, contentId: string | null, archived: boolean, title: string, cursor: string | null, signal: AbortSignal,
) {
  const query = new URLSearchParams();
  if (contentId) query.set('contentId', contentId);
  if (archived) query.set('archived', 'true');
  if (title) query.set('q', title);
  if (cursor) query.set('cursor', cursor);
  const path = `/api/v1/channels/${channelId}/conversations`;
  return request<components['schemas']['ConversationPage']>(query.size ? `${path}?${query}` : path, { signal });
}

const path = (id: string) => `/api/v1/conversations/${id}`;

// 제목과 보관 상태 확인에 필요한 최소 페이지를 읽는다. 대화창의 메시지 캐시는 교체하지 않는다.
export async function latestConversation(id: string) {
  const detail = await request<ConversationDetail>(`${path(id)}?limit=1`, { cache: 'no-store' });
  return detail.conversation;
}

export function renameConversation(id: string, title: string, csrf: string) {
  const body: components['schemas']['ConversationUpdate'] = { title };
  return request<Conversation>(path(id), { ...postJson(body, { 'X-CSRF-Token': csrf }), method: 'PATCH' });
}

export function setConversationArchived(id: string, archived: boolean, csrf: string) {
  return request<void>(`${path(id)}/archive`, {
    method: archived ? 'PUT' : 'DELETE',
    headers: { 'X-CSRF-Token': csrf },
  });
}
