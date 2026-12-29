import { QueryClientProvider } from '@tanstack/react-query';
import { cleanup, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import type { ReactNode } from 'react';
import { afterEach, expect, vi } from 'vitest';
import type { Asset, AudioTrack, AudioTrackRights, Channel, ErrorCode, Session } from '@/api/client';
import { AuthGate } from '@/session/auth-gate';
import { createQueryClient } from '@/session/session';

export const TRACE_ID = '0b9f6c1e-1111-4222-8333-444455556666';

export const session = (user: Partial<Session['user']> = {}): Session => ({
  user: { userId: 'user-1', loginId: 'operator', admin: true, ...user },
  csrfToken: 'csrf-1',
  expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
  mfa: { enrolled: false, pending: false, verifiedAt: null },
});

export const channel = (slug: string): Channel => ({
  channelId: `id-${slug}`,
  slug,
  locale: 'ko-KR',
  zoneId: 'Asia/Seoul',
  createdAt: '2026-10-01T03:04:05.123456Z',
});

export const CHANNEL_ID = '3f0c2a10-1111-4222-8333-444455556666';
export const ASSET_ID = '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70';

export const asset = (values: Partial<Asset> = {}): Asset => ({
  assetId: ASSET_ID,
  channelId: 'id-history',
  kind: 'IMAGE',
  mediaType: 'image/png',
  sizeBytes: 3,
  sha256: 'a'.repeat(64),
  durationMs: null,
  sourceMode: 'MANUAL_IMPORT',
  rightsStatus: 'REVIEW_REQUIRED',
  sourceNote: '직접 그림',
  status: 'READY',
  uploaded: true,
  createdAt: '2026-10-01T03:04:05.123456Z',
  expiresAt: '2026-10-02T03:04:05.123456Z',
  readyAt: '2026-10-01T03:05:05.123456Z',
  uploadUrl: null,
  contentUrl: `/api/v1/assets/${ASSET_ID}/content`,
  ...values,
});

export const TRACK_ID = '1c2d3e4f-2222-4333-8444-555566667777';
export const EVIDENCE_ID = '9a8b7c6d-3333-4444-8555-666677778888';

export const audioTrack = (values: Partial<AudioTrack> = {}): AudioTrack => ({
  trackId: TRACK_ID,
  channelId: CHANNEL_ID,
  assetId: ASSET_ID,
  kind: 'MUSIC',
  title: '잔잔한 피아노',
  mood: 'calm',
  bpm: null,
  loudnessLufs: -14,
  effectPurpose: null,
  durationMs: 61_500,
  rightsStatus: 'REVIEW_REQUIRED',
  rights: null,
  createdAt: '2026-10-01T03:04:05.123456Z',
  ...values,
});

export const rights = (values: Partial<AudioTrackRights> = {}): AudioTrackRights => ({
  decision: 'CLEARED',
  licenseName: 'CC BY 4.0',
  source: 'https://music.example/piano',
  attributionText: null,
  evidenceAssetId: EVIDENCE_ID,
  expiresAt: null,
  note: null,
  confirmedBy: 'user-1',
  confirmedAt: '2026-10-02T03:04:05.123456Z',
  expired: false,
  ...values,
});

export const reply = (status: number, body?: unknown) =>
  new Response(body === undefined ? null : JSON.stringify(body), { status });

export const failure = (status: number, code: ErrorCode, details: { path: string; reason: string }[] = []) =>
  reply(status, { code, message: `${code} 설명`, traceId: TRACE_ID, details });

export const page = (slugs: string[], nextCursor: string | null = null) =>
  reply(200, { items: slugs.map(channel), nextCursor });

type Handler = (init: RequestInit) => Response | Promise<Response>;

/** `GET /api/v1/channels` 처럼 적은 요청에만 답한다. 테스트 중에 routes 를 바꿔 다음 응답을 정한다. */
export function stubApi(routes: Record<string, Handler>) {
  const calls: { route: string; init: RequestInit }[] = [];
  vi.stubGlobal('fetch', async (path: string, init: RequestInit) => {
    const route = `${init.method ?? 'GET'} ${path}`;
    calls.push({ route, init });
    const handler = routes[route];
    if (!handler) throw new TypeError(`준비하지 않은 요청: ${route}`);
    return handler(init);
  });
  return { routes, callsTo: (route: string) => calls.filter((call) => call.route === route) };
}

export const networkError = (): Promise<Response> => Promise.reject(new TypeError('Failed to fetch'));

export function renderApp(children: ReactNode) {
  const client = createQueryClient();
  render(
    <QueryClientProvider client={client}>
      <AuthGate>{children}</AuthGate>
    </QueryClientProvider>,
  );
  return { client, user: userEvent.setup() };
}

export const loginScreen = () => screen.findByRole('heading', { name: /로그인/ });

afterEach(() => {
  cleanup();
  vi.unstubAllGlobals();
  // 어떤 화면도 토큰이나 응답을 브라우저 저장소에 남기지 않는다
  expect([localStorage.length, sessionStorage.length]).toEqual([0, 0]);
});
