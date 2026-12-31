import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Session = Schemas['SessionInfo'];
export type LoginRequest = Schemas['LoginRequest'];
export type Channel = Schemas['Channel'];
export type ChannelCreate = Schemas['ChannelCreate'];
export type Asset = Schemas['Asset'];
export type StorageUsage = Schemas['StorageUsage'];
export type AssetUploadCreate = Schemas['AssetUploadCreate'];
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
    /** 429 의 Retry-After. */
    readonly retryAfterSeconds: number | null = null,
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

export const errorFrom = (status: number, body: unknown, retryAfterSeconds: number | null = null) =>
  new ApiError(status, isErrorBody(body) ? body : null, retryAfterSeconds);

export async function request<T>(path: string, init: RequestInit): Promise<T> {
  let status: number | null = null;
  let retryAfterSeconds: number | null = null;
  try {
    const response = await fetch(path, init);
    status = response.status;
    if (status === 204) return undefined as T;
    if (status === 429) {
      const seconds = Number(response.headers.get('Retry-After'));
      if (Number.isSafeInteger(seconds) && seconds > 0) retryAfterSeconds = seconds;
    }
    const body: unknown = await response.json();
    if (response.ok) return body as T;
    throw errorFrom(status, body, retryAfterSeconds);
  } catch (error) {
    // 연결 실패, 중간에 끊긴 본문, JSON 이 아닌 본문(API 가 꺼졌을 때 프록시가 주는 텍스트 500)
    throw error instanceof ApiError ? error : new ApiError(status, null, retryAfterSeconds);
  }
}

/** 접수 요청의 Idempotency-Key. crypto.randomUUID 는 HTTPS 나 localhost 가 아니면 없다. */
export const newKey = () =>
  Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('');

export function postJson(body: unknown, headers: Record<string, string> = {}): RequestInit {
  return { method: 'POST', headers: { 'Content-Type': 'application/json', ...headers }, body: JSON.stringify(body) };
}

export const getSession = (signal: AbortSignal) => request<Session>('/api/v1/auth/session', { signal });

export const login = (body: LoginRequest) => request<Session>('/api/v1/auth/login', postJson(body));

/** 성공하면 쿠키와 CSRF 토큰이 바뀐다. rotateSession 으로 보낸다. */
export const changePassword = (body: Schemas['ChangePasswordRequest'], csrfToken: string) =>
  request<Session>('/api/v1/auth/password', {
    ...postJson(body, { 'X-CSRF-Token': csrfToken }),
    method: 'PUT',
  });

export const logout = (csrfToken: string) =>
  request<void>('/api/v1/auth/logout', { method: 'POST', headers: { 'X-CSRF-Token': csrfToken } });

export type TotpEnrollment = Schemas['TotpEnrollment'];
export type Device = Schemas['Device'];
export type ProviderConnection = Schemas['ProviderConnection'];
export type StartedSignIn = Schemas['ChatGptSignIn'];

const MFA = '/api/v1/auth/mfa';
const CHATGPT = '/api/v1/provider-connections/chatgpt';

/** 성공하면 쿠키와 CSRF 토큰이 바뀐다. rotateSession 으로 보낸다. confirmTotp 도 같다. */
export const verifyMfa = (code: string, csrfToken: string) =>
  request<Session>(`${MFA}/verify`, postJson({ code }, { 'X-CSRF-Token': csrfToken }));

export const startTotp = (password: string, csrfToken: string) =>
  request<TotpEnrollment>(`${MFA}/totp`, postJson({ password }, { 'X-CSRF-Token': csrfToken }));

export const confirmTotp = (code: string, csrfToken: string) =>
  request<Schemas['TotpConfirmation']>(`${MFA}/totp/confirm`, postJson({ code }, { 'X-CSRF-Token': csrfToken }));

export const disableTotp = (code: string, csrfToken: string) =>
  request<Session>(`${MFA}/totp/disable`, postJson({ code }, { 'X-CSRF-Token': csrfToken }));

export const replaceRecoveryCodes = (code: string, csrfToken: string) =>
  request<Schemas['RecoveryCodes']>(`${MFA}/recovery-codes`, postJson({ code }, { 'X-CSRF-Token': csrfToken }));

export const listDevices = (signal: AbortSignal) => request<Schemas['DeviceList']>('/api/v1/auth/sessions', { signal });

export const revokeDevice = (sessionId: string, csrfToken: string) =>
  request<void>(`/api/v1/auth/sessions/${sessionId}`, { method: 'DELETE', headers: { 'X-CSRF-Token': csrfToken } });

export const getChatGpt = (signal: AbortSignal) => request<ProviderConnection>(CHATGPT, { signal });

/** 두 요청 모두 Idempotency-Key 를 보내지 않는다. 받으면 일회용 주소가 서버의 멱등 기록에 남는다. */
export const startChatGptSignIn = (csrfToken: string) =>
  request<StartedSignIn>(`${CHATGPT}/sign-in`, { method: 'POST', headers: { 'X-CSRF-Token': csrfToken } });

export const completeChatGptSignIn = (callbackUrl: string, csrfToken: string) =>
  request<ProviderConnection>(`${CHATGPT}/sign-in/complete`, postJson({ callbackUrl }, { 'X-CSRF-Token': csrfToken }));

export const disconnectChatGpt = (csrfToken: string) =>
  request<ProviderConnection>(CHATGPT, { method: 'DELETE', headers: { 'X-CSRF-Token': csrfToken } });

export const setScheduledUse = (method: 'PUT' | 'DELETE', csrfToken: string) =>
  request<ProviderConnection>(`${CHATGPT}/scheduled-use-consent`, { method, headers: { 'X-CSRF-Token': csrfToken } });

export const listChannels = (cursor: string | null, signal: AbortSignal) =>
  request<ChannelPage>(`/api/v1/channels${cursor === null ? '' : `?${new URLSearchParams({ cursor })}`}`, { signal });

export const createChannel = (body: ChannelCreate, csrfToken: string, idempotencyKey: string) =>
  request<Channel>(
    '/api/v1/channels',
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

export type ProductionSettings = Schemas['ProductionSettings'];
/** voiceSource 를 보내면 그 방식을 고른 것이 된다. 바꾸지 않았으면 빼야 서버가 저장된 것을 유지한다. */
export type ProductionSettingsValues = Schemas['ProductionSettingsValues'] &
  Pick<Schemas['ChannelProductionSettingsValues'], 'voiceSource'>;
const productionSettingsPath = (channelId: string) => `/api/v1/channels/${channelId}/production-settings`;

export const getProductionSettings = (channelId: string, signal: AbortSignal) =>
  request<ProductionSettings>(productionSettingsPath(channelId), { signal });

/** version 은 고치기 시작할 때 읽은 것이다. 그 뒤 다른 저장이 있었으면 서버가 409 로 거절한다. */
export const updateProductionSettings = (
  channelId: string,
  version: number,
  body: ProductionSettingsValues,
  csrfToken: string,
) =>
  request<ProductionSettings>(productionSettingsPath(channelId), {
    ...postJson(body, { 'X-CSRF-Token': csrfToken, 'If-Match': `"${version}"` }),
    method: 'PUT',
  });

export const createAssetUpload = (body: AssetUploadCreate, csrfToken: string, idempotencyKey: string, signal: AbortSignal) =>
  request<Asset>('/api/v1/assets/uploads', {
    ...postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
    signal,
  });

export const getAsset = (assetId: string, signal: AbortSignal) => request<Asset>(`/api/v1/assets/${assetId}`, { signal });

export type AssetRights = Schemas['AssetRights'];
export type AssetRightsRecord = Schemas['AssetRightsRecord'];
export type AssetRightsCreate = Schemas['AssetRightsCreate'];

/** 기록이 없는 파일도 준다. 이 경로가 없는 이전 서버는 404 로 답한다. */
export const getAssetRights = (assetId: string, signal?: AbortSignal) =>
  request<AssetRights>(`/api/v1/assets/${assetId}/rights`, { signal });

export const confirmAssetRights = (assetId: string, body: AssetRightsCreate, csrfToken: string, idempotencyKey: string) =>
  request<AssetRights>(
    `/api/v1/assets/${assetId}/rights`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

/** 확정한 파일만, 최근에 확정한 것부터 온다. */
export function listChannelAssets(
  channelId: string,
  {
    kind = null,
    rightsStatus = null,
    cursor = null,
  }: { kind?: Asset['kind'] | null; rightsStatus?: Asset['rightsStatus'] | null; cursor?: string | null } = {},
  signal?: AbortSignal,
) {
  const query = new URLSearchParams({
    ...(kind && { kind }),
    ...(rightsStatus && { rightsStatus }),
    ...(cursor !== null && { cursor }),
  }).toString();
  return request<Schemas['AssetPage']>(`/api/v1/channels/${channelId}/assets${query && `?${query}`}`, { signal });
}

export const getStorageUsage = (channelId: string, signal?: AbortSignal) =>
  request<StorageUsage>(`/api/v1/channels/${channelId}/storage-usage`, { signal });

/** 같은 파일의 확정은 몇 번을 보내도 같은 요청이라 키가 하나다. */
export const completeAssetUpload = (assetId: string, csrfToken: string, signal: AbortSignal) =>
  request<Asset>(`/api/v1/assets/${assetId}/complete`, {
    method: 'POST',
    headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': assetId },
    signal,
  });

/** 멱등 키가 없다. 이미 지운 파일이면 404, 쓰이는 곳이 있으면 409 의 details 에 사용처가 온다. */
export const deleteAsset = (assetId: string, csrfToken: string) =>
  request<void>(`/api/v1/assets/${assetId}`, { method: 'DELETE', headers: { 'X-CSRF-Token': csrfToken } });

/** 응답의 uploadUrl, contentUrl 과 같은 경로다. 만들어 쓰면 다른 주소로 토큰이나 파일을 보낼 일이 없다. */
export const assetContentPath = (assetId: string) => `/api/v1/assets/${assetId}/content`;

/** 미디어 요소는 실패한 이유를 알려 주지 않는다. 한 바이트만 청해 볼 수 있는지 먼저 확인한다. */
export async function checkAssetContent(assetId: string, signal: AbortSignal): Promise<true> {
  try {
    const response = await fetch(assetContentPath(assetId), { headers: { Range: 'bytes=0-0' }, signal });
    if (!response.ok) throw errorFrom(response.status, await response.json().catch(() => null));
    // Range 를 무시하고 전체를 보내더라도 받지 않는다
    void response.body?.cancel();
    return true;
  } catch (error) {
    throw error instanceof ApiError ? error : new ApiError(null, null);
  }
}

/** 파일을 그대로 올린다. fetch 는 얼마나 올렸는지 알려 주지 않는다. */
export function putAssetContent(
  assetId: string,
  file: File,
  csrfToken: string,
  onProgress: (sentBytes: number) => void,
  signal: AbortSignal,
): Promise<void> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    xhr.open('PUT', assetContentPath(assetId));
    xhr.setRequestHeader('Content-Type', 'application/octet-stream');
    xhr.setRequestHeader('X-CSRF-Token', csrfToken);
    xhr.upload.onprogress = ({ loaded }) => onProgress(loaded);
    xhr.onload = () => {
      if (xhr.status === 204) return resolve();
      let body: unknown = null;
      try {
        body = JSON.parse(xhr.responseText);
      } catch {
        // 프록시가 주는 텍스트 500
      }
      reject(errorFrom(xhr.status, body));
    };
    xhr.onerror = xhr.onabort = () => reject(new ApiError(null, null));
    signal.addEventListener('abort', () => xhr.abort(), { once: true });
    xhr.send(file);
  });
}

export type AudioTrack = Schemas['AudioTrack'];
export type AudioTrackKind = Schemas['AudioTrackKind'];
export type AudioTrackRights = Schemas['AudioTrackRights'];
export type AudioTrackCreate = Schemas['AudioTrackCreate'];
export type AudioTrackRightsCreate = Schemas['AudioTrackRightsCreate'];
const audioTracksPath = (channelId: string) => `/api/v1/channels/${channelId}/audio-tracks`;

/** 최근에 등록한 것부터 온다. */
export function listAudioTracks(
  channelId: string,
  { kind = null, cursor = null }: { kind?: AudioTrackKind | null; cursor?: string | null } = {},
  signal?: AbortSignal,
) {
  const query = new URLSearchParams({ ...(kind && { kind }), ...(cursor !== null && { cursor }) }).toString();
  return request<Schemas['AudioTrackPage']>(`${audioTracksPath(channelId)}${query && `?${query}`}`, { signal });
}

export const getAudioTrack = (trackId: string, signal?: AbortSignal) =>
  request<AudioTrack>(`/api/v1/audio-tracks/${trackId}`, { signal });

export const createAudioTrack = (channelId: string, body: AudioTrackCreate, csrfToken: string, idempotencyKey: string) =>
  request<AudioTrack>(
    audioTracksPath(channelId),
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );

export const confirmAudioTrackRights = (
  trackId: string,
  body: AudioTrackRightsCreate,
  csrfToken: string,
  idempotencyKey: string,
) =>
  request<AudioTrack>(
    `/api/v1/audio-tracks/${trackId}/rights`,
    postJson(body, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
  );
