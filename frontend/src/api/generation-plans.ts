import { request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type GenerationPlanPreview = Schemas['GenerationPlanPreview'];
export type GenerationPlanOption = Schemas['GenerationPlanOption'];

/** 본문은 없다. version 은 대본을 승인한 뒤 다시 읽은 콘텐츠의 버전이다. */
export const previewGenerationPlans = (revisionId: string, version: number, csrfToken: string, idempotencyKey: string) =>
  request<GenerationPlanPreview>(`/api/v1/revisions/${revisionId}/generation-plans`, {
    method: 'POST',
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"`, 'Idempotency-Key': idempotencyKey },
  });
