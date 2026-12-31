import { expect, test, type Page, type Route } from '@playwright/test';
import { channelNamed, createChannel, expectNoOverflow, logIn, newSlug, notice, openLoggedIn } from './support';

const TITLE = '훈민정음은 왜 백성에게 필요했나';

/** 새 채널의 콘텐츠 목록을 연다. */
async function openContents(page: Page) {
  const slug = newSlug();
  await openLoggedIn(page);
  const channelName = await createChannel(page, slug);
  await page.getByRole('link', { name: `${channelName} 콘텐츠` }).click();
  await expect(page.getByText('콘텐츠가 없습니다', { exact: true })).toBeVisible();
  await expect(page.getByRole('heading', { level: 1 })).toContainText(channelName);
  await expectNoOverflow(page);
  return channelName;
}

/** 첫 요청만 서버에 보내고 응답을 버린다. */
async function loseFirstResponse(page: Page, url: string) {
  let lost = false;
  await page.route(url, async (route: Route) => {
    if (route.request().method() !== 'POST' || lost) return route.continue();
    lost = true;
    expect((await route.fetch()).status()).toBe(201);
    return route.abort();
  });
}

const backToList = (page: Page) => page.getByRole('link', { name: '이 채널의 콘텐츠' }).click();
const items = (page: Page) => page.getByRole('main').getByRole('listitem');

test('주제를 적어 콘텐츠를 만들고 구분에 따라 목록에서 찾는다', async ({ page }) => {
  const channelName = await openContents(page);
  const list = page.url();
  await page.getByRole('link', { name: '콘텐츠 만들기' }).click();
  await page.getByLabel('제목').fill(`${TITLE} ${'x'.repeat(120)}`);
  await page.getByLabel('설명').fill('첫 줄\n둘째 줄');
  await expectNoOverflow(page);
  await page.getByRole('button', { name: '만들기' }).dblclick();

  await expect(page).toHaveURL(/\/contents\/view\?id=/);
  await expect(page.getByRole('heading', { level: 1 })).toContainText(TITLE);
  await expect(page.getByText('아직 대본이 없습니다')).toBeVisible();
  await expect(channelNamed(page, channelName)).toBeVisible();
  await expectNoOverflow(page);
  // 뒤로 가면 폼이 아니라 목록이다
  await page.goBack();
  await expect(page).toHaveURL(list);
  await expect(page.getByText('불러온 콘텐츠 1개', { exact: true })).toBeVisible();
  await expect(items(page)).toHaveCount(1);
  for (const text of ['초안', '대본 없음']) await expect(items(page)).toContainText(text);
  await expectNoOverflow(page);

  await page.getByRole('button', { name: '진행 중' }).click();
  await expect(page.getByRole('heading', { name: '초안' })).toBeVisible();
  await expect(items(page)).toHaveCount(1);
  await page.getByRole('button', { name: '확인할 것' }).click();
  await expect(page.getByText('이 구분의 콘텐츠가 없습니다')).toBeVisible();
  await expect(items(page)).toHaveCount(0);
  await expectNoOverflow(page);
});

for (const [what, url, lost] of [
  ['주제', '**/api/v1/channels/*/topics', '주제가 등록됐는지 확인하지 못했습니다'],
  ['콘텐츠', '**/api/v1/topics/*/contents', '콘텐츠가 만들어졌는지는 확인하지 못했습니다'],
]) {
  test(`${what}의 응답을 잃어도 다시 보내면 콘텐츠는 하나다`, async ({ page }) => {
    await openContents(page);
    await loseFirstResponse(page, url);
    await page.getByRole('link', { name: '콘텐츠 만들기' }).click();
    await page.getByLabel('제목').fill(TITLE);
    await page.getByRole('button', { name: '만들기' }).click();
    await expect(notice(page)).toContainText(lost);
    await expect(page.getByLabel('제목')).not.toBeEditable();
    await expectNoOverflow(page);

    await page.getByRole('button', { name: '그대로 다시 보내기' }).click();
    await expect(page).toHaveURL(/\/contents\/view\?id=/);
    await backToList(page);
    await expect(page.getByText('불러온 콘텐츠 1개', { exact: true })).toBeVisible();
    await expect(items(page)).toHaveCount(1);
  });
}

for (const width of [360, 1280]) {
  test.describe(`첫 영상 ${width}px`, () => {
    test.use({ viewport: { width, height: 800 } });

    test('채널 등록부터 연결 없이 대본 작업을 시작하고 다시 로그인해 이어간다', async ({ page }) => {
      // 다른 시험이 만든 채널은 첫 등록까지만 숨긴다. 등록부터는 로컬 API를 그대로 쓴다.
      const writes: string[] = [];
      await page.route('**/api/v1/**', async (route) => {
        const request = route.request();
        const path = new URL(request.url()).pathname;
        if (!['GET', 'HEAD'].includes(request.method())) {
          writes.push(path);
          if (!/\/(login|logout|channels|topics|contents|conversations)$/.test(path)) return route.abort();
        }
        return route.continue();
      });
      await page.route('**/api/v1/channels', route => route.fulfill({ json: { items: [], nextCursor: null } }));
      await logIn(page, '/');
      await expect(page.getByText('볼 수 있는 채널이 없습니다')).toBeVisible();
      await expect(page.getByRole('heading', { name: '첫 영상 만들기' })).toBeVisible();
      await expectNoOverflow(page);
      await page.unroute('**/api/v1/channels');
      await page.getByRole('link', { name: '채널 등록' }).click();
      const slug = newSlug();
      const name = `첫 영상 ${slug}`;
      await page.getByLabel('채널 이름').fill(name);
      await page.getByLabel('영문 주소 이름').fill(slug);
      await page.getByRole('button', { name: '등록' }).click();
      await page.getByRole('link', { name: `${name} 주제 입력` }).click();
      await expect(page.getByText(/필수 · 예시/)).toBeVisible();
      await expect(page.getByLabel('제목')).toHaveJSProperty('required', true);
      await page.getByLabel('제목').fill(TITLE);
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '만들기' }).click();
      const next = page.getByRole('link', { name: '대본 작성하기' });
      await expect(next).toBeVisible();
      const detail = page.url();
      const id = new URL(detail).searchParams.get('id');
      await next.click();
      await expect(page.getByRole('heading', { name: TITLE, exact: true })).toBeVisible();
      await expect(page.getByText(/ChatGPT 계정을 연결하지 않아도/)).toBeVisible();
      await expectNoOverflow(page);
      const created = page.waitForRequest(request => request.method() === 'POST' && request.url().endsWith('/conversations'));
      await page.getByRole('button', { name: '대본 작업 시작' }).click();
      expect((await created).postDataJSON()).toEqual({ contentId: id });
      await page.getByLabel('직접 쓴 요청').fill('이 주제로 1분짜리 대본을 써 주세요.');
      await expect(page.getByRole('button', { name: '프롬프트 복사' })).toBeEnabled();
      const answer = page.getByLabel('외부 답변 붙여넣기');
      await answer.fill('아직 저장하지 않은 대본');
      await expectNoOverflow(page);
      // 다른 탭에서 답변을 복사해 돌아오며 상세 조회가 일시적으로 실패한다.
      const contentPath = `**/api/v1/contents/${id}`;
      await page.route(contentPath, route => route.fulfill({
        status: 503, json: { code: 'INTERNAL_ERROR', message: '일시 오류', traceId: 'test', details: [] },
      }));
      await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
      const retry = page.getByRole('button', { name: '콘텐츠 다시 확인' });
      await expect(retry).toBeVisible();
      await expect(answer).toHaveValue('아직 저장하지 않은 대본');
      await page.unroute(contentPath);
      await retry.click();
      await expect(retry).toHaveCount(0);
      await expect(page.getByLabel('직접 쓴 요청')).toHaveValue('이 주제로 1분짜리 대본을 써 주세요.');
      await page.getByRole('button', { name: '로그아웃' }).click();
      await expect(page.getByLabel('로그인 ID')).toBeVisible();
      await logIn(page);
      await page.getByRole('button', { name: `${name} 이어하기` }).click();
      await page.getByRole('link', { name: new RegExp(TITLE) }).click();
      await expect(page).toHaveURL(detail);
      await page.reload();
      await expect(next).toBeVisible();
      await expectNoOverflow(page);
      expect(writes.map(path => path.split('/').pop())).toEqual([
        'login', 'channels', 'topics', 'contents', 'conversations', 'logout', 'login',
      ]);
    });

    test('처리 중, 차단, 수정 필요 상태와 쓰기 권한 부족을 구분한다', async ({ page }) => {
      await openLoggedIn(page);
      const slug = newSlug();
      const channelName = await createChannel(page, slug);
      await page.getByRole('link', { name: `${channelName} 주제 입력` }).click();
      const channel = new URL(page.url()).searchParams.get('channel');
      await page.route('**/channels/*/topics', route => route.fulfill({
        status: 403, json: { code: 'CHANNEL_ACCESS_DENIED', message: '권한 부족', traceId: 'test', details: [] },
      }));
      await page.getByLabel('제목').fill(TITLE);
      await page.getByRole('button', { name: '만들기' }).click();
      await expect(notice(page)).toContainText('채널 관리자에게 편집 권한을 요청하세요');
      await expectNoOverflow(page);
      const id = '7616f878-21c7-4499-a197-df2960aa0f00';
      const path = `**/api/v1/contents/${id}`;
      await page.route(path + '/events', route => route.fulfill({ contentType: 'text/event-stream', body: 'retry: 60000\n\n' }));
      let state = '';
      await page.route(path, route => route.fulfill({ json: {
        contentId: id, channelId: channel, state, topic: { title: TITLE }, currentRevision: null, version: 1,
        createdAt: new Date().toISOString(), updatedAt: new Date().toISOString(),
      } }));
      const jobs = `/channels/jobs?id=${channel}`;
      for (const [value, reason, href] of [
        ['RENDERING', '한 편의 영상으로 합치는 단계', `/contents/first-review?id=${id}#approval`],
        ['BLOCKED', '차단 사유와 오류 코드', jobs],
        ['CORRECTION_REQUIRED', '관리자에게 수정할 부분', jobs],
        ['REVIEW_REQUIRED', '끝까지 보고 승인하거나 반려하세요', `/contents/final-review?id=${id}`],
      ]) {
        state = value;
        await page.goto(`/contents/view?id=${id}`);
        const guide = page.getByRole('region', { name: '영상 제작 안내' });
        await expect(guide).toContainText(reason);
        await expect(guide.getByRole('link')).toHaveAttribute('href', href);
        await expectNoOverflow(page);
      }
    });
  });
}

const reviewContent = '6a56c8ec-6b07-4566-aaf6-c95ba450a421';
const conversationId = 'ea190a2c-0f41-4d92-865b-e5bebe370801';
const messageId = '5daa6512-2e93-4e86-9fad-1c11e36f2611';
const activity = `/api/v1/conversations/${conversationId}/messages/${messageId}/web-activity`;

async function reviewApi(page: Page, scope: number | null | 'direct') {
  const calls: string[] = [];
  const now = '2026-10-01T03:04:05Z';
  const source = scope === 'direct' ? null : { conversationId, messageId, sceneSeq: scope,
    provider: 'CHATGPT', model: 'test', importedFrom: null, template: null };
  const revision = {
    contentId: reviewContent, revisionId: '8c7b6a59-4444-4555-8666-ddddeeeeffff', revisionNo: 3,
    sceneCount: 2, title: '위성과 시간', createdAt: now, source,
    scenes: [1, 2].map(seq => ({
      sceneId: `8c7b6a59-4444-4555-8666-ddddeeeefff${seq}`, seq, durationMs: 5000,
      caption: `신호 ${seq}`, narration: '위성이 신호를 보낸다. 거리를 계산한다.', imagePrompt: null, videoPrompt: null,
    })),
  };
  const channelId = '3f0c2a10-1111-4222-8333-444455556666';
  const state = { status: 200, empty: false };
  const read = { provider: 'HTTP', title: '관측 자료', url: 'https://example.test/article?secret=private-canary',
    reason: null, version: { versionId: 'page-1', versionNo: 2, provider: 'HTTP', truncated: true } };
  await page.route('**/api/v1/**', route => {
    const request = route.request();
    const path = new URL(request.url()).pathname;
    calls.push(request.method() + ' ' + path);
    const send = (json: unknown) => route.fulfill({ json });
    if (path === '/api/v1/auth/session') return send({
      user: { userId: 'viewer', loginId: 'viewer', admin: false }, csrfToken: 'fake',
      expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
    });
    if (path === '/api/v1/channels') return send({ items: [{ channelId, slug: 'test' }], nextCursor: null });
    if (path === `/api/v1/contents/${reviewContent}`) return send({
      contentId: reviewContent, channelId, topic: { title: '위치 측정' }, currentRevision: revision,
      state: 'SCRIPT_READY', version: 5, createdAt: now, updatedAt: now,
    });
    if (path === `/api/v1/contents/${reviewContent}/revisions/3`) return send(revision);
    if (path.endsWith('/events')) return route.fulfill({ status: 204 });
    if (path === activity) {
      if (state.status !== 200) return route.fulfill({ status: state.status, json: {
        code: 'CHANNEL_ACCESS_DENIED', message: '권한 없음', traceId: 'test', details: [],
      } });
      return send({
        searches: [{ results: [{ title: '검색만 한 자료', url: 'https://example.test/search' }] }],
        reads: [
          { ...read, provider: 'FAKE', title: '시험 자료 A' },
          { ...read, title: '시험 자료 B', version: { ...read.version, provider: 'FAKE' } },
          { ...read, title: '읽기 실패 자료', reason: 'TIMEOUT', version: null },
          ...state.empty ? [] : [read, read],
        ],
      });
    }
    return route.fulfill({ status: 404 });
  });
  return { calls, state };
}

for (const width of [360, 1280]) {
  test(`문장별 근거 · 한 장면의 답변과 원문 후보를 검증 결과로 취급하지 않는다 (${width}px)`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { calls } = await reviewApi(page, 2);
    await page.goto(`/contents/view?id=${reviewContent}`);
    const review = page.getByRole('region', { name: '문장별 근거' });
    await expect(review).toBeVisible();
    expect(calls).not.toContain('GET ' + activity);
    await review.getByRole('button').click();
    await expect(review).toContainText('장면 2만 · 답변에서 읽은 원문 후보 1개');
    await expect(review.getByText('근거 연결 미확인')).toHaveCount(7);
    await expect(review.getByRole('combobox')).toHaveCount(3);
    const pick = review.getByRole('combobox', { name: '장면 2 내레이션 · 2번 문장 원문 후보' });
    await expect(pick.locator('option')).toHaveCount(2);
    await pick.selectOption('page-1');
    await expect(review.getByText('임시 후보 선택 · 검증 미확인')).toHaveCount(1);
    await expect(review).toContainText('관측 자료 · example.test · 원문 버전 2 (일부만 저장)');
    await expect(review).not.toContainText(/시험 자료 [AB]|읽기 실패 자료|검색만 한 자료|private-canary/);
    await expectNoOverflow(page);
    await review.getByText('문장별 근거 닫기').click();
    await review.getByText('문장별 근거 살펴보기').click();
    await expect(pick).toHaveValue('');
    expect(calls.every(call => /^(GET|HEAD) /.test(call))).toBe(true);
  });
}

test('문장별 근거 · 오류와 빈 기록을 구분하고 편집한 문장에 이전 후보를 붙이지 않는다', async ({ page }) => {
  const { calls, state } = await reviewApi(page, null);
  state.status = 403;
  await page.goto(`/contents/edit?id=${reviewContent}`);
  const review = page.getByRole('region', { name: '문장별 근거' });
  await review.getByText('문장별 근거 살펴보기').click();
  await expect(review.getByRole('alert')).toContainText('원문 기록을 읽지 못했습니다');
  state.status = 200;
  state.empty = true;
  await review.getByText('원문 기록 다시 읽기').click();
  await expect(review).toContainText('원문 후보 0개');
  await review.getByText('문장별 근거 닫기').click();
  state.empty = false;
  await review.getByText('문장별 근거 살펴보기').click();
  await review.getByRole('combobox', { name: '제목 · 1번 문장 원문 후보' }).selectOption('page-1');
  await page.getByLabel('대본 제목').fill('편집한 제목');
  await expect(review).toContainText('편집한 제목');
  await expect(review.getByRole('combobox')).toHaveCount(0);
  await expect(review).not.toContainText('관측 자료');
  await expectNoOverflow(page);
  expect(calls.every(call => call.startsWith('GET '))).toBe(true);
});

test('문장별 근거 · 직접 작성한 버전은 대화 기록을 요청하지 않는다', async ({ page }) => {
  const { calls } = await reviewApi(page, 'direct');
  await page.goto(`/contents/edit?id=${reviewContent}`);
  await page.getByText('문장별 근거 살펴보기').click();
  await expect(page.getByText('이 버전에 연결된 대화 답변이 없습니다.')).toBeVisible();
  await expect(page.getByText('근거 연결 미확인')).toHaveCount(7);
  expect(calls.some(call => call.includes('web-activity'))).toBe(false);
});

test('문장별 근거 · 긴 입력을 나눠 보고 줄이면 첫 화면으로 돌아온다', async ({ page }) => {
  await page.addInitScript(() => Object.defineProperty(Intl, 'Segmenter', { value: undefined }));
  await reviewApi(page, 'direct');
  await page.goto(`/contents/edit?id=${reviewContent}`);
  await page.getByText('문장별 근거 살펴보기').click();
  const first = page.getByRole('group', { name: '장면 1', exact: true }).getByLabel('내레이션');
  await first.fill('무엇일까? '.repeat(23));
  const review = page.getByRole('region', { name: '문장별 근거' });
  await expect(review.getByRole('listitem')).toHaveCount(20);
  await review.getByText('다음 문장').click();
  await expect(review).toContainText('장면 1 내레이션 · 23번 문장');
  await first.fill('짧은 문장.');
  await expect(review).toContainText('짧은 문장.');
  await expect(review.getByText('다음 문장')).toHaveCount(0);
});
