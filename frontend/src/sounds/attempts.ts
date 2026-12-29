import type { QueryClient } from '@tanstack/react-query';
import type { AudioTrackRightsCreate } from '@/api/client';
import type { RightsDraft } from './track';

export type Attempt = {
  idempotencyKey: string;
  body: AudioTrackRightsCreate;
  draft: RightsDraft;
  /** 보낼 때 사람이 본 마지막 기록. */
  base: string | null;
  /** 응답을 받지 못했다. 뒤늦게 기록될 수 있다. */
  unsettled: boolean;
};

const attempts = new WeakMap<QueryClient, Map<string, Attempt>>();

/**
 * 결과를 모르는 권리 기록. 화면을 떠났다 돌아와도 새 키로 또 보내지 않게 폼보다 오래 둔다. 세션이 끝나 다시
 * 로그인해도 남으므로 사용자마다 나눈다. 새로고침하면 사라진다.
 */
export function attemptsOf(client: QueryClient): Map<string, Attempt> {
  let map = attempts.get(client);
  if (!map) attempts.set(client, (map = new Map()));
  return map;
}
