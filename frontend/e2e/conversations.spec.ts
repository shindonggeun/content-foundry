import { randomUUID } from 'node:crypto';
import { createServer, type Server, type ServerResponse } from 'node:http';
import { expect, test, type Page } from '@playwright/test';
import { createChannel, expectNoOverflow, fakeClock, loginHeading, logIn, newSlug, notice, openLoggedIn } from './support';

const PHONE = { width: 360, height: 740 };
const PC = { width: 1280, height: 800 };
/** 키보드가 올라온 폰. */
const KEYBOARD = { width: 360, height: 380 };

const box = (page: Page) => page.getByLabel('메시지');
const sendButton = (page: Page) => page.getByRole('button', { name: '보내기', exact: true });
const messages = (page: Page) => page.locator('main ol > li');
const completed = (page: Page) => messages(page).getByText('답변 완료');
const isMessagePost = (url: string, method: string) => method === 'POST' && url.endsWith('/messages');

function countPosts(page: Page) {
  const posts: string[] = [];
  page.on('request', (request) => {
    if (isMessagePost(request.url(), request.method())) posts.push(request.headers()['idempotency-key']);
  });
  return posts;
}

async function startConversation(page: Page) {
  const slug = newSlug();
  const channelName = await createChannel(page, slug);
  await page.getByRole('link', { name: `${channelName} GPT 작업실` }).click();
  await expect(page.getByText('대화가 없습니다')).toBeVisible();
  await page.getByRole('button', { name: '새 자유 메모' }).click();
  await expect(page.getByRole('heading', { name: '제목 없는 대화' })).toBeVisible();
}

test('폰에서 묻고 답을 받은 뒤 PC 에서 같은 대화를 이어 간다', async ({ page, browser }) => {
  const posts = countPosts(page);
  await openLoggedIn(page);
  await startConversation(page);
  const html = '첫 질문 <img src=x onerror="document.title=\'실행됨\'"><script>document.title="실행됨"</script>';
  await box(page).fill(html);
  await sendButton(page).dblclick();
  await expect(completed(page)).toHaveCount(1);
  await expect(messages(page)).toHaveCount(2);
  expect(posts).toHaveLength(1);
  await expect(messages(page).first()).toContainText(html);
  await expect(page.locator('main img, main script')).toHaveCount(0);
  expect(await page.title()).toBe('Content Foundry');
  await expect(messages(page).last()).toContainText('시험용 답변. GPT 가 아닙니다');
  await expect(page.getByRole('heading', { name: '첫 질문' })).toBeVisible();
  await expect(box(page)).toHaveValue('');
  await expectNoOverflow(page);

  const { url, storage } = { url: page.url(), storage: await page.context().storageState() };
  const pc = await browser.newContext({ viewport: PC, storageState: storage });
  const desktop = await pc.newPage();
  await desktop.goto(url);
  await expect(messages(desktop)).toHaveCount(2);
  expect(await messages(desktop).allTextContents()).toEqual(await messages(page).allTextContents());
  await box(desktop).fill('PC 에서 이어 쓴 질문');
  await box(desktop).press('Control+Enter');
  await expect(completed(desktop)).toHaveCount(2);
  await expectNoOverflow(desktop);

  await page.reload();
  await expect(messages(page)).toHaveCount(4);
  await expect(messages(page).nth(2)).toContainText('PC 에서 이어 쓴 질문');
  for (const view of [page, desktop]) {
    await view.getByRole('link', { name: '대화 목록' }).click();
    await expect(view.getByRole('link', { name: /첫 질문.*자유 메모.*메시지 4개/ })).toBeVisible();
    await expectNoOverflow(view);
  }
  await pc.close();
});

test('PC 에서도 새 대화를 시작해 답을 받는다', async ({ page }) => {
  await page.setViewportSize(PC);
  const posts = countPosts(page);
  await openLoggedIn(page);
  await startConversation(page);
  await box(page).fill('PC 에서 시작한 질문');
  await sendButton(page).click();
  await expect(completed(page)).toHaveCount(1);
  await expect(messages(page)).toHaveCount(2);
  await expect(page.getByRole('heading', { name: 'PC 에서 시작한 질문' })).toBeVisible();
  expect(posts).toHaveLength(1);
  await expectNoOverflow(page);
});

test('쓰던 글은 새로고침해도 남고, 키보드가 올라와도 입력창과 버튼이 보이며, 로그아웃하면 지운다', async ({ page }) => {
  await logIn(page);
  await startConversation(page);
  await box(page).fill('질문');
  await sendButton(page).click();
  await expect(completed(page)).toHaveCount(1);
  await box(page).fill('쓰던 글\n둘째 줄');
  await page.reload();
  await expect(box(page)).toHaveValue('쓰던 글\n둘째 줄');
  await expect(page.locator('meta[name=viewport]')).toHaveAttribute('content', /interactive-widget=resizes-content/);
  await expect(page.locator('meta[name=theme-color]')).toHaveCount(2);

  await page.setViewportSize(KEYBOARD);
  await box(page).fill(Array.from({ length: 40 }, (_, line) => `긴 글 ${line}`).join('\n'));
  for (const element of [box(page), sendButton(page)]) await expect(element).toBeInViewport({ ratio: 1 });
  // 입력창이 화면을 덮지 않아 답변을 보면서 쓸 수 있다
  expect((await box(page).boundingBox())!.height).toBeLessThan(KEYBOARD.height / 2);
  await expect(messages(page).last()).toBeInViewport();
  for (const control of [sendButton(page), box(page)]) expect((await control.boundingBox())!.height).toBeGreaterThanOrEqual(44);
  expect(await box(page).evaluate((element) => parseFloat(getComputedStyle(element).fontSize))).toBeGreaterThanOrEqual(16);
  await expectNoOverflow(page);
  await page.setViewportSize(PHONE);

  await page.getByRole('button', { name: '로그아웃', exact: true }).click();
  await expect(loginHeading(page)).toBeVisible();
  expect(await page.evaluate(() => [localStorage.length, sessionStorage.length])).toEqual([0, 0]);
});

test('답변 중에 끊기면 완료로 보이지 않고, 다시 보내지 않으며, 저장된 상태를 읽어 보인다', async ({ page }) => {
  const posts = countPosts(page);
  const forward = await fakeClock(page);
  await openLoggedIn(page);
  await startConversation(page);
  await page.route(
    ({ pathname }) => pathname.endsWith('/messages'),
    async (route) => {
      const response = await route.fetch();
      const whole = await response.text();
      const body = whole.slice(0, whole.indexOf('event: finished'));
      await route.fulfill({ status: 200, contentType: 'text/event-stream', body });
    },
  );
  // 서버에는 끝난 답변이 있다. 끊긴 직후의 조회를 막아 화면이 스스로 완료로 바꾸지 않는지 본다
  let blocked = true;
  await page.route(
    ({ pathname }) => /\/conversations\/[^/]+$/.test(pathname),
    (route) => (blocked ? route.abort() : route.continue()),
  );
  await box(page).fill('끊길 질문');
  await sendButton(page).click();
  await expect(page.getByText(/서버에 저장된 답변을 확인하고 있습니다/)).toBeVisible();
  await expect(messages(page).last()).toContainText('가짜 공급사의 답변입니다');
  await expect(completed(page)).toHaveCount(0);
  blocked = false;
  await forward(2000);
  await expect(completed(page)).toHaveCount(1);
  expect(posts).toHaveLength(1);
});

test('보내기의 응답을 잃으면 글이 남고, 사람이 다시 눌러도 메시지는 하나다', async ({ page }) => {
  const posts = countPosts(page);
  await openLoggedIn(page);
  await startConversation(page);
  const isMessages = ({ pathname }: URL) => pathname.endsWith('/messages');
  await page.route(isMessages, async (route) => {
    // 서버는 처리했지만 브라우저는 답을 받지 못한다
    await route.fetch();
    await route.abort();
  });
  await box(page).fill('한 번만 저장할 질문');
  await sendButton(page).click();
  await expect(notice(page)).toContainText('저장됐는지 확인하지 못했습니다');
  await expect(box(page)).toHaveValue('한 번만 저장할 질문');
  expect(posts).toHaveLength(1);
  await page.unroute(isMessages);
  await page.reload();
  await sendButton(page).click();
  await expect(box(page)).toHaveValue('');
  await expect(completed(page)).toHaveCount(1);
  await expect(messages(page)).toHaveCount(2);
  expect(posts).toEqual([posts[0], posts[0]]);
});

test.describe('화면 서버를 거친 조각', () => {
  // 실제 프록시 뒤에 조각을 하나씩 내보내는 가짜 API 를 둔다
  test.use({ baseURL: 'http://127.0.0.1:3001' });

  const at = '2026-10-01T03:04:05Z';
  const user = { userId: randomUUID(), loginId: 'fake', admin: false };
  const conversation = {
    conversationId: randomUUID(),
    channelId: randomUUID(),
    contentId: null,
    title: '긴 대화',
    createdBy: user.userId,
    messageCount: 40,
    createdAt: at,
    lastMessageAt: at,
  };
  const session = { user, csrfToken: 'fake-csrf', expiresAt: new Date(Date.now() + 3_600_000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null } };
  const message = (seq: number, text: string, state: string | null) => ({
    messageId: `00000000-0000-4000-8000-${String(seq).padStart(12, '0')}`,
    seq,
    role: state ? 'ASSISTANT' : 'USER',
    text,
    createdAt: at,
    answer: state && { state, reason: null, provider: 'CHATGPT', model: 'gpt-test', omittedMessages: 0, stopRequested: false, finishedAt: state === 'STREAMING' ? null : at, importedFrom: null },
  });
  const stored = Array.from({ length: 40 }, (_, index) => message(index + 1, `메시지 ${index + 1} `.repeat(20), index % 2 ? 'COMPLETED' : null));

  let server: Server;
  let live: ServerResponse | null;
  let closed: boolean;
  let current: ReturnType<typeof message>[];
  const event = (name: string, data: unknown) => live!.write(`event: ${name}\ndata: ${JSON.stringify(data)}\n\n`);

  test.beforeEach(async () => {
    live = null;
    closed = false;
    current = [...stored];
    server = createServer((req, res) => {
      const { pathname, searchParams } = new URL(req.url!, 'http://fake');
      const json = (body: unknown) => res.writeHead(200, { 'Content-Type': 'application/json' }).end(JSON.stringify(body));
      if (pathname === '/api/v1/auth/session') return json(session);
      if (pathname.endsWith('/messages')) {
        live = res;
        res.on('close', () => (closed = true));
        res.writeHead(200, { 'Content-Type': 'text/event-stream;charset=UTF-8', 'Cache-Control': 'private, no-store, no-transform' });
        current.push(message(41, '새 질문', null), message(42, '', 'STREAMING'));
        return event('accepted', { userMessage: current[40], answer: current[41] });
      }
      if (pathname.endsWith(conversation.conversationId)) {
        const end = Number(searchParams.get('cursor') ?? current.length + 1) - 1;
        const start = Math.max(0, end - 20);
        return json({ conversation, messages: current.slice(start, end), nextCursor: start > 0 ? String(start + 1) : null });
      }
      return json({ items: [], nextCursor: null });
    });
    await new Promise<void>((resolve) => server.listen(18081, '127.0.0.1', resolve));
  });
  test.afterEach(async () => {
    server.closeAllConnections();
    await new Promise((resolve) => server.close(resolve));
  });

  const fromBottom = (page: Page) =>
    page.evaluate(() => {
      const { scrollHeight, scrollTop, clientHeight } = document.documentElement;
      return Math.round(scrollHeight - scrollTop - clientHeight);
    });

  test('iOS 처럼 키보드가 화면을 덮어도 마지막 메시지와 입력창이 그 위에 보인다', async ({ page }) => {
    const keyboard = 300;
    // Chromium 은 키보드를 흉내 내지 못한다. 화면 높이는 그대로 두고 보이는 높이만 줄인다
    await page.addInitScript(() => {
      const view = Object.assign(new EventTarget(), { height: window.innerHeight, offsetTop: 0, scale: 1 });
      Object.defineProperty(window, 'visualViewport', { value: view });
    });
    await page.goto(`/conversations/view?id=${conversation.conversationId}`);
    // 그려지기 전에는 빈 화면이라 맨 아래로 보인다
    await expect(messages(page)).toHaveCount(20);
    await expect.poll(() => fromBottom(page)).toBeLessThan(5);
    await page.evaluate((covered) => {
      Object.assign(window.visualViewport!, { height: window.innerHeight - covered });
      window.visualViewport!.dispatchEvent(new Event('resize'));
    }, keyboard);
    await expect.poll(() => fromBottom(page)).toBeLessThan(5);
    const bottomOf = async (locator: ReturnType<typeof messages>) => {
      const { y, height } = (await locator.boundingBox())!;
      return y + height;
    };
    expect(await bottomOf(sendButton(page))).toBeLessThanOrEqual(PHONE.height - keyboard);
    expect(await bottomOf(messages(page).last())).toBeLessThanOrEqual((await box(page).boundingBox())!.y);
  });

  test('조각이 하나씩 보이고, 위를 읽는 중이면 움직이지 않으며, 화면을 옮겨도 이어 받는다', async ({ page }) => {
    await page.goto(`/conversations/view?id=${conversation.conversationId}`);
    await expect(messages(page)).toHaveCount(20);
    await expect.poll(() => fromBottom(page)).toBeLessThan(5);

    await box(page).fill('새 질문');
    await sendButton(page).click();
    await expect(messages(page)).toHaveCount(22);
    const last = messages(page).last();
    for (const piece of ['하나', '둘', '셋']) {
      event('delta', { text: `${piece}\n`.repeat(15) });
      await expect(last).toContainText(piece);
      await expect.poll(() => fromBottom(page)).toBeLessThan(5);
    }

    // 위로 올려 읽는 동안에는 새 글이 와도 읽던 자리에 있다
    await page.mouse.move(180, 300);
    await page.mouse.wheel(0, -900);
    await expect(page.getByRole('button', { name: '맨 아래로' })).toBeVisible();
    const before = await page.evaluate(() => document.documentElement.scrollTop);
    event('delta', { text: '넷\n'.repeat(15) });
    await expect(last).toContainText('넷');
    expect(await page.evaluate(() => document.documentElement.scrollTop)).toBe(before);
    await page.getByRole('button', { name: '맨 아래로' }).focus();
    await page.keyboard.press('Enter');
    await expect(page.getByRole('region', { name: '대화 내용' })).toBeFocused();
    await expect.poll(() => fromBottom(page)).toBeLessThan(5);

    // 이전 메시지를 넣어도 보던 메시지가 제자리에 있다
    const first = messages(page).first();
    const older = page.getByRole('button', { name: '이전 메시지 보기' });
    await older.scrollIntoViewIfNeeded();
    const anchor = messages(page).filter({ has: page.getByText(stored[20].text.trim()) });
    const y = (await first.boundingBox())!.y;
    await older.click();
    await expect(messages(page)).toHaveCount(42);
    // 읽을 것이 더 없으면 버튼이 사라져도 자리는 그대로다
    expect(Math.abs((await anchor.boundingBox())!.y - y)).toBeLessThan(3);

    await page.getByRole('link', { name: '대화 목록' }).click();
    await expect(page.getByText('대화가 없습니다')).toBeVisible();
    event('delta', { text: '다섯' });
    await page.goBack();
    await expect(messages(page).last()).toContainText('다섯');
    await expect.poll(() => fromBottom(page)).toBeLessThan(5);
    expect(closed).toBe(false);

    current[41] = message(42, '끝난 답변', 'COMPLETED');
    event('finished', { message: current[41] });
    live!.end();
    await expect(messages(page).last()).toContainText('끝난 답변');
    await expect(messages(page).last()).toContainText('답변 완료');
  });

  for (const colorScheme of ['light', 'dark'] as const) {
    test(`넓은 서식이 섞인 답변이 화면을 넓히지 않는다 (${colorScheme})`, async ({ page }) => {
      const long = 'a'.repeat(300);
      const row = (cell: string) => `|${` ${cell} |`.repeat(8)}`;
      const markdown = [
        `## ${long}`,
        `- ${long} \`${long}\``,
        [row('항목 이름'), row('---'), row('넓은 표의 칸')].join('\n'),
        `\`\`\`\n${long}\n\`\`\``,
        '![그림](https://images.example.invalid/a.png)',
        `[문서](https://docs.example.invalid/${long})`,
      ].join('\n\n');
      current = [message(1, '질문', null), message(2, markdown, 'COMPLETED')];
      const outside: string[] = [];
      page.on('request', (request) => {
        if (new URL(request.url()).hostname !== '127.0.0.1') outside.push(request.url());
      });
      await page.emulateMedia({ colorScheme });
      await page.goto(`/conversations/view?id=${conversation.conversationId}`);
      const table = page.getByRole('group', { name: '표' });
      const code = page.getByRole('group', { name: '코드' });
      await expect(table).toBeVisible();
      await expect(page.getByRole('link', { name: '문서' })).toBeVisible();
      await expect(page.getByText('(docs.example.invalid)')).toBeVisible();
      await expect(page.locator('main img')).toHaveCount(0);
      for (const viewport of [PHONE, PC]) {
        await page.setViewportSize(viewport);
        await expectNoOverflow(page);
        if (viewport === PHONE) {
          for (const scroller of [table, code]) {
            expect(await scroller.evaluate((element) => element.scrollWidth > element.clientWidth)).toBe(true);
          }
        }
      }
      expect(outside).toEqual([]);
    });
  }
});

for (const viewport of [PHONE, PC]) {
  test(`초안 작업실 ${viewport.width}px · 템플릿에서 장면 수정까지`, async ({ page }) => {
    await page.setViewportSize(viewport);
    await openLoggedIn(page);
    const slug = newSlug();
    const channelName = await createChannel(page, slug);
    await page.getByRole('link', { name: `${channelName} GPT 작업실` }).click();
    await expect(page.getByText('대화가 없습니다')).toBeVisible();
    const channel = '/api/v1/channels/' + new URL(page.url()).searchParams.get('id');
    const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
    const post = async (path: string, data?: object) => {
      const response = await page.request.post(path, {
        headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
      });
      expect(response.status()).toBe(201);
      return response.json();
    };
    const { topicId } = await post(channel + '/topics', { title: '한글 이야기' });
    const content = await post(`/api/v1/topics/${topicId}/contents`);
    const { conversationId } = await post(channel + '/conversations', { contentId: content.contentId });
    const { templateId } = await post(channel + '/prompt-templates', { name: '대본 쓰기', body: '{{주제}} 소개하기' });
    await page.reload();
    await page.getByRole('link', { name: '프롬프트와 초안 작업실' }).click();
    await page.getByLabel('작업할 대화').selectOption(conversationId);
    await page.getByLabel('템플릿 선택').selectOption(templateId);
    await page.getByLabel('주제', { exact: true }).fill('한글');
    await page.getByRole('button', { name: '미리보기', exact: true }).click();
    await expect(page.getByText('한글 소개하기', { exact: true })).toBeVisible();
    await expect(page.getByLabel('복사할 프롬프트')).toHaveValue(/한글 소개하기$/);
    await expectNoOverflow(page);

    const answer = page.getByLabel('외부 답변 붙여넣기');
    const bring = page.getByRole('button', { name: '대화에 가져오기' });
    const scene = { durationMs: 3000, caption: '첫 장면', narration: '훈민정음 이야기' };
    const script = { title: '한글', scenes: [scene] };
    const invalid = JSON.stringify({ ...script, scenes: [{ ...scene, narration: '' }] });
    await answer.fill(invalid);
    await bring.click();
    await expect(page.getByText('/answer/scenes/0/narration')).toBeVisible();
    await expect(answer).toHaveValue(invalid);
    await answer.fill(JSON.stringify(script));
    await bring.click();
    await expect(page.getByText(/대화에 가져왔습니다/)).toBeVisible();
    const save = page.getByRole('button', { name: '답변을 초안으로 저장' });
    if (viewport === PHONE) {
      const edit = await page.request.patch('/api/v1/contents/' + content.contentId, {
        headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${content.version}"` },
        data: { ...script, title: '다른 편집자의 제목' },
      });
      expect(edit.ok()).toBeTruthy();
      await save.click();
      await expect(page.getByText(/다른 편집자의 제목/)).toBeVisible();
      await expect(save).toBeDisabled();
      await expect(answer).toHaveValue(JSON.stringify(script));
      await page.getByRole('button', { name: '최신 버전으로 다시 검토' }).click();
    }
    await save.click();
    await expect(page.getByText(/초안 저장 완료/)).toBeVisible();
    await page.getByLabel('저장 범위').selectOption({ index: 1 });
    await page.getByRole('button', { name: '이 부분만 다시 써줘' }).click();
    await expect(page.getByLabel('복사할 프롬프트')).toHaveValue(/이 부분만 다시 써줘/);
    await answer.fill(JSON.stringify({ ...scene, narration: '다시 쓴 해설' }));
    await bring.click();
    await expect(page.getByText(/대화에 가져왔습니다/)).toBeVisible();
    await page.getByRole('button', { name: '이 장면만 초안으로 저장' }).click();
    await expect(page.getByText('이전', { exact: true })).toBeVisible();
    await expect(page.getByText('3초 · 다시 쓴 해설')).toBeVisible();
    await expectNoOverflow(page);
  });
}

test('초안 작업실에서 말투가 바뀌면 비교하고 전송 응답이 유실돼도 한 번만 접수한다', async ({ page }) => {
  const posts = countPosts(page);
  await openLoggedIn(page);
  await startConversation(page);
  await page.getByRole('link', { name: '대화 목록' }).click();
  await expect(page).toHaveURL(/\/channels\/conversations\?id=/);
  const channel = '/api/v1/channels/' + new URL(page.url()).searchParams.get('id');
  await page.getByRole('link', { name: '프롬프트와 초안 작업실' }).click();
  await page.getByLabel('작업할 대화').selectOption({ index: 1 });
  await page.getByText('채널 말투 편집').click();
  await page.getByLabel('말투', { exact: true }).fill('다정하게');
  await page.getByLabel('대상 시청자').fill('학생');
  await page.getByRole('button', { name: '채널 말투 저장' }).click();
  await expect(page.getByText('채널 말투 저장을 마쳤습니다.')).toBeVisible();
  await page.getByLabel('템플릿 선택').selectOption('new');
  await page.getByLabel('템플릿 이름').fill('한 줄 질문');
  await page.getByLabel('템플릿 본문').fill('{{채널_말투}} 소개해 줘');
  await page.getByRole('button', { name: '템플릿 저장' }).click();
  const preview = page.getByRole('button', { name: '미리보기', exact: true });
  await preview.click();
  await expect(page.getByText('다정하게 소개해 줘', { exact: true })).toBeVisible();

  const { csrfToken } = await (await page.request.get('/api/v1/auth/session')).json();
  const updated = await page.request.put(channel + '/writing-style', {
    headers: { 'X-CSRF-Token': csrfToken, 'If-Match': '"1"' },
    data: { tone: '명확하게', audience: '학생', avoid: [] },
  });
  expect(updated.status()).toBe(200);
  const send = page.getByRole('button', { name: 'GPT로 보내기' });
  await send.click();
  await expect(notice(page)).toContainText('보내려던 내용 · 다정하게 소개해 줘');
  await expect(notice(page)).toContainText('현재 내용 · 명확하게 소개해 줘');
  await expect(send).toBeDisabled();
  expect(posts).toHaveLength(1);
  await preview.click();
  await expect(page.getByText('명확하게 소개해 줘', { exact: true })).toBeVisible();

  await page.route('**/messages', async route => {
    await route.fetch();
    await route.abort();
  }, { times: 1 });
  await send.click();
  await expect(notice(page)).toContainText('응답 없음');
  await expect(page.getByLabel('저장할 답변').locator('option')).toHaveCount(1);
  await send.click();
  await expect(notice(page)).toHaveCount(0);
  await expect.poll(() => posts.length).toBe(3);
  expect(posts[2]).toBe(posts[1]);
  await expect(page.getByLabel('저장할 답변').locator('option')).toHaveCount(1);
});
