import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Research = Schemas['TopicResearch'];
export type ResearchRevision = Schemas['ResearchRevision'];
export type Claim = Schemas['ResearchClaim'];
export type Evidence = Schemas['ResearchEvidence'];
export type ResearchReviewCreate = Schemas['ResearchReviewCreate'];
export type EvidenceApprovalRequest = Schemas['EvidenceApprovalRequest'];

/** 회차를 정하지 않으면 가장 최근 회차다. */
export function getResearch(topicId: string, revision: number | null, signal: AbortSignal) {
  const query = revision === null ? '' : `?researchRevision=${revision}`;
  return request<Research>(`/api/v1/topics/${topicId}/research${query}`, { signal });
}

/** 사람이 검토한 결과로 다음 회차를 만든다. 승인이 아니다. */
export const reviewResearch = (topicId: string, body: ResearchReviewCreate, csrfToken: string, idempotencyKey: string) =>
  request<Schemas['ResearchReviewed']>(
    `/api/v1/topics/${topicId}/research-reviews`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

/** 가장 최근 회차의 근거를 승인하거나 반려한다. 조회가 준 회차, 해시, 마지막 결정을 그대로 보낸다. */
export const decideEvidence = (topicId: string, body: EvidenceApprovalRequest, csrfToken: string, idempotencyKey: string) =>
  request<Schemas['Approval']>(
    `/api/v1/topics/${topicId}/evidence-approvals`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );
