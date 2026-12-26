export function parseAllowedHosts(value = '127.0.0.1,localhost'): Set<string> {
  const names = value.split(',').map((name) => name.trim().toLowerCase());
  // 포트·스킴·* 가 든 이름은 어떤 Host 와도 맞지 않는다. 조용히 넘기면 왜 막히는지 알 수 없다
  const invalid = names.find((name) => !/^[a-z0-9-]+(\.[a-z0-9-]+)*$/.test(name));
  if (invalid !== undefined) {
    throw new Error(`WEB_ALLOWED_HOSTS 에는 포트 없는 Host 이름을 쉼표로 나눠 적습니다: "${invalid}"`);
  }
  return new Set(names);
}

export function parseApiOrigin(value = 'http://127.0.0.1:18080'): string {
  const url = URL.canParse(value) ? new URL(value) : null;
  // 경로·쿼리·사용자정보가 있으면 href 가 origin 보다 길다
  if (!url || !/^https?:$/.test(url.protocol) || url.href !== `${url.origin}/`) {
    // 사용자정보가 들어 있을 수 있어 받은 값은 적지 않는다
    throw new Error('API_ORIGIN 은 http(s)://host[:port] 모양이어야 합니다');
  }
  return url.origin;
}

const allowedHosts = parseAllowedHosts(process.env.WEB_ALLOWED_HOSTS);
export const apiOrigin = parseApiOrigin(process.env.API_ORIGIN);

export const HOST_REJECTED = '허용하지 않은 Host 입니다\n';

/** 포트는 비교하지 않는다. */
export function isAllowedHost(host: string | null | undefined): boolean {
  const name = host?.replace(/:\d+$/, '').toLowerCase();
  return Boolean(name) && allowedHosts.has(name!);
}
