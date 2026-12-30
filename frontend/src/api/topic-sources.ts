import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schema = components['schemas'];
const sources = (channel: string) => `/api/v1/channels/${channel}/topic-sources`;

export const listSources = (channel: string, signal: AbortSignal) =>
  request<Schema['TopicSourceList']>(sources(channel), { signal });

export const registerSource = (channel: string, body: Schema['TopicSourceCreate'], csrf: string, key: string) =>
  request<Schema['TopicSource']>(sources(channel), postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }));

export const archiveSource = (id: string, csrf: string) =>
  request<Schema['TopicSource']>(`/api/v1/topic-sources/${id}/archive`, { method: 'PUT', headers: { 'X-CSRF-Token': csrf } });

export const recentRuns = (channel: string, signal: AbortSignal) =>
  request<Schema['DiscoveryRunList']>(`/api/v1/channels/${channel}/discovery-runs`, { signal });
