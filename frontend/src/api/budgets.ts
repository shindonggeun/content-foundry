import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schema = components['schemas'];
export type Budgets = Schema['Budgets'];
export type AccountBudget = Schema['AccountBudget'];
export type QuotaPool = Schema['QuotaPool'];
export type ProviderAccount = Schema['ProviderAccount'];
export type OpenRequest = Schema['UnresolvedProviderRequest'];
export type SourceMode = Schema['SourceMode'];
export type UsageUnit = Schema['UsageUnit'];
export type ObservationCreate = Schema['QuotaObservationCreate'];
export type PoolPolicy = Schema['QuotaPoolPolicy'];

export const getBudgets = (signal?: AbortSignal) => request<Budgets>('/api/v1/budgets', { signal });

export const listProviderAccounts = (signal: AbortSignal) =>
  request<Schema['ProviderAccountList']>('/api/v1/provider-accounts', { signal });

export const recordObservation = (accountId: string, body: ObservationCreate, csrf: string, key: string) =>
  request<Schema['RecordedQuotaObservation']>(
    `/api/v1/provider-accounts/${accountId}/quota-observations`,
    postJson(body, { 'X-CSRF-Token': csrf, 'Idempotency-Key': key }),
  );

/** version 은 사람이 확인한 값이다. 응답을 잃으면 다시 조회해 비교한다. */
export const updatePoolPolicy = (poolId: string, version: number, body: PoolPolicy, csrf: string) =>
  request<QuotaPool>(`/api/v1/quota-pools/${poolId}/policy`, {
    ...postJson(body, { 'X-CSRF-Token': csrf, 'If-Match': `"${version}"` }),
    method: 'PUT',
  });
