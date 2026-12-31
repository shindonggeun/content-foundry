import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const channelId = '3f0c2a10-1111-4222-8333-444455556666';
const account = '/api/v1/provider-connections/chatgpt';
const settings = `/api/v1/channels/${channelId}/production-settings`;
const at = '2026-10-01T03:04:05Z';

async function fakeApi(page: Page) {
  const state = { connected: true, consent: true, readError: false, version: 2 };
  const writes: string[] = [];
  const values = {
    voiceId: 'sample', captionPresetId: 'default', targetDurationSeconds: 45, targetSceneCount: 8,
    productionModePriority: ['IMAGE_CENTRIC'], discoveryTime: '07:30', dailyTopicCount: 1, defaultPublishTime: null,
    defaultVideoTool: 'MUSE', voiceSource: 'APP_SPEECH',
  };
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const send = (json: unknown, status = 200) => route.fulfill({ status, json });
    const fail = (code: string, status: number) => send({ code, message: '시험 오류', traceId: 'test', details: [] }, status);
    if (request.method() !== 'GET') writes.push(`${request.method()} ${path} ${request.headers()['if-match'] ?? '-'}`);
    if (path === '/api/v1/auth/session') return send({
      user: { userId: 'operator', loginId: 'operator', admin: true },
      csrfToken: 'session-canary', expiresAt: new Date(Date.now() + 3600000).toISOString(),
      mfa: { enrolled: true, pending: false, verifiedAt: at },
    });
    if (path === '/api/v1/channels') return send({
      items: [{ channelId, slug: 'sample', name: '첫 채널'.repeat(18), locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at }],
      nextCursor: null,
    });
    if (path === account || path === account + '/scheduled-use-consent') {
      if (request.method() === 'DELETE') {
        state.consent = false;
        if (path === account) state.connected = false;
      }
      return send({
        status: state.connected ? 'CONNECTED' : 'DISCONNECTED', connectedAt: at, lastRefreshedAt: null,
        scheduledUseConsentedAt: state.consent ? at : null, remoteRevocation: state.connected ? null : 'CONFIRMED',
      });
    }
    if (path === settings) {
      if (request.method() === 'PUT') {
        if (state.version === 2) {
          state.version++;
          values.targetDurationSeconds = 60;
          values.dailyTopicCount = 3;
          state.readError = true;
          return fail('VERSION_CONFLICT', 409);
        }
        Object.assign(values, request.postDataJSON());
        state.version++;
      }
      if (state.readError) return fail('CHANNEL_ACCESS_DENIED', 403);
      return send({ channelId, version: state.version, settings: values, usingDefaults: false, voiceSourceChosen: false, updatedAt: at, zoneId: 'Asia/Seoul' });
    }
    return fail('RESOURCE_NOT_FOUND', 404);
  });
  return { state, writes, values };
}

for (const width of [360, 1280]) {
  test.describe(`첫 설정 ${width}px`, () => {
    test.use({ viewport: { width, height: 740 } });

    test('동의 철회와 해제 전에 영향을 확인하고 결과를 반영한다', async ({ page }) => {
      const { writes } = await fakeApi(page);
      await page.goto('/connections');
      const panel = page.getByRole('region', { name: '첫 설정 확인' });
      await expect(panel).toContainText('동의 완료');
      await expect(panel).toContainText('저장한 값 사용 중');
      await expectNoOverflow(page);
      await panel.getByText('동의 관리').click();
      for (const label of ['예약 작업 동의 끄기', 'ChatGPT 연결 해제']) {
        const before = writes.length;
        await page.getByRole('button', { name: label }).click();
        const confirm = page.getByRole('group', { name: label + ' 확인' });
        await expect(confirm).toContainText('예약 자동화가 멈춥니다');
        await expect(confirm).toContainText('붙여넣기');
        await expect(confirm).toContainText('직접 편집');
        await expectNoOverflow(page);
        expect(writes).toHaveLength(before);
        await confirm.getByRole('button', { name: label }).click();
        await expect(panel).toContainText(before ? '로그인 필요' : '미동의');
      }
      expect(writes).toEqual([`DELETE ${account}/scheduled-use-consent -`, `DELETE ${account} -`]);
      const visible = await page.evaluate(() => [document.body.innerText, location.href, JSON.stringify(localStorage), JSON.stringify(sessionStorage)]);
      expect(visible.join(' ')).not.toContain('session-canary');
    });

    test('읽기 오류와 409 후에도 선택하고 저장하기 전에는 새 버전을 덮지 않는다', async ({ page }) => {
      const { state, writes, values } = await fakeApi(page);
      state.readError = true;
      await page.goto('/connections');
      await page.getByRole('button', { name: '설정 다시 읽기' }).waitFor();
      await expect(page.getByText('저장한 값 사용 중')).toHaveCount(0);
      state.readError = false;
      await page.getByRole('button', { name: '설정 다시 읽기' }).click();
      await expect(page.getByText('저장한 값 사용 중')).toBeVisible();
      await page.getByText('제작 설정 열기').click();
      const daily = page.getByLabel('하루 소재 수');
      await daily.fill('2');
      const save = page.getByRole('button', { name: '저장', exact: true });
      await save.click();
      await expect(page.getByText('최신 설정을 읽지 못했습니다.')).toBeVisible();
      await expect(save).toBeDisabled();
      await expect(daily).toHaveValue('2');
      state.readError = false;
      await page.getByRole('button', { name: '최신 설정 다시 읽기' }).click();
      await expect(page.getByRole('region', { name: '저장 충돌' })).toContainText('최신 값: 60');
      await expect(save).toBeDisabled();
      await expectNoOverflow(page);
      await page.getByText('내가 고친 값만 남기기').click();
      await expect(page.getByLabel('목표 길이(초)')).toHaveValue('60');
      expect(writes).toEqual([`PUT ${settings} "2"`]);
      expect(values.dailyTopicCount).toBe(3);
      await save.click();
      await expect(page.getByText('저장했습니다', { exact: true })).toBeVisible();
      expect(writes).toEqual([`PUT ${settings} "2"`, `PUT ${settings} "3"`]);
      expect(values).toMatchObject({ dailyTopicCount: 2, targetDurationSeconds: 60 });
    });
  });
}
