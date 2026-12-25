import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Session = Schemas['SessionInfo'];
export type LoginRequest = Schemas['LoginRequest'];
export type Channel = Schemas['Channel'];
export type ChannelCreate = Schemas['ChannelCreate'];
type ChannelPage = Schemas['ChannelPage'];
type ErrorBody = Schemas['Error'];
export type ErrorCode = ErrorBody['code'];

/** 응답이 없으면 status 가, 계약에 맞는 오류 본문이 아니면 code 와 traceId 가 null 이다. */
export class ApiError extends Error {
  readonly code: ErrorCode | null;
  readonly traceId: string | null;
  readonly details: ErrorBody['details'];

  constructor(
    readonly status: number | null,
    body: ErrorBody | null,
  ) {
    super(body?.message ?? '응답을 받지 못했습니다. API 가 켜져 있는지 확인하세요.');
    this.code = body?.code ?? null;
    this.traceId = body?.traceId ?? null;
    this.details = body?.details ?? [];
  }

  /** 서버가 이유를 밝혀 거절한 것이 아니면 요청이 처리됐는지 알 수 없다. */
  get outcomeUnknown(): boolean {
    return this.code === null || this.code === 'INTERNAL_ERROR';
  }
}

function isErrorBody(body: unknown): body is ErrorBody {
  if (typeof body !== 'object' || body === null) return false;
  const { code, message, traceId, details } = body as Record<string, unknown>;
  return [code, message, traceId].every((value) => typeof value === 'string') && Array.isArray(details);
}

async function request<T>(path: string, init: RequestInit): Promise<T> {
  let status: number | null = null;
  try {
    const response = await fetch(path, init);
    status = response.status;
    if (status === 204) return undefined as T;
    const body: unknown = await response.json();
    if (response.ok) return body as T;
    throw new ApiError(status, isErrorBody(body) ? body : null);
  } catch (error) {
    // 연결 실패, 중간에 끊긴 본문, JSON 이 아닌 본문(API 가 꺼졌을 때 프록시가 주는 텍스트 500)
    throw error instanceof ApiError ? error : new ApiError(status, null);
  }
}

function postJson(body: unknown, headers: Record<string, string> = {}): RequestInit {
  return { method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) };
}

export const getSession = (signal: AbortSignal) => request<Session>('/api/v1/auth/session', { signal });

export const login = (body: LoginRequest) => request<Session>('/api/v1/auth/login', postJson(body));

export const logout = (csrfToken: string) =>
  request<void>('/api/v1/auth/logout', { method: 'POST', headers: { 'X-CSRF-Token': csrfToken } });

export const listChannels = (cursor: string | null, signal: AbortSignal) =>
  request<ChannelPage>(`/api/v1/channels${cursor === null ? '' : `?${new URLSearchParams({ cursor })}`}`, { signal });

export const createChannel = (body: ChannelCreate, csrfToken: string, idempotencyKey: string) =>
  request<Channel>(
    '/api/v1/channels',
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );
