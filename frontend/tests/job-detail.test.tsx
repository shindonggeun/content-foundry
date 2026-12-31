import { screen } from '@testing-library/react';
import { expect, it, vi } from 'vitest';
import type { Job } from '@/api/jobs';
import { JobDetail } from '@/components/job-detail';
import { CHANNEL_ID, renderApp, reply, session, stubApi } from './helpers';

const JOB_ID = '00000000-0000-4000-8000-000000000001';
vi.mock('next/navigation', () => ({
  usePathname: () => '/jobs/view', useRouter: () => ({ push: () => {} }), useSearchParams: () => new URLSearchParams({ id: JOB_ID }),
}));

const AT = '2026-12-31T00:00:00Z';
const waiting = (lastErrorCode: string): Job => ({
  jobId: JOB_ID, channelId: CHANNEL_ID, subjectType: 'CHANNEL', topicId: null, contentId: null, revisionId: null, type: 'DISCOVERY_RUN',
  status: 'RETRY_WAIT', attempts: [], dispatchGeneration: 1, lastErrorCode, nextRunAt: AT, createdAt: AT, updatedAt: AT,
  actions: { retry: { allowed: false, reasonCode: 'JOB_STATE_CONFLICT' }, cancel: { allowed: true, reasonCode: null } },
});

it.each([
  ['PRODUCTION_HELD', /정지해 기다리는 작업입니다/, /자동 재시도 예정|오류 ·/],
  // 공급사만 정지했으면 정지 중에도 다시 시도한다
  ['PRODUCTION_PAUSED', /자동 재시도 예정/, /정지해 기다리는/],
])('%s 로 기다리는 작업은 언제 이어지는지 알린다', async (code, shown, hidden) => {
  stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [`GET /api/v1/jobs/${JOB_ID}`]: () => reply(200, waiting(code)),
  });
  renderApp(<JobDetail />);
  await screen.findByText(shown, { exact: false });
  expect(screen.queryByText(hidden)).toBeNull();
});
