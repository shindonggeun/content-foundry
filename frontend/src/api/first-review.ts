import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type FirstReview = Schemas['FirstReview'];
export type FirstApproval = Schemas['FirstApprovalRequest'];
export type AcceptedProduction = Schemas['AcceptedProduction'];
export type ScriptDecision = Schemas['ScriptDecision'];

export const getFirstReview = (contentId: string, signal: AbortSignal) =>
  request<FirstReview>(`/api/v1/contents/${contentId}/first-review`, { signal });

/** body 는 사람에게 보여 준 getFirstReview 의 값이다. */
export const approveFirstReview = (contentId: string, body: FirstApproval, csrfToken: string, idempotencyKey: string) =>
  request<AcceptedProduction>(
    `/api/v1/contents/${contentId}/first-approvals`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );
