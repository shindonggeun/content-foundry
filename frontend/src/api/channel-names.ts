import { ApiError, postJson, request, type Channel } from './client';

export const channelName = (channel: Pick<Channel, 'name' | 'slug'>) => channel.name ?? channel.slug;

export function channelLabels(channels: readonly Channel[]) {
  const nameCounts = new Map<string, number>();
  for (const channel of channels) {
    const name = channelName(channel);
    nameCounts.set(name, (nameCounts.get(name) ?? 0) + 1);
  }
  return channels.map((channel) => {
    const name = channelName(channel);
    const sharesName = (nameCounts.get(name) ?? 0) > 1;
    return { channel, name, sharesName, label: sharesName ? `${name} (${channel.slug})` : name };
  });
}

export const renameChannel = (channelId: string, name: string, csrfToken: string) =>
  request<Channel>(`/api/v1/channels/${channelId}`, {
    ...postJson({ name }, { 'X-CSRF-Token': csrfToken }),
    method: 'PATCH',
  });

export const hasAddressError = (error: ApiError) =>
  error.details.some(({ path }) => path === '/slug' || path === 'slug');

export const ADDRESS_FORMAT = '영문 소문자와 숫자를 사용하고, 단어 사이는 하이픈(-)으로 연결해 주세요.';
export const ADDRESS_TAKEN = '이미 사용 중인 영문 주소 이름입니다.';

export function channelNotice(error: ApiError): ApiError {
  if (error.code === null || error.traceId === null) return error;
  const withAddressLabel = (text: string) => text.replace(/\/?\bslug\b/gi, '영문 주소 이름');
  return new ApiError(error.status, {
    code: error.code,
    traceId: error.traceId,
    message: withAddressLabel(error.message),
    details: error.details
      .filter(({ path }) => path !== '/slug' && path !== 'slug')
      .map(({ path, reason }) => ({ path: withAddressLabel(path), reason: withAddressLabel(reason) })),
  }, error.retryAfterSeconds);
}

export function channelNameError(name: string): string {
  if (!/[^\p{White_Space}]/u.test(name)) return '채널 이름을 입력해 주세요.';
  if ([...name].length > 100) return '채널 이름은 100자까지 입력할 수 있습니다.';
  return '';
}
