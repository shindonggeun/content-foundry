import { expect, test, type Page } from '@playwright/test';
import type { AccountBudget, OpenRequest, QuotaPool } from '../src/api/budgets';
import { expectNoOverflow } from './support';

const [accountId, mockId, poolId, creditId, pastId, jobId] =
  ['a', 'b', 'c', 'd', 'e', 'f'].map((digit) => `3f0c2a10-1111-4222-8333-44445555666${digit}`);
const HOUR = 3_600_000;
const iso = (ms: number) => new Date(ms).toISOString();
const capture = process.env.QUOTA_SHOTS;

async function fakeApi(page: Page) {
  const start = Date.now();
  const writes: { path: string; headers: Record<string, string>; body: Record<string, unknown> }[] = [];
  const pool = (values: Partial<QuotaPool>): QuotaPool => ({
    id: poolId, poolKind: 'PER_MONTH', unit: 'CHARACTERS', periodKey: 'now', startsAt: iso(start - 200 * HOUR), endsAt: iso(start + 400 * HOUR),
    appLimit: '100000', reservedEstimate: '1200', unknownEstimate: '0', settledActual: '3400.5', available: null, observation: null,
    blockedReason: null, alertedPercent: 0, version: 3, ...values,
  });
  const main = pool({});
  const accounts: AccountBudget[] = [
    {
      id: accountId, provider: 'ELEVENLABS', label: '제작용 음성 계정'.repeat(4), sourceMode: 'OFFICIAL_API', enabled: true,
      cash: [{ currency: 'USD', settled: '1234.5' }], cashUnknownSettlements: 2,
      pools: [
        pool({ id: pastId, startsAt: iso(start - 900 * HOUR), endsAt: main.startsAt, unknownEstimate: '1200' }), main,
        pool({ id: creditId, unit: 'USD', appLimit: '123456789012.123456789', available: '5', blockedReason: 'CASH_CHARGED',
          observation: { providerRemaining: '5', observedAt: iso(start - 2 * HOUR) } }),
      ],
    },
    { id: mockId, provider: 'MOCK', label: '모의', sourceMode: 'MOCK', enabled: false, cash: [], cashUnknownSettlements: 0,
      pools: [pool({ id: mockId, unit: 'IMAGES', available: '20', settledActual: '0' })] },
  ];
  const open: OpenRequest = {
    id: jobId, requestKey: 'job:' + 'k'.repeat(90), jobId, accountId, provider: 'ELEVENLABS', sourceMode: 'OFFICIAL_API', model: 'voice-v3',
    capability: 'SPEECH', unit: 'CHARACTERS', estimatedMax: '1200', state: 'UNKNOWN', accepted: true, createdAt: iso(start - 300 * HOUR),
  };
  await page.route('**/api/v1/**', async (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    const send = (json: unknown, status = 200) => route.fulfill({ status, json });
    if (path === '/api/v1/auth/session') return send({
      user: { userId: 'operator', loginId: 'operator', admin: true },
      csrfToken: 'session-canary', expiresAt: iso(Date.now() + HOUR), mfa: { enrolled: true, pending: false, verifiedAt: iso(start) },
    });
    if (request.method() !== 'GET') writes.push({ path, headers: request.headers(), body: request.postDataJSON() });
    if (path === '/api/v1/budgets') return send({ asOf: iso(Date.now()), accounts, unresolvedRequests: [open], unresolvedRequestsTruncated: true });
    if (path === '/api/v1/provider-accounts') return send({ items: accounts.map(({ id, provider, label, sourceMode, enabled }) => ({
      id, provider, label, sourceMode, enabled, prices: id === mockId ? [] : [{
        model: 'voice-v3', capability: 'SPEECH', unit: 'CHARACTERS', cashFree: true, pricePerUnit: null, currency: null,
        effectiveAt: iso(start - 900 * HOUR), checkedAt: iso(start - 48 * HOUR), sourceUrl: 'https://provider.example/pricing/' + 'long'.repeat(40),
      }],
    })) });
    if (path === `/api/v1/provider-accounts/${accountId}/quota-observations`) {
      const { providerRemaining, observedAt } = request.postDataJSON();
      Object.assign(main, { observation: { providerRemaining, observedAt }, available: providerRemaining });
      return send({ id: jobId, poolId, providerRemaining, observedAt, available: providerRemaining }, 201);
    }
    if (path === `/api/v1/quota-pools/${poolId}/policy`) {
      const { appLimit, blocked } = request.postDataJSON();
      Object.assign(main, { appLimit, blockedReason: blocked ? 'MANUAL' : null, version: main.version + 1, available: '45399.5' });
      return send(main);
    }
    return send({ code: 'RESOURCE_NOT_FOUND', message: '시험 오류', traceId: 'test', details: [] }, 404);
  });
  return writes;
}

for (const width of [360, 1280]) {
  test.describe(`한도 ${width}px`, () => {
    test.use({ viewport: { width, height: 800 }, timezoneId: 'Asia/Seoul' });
    const shot = (page: Page, name: string) => capture && page.screenshot({ path: `${capture}/${width}-${name}.png`, fullPage: true });

    test('조회하고, 남은 양을 적고, 상한 변경을 확인한 뒤 새로고침해도 남는다', async ({ page }) => {
      const writes = await fakeApi(page);
      await page.goto('/quotas');
      const card = page.getByRole('article', { name: '한 달 한도 · 글자', exact: true });
      await expect(card).toContainText('알 수 없음 · 확인한 값 없음');
      await expect(page.getByRole('article', { name: /지난 기간/ }).getByRole('button')).toHaveCount(0);
      await expect(page.getByRole('article', { name: '한 달 한도 · USD' })).toContainText('지금은 쓸 수 없음 · 막힌 한도');
      await page.getByText('가격 1개').click();
      await expectNoOverflow(page);
      await shot(page, '1-view');

      await card.getByRole('button', { name: '남은 양 적기' }).click();
      await expect(page.getByRole('heading', { name: '공급사 화면에서 본 남은 양' })).toBeFocused();
      const seenAt = card.getByLabel('확인한 시각');
      await expect(seenAt).toHaveValue('');
      await card.getByLabel(/^남은 양 \(/).fill('70000.50');
      await seenAt.fill('2099-01-01T00:00:00');
      await card.getByRole('button', { name: '적기', exact: true }).click();
      await expect(card).toContainText('아직 오지 않은 시각입니다.');
      expect(writes).toEqual([]);
      await expectNoOverflow(page);
      await shot(page, '2-observation');
      await card.getByRole('button', { name: '지금 시각 넣기' }).click();
      const filled = Date.parse(await seenAt.inputValue() + '+09:00');
      expect(Math.abs(Date.now() - filled)).toBeLessThan(10_000);
      const typed = Date.now() - 90 * 60_000;
      await seenAt.fill(iso(typed + 9 * HOUR).slice(0, 19));
      await card.getByRole('button', { name: '적기', exact: true }).click();
      await expect(card).toContainText('적었습니다. 남은 양 70,000.5 글자');
      await expect(card.getByRole('button', { name: '남은 양 적기' })).toBeFocused();
      expect(writes[0].body).toEqual({ poolId, providerRemaining: '70000.5', observedAt: iso(typed).slice(0, 19) + '.000Z' });
      expect(writes[0].headers['idempotency-key']).toMatch(/^[0-9a-f]{32}$/);

      await card.getByText('상한과 막힘 바꾸기').click();
      await card.getByLabel('새 상한 (글자)').fill('50000');
      await card.getByRole('button', { name: '상한 바꾸기' }).click();
      const confirm = page.getByRole('group', { name: '상한 바꾸기 확인' });
      await expect(confirm).toBeFocused();
      await expect(confirm).toContainText('100,000 글자 → 50,000 글자');
      await expectNoOverflow(page);
      await shot(page, '3-policy');
      expect(writes).toHaveLength(1);
      await confirm.getByRole('button', { name: '상한 바꾸기' }).click();
      await expect(card).toContainText('바꿨습니다. 상한 50,000 글자, 열림');
      expect(writes[1]).toMatchObject({ body: { appLimit: '50000', blocked: false }, headers: { 'if-match': '"3"' } });

      const small = await page.locator('main :is(a, button, input, summary)').evaluateAll((items) =>
        items.filter((item) => item.checkVisibility() && item.getBoundingClientRect().height < 44).map((item) => item.textContent));
      expect(small).toEqual([]);

      const usd = page.getByRole('article', { name: '한 달 한도 · USD' });
      await usd.getByText('상한과 막힘 바꾸기').click();
      await usd.getByRole('button', { name: '막은 한도 풀기' }).click();
      await expect(usd).toContainText('원인을 먼저 확인하세요');
      await expectNoOverflow(page);
      await shot(page, '4-unblock');

      await page.reload();
      await expect(card).toContainText('70,000.5 글자');
      await expect(card).toContainText('50,000 글자');
      await expectNoOverflow(page);
      expect(writes).toHaveLength(2);
      const kept = await page.evaluate(() => [document.body.innerText, JSON.stringify(localStorage), JSON.stringify(sessionStorage)]);
      expect(kept.join(' ')).not.toContain('session-canary');
    });
  });
}
