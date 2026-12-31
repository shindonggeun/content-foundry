import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow, newSlug, openLoggedIn } from './support';

const channelId = randomUUID();
const otherId = randomUUID();
const candidateId = randomUUID();
const conversationId = randomUUID();
const userId = randomUUID();
const createdAt = new Date().toISOString();
const question = '태양이 지면 하늘은 왜 붉어질까?';
const memo = '빛의 산란을 그림으로 설명하기';
const idea = `${question}\n${memo}`;
const signalTitle = '<em>노을을 보며 떠올린 질문</em>';
const path = `/channels/${channelId}`;
const candidates = `${path}/topic-candidates`;
const detail = `/topic-candidates/${candidateId}`;
const maximums = {
  INTEREST: 25, GENERAL_RELEVANCE: 25, EDUCATIONAL_VALUE: 15, VISUAL_POTENTIAL: 15, EVIDENCE_ACCESS: 20,
};

// 메시지 전송을 포함한 모든 API 요청을 가로챈다. 지정하지 않은 요청은 실제 서버로 보내지 않는다.
async function openIdeas(page: Page) {
  const writes: string[] = [];
  const csrfToken = 'a'.repeat(64);
  const channels = [channelId, otherId].map((id, index) => ({
    channelId: id, slug: index === 0 ? 'science' : 'history', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt,
  }));
  const conversation = {
    conversationId, channelId, contentId: null, title: null, createdBy: userId, messageCount: 0, createdAt, lastMessageAt: null,
  };
  const score = {
    version: 'v1', points: 0, knownMaximum: 0,
    components: Object.entries(maximums).map(([item, maximum]) => ({
      item, points: null, maximum, reason: '아직 평가하지 않았습니다',
    })),
  };
  const signal = {
    signalId: randomUUID(), kind: 'IDEA', source: null, title: question, link: null,
    publishedAt: null, ratings: {}, observedAt: createdAt,
  };
  const feed = {
    ...signal, kind: 'RSS', signalId: randomUUID(), source: { sourceId: randomUUID(), name: '과학 소식' },
    title: signalTitle, link: 'https://example.org/science',
  };
  const topicId = randomUUID();
  let status = '';
  const candidate = () => ({
    candidateId, channelId, question, memo, status, score, createdAt, updatedAt: createdAt,
    topicId: status === 'SELECTED' ? topicId : null, selectedAt: status === 'SELECTED' ? createdAt : null,
  });

  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const url = new URL(request.url());
    const resource = url.pathname.slice('/api/v1'.length);
    const reply = (json: unknown, code = 200) => route.fulfill({ status: code, json });
    if (request.method() === 'GET') {
      if (resource === '/auth/session') return reply({
        user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false },
        csrfToken, expiresAt: new Date(Date.now() + 3600000).toISOString(),
      });
      if (resource === '/channels') return reply({ items: channels, nextCursor: null });
      if (resource === candidates || resource === `/channels/${otherId}/topic-candidates`) {
        const filter = url.searchParams.get('status');
        const matches = resource === candidates && status && (!filter || filter === status);
        return reply({ items: matches ? [candidate()] : [], nextCursor: null });
      }
      if (resource === detail) return reply({ candidate: candidate(), signals: [signal, feed] });
      if (resource === `/conversations/${conversationId}`) return reply({ conversation, messages: [], nextCursor: null });
      if (resource === path + '/discovery-runs') return reply({ items: [{
        jobId: randomUUID(), status: 'SUCCEEDED', createdAt, runDate: '2026-12-29', pickOutcome: 'NO_CANDIDATE',
        waitingCount: 0, sources: [
          { sourceId: randomUUID(), name: '과학 소식', errorCode: null, itemCount: 0, finishedAt: createdAt },
          { sourceId: randomUUID(), name: '<b>별 소식</b>', errorCode: 'RSS_TIMEOUT', itemCount: null, finishedAt: createdAt },
        ],
      }] });
      if (/\/(topic-sources|discovery-runs)$/.test(resource)) return reply({ items: [] });
      return route.abort();
    }

    writes.push(resource);
    expect(request.method()).toBe('POST');
    expect(request.headers()['x-csrf-token']).toBe(csrfToken);
    expect(request.headers()['idempotency-key']).toBeTruthy();
    if (resource === candidates) {
      expect(request.postDataJSON()).toMatchObject({ kind: 'IDEA', question, memo });
      status = 'OPEN';
      return reply({ merged: false, candidate: candidate() }, 201);
    }
    if (resource === detail + '/hold' || resource === detail + '/select') {
      status = resource.endsWith('/hold') ? 'HOLD' : 'SELECTED';
      return reply(candidate());
    }
    if (resource === path + '/conversations') {
      expect(request.postDataJSON()).toEqual({ contentId: null });
      return reply(conversation, 201);
    }
    return route.abort();
  });

  await page.goto(`/ideas?id=${channelId}`);
  await expect(page.getByRole('combobox', { name: '채널', exact: true })).toHaveValue(channelId);
  await page.getByLabel('아이디어 메모').fill(idea);
  await expectNoOverflow(page);
  return writes;
}

for (const width of [360, 1280]) {
  test.describe(`아이디어 ${width}px`, () => {
    test.use({ viewport: { width, height: 800 } });

    test('공용 메뉴에서 아이디어 노트를 열고 현재 위치를 표시한다', async ({ page }) => {
      await openLoggedIn(page);
      const menu = page.getByRole('navigation');
      const ideas = menu.getByRole('link', { name: '아이디어', exact: true });
      const current = menu.locator('a[aria-current="page"]');
      await expect(current).toHaveText('채널');
      await expect(ideas).toBeInViewport();
      await expectNoOverflow(page);
      await ideas.click();
      await expect(page).toHaveURL('/ideas');
      await expect(page.getByRole('heading', { name: '아이디어 노트', level: 1 })).toBeVisible();
      await expect(current).toHaveText('아이디어');
      await expectNoOverflow(page);
    });

    test('수집 완료에서도 출처별 실패와 0건을 구분하고 채널 전환 시 결과를 비운다', async ({ page }) => {
      const writes = await openIdeas(page);
      await page.getByText('최근 수집', { exact: true }).click();
      await expect(page.getByText('확인 대기 0건')).toBeVisible();
      await expect(page.getByText('과학 소식 · 0건 읽음')).toBeVisible();
      await expect(page.getByText('<b>별 소식</b>')).toContainText('읽기 실패 (RSS_TIMEOUT)');
      await expectNoOverflow(page);
      await page.getByLabel('채널', { exact: true }).selectOption(otherId);
      await page.getByText('최근 수집', { exact: true }).click();
      await expect(page.getByText('최근 수집 기록이 없습니다.')).toBeVisible();
      await expect(page.getByText(/RSS_TIMEOUT/)).toHaveCount(0);
      expect(writes).toEqual([]);
    });

    test('메모 저장 후 출처와 미확인 점수를 보고 보류했다가 선택한다', async ({ page }) => {
      const writes = await openIdeas(page);
      await page.getByRole('button', { name: '후보로 저장' }).click();
      const main = page.getByRole('main');
      await expect(main).toContainText(signalTitle);
      await expect(main).toContainText('RSS 과학 소식');
      await expect(main).toContainText('같은 후보에 묶인 기록 2건');
      await expect(main).toContainText('점수 미확인');
      await expect(main.getByText('미확인', { exact: true })).toHaveCount(5);
      await expect(main).toContainText('아직 평가하지 않았습니다');
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '보류', exact: true }).click();
      await expect(main.getByText('보류 중', { exact: true }).filter({ visible: true }).first()).toBeVisible();
      await page.getByRole('button', { name: '선택', exact: true }).click();
      await expect(main.getByText('선택됨', { exact: true }).filter({ visible: true }).first()).toBeVisible();
      await expect.poll(() => writes).toEqual([candidates, detail + '/hold', detail + '/select']);
      await page.getByLabel('아이디어 메모').fill('이 채널에만 남아야 할 메모');
      await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(otherId);
      await expect(main).not.toContainText(question);
      await expect(main).not.toContainText(signalTitle);
      await expect(page.getByLabel('아이디어 메모')).toHaveValue('');
      await expectNoOverflow(page);
    });

    test('새 대화에 메모를 초안으로만 옮기고 메시지를 보내지 않는다', async ({ page }) => {
      const writes = await openIdeas(page);
      await page.getByRole('button', { name: 'GPT 초안 열기' }).click();
      await expect(page).toHaveURL(`/conversations/view?id=${conversationId}`);
      await expect(page.getByRole('textbox', { name: '메시지', exact: true })).toHaveValue(idea);
      await expectNoOverflow(page);
      expect(writes).toEqual([path + '/conversations']);
    });
  });
}

for (const width of [360, 1280]) {
  test(`채널별 저장·중복·선택 결과가 새로고침 뒤에도 남는다 (${width}px)`, async ({ page }) => {
    await openNewChannel(page, width);
    const note = page.getByLabel('아이디어 메모');
    const submit = page.getByRole('button', { name: '후보로 저장' });
    await note.fill(idea);
    await submit.click();
    const review = page.getByRole('region', { name: '후보 상세' });
    await expect(review).toContainText(memo);
    await expect(review).toContainText('점수 미확인');
    await note.fill(question + '\n새 설명');
    await submit.click();
    await expect(page.getByText(/새 설명은 저장되지 않았습니다/)).toBeVisible();
    await expect(note).toHaveValue(question + '\n새 설명');
    await expect(review).toContainText('같은 후보에 묶인 기록 2건');
    await review.getByRole('button', { name: '선택', exact: true }).click();
    await expect(review).toContainText('선택됨');
    await expectNoOverflow(page);
    await page.reload();
    await page.getByRole('combobox', { name: '후보 상태' }).selectOption('SELECTED');
    await expect(page.getByRole('button', { name: new RegExp(question.slice(0, -1)) })).toHaveCount(1);
    await expectNoOverflow(page);
  });

  test(`RSS 등록·보관과 CSV 중복 가져오기 (${width}px)`, async ({ page }) => {
    await openNewChannel(page, width);
    await page.getByText('RSS 출처', { exact: true }).click();
    await page.getByLabel('출처 이름').fill('과학 뉴스');
    const url = 'https://example.org/' + 'feed'.repeat(30);
    await page.getByLabel('피드 주소').fill(url);
    await page.getByText('출처 등록', { exact: true }).click();
    await expect(page.getByText(url)).toBeVisible();
    await expectNoOverflow(page);
    page.once('dialog', dialog => dialog.accept());
    await page.getByText('출처 보관', { exact: true }).click();
    await expect(page.getByText('등록한 출처가 없습니다.')).toBeVisible();
    await page.getByText('CSV 가져오기', { exact: true }).click();
    await page.getByLabel('후보 상태').selectOption('SELECTED');
    await page.getByLabel('CSV 파일').setInputFiles({
      name: 'ideas.csv', mimeType: 'text/csv', buffer: Buffer.from('question,memo,link\n별의 색,,\n별의 색,,'),
    });
    await page.getByText('후보 가져오기', { exact: true }).click();
    await expect(page.getByText('새 후보 1건 · 기존 후보에 묶음 1건')).toBeVisible();
    await expect(page.getByRole('button', { name: /별의 색/ })).toHaveCount(1);
    await expectNoOverflow(page);
  });
}

async function openNewChannel(page: Page, width: number) {
  await page.setViewportSize({ width, height: 800 });
  await openLoggedIn(page);
  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const response = await page.request.post('/api/v1/channels', {
    headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() },
    data: { slug: newSlug(), name: '별 관찰', locale: 'ko-KR', zoneId: 'Asia/Seoul' },
  });
  expect(response.status()).toBe(201);
  const { channelId } = await response.json();
  await page.goto('/ideas');
  await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(channelId);
}
