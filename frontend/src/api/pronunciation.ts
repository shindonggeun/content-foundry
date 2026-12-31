import { postJson, request } from './client';
import type { components } from './schema.gen';

export type PronunciationDictionary = components['schemas']['PronunciationDictionary'];
export type PronunciationEntry = components['schemas']['PronunciationEntry'];

const path = (channelId: string) => `/api/v1/channels/${channelId}/pronunciation-dictionary`;

export const getPronunciationDictionary = (channelId: string, signal: AbortSignal) =>
  request<PronunciationDictionary>(path(channelId), { signal });

/** entries 가 사전 전체가 된다. version 은 고치기 시작할 때 읽은 것이고, 저장한 적이 없으면 0 이다. */
export const updatePronunciationDictionary = (
  channelId: string,
  version: number,
  entries: PronunciationEntry[],
  csrfToken: string,
) =>
  request<PronunciationDictionary>(path(channelId), {
    ...postJson({ entries }, { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"` }),
    method: 'PUT',
  });
