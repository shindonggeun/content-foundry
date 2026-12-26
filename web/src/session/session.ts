import {
  MutationCache,
  QueryCache,
  QueryClient,
  queryOptions,
  type QueryFunctionContext,
} from '@tanstack/react-query';
import { ApiError, getSession, type Session } from '@/api/client';

declare module '@tanstack/react-query' {
  interface Register {
    defaultError: ApiError;
  }
}

/** 로그인 전은 null, 쓰던 세션이 끝났으면 'expired' 다. QueryClient 메모리에만 두고 브라우저 저장소에 쓰지 않는다. */
export type SessionState = Session | 'expired' | null;

// setTimeout 은 이보다 긴 시간을 받으면 바로 실행된다
const MAX_TIMEOUT_MS = 2 ** 31 - 1;

export const sessionQuery = queryOptions({
  queryKey: ['session'],
  queryFn: loadSession,
  // 만료 시각에 다시 읽는다. 이 기기의 시계가 빨라 아직 살아 있으면 1분마다 다시 본다
  refetchInterval: ({ state }) => {
    if (!state.data || state.data === 'expired') return false;
    const remaining = Date.parse(state.data.expiresAt) - Date.now();
    return Math.min(remaining > 0 ? remaining : 60_000, MAX_TIMEOUT_MS);
  },
});

async function loadSession({ client, signal }: QueryFunctionContext): Promise<SessionState> {
  return getSession(signal).catch((error: ApiError) => {
    // 만료 시각이 지났는데 API 에 닿지 못했다. 앞 세션으로 화면을 계속 보여 주지 않는다
    if (error.status === 401 || hasExpired(client)) return endedState(client);
    throw error;
  });
}

function hasExpired(client: QueryClient): boolean {
  const session = client.getQueryData(sessionQuery.queryKey);
  return Boolean(session) && session !== 'expired' && Date.parse(session!.expiresAt) <= Date.now();
}

const endedState = (client: QueryClient) => (client.getQueryData(sessionQuery.queryKey) ? 'expired' : null);

/** 조회 중이던 요청을 먼저 끊어, 늦게 온 응답이 새 상태를 덮지 않게 한다. */
export function replaceSession(client: QueryClient, next: SessionState) {
  void client.cancelQueries();
  client.setQueryData(sessionQuery.queryKey, next);
}

/** 화면에서 쓰지 않는 조회만 지운다. 떠 있는 목록의 캐시를 지우면 목록이 곧바로 다시 요청한다. */
export function dropUserData(client: QueryClient) {
  client.removeQueries({ type: 'inactive' });
  client.getMutationCache().clear();
}

export const reloadSession = (client: QueryClient) => client.invalidateQueries({ queryKey: sessionQuery.queryKey });

/**
 * 401 은 다시 로그인하기 전에 보낸 요청의 늦은 응답일 수 있어 지금 세션을 확인한다. CSRF 는 다른 탭에서 다시
 * 로그인해 토큰이 바뀐 경우다. 자동으로 다시 보내지 않고 새 토큰만 받아 사람이 다시 누르게 한다
 */
export function recheckSession(client: QueryClient, error: ApiError) {
  if (error.status === 401 || error.code === 'CSRF_TOKEN_INVALID') return reloadSession(client);
}

export function createQueryClient(): QueryClient {
  const client: QueryClient = new QueryClient({
    queryCache: new QueryCache({
      onError: (error) => {
        if (error.status === 401) replaceSession(client, endedState(client));
      },
    }),
    mutationCache: new MutationCache({ onError: (error) => recheckSession(client, error) }),
    defaultOptions: {
      // 'always' 가 아니면 오프라인에서 멈췄다가 연결된 뒤 사람이 모르게 보낸다
      queries: { networkMode: 'always', retry: (count, { status }) => count < 1 && !(status && status >= 400 && status < 500) },
      mutations: { networkMode: 'always', retry: 0 },
    },
  });
  return client;
}
