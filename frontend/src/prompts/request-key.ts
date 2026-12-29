import { useRef } from 'react';
import { newKey } from '@/api/client';

/** 응답이 유실된 요청을 다시 누르면 처음 키로 확인한다. */
export function useRequestKey() {
  const last = useRef<{ body: string; key: string } | null>(null);
  return (request: unknown) => {
    const body = JSON.stringify(request);
    if (last.current?.body !== body) last.current = { body, key: newKey() };
    return last.current.key;
  };
}
