import { request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Research = Schemas['TopicResearch'];
export type ResearchRevision = Schemas['ResearchRevision'];
export type Claim = Schemas['ResearchClaim'];
export type Evidence = Schemas['ResearchEvidence'];

/** 회차를 정하지 않으면 가장 최근 회차다. */
export function getResearch(topicId: string, revision: number | null, signal: AbortSignal) {
  const query = revision === null ? '' : `?researchRevision=${revision}`;
  return request<Research>(`/api/v1/topics/${topicId}/research${query}`, { signal });
}
