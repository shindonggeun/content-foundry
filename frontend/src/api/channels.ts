import { request } from './client';
import type { components } from './schema.gen';

export function listArchivedChannels(cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ archived: 'true' });
  if (cursor !== null) query.set('cursor', cursor);
  return request<components['schemas']['ChannelPage']>(`/api/v1/channels?${query}`, { signal });
}

/** 승인하거나 반려할 수 없는 역할인 것이 확실한지. 역할을 모르면 false 라 버튼을 두고 서버의 답을 따른다. */
export const cannotReview = (channel: components['schemas']['Channel'] | undefined) =>
  channel?.myRole === 'VIEWER' || channel?.myRole === 'EDITOR';

export const setChannelArchived = (id: string, archived: boolean, csrf: string) =>
  request<void>(`/api/v1/channels/${id}/archive`, {
    method: archived ? 'PUT' : 'DELETE',
    headers: { 'X-CSRF-Token': csrf },
  });
