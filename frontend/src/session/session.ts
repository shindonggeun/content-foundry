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
// 타이머는 Date.now() 로 재면 1ms 쯤 일찍 울릴 수 있다. 만료 전에 확인하면 아직 산 세션으로 보고 1초 뒤에야 다시 본다
const AFTER_EXPIRY_MS = 50;

export const sessionQuery = queryOptions({
  queryKey: ['session'],
  queryFn: loadSession,
  // 만료 직후에 다시 읽는다. 이 기기의 시계가 빨라 아직 살아 있으면 1분마다 다시 본다
  refetchInterval: ({ state }) => {
    if (!state.data || state.data === 'expired') return false;
    const remaining = Date.parse(state.data.expiresAt) - Date.now();
    // 화면이 다시 그려질 때마다 다시 계산한다. 곧 울릴 타이머를 1분 뒤로 미루지 않는다
    return Math.min(remaining > -AFTER_EXPIRY_MS ? remaining + AFTER_EXPIRY_MS : 60_000, MAX_TIMEOUT_MS);
  },
});

/** 쿠키를 바꾸는 요청의 결과를 기다리는 중. 그동안의 401 은 옛 쿠키로 보낸 조회일 수 있어 세션을 끝내지 않는다. */
const rotating = new WeakMap<QueryClient, number>();

// 보안 화면에서 비밀번호 변경과 2단계 인증 요청이 겹치면 마지막 응답까지 보호한다.
async function sendRotation<T>(client: QueryClient, send: () => Promise<T>): Promise<T> {
  rotating.set(client, (rotating.get(client) ?? 0) + 1);
  try {
    return await send();
  } finally {
    const remaining = rotating.get(client)! - 1;
    if (remaining) rotating.set(client, remaining);
    else rotating.delete(client);
  }
}

async function loadSession({ client, signal }: QueryFunctionContext): Promise<SessionState> {
  return getSession(signal).catch((error: ApiError) => {
    // 만료 시각이 지났는데 API 에 닿지 못했다. 앞 세션으로 화면을 계속 보여 주지 않는다
    if (!rotating.has(client) && (error.status === 401 || hasExpired(client))) return endedState(client);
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

/** 여러 요청을 이어 보내는 일은 요청마다 이 값을 읽는다. 그사이 2단계 인증을 하면 토큰이 바뀐다. */
export function currentCsrfToken(client: QueryClient): string {
  const session = client.getQueryData(sessionQuery.queryKey);
  return session && session !== 'expired' ? session.csrfToken : '';
}

export function currentUserId(client: QueryClient): string | null {
  const session = client.getQueryData(sessionQuery.queryKey);
  return session && session !== 'expired' ? session.user.userId : null;
}

const reloadViews = (client: QueryClient) =>
  client.invalidateQueries({ predicate: ({ queryKey }) => queryKey[0] !== sessionQuery.queryKey[0] });

/**
 * 비밀번호를 변경하거나 2단계 인증을 확인·설정하는 요청을 보내고 받은 세션으로 바꾼다. 옛 쿠키로 보낸 조회는 끊고, 끊긴 화면이
 * "불러오는 중" 에 멈추지 않게 다시 읽는다
 */
export async function rotateSession<T>(
  client: QueryClient,
  send: () => Promise<T>,
  sessionOf: (result: T) => Session,
): Promise<T> {
  const tokenBefore = currentCsrfToken(client);
  try {
    const result = await sendRotation(client, send);
    // 기다리는 사이 다른 탭에서 다시 로그인했으면 이 응답의 세션은 지금 쿠키의 세션이 아닐 수 있다
    if (currentCsrfToken(client) === tokenBefore) replaceSession(client, sessionOf(result));
    else void reloadSession(client);
    void reloadViews(client);
    return result;
  } catch (failure) {
    // 응답만 잃고 쿠키는 이미 바뀌었을 수 있다. 다시 보내지 않고 실제 세션을 읽는다
    if ((failure as ApiError).outcomeUnknown) {
      void client.cancelQueries();
      void reloadViews(client);
      await reloadSession(client);
    }
    throw failure;
  }
}

/** 화면에서 쓰지 않는 조회만 지운다. 떠 있는 목록의 캐시를 지우면 목록이 곧바로 다시 요청한다. */
export function dropUserData(client: QueryClient) {
  client.removeQueries({ type: 'inactive' });
  client.getMutationCache().clear();
}

export const reloadSession = (client: QueryClient) => client.invalidateQueries({ queryKey: sessionQuery.queryKey });

/**
 * 401 은 다시 로그인하기 전에 보낸 요청의 늦은 응답일 수 있어 지금 세션을 확인한다. CSRF 는 다른 탭에서 다시
 * 로그인해 토큰이 바뀐 경우다. 자동으로 다시 보내지 않고 새 토큰만 받아 사람이 다시 누르게 한다. MFA 상태 충돌은
 * 화면이 아는 2단계 인증 상태가 실제와 다르다는 뜻이다
 */
export function recheckSession(client: QueryClient, error: ApiError) {
  if (error.status === 401 || error.code === 'CSRF_TOKEN_INVALID' || error.code === 'MFA_STATE_CONFLICT') return reloadSession(client);
}

export function createQueryClient(): QueryClient {
  const client: QueryClient = new QueryClient({
    queryCache: new QueryCache({
      onError: (error) => {
        if (error.status !== 401 || rotating.has(client)) return;
        // 세션은 살아 있다. 끝난 것으로 보면 로그인과 이 오류가 되풀이된다
        if (error.code === 'MFA_REQUIRED') void reloadSession(client);
        else replaceSession(client, endedState(client));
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
