import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type FinalReview = Schemas['FinalReview'];
export type FinalReviewVideo = Schemas['FinalReviewVideo'];
export type FinalVideoApproval = Schemas['FinalVideoApprovalRequest'];

export const getFinalReview = (contentId: string, signal: AbortSignal) =>
  request<FinalReview>(`/api/v1/contents/${contentId}/final-review`, { signal });

/** body 는 사람에게 보여 준 getFinalReview 의 값이다. */
export const decideFinalVideo = (renderId: string, body: FinalVideoApproval, csrfToken: string, idempotencyKey: string) =>
  request<Schemas['Approval']>(
    `/api/v1/renders/${renderId}/approvals`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );
