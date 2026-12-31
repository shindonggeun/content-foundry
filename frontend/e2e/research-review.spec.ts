import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const [topicId, claimId, userId, first, second, third, origin] = Array.from({ length: 7 }, () => randomUUID());
const at = '2026-11-01T00:00:00Z';
const html = '<img src="https://tracker.example/x.png" onerror="window.hacked = 1">';

type Saved = { researchRevision: number; sources: object[]; reviews: { evidenceIndex: number; finding: string }[] };
const cite = (sourceVersionId: string, host: string, locator: string, review: object | null = null) => ({
  sourceVersionId, locator, relation: 'SUPPORTS', url: `https://${host}/${'long'.repeat(60)}`, provider: 'HTTP', versionNo: 1, fetchedAt: at, review,
});
const reviewOf = (values: object) => ({ locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: randomUUID(), expiresAt: null, ...values });

/** 서버를 흉내 낸다. 저장하면 다음 회차에 검토가 붙는다. */
async function open(page: Page) {
  const outside: string[] = [];
  const posts: { key: string | undefined; body: Saved }[] = [];
  const state = { no: 1, status: 'UNAVAILABLE', evidence: [
    cite(first, 'annals.example', '세종 25년 12월 30일 기사'), cite(second, `${'very-long-host-'.repeat(4)}.example`, `${html}${'가'.repeat(200)}`),
    cite(third, 'refute.example', '반박하는 위치', reviewOf({ finding: 'REFUTES', originId: origin })),
  ] };
  await page.route('**/*', (route) => {
    const url = new URL(route.request().url());
    if (url.origin === 'http://127.0.0.1:3000') return route.continue();
    outside.push(url.href);
    return route.abort();
  });
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const fail = (status: number, code: string) => route.fulfill({ status, json: { code, message: '설명', details: [], traceId: 'test' } });
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false },
      csrfToken: 'b'.repeat(64), expiresAt: new Date(Date.now() + 3600000).toISOString(),
    } });
    if (path === `/topics/${topicId}/research-reviews` && request.method() === 'POST') {
      const body = request.postDataJSON() as Saved;
      posts.push({ key: request.headers()['idempotency-key'], body });
      if (body.researchRevision !== state.no) return fail(409, 'VERSION_CONFLICT');
      for (const { evidenceIndex, finding } of body.reviews) state.evidence[evidenceIndex]!.review = reviewOf({ finding });
      state.no += 1;
      state.status = 'CONTRADICTED';
      return route.fulfill({ status: 201, json: { topicId, researchRevision: state.no } });
    }
    if (path === `/topics/${topicId}/research`) return route.fulfill({ json: { topicId, latestRevision: state.no, research: {
      researchRevision: state.no, checkedAt: '2026-12-01T00:00:00Z', omittedRefutationCount: 0, omittedRefutations: [],
      claims: [{ claimId, version: 1, statement: '훈민정음은 1443년에 만들어졌다', scope: '조선 전기', type: 'FACT', verificationStatus: state.status, evidence: state.evidence }],
    } } });
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  await page.goto(`/topics/research?id=${topicId}`);
  await expect(page.getByRole('heading', { name: '담은 검토 0건' })).toBeVisible();
  return { state, posts, outside };
}

const slot = (page: Page, no: number) => page.getByRole('group', { name: `주장 1 · 근거 ${no} 검토` });
async function gather(page: Page, no: number, finding: RegExp) {
  const at = slot(page, no);
  await at.getByRole('button', { name: '검토하기' }).click();
  await at.getByRole('radio', { name: finding }).check();
  await at.getByRole('checkbox', { name: /인용 위치/ }).check();
  await at.getByRole('checkbox', { name: /이용 권리/ }).check();
  await expectNoOverflow(page);
  await at.getByRole('button', { name: '검토 담기' }).click();
  await expect(at.getByText('저장 전 검토')).toBeVisible();
  await expect(at).toBeFocused();
}

for (const width of [360, 1280]) {
  test(`${width}px 검토 두 건을 담고 새로고침한 뒤 원천을 골라 저장하고 새 회차를 본다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { posts, outside } = await open(page);
    await gather(page, 1, /^직접 뒷받침/);
    await page.reload();
    await expect(page.getByRole('heading', { name: '담은 검토 1건' })).toBeVisible();
    await gather(page, 2, /^일부만 뒷받침/);
    await slot(page, 2).getByRole('button', { name: '담은 검토 2건 보기' }).click();
    const panel = page.getByRole('region', { name: '담은 검토 2건' });
    await expect(panel.getByRole('heading', { name: '담은 검토 2건' })).toBeFocused();

    await panel.getByRole('button', { name: '담은 검토 저장' }).click();
    await expect(panel.getByText('이 원문의 원천을 고르세요.')).toHaveCount(2);
    const annals = panel.getByRole('radiogroup', { name: /^annals.example/ });
    await annals.getByRole('radio', { name: /따로 된 원자료/ }).check();
    const copy = panel.getByRole('radiogroup', { name: /^very-long-host/ });
    await copy.getByRole('radio', { name: /같은 원자료입니다/ }).check();
    await copy.getByLabel('같은 원자료인 원문').selectOption({ label: 'annals.example 버전 1 · 주장 1 · 근거 1' });
    await expectNoOverflow(page);
    // 누르는 곳은 44px 이상이어야 한다
    for (const control of await panel.locator('button, select, label:has(input)').all()) {
      expect((await control.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    }

    await panel.getByRole('button', { name: '담은 검토 저장' }).click();
    await expect(panel.getByRole('heading', { name: '저장하기 전에 확인하세요' })).toBeFocused();
    await expectNoOverflow(page);
    await panel.getByRole('button', { name: '검토 저장', exact: true }).click();
    await expect(page.getByText('조사 회차 2에 검토를 저장했습니다.')).toBeFocused();
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await expect(page.getByRole('heading', { name: '주장 1 반박됨' })).toBeVisible();
    await expect(page.getByText('검토 결과: 직접 뒷받침')).toBeVisible();
    await expect(page.getByRole('heading', { name: '담은 검토 0건' })).toBeVisible();
    await page.reload();
    await expect(page.getByRole('heading', { name: '담은 검토 0건' })).toBeVisible();

    const checked = { claimId, locatorConfirmed: true, rightsConfirmed: true, expiresAt: null };
    expect(posts).toEqual([{ key: expect.stringMatching(/^[0-9a-f]{32}$/), body: {
      researchRevision: 1,
      sources: [{ sourceVersionId: first, sameOriginAs: null }, { sourceVersionId: second, sameOriginAs: first }],
      reviews: [{ ...checked, evidenceIndex: 0, finding: 'DIRECT' }, { ...checked, evidenceIndex: 1, finding: 'PARTIAL' }],
    } }]);
    expect(await page.evaluate(() => 'hacked' in window)).toBe(false);
    expect(outside).toEqual([]);
  });
}

test('이미 정해진 원천을 그대로 쓰는 반증을 원천 없이 저장한다', async ({ page }) => {
  const { posts } = await open(page);
  await gather(page, 1, /^반증/);
  const panel = page.getByRole('region', { name: /^담은 검토/ });
  await panel.getByRole('radio', { name: /이미 정해진 원천이 있으면 그대로 씁니다/ }).check();
  await expectNoOverflow(page);
  await panel.getByRole('button', { name: '담은 검토 저장' }).click();
  await expect(panel.getByText('annals.example 버전 1: 이미 정해진 원천을 그대로 씀')).toBeVisible();
  await expectNoOverflow(page);
  await panel.getByRole('button', { name: '검토 저장', exact: true }).click();
  await expect(page.getByText('조사 회차 2에 검토를 저장했습니다.')).toBeFocused();
  expect(posts.map(({ body }) => body)).toMatchObject([{ researchRevision: 1, sources: [], reviews: [{ evidenceIndex: 0, finding: 'REFUTES' }] }]);
});

test('저장하는 사이 새 회차가 생기면 잠그고 같은 근거만 옮겨 다시 확인받는다', async ({ page }) => {
  const { state, posts } = await open(page);
  await gather(page, 1, /^직접 뒷받침/);
  await gather(page, 2, /^배경 설명/);
  const panel = page.getByRole('region', { name: /^담은 검토/ });
  for (const answer of await panel.getByRole('radio', { name: /따로 된 원자료/ }).all()) await answer.check();
  await panel.getByRole('button', { name: '담은 검토 저장' }).click();
  state.no = 2;
  state.evidence = [state.evidence[2]!, state.evidence[0]!];
  await panel.getByRole('button', { name: '검토 저장', exact: true }).click();
  await expect(page.getByRole('heading', { name: '그 사이 회차 2번이 생겼습니다' })).toBeInViewport();
  await expect(page.getByRole('button', { name: '담은 검토 저장' })).toHaveCount(0);
  await expectNoOverflow(page);
  await page.getByRole('button', { name: '새 회차에서 다시 확인' }).click();
  await expect(page.getByText('1건은 새 회차에 같은 근거가 없어 옮기지 못했습니다.')).toBeVisible();
  await expect(panel.getByRole('radio', { checked: true })).toHaveCount(0);
  await expectNoOverflow(page);
  await panel.getByRole('radio', { name: /따로 된 원자료/ }).check();
  await panel.getByRole('button', { name: '담은 검토 저장' }).click();
  await panel.getByRole('button', { name: '검토 저장', exact: true }).click();
  await expect(page.getByText('조사 회차 3에 검토를 저장했습니다.')).toBeVisible();
  expect(posts.map(({ body }) => body)).toMatchObject([
    { researchRevision: 1 }, { researchRevision: 2, reviews: [{ evidenceIndex: 1, finding: 'DIRECT' }] },
  ]);
  expect(posts[0]!.key).not.toBe(posts[1]!.key);
});
