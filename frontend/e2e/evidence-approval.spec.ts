import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const [topicId, userId, origin, ...claimIds] = Array.from({ length: 26 }, () => randomUUID());
const at = '2026-11-01T00:00:00Z';
const hashOf = (no: number) => `${no}`.repeat(64);
const long = 'very-long-word'.repeat(20);

type Decision = { approvalId: string; researchRevision: number; decision: 'APPROVE' | 'REJECT'; decidedAt: string };

/** 판정과 저장을 서버처럼 한다. replaced 는 저장한 뒤 원문이 바뀐 주장의 번호다. 검증 상태에는 드러나지 않는다. */
async function open(page: Page) {
  const server = { no: 1, replaced: [] as number[], last: null as Decision | null, omitted: 0, lost: false };
  const sent: { key: string | undefined; body: Record<string, unknown> }[] = [];
  const problems = () => server.replaced.map((index) => ({ path: `/claims/${index}`, reason: '근거로 확인되지 않은 사실 주장입니다(STALE)' }));
  const effective = () => (server.last?.decision === 'APPROVE' && server.last.researchRevision === server.no && server.replaced.length === 0 ? server.last.approvalId : null);

  // 가짜 세션이라 하나라도 실제 API 로 가면 401 을 받아 로그인 화면으로 바뀐다
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const path = new URL(request.url()).pathname.slice('/api/v1'.length);
    const fail = (status: number, code: string, details: object[] = []) => route.fulfill({ status, json: { code, message: '처리할 수 없습니다', details, traceId: 'test' } });
    if (path === '/auth/session') return route.fulfill({ json: {
      user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false, verifiedAt: null },
      csrfToken: 'b'.repeat(64), expiresAt: '2099-01-01T00:00:00Z',
    } });
    if (path === `/topics/${topicId}/research`) return route.fulfill({ json: { topicId, latestRevision: server.no, lastDecision: server.last, research: {
      researchRevision: server.no, checkedAt: new Date().toISOString(), evidenceSubjectHash: hashOf(server.no),
      approvalProblems: problems(), effectiveApprovalId: effective(), omittedRefutationCount: server.omitted,
      omittedRefutations: Array.from({ length: server.omitted }, (_, no) => (
        { researchRevision: 1, claimId: claimIds[no], version: 1, statement: `빠진 주장 ${no + 1} ${long}`, scope: '범위', refutingEvidenceCount: 1, confirmed: false })),
      claims: claimIds.slice(0, 22).map((claimId, no) => ({
        claimId, version: 1, statement: `훈민정음은 1443년에 만들어졌다 ${no + 1}`, scope: '조선 전기', type: 'FACT', verificationStatus: 'SUPPORTED',
        evidence: [{ sourceVersionId: origin, locator: '세종 25년 12월 30일 기사', relation: 'SUPPORTS', url: `https://annals.example/${no}`, provider: 'HTTP', versionNo: 1, fetchedAt: at,
          review: { finding: 'AUTHORITATIVE', locatorConfirmed: true, rightsConfirmed: true, superseded: false, originId: origin, expiresAt: null } }],
      })),
    } } });
    if (path === `/topics/${topicId}/evidence-approvals` && request.method() === 'POST') {
      const body = request.postDataJSON();
      sent.push({ key: request.headers()['idempotency-key'], body });
      if (body.subjectVersion !== server.no || body.subjectHash !== hashOf(server.no)) return fail(409, 'APPROVAL_STALE');
      if (body.decision === 'APPROVE' && problems().length > 0) return fail(422, 'UNPROCESSABLE_REQUEST', problems());
      if (body.decision === 'APPROVE' && body.lastDecisionId !== (server.last?.approvalId ?? null)) return fail(409, 'APPROVAL_STALE');
      server.last = { approvalId: randomUUID(), researchRevision: server.no, decision: body.decision, decidedAt: new Date().toISOString() };
      return server.lost ? route.abort() : route.fulfill({ status: 201, json: {
        approvalId: server.last.approvalId, subjectId: topicId, subjectVersion: server.no, subjectHash: body.subjectHash, decision: body.decision, decidedAt: server.last.decidedAt } });
    }
    return fail(404, 'RESOURCE_NOT_FOUND');
  });
  return { server, sent };
}

const area = (page: Page) => page.getByRole('region', { name: '근거 승인' });
const tall = async (page: Page) => {
  for (const control of await area(page).locator('button, a, summary, textarea, label:has(input)').all()) {
    if (await control.isVisible()) expect((await control.boundingBox())!.height).toBeGreaterThanOrEqual(44);
  }
};

for (const width of [360, 1280]) {
  test(`막는 이유의 주장을 고친 뒤 승인하고 다시 거둔다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    server.replaced = [0, 1, 2, 3, 4, 21];
    await page.goto(`/topics/research?id=${topicId}`);
    const region = area(page);
    const approve = region.getByRole('button', { name: '근거 승인', exact: true });
    await expect(region).toContainText('지금은 승인할 수 없습니다. 이유 6개');
    await expect(region).toContainText('검토를 저장한 뒤 원문이 바뀐 것은 검증 상태에 드러나지 않습니다');
    await expect(approve).toHaveCount(0);
    await expect(region.getByRole('button', { name: '근거 반려' })).toBeVisible();
    await region.getByText('이유 1개 더 보기').click();
    await tall(page);
    await expectNoOverflow(page);
    await region.getByRole('button', { name: '주장 22' }).click();
    await expect(page.getByRole('heading', { name: '주장 22 뒷받침됨' })).toBeFocused();
    await expect(page.getByRole('heading', { name: '주장 22 뒷받침됨' })).toBeInViewport();

    // 원문을 다시 읽어 저장한 다음 회차다
    Object.assign(server, { no: 2, replaced: [], omitted: 1 });
    await page.getByRole('button', { name: '상태 다시 확인' }).click();
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await approve.click();
    const confirmation = region.getByRole('group', { name: '근거 승인 확인' });
    await expect(confirmation).toBeFocused();
    await expect(confirmation).toContainText('조사 회차 2번의 주장 22개와 근거 22건, 저장된 검토, 빠진 반박 1개를 함께 승인합니다');
    await expect(approve).toBeDisabled();
    await confirmation.getByRole('button', { name: '빠진 반박 1개 보기' }).click();
    await expect(page.getByRole('heading', { name: '반박이 풀리지 않은 채 빠진 주장 1개' })).toBeFocused();
    await confirmation.getByRole('checkbox', { name: /빠진 주장 1개를 읽었습니다/ }).check();
    await region.getByLabel('승인 메모 (선택)').fill(`표를 확인했다 ${long}`);
    await tall(page);
    await expectNoOverflow(page);
    await approve.click();
    await expect(region.getByRole('status')).toHaveText('조사 회차 2번의 근거를 승인했습니다.');
    await expect(region).toContainText('조사 회차 2번의 근거 승인이 지금 유효합니다.');
    await expect(approve).toHaveCount(0);
    await expect(region).toBeFocused();
    await expectNoOverflow(page);

    const approvalId = server.last!.approvalId;
    const withdraw = region.getByRole('button', { name: '근거 승인 거두기' });
    await withdraw.click();
    await expect(region.getByRole('group', { name: '근거 승인 거두기 확인' })).toContainText('지금 유효한 승인이 무효가 됩니다');
    await tall(page);
    await expectNoOverflow(page);
    // 저장은 됐지만 응답을 잃었다
    server.lost = true;
    await withdraw.click();
    await expect(region.getByRole('status')).toContainText('같은 결정(회차 2번 반려)이 저장돼 있습니다. 보낸 결정인지');
    await expect(region).toContainText('조사 회차 2번의 근거를 반려했습니다.');
    await expect(region).toBeFocused();
    await expectNoOverflow(page);
    expect(sent.map(({ body }) => body)).toEqual([
      { decision: 'APPROVE', subjectVersion: 2, subjectHash: hashOf(2), lastDecisionId: null, notes: `표를 확인했다 ${long}` },
      { decision: 'REJECT', subjectVersion: 2, subjectHash: hashOf(2), lastDecisionId: approvalId },
    ]);
    expect(new Set(sent.map(({ key }) => key)).size).toBe(2);
  });

  test(`담은 검토가 있거나 그사이 새 회차가 생기면 승인하지 않는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 740 });
    const { server, sent } = await open(page);
    await page.goto(`/topics/research?id=${topicId}`);
    const region = area(page);
    const approve = region.getByRole('button', { name: '근거 승인', exact: true });
    await expect(approve).toBeVisible();
    const slot = page.getByRole('group', { name: '주장 1 · 근거 1 검토' });
    await slot.getByRole('button', { name: '다시 검토' }).click();
    await expect(region).toContainText('담지 않고 쓰던 검토 1건을 담거나 취소하세요');
    await slot.getByRole('radio', { name: /^일부만/ }).check();
    await slot.getByRole('button', { name: '검토 담기' }).click();
    await expect(region).toContainText('담은 검토 1건을 저장하거나 비우세요');
    await expect(approve).toHaveCount(0);
    await tall(page);
    await expectNoOverflow(page);
    await slot.getByRole('button', { name: '빼기' }).click();

    await approve.click();
    server.no = 2;
    await approve.click();
    await expect(region.getByRole('status')).toContainText('확인하는 사이 상태가 바뀌어 결정을 보내지 않았습니다');
    await expect(page.getByRole('heading', { name: '조사 회차 2 최근' })).toBeVisible();
    await expect(region).toBeFocused();
    await expect(region.getByRole('group')).toHaveCount(0);
    await expectNoOverflow(page);
    expect(sent).toHaveLength(0);
  });
}
