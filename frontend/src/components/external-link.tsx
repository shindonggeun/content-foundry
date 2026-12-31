/** 밖에서 받은 주소. http 와 https 만 열고, 사용자 정보가 든 주소는 호스트를 속일 수 있어 받지 않는다. */
export function safeLink(value: string | null) {
  if (!value || !/^https?:\/\//i.test(value)) return;
  try {
    const url = new URL(value);
    if (!url.username && !url.password) return url;
  } catch {
    return;
  }
}

/** 경로와 검색어에는 접근 값이 들어 있을 수 있어 호스트만 보인다. */
export function ExternalLink({ url }: { url: URL }) {
  return <a href={url.href} rel="noopener noreferrer" target="_blank"
    className="inline-flex min-h-11 max-w-full items-center text-accent underline">{url.host} ↗</a>;
}
