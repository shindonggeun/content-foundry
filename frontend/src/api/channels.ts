import { request } from './client';
import type { components } from './schema.gen';

export function listArchivedChannels(cursor: string | null, signal: AbortSignal) {
  const query = new URLSearchParams({ archived: 'true' });
  if (cursor !== null) query.set('cursor', cursor);
  return request<components['schemas']['ChannelPage']>(`/api/v1/channels?${query}`, { signal });
}

export const setChannelArchived = (id: string, archived: boolean, csrf: string) =>
  request<void>(`/api/v1/channels/${id}/archive`, {
    method: archived ? 'PUT' : 'DELETE',
    headers: { 'X-CSRF-Token': csrf },
  });
