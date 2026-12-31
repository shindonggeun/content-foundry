import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const html = '<script>window.hacked = 1</script><img src="https://tracker.example/x.png" onerror="window.hacked = 1">';
const at = '2026-11-01T00:00:00Z';
const [topicId, contentId, channelId, originId] = [randomUUID(), randomUUID(), randomUUID(), randomUUID()];

const review = (values = {}) => ({
  finding: 'DIRECT', locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: randomUUID(), expiresAt: null, ...values,
});
const evidence = (values = {}) => ({
  sourceVersionId: randomUUID(), locator: '둘째 문단', relation: 'SUPPORTS', url: `https://source.example/${'long'.repeat(60)}`,
  provider: 'HTTP', versionNo: 1, fetchedAt: at, review: review(), ...values,
});
const claim = (statement: string, verificationStatus: string, items: object[]) => ({
  claimId: randomUUID(), version: 1, statement, scope: '조선 전기', type: 'FACT', verificationStatus, evidence: items,
});

const second = {
  researchRevision: 2, checkedAt: '2026-12-01T00:00:00Z',
  claims: [
    claim('훈민정음은 1443년에 만들어졌다', 'SUPPORTED', [evidence(), evidence({ url: 'http://archive.example/1' })]),
    claim(`빈칸없는주장${'가'.repeat(300)}`, 'STALE', [
      evidence({ review: review({ superseded: true }) }), evidence({ review: review({ expiresAt: '2026-11-30T00:00:00Z' }) }),
    ]),
    claim('근거가 모자란 주장', 'INSUFFICIENT', []),
    claim('재인용뿐인 주장', 'INSUFFICIENT', [
      evidence({ review: review({ originId }) }), evidence({ url: 'https://copy.example/', review: review({ originId }) }),
    ]),
    ...Array.from({ length: 19 }, (_, i) => claim(`이어지는 주장 ${i + 5}`, 'UNAVAILABLE', [evidence({ review: null })])),
    claim(`반박된 주장 ${html}`, 'CONTRADICTED', [
      evidence({ locator: '지지하는 위치' }),
      evidence({ locator: `반박하는 위치\n${html}\n${'x'.repeat(400)}`, url: 'https://refute.example/a?key=1', review: review({ finding: 'REFUTES' }) }),
      evidence({ locator: '위험한 주소', url: 'javascript:window.hacked=1', review: null }),
      evidence({ locator: '시험 위치', provider: 'FAKE', review: null }),
    ]),
  ],
  omittedRefutationCount: 1,
  omittedRefutations: [{
    researchRevision: 1, claimId: randomUUID(), version: 1, statement: `앞 회차에만 있던 주장 ${html}`, scope: '전체', refutingEvidenceCount: 1, confirmed: true,
  }],
};
const first = {
  researchRevision: 1, checkedAt: '2026-12-01T00:00:00Z', omittedRefutationCount: 0, omittedRefutations: [],
  claims: [claim('첫 회차의 주장', 'CONTRADICTED', [evidence({ relation: 'REFUTES', review: review({ finding: 'REFUTES' }) })])],
};

async function open(page: Page) {
  const outside: string[] = [];
  // 나중에 등록한 규칙이 먼저 걸린다. 화면과 API 말고는 아무 데도 보내지 않는다
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin === 'http://127.0.0.1:3000') return route.continue();
    outside.push(url.href);
    return route.abort();
  });
  await page.route('**/api/v1/**', route => {
    const url = new URL(route.request().url());
    const path = url.pathname.slice('/api/v1'.length);
    expect(route.request().method()).toBe('GET');
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId: randomUUID(), loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false },
      csrfToken: 'b'.repeat(64), expiresAt: new Date(Date.now() + 3600000).toISOString(),
    } });
    if (path === '/channels') return route.fulfill({ json: { items: [{ channelId, slug: 'history' }], nextCursor: null } });
    if (path === `/contents/${contentId}`) return route.fulfill({ json: {
      contentId, channelId, topic: { topicId, title: '한글의 역사' }, currentRevision: null, createdAt: at, updatedAt: at, version: 1, state: 'DRAFT',
    } });
    if (path.endsWith('/events')) return route.fulfill({ contentType: 'text/event-stream', body: 'retry: 10000\n\n' });
    if (path === `/topics/${topicId}/research`) {
      const asked = url.searchParams.get('researchRevision');
      return route.fulfill({ json: { topicId, latestRevision: 2, research: asked === '1' ? first : second } });
    }
    return route.fulfill({ status: 404, json: { code: 'RESOURCE_NOT_FOUND', message: '없음', details: [], traceId: 'test' } });
  });
  await page.goto(`/contents/view?id=${contentId}`);
  return outside;
}

for (const width of [360, 1280]) {
  test(`${width}px 콘텐츠에서 근거로 들어가 반박과 빠진 반박을 확인하고 회차를 오간다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const outside = await open(page);
    await page.getByRole('link', { name: '근거 확인', exact: true }).click();
    await expect(page).toHaveURL(`/topics/research?id=${topicId}&content=${contentId}`);
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await expect(page.getByText('한글의 역사')).toBeVisible();
    await expect(page.getByRole('heading', { name: '주장 2 오래된 근거' })).toBeVisible();
    await expect(page.getByText('원문이 교체됨')).toBeVisible();
    await expect(page.getByText('기한 지남')).toBeVisible();
    await expect(page.getByText('연결된 근거가 없습니다.')).toBeVisible();
    const omitted = page.getByRole('region', { name: '빠진 반박' });
    await expect(omitted.getByText(html)).toBeVisible();
    await expect(page.getByText('같은 원자료, 하나로 셈')).toHaveCount(2);
    await expectNoOverflow(page);

    await page.getByRole('button', { name: '주장 24', exact: true }).click();
    await expect(page.getByRole('heading', { name: '주장 24 반박됨' })).toBeFocused();
    await expect(page.getByRole('heading', { name: '주장 24 반박됨' })).toBeInViewport();
    const claims = page.getByRole('region', { name: '주장 목록' });
    const refuted = claims.locator('ol > li').filter({ hasText: '반박된 주장' });
    await expect(refuted.locator('ul > li').first()).toContainText('반박하는 위치');
    await expect(refuted.getByText('검토 결과: 반증')).toBeVisible();
    await expect(refuted.getByText('열 수 없는 주소')).toBeVisible();
    await expect(refuted.getByText('시험 자료라 근거가 될 수 없음')).toBeVisible();
    await expect(refuted.getByRole('link')).toHaveText(['refute.example ↗', 'source.example ↗']);
    const source = refuted.getByRole('link', { name: 'refute.example' });
    await expect(source).toHaveAttribute('href', 'https://refute.example/a?key=1');
    await expect(source).toHaveAttribute('target', '_blank');
    await expect(source).toHaveAttribute('rel', 'noopener noreferrer');
    await expect(page.getByRole('main').locator('script, img, iframe')).toHaveCount(0);
    await expectNoOverflow(page);

    await omitted.getByRole('link', { name: '마지막으로 있던 회차 1 보기' }).click();
    await expect(page).toHaveURL(`/topics/research?id=${topicId}&revision=1&content=${contentId}`);
    await expect(page.getByText('최근 회차는 2번입니다.')).toBeVisible();
    await expect(page.getByRole('heading', { name: '조사 회차 1' })).toBeFocused();
    await expect(page.getByText('첫 회차의 주장')).toBeVisible();
    await expect(page.getByText('반박된 주장')).toHaveCount(0);
    await expectNoOverflow(page);
    await page.getByRole('link', { name: '다음 회차 2' }).click();
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await page.goBack();
    await expect(page.getByText('첫 회차의 주장')).toBeVisible();
    await page.goBack();
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await page.getByRole('link', { name: '콘텐츠로 돌아가기' }).click();
    await expect(page).toHaveURL(`/contents/view?id=${contentId}`);

    expect(await page.evaluate(() => 'hacked' in window)).toBe(false);
    expect(outside).toEqual([]);
  });
}
