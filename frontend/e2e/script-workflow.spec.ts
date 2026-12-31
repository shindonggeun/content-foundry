import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';

const at = '2026-10-01T03:04:05Z';
const user = { userId: randomUUID(), loginId: 'writer-test', admin: false };
const channel = {
  channelId: randomUUID(), slug: 'script-test', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at,
};
const content = {
  contentId: randomUUID(), channelId: channel.channelId,
  topic: { topicId: randomUUID(), title: '도서관 이야기' },
  state: 'DRAFT', version: 1, currentRevision: null, createdAt: at, updatedAt: at,
};
const conversation = {
  conversationId: randomUUID(), channelId: channel.channelId, contentId: content.contentId,
  title: null, createdBy: user.userId, messageCount: 0, createdAt: at, lastMessageAt: null,
};
const question = '도서관을 소개하는 짧은 대본을 써 주세요.';
const scene = { durationMs: 3000, caption: '도서관에 오신 것을 환영합니다', narration: '책을 빌리는 곳을 소개합니다.' };
const answerText = JSON.stringify({ title: content.topic.title, scenes: [scene] }, null, 2);
const outputRule = 'title과 scenes가 있는 대본 JSON 객체 하나로 답하세요.';
const promptText = `${outputRule}\n\n이번 요청\n`;
const revision = {
  revisionId: randomUUID(), revisionNo: 1, title: content.topic.title,
  sceneCount: 1, contentHash: 'a'.repeat(64), createdAt: at,
};
const messages = [
  { messageId: randomUUID(), seq: 1, role: 'USER', text: question, createdAt: at, answer: null, template: null },
  {
    messageId: randomUUID(), seq: 2, role: 'ASSISTANT', text: answerText, createdAt: at, template: null,
    answer: {
      state: 'COMPLETED', reason: null, provider: null, model: null, omittedMessages: null,
      stopRequested: false, finishedAt: at, importedFrom: 'CHATGPT',
    },
  },
];
const channelApi = `/api/v1/channels/${channel.channelId}`;
const contentApi = `/api/v1/contents/${content.contentId}`;
const conversationApi = `/api/v1/conversations/${conversation.conversationId}`;

async function mockApi(page: Page, admin = false) {
  const writes: { path: string; body: unknown; ifMatch: string | undefined }[] = [];
  const unexpected: string[] = [];
  let imported = false;
  let saved = false;
  await page.route('**/api/v1/**', (route) => {
    const request = route.request();
    const { pathname, searchParams } = new URL(request.url());
    const method = request.method();
    const json = (value: unknown, status = 200) => route.fulfill({ json: value, status });

    switch (`${method} ${pathname}`) {
      case 'GET /api/v1/auth/session':
        return json({
          user: { ...user, admin }, csrfToken: 'script-test-csrf', expiresAt: new Date(Date.now() + 3_600_000).toISOString(),
          mfa: { enrolled: false, pending: false, verifiedAt: null },
        });
      case 'GET /api/v1/provider-connections/chatgpt':
        if (!admin) break;
        return json({ status: 'DISCONNECTED' });
      case 'GET /api/v1/channels':
        return json({ items: [channel], nextCursor: null });
      case `GET ${channelApi}/contents`:
      case `GET ${contentApi}`: {
        const current = saved
          ? { ...content, state: 'SCRIPT_READY', version: 2, currentRevision: revision }
          : content;
        return json(pathname === contentApi ? current : { items: [current], nextCursor: null });
      }
      case `GET ${channelApi}/prompt-templates`:
      case `GET /api/v1/revisions/${revision.revisionId}/script-approvals`:
        return json({ items: [], nextCursor: null });
      case `GET ${contentApi}/revisions/1`:
        return json({
          ...revision, contentId: content.contentId, scriptSubjectHash: 'b'.repeat(64),
          scenes: [{ ...scene, seq: 1, sceneId: revision.revisionId, imagePrompt: null, videoPrompt: null }],
        });
      case `GET ${conversationApi}`:
        return json({
          conversation: imported
            ? { ...conversation, title: question, messageCount: 2, lastMessageAt: at }
            : conversation,
          messages: imported ? messages : [],
          nextCursor: null,
        });
      case `GET ${conversationApi}/prompt-export`:
        if (searchParams.get('format') === 'SCRIPT_DRAFT') {
          return json({ text: promptText, question: null, omittedMessages: 0, outputRule });
        }
        break;
      case `POST ${channelApi}/conversations`:
      case `POST ${conversationApi}/imports`:
      case `POST ${conversationApi}/drafts`:
        writes.push({ path: pathname, body: request.postDataJSON(), ifMatch: request.headers()['if-match'] });
        if (pathname === `${channelApi}/conversations`) return json(conversation, 201);
        if (pathname === `${conversationApi}/imports`) {
          imported = true;
          return json({ userMessage: messages[0], answer: messages[1] }, 201);
        }
        saved = true;
        return json({
          ...revision, contentId: content.contentId, version: 2, state: 'SCRIPT_READY', created: true,
        }, 201);
    }
    unexpected.push(`${method} ${pathname}`);
    return route.abort();
  });

  return { writes, unexpected };
}

async function mockClipboard(page: Page, reject = false) {
  await page.addInitScript((rejected) => {
    let copied = '';
    Object.defineProperty(navigator, 'clipboard', {
      value: {
        writeText: async (value: string) => {
          if (rejected) throw new DOMException('Clipboard permission denied', 'NotAllowedError');
          copied = value;
        },
        readText: async () => copied,
      },
    });
    window.open = (url) => {
      document.documentElement.dataset.openedUrl = String(url);
      return null;
    };
  }, reject);
}

const channelPicker = (page: Page) => page.getByRole('combobox', { name: '채널', exact: true });
const topicPicker = (page: Page) => page.getByRole('combobox', { name: '소재', exact: true });
const requestField = (page: Page) => page.getByRole('textbox', { name: '직접 쓴 요청', exact: true });
const promptField = (page: Page) => page.getByRole('textbox', { name: '복사할 프롬프트', exact: true });
const pasteField = (page: Page) => page.getByRole('textbox', { name: '외부 답변 붙여넣기', exact: true });
const copyButton = (page: Page) => page.getByRole('button', { name: '프롬프트 복사하고 ChatGPT 열기', exact: true });

async function openScript(page: Page) {
  await page.goto('/channels');
  await page.getByRole('link', { name: '대본 짜기', exact: true }).click();
  await expect(page).toHaveURL(/\/scripts\/?$/);
  await channelPicker(page).selectOption(channel.channelId);
  await topicPicker(page).selectOption(content.contentId);
  await page.getByRole('button', { name: 'ChatGPT에서', exact: true }).click();
  await requestField(page).fill(question);
  await expect(promptField(page)).toBeHidden();
  await page.getByText('요청 미리보기', { exact: true }).click();
  await expect(promptField(page)).toHaveValue(promptText + question);
}

async function expectNoOverflow(page: Page) {
  const [contentWidth, viewportWidth] = await page.evaluate(() => {
    const { scrollWidth, clientWidth } = document.documentElement;
    return [scrollWidth, clientWidth];
  });
  expect(contentWidth).toBeLessThanOrEqual(viewportWidth);
}

for (const width of [360, 1280]) {
  test(`대본 짜기 ${width}px · ChatGPT에서 받은 답변을 검토하고 초안으로 저장한다`, async ({ page }) => {
    const { writes, unexpected } = await mockApi(page);
    await mockClipboard(page);
    await page.setViewportSize({ width, height: 800 });
    await openScript(page);
    await copyButton(page).click();
    await expect(page.locator('html')).toHaveAttribute('data-opened-url', 'https://chatgpt.com/');
    expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(promptText + question);
    await expectNoOverflow(page);

    const paste = pasteField(page);
    const bring = page.getByRole('button', { name: '대화에 가져오기', exact: true });
    const invalid = '{"title":';
    await paste.fill(invalid);
    await expect(page.getByText(/JSON 형식을 확인하세요/)).toBeVisible();
    await expect(paste).toHaveValue(invalid);
    await expect(bring).toBeDisabled();
    await paste.fill(JSON.stringify({ title: content.topic.title, scenes: [{ ...scene, narration: '' }] }));
    await expect(page.getByText(/narration에 내레이션을/)).toBeVisible();
    await expect(bring).toBeDisabled();
    expect(writes).toHaveLength(1);

    await paste.fill(answerText);
    await page.reload();
    await expect(channelPicker(page)).toHaveValue(channel.channelId);
    await expect(topicPicker(page)).toHaveValue(content.contentId);
    await expect(requestField(page)).toHaveValue(question);
    await expect(paste).toHaveValue(answerText);
    const preview = page.getByRole('article');
    await expect(preview.getByText(/장면 1 · 3초/)).toBeVisible();
    await expect(preview).toContainText(scene.caption);
    await expectNoOverflow(page);

    await bring.click();
    await expect(bring).toBeDisabled();
    await page.getByRole('button', { name: '답변을 초안으로 저장', exact: true }).click();
    await expect(page.getByText(/초안 저장 완료/)).toBeVisible();
    const videoGuide = page.getByRole('link', { name: '영상 만들기 안내로 이동', exact: true });
    await expect(videoGuide).toHaveAttribute('href', `/contents/view?id=${content.contentId}`);
    await expectNoOverflow(page);
    await page.reload();
    await expect(bring).toBeDisabled();
    await expect(videoGuide).toBeVisible();
    expect(writes).toEqual([
      { path: `${channelApi}/conversations`, body: { contentId: content.contentId }, ifMatch: undefined },
      {
        path: `${conversationApi}/imports`,
        body: { question, answer: answerText, importedFrom: 'CHATGPT', format: 'SCRIPT_DRAFT' },
        ifMatch: undefined,
      },
      {
        path: `${conversationApi}/drafts`, body: { contentId: content.contentId, messageId: messages[1].messageId },
        ifMatch: '"1"',
      },
    ]);
    expect(unexpected).toEqual([]);
  });
}

for (const width of [360, 1280]) {
  test(`형식 없는 답변 ${width}px · 붙여넣기 편집으로 옮기고, 저장이 거절되면 글을 둔 채 오류 정보를 펼쳐 본다`, async ({ page }) => {
    const { writes, unexpected } = await mockApi(page);
    const patches: unknown[] = [];
    await page.route('**' + contentApi, route => {
      if (route.request().method() !== 'PATCH') return route.fallback();
      patches.push(route.request().postDataJSON());
      return route.fulfill({ status: 422, json: {
        code: 'UNPROCESSABLE_REQUEST', message: '저장할 수 없는 대본입니다.', traceId: 'local-test', details: [],
      } });
    });
    await page.setViewportSize({ width, height: 800 });
    await openScript(page);
    const prose = '도서관 이야기\n\n책을 빌리는 곳을 소개합니다.';
    await pasteField(page).fill(prose);
    await expect(page.getByRole('button', { name: '대화에 가져오기', exact: true })).toBeDisabled();
    await expectNoOverflow(page);
    await page.getByRole('button', { name: '붙여넣은 글을 편집해서 저장', exact: true }).click();
    const original = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await expect(original).toHaveValue(prose);
    await page.reload();
    await expect(original).toHaveValue(prose);
    await page.getByRole('button', { name: '다음 · 장면 검토하기', exact: true }).click();
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    await expect(page.getByText(/원문과 편집한 내용은 그대로 있습니다/)).toBeVisible();
    const notice = page.getByRole('alert').filter({ hasText: '쓸 수 없는 값이 있습니다' });
    await expect(notice).toContainText('저장할 수 없는 대본입니다.');
    await expect(notice.getByText('HTTP 422 · UNPROCESSABLE_REQUEST')).toBeHidden();
    await notice.getByText('오류 정보', { exact: true }).click();
    await expect(notice.getByText('HTTP 422 · UNPROCESSABLE_REQUEST')).toBeVisible();
    await expect(notice.getByText('local-test')).toBeVisible();
    await expectNoOverflow(page);
    expect(patches).toHaveLength(1);
    expect(writes).toHaveLength(1);
    expect(unexpected).toEqual([]);
  });
}

test('클립보드 접근이 거절되어도 프롬프트를 직접 복사할 수 있다', async ({ page }) => {
  const { writes, unexpected } = await mockApi(page, true);
  await mockClipboard(page, true);
  await openScript(page);

  await expect(page.getByRole('link', { name: 'ChatGPT 연결 관리' })).toHaveAttribute('href', '/connections');
  await page.getByText('요청 미리보기', { exact: true }).click();
  await expect(promptField(page)).toBeHidden();
  await copyButton(page).click();
  await expect(page.getByText(/위 글을 선택해 직접 복사하세요/)).toBeVisible();
  await expect(promptField(page)).toHaveValue(promptText + question);
  await expect(promptField(page)).toBeVisible();
  await expect(page.getByRole('link', { name: /ChatGPT 직접 열기/ })).toHaveAttribute('href', 'https://chatgpt.com/');
  await expect(requestField(page)).toHaveValue(question);
  await expectNoOverflow(page);
  expect(writes).toHaveLength(1);
  expect(unexpected).toEqual([]);
});

test('앱에서 바로 받은 모의 대본을 장면별로 확인한다', async ({ page }) => {
  const { unexpected } = await mockApi(page);
  const sent: unknown[] = [];
  await page.route('**' + conversationApi + '/messages', route => {
    sent.push(route.request().postDataJSON());
    const message = { ...messages[1], answer: { ...messages[1].answer, provider: 'FAKE', importedFrom: null } };
    const answer = { ...message, text: '', answer: { ...message.answer, state: 'STREAMING' } };
    return route.fulfill({
      contentType: 'text/event-stream',
      body: 'event: accepted\ndata: ' + JSON.stringify({ userMessage: messages[0], answer }) +
        '\n\nevent: finished\ndata: ' + JSON.stringify({ message }) + '\n\n',
    });
  });
  await page.goto('/scripts');
  await channelPicker(page).selectOption(channel.channelId);
  await topicPicker(page).selectOption(content.contentId);
  await page.getByRole('button', { name: '앱에서 바로' }).click();
  await requestField(page).fill(question);
  await expect(page.getByLabel('템플릿 선택')).toHaveCount(0);
  await page.getByText('템플릿으로 요청 작성').click();
  await expect(page.getByLabel('템플릿 선택')).toBeVisible();
  await page.getByText('템플릿으로 요청 작성').click();
  await expect(page.getByText(outputRule, { exact: false })).toBeHidden();
  await page.getByText('요청 미리보기', { exact: true }).click();
  await expect(page.getByText(outputRule, { exact: false })).toBeVisible();
  await page.getByRole('button', { name: 'GPT로 보내기' }).click();
  await expect(page.getByRole('article')).toContainText(scene.narration);
  await expect(page.getByRole('button', { name: '답변을 초안으로 저장' })).toBeEnabled();
  expect(sent).toEqual([{ text: question + '\n\n' + outputRule }]);
  expect(unexpected).toEqual([]);
});

for (const width of [360, 1280]) {
  test(`연결 없음과 한도 거절 ${width}px · 명시적으로 붙여넣기로 전환하고 요청을 복구한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { writes, unexpected } = await mockApi(page, true);
    let sends = 0;
    await page.route('**' + conversationApi + '/messages', route => {
      sends++;
      return route.fulfill({ status: 429, json: {
        code: 'PROVIDER_LIMIT_REACHED', message: '잠시 뒤 시도하세요.', traceId: 'local-test', details: [],
      } });
    });
    await page.goto(`/scripts?channel=${channel.channelId}&id=${content.contentId}`);
    await page.getByRole('button', { name: '앱에서 바로' }).click();
    await requestField(page).fill(question);
    const fallback = page.getByRole('button', { name: '요청 유지하고 붙여넣기로 계속' });
    await fallback.click();
    const original = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await original.fill('기존 원문');
    expect(sends).toBe(0);
    await page.getByRole('button', { name: '요청으로 돌아가기' }).click();
    await expect(requestField(page)).toHaveValue(question);
    await page.getByRole('button', { name: 'GPT로 보내기' }).click();
    await expect(page.getByText(/^사용 한도에 닿았습니다/)).toBeVisible();
    await expect(requestField(page)).toHaveValue(question);
    await fallback.click();
    await page.reload();
    await expect(original).toHaveValue('기존 원문');
    await page.getByRole('button', { name: '요청으로 돌아가기' }).click();
    await expect(requestField(page)).toHaveValue(question);
    await expectNoOverflow(page);
    expect(sends).toBe(1);
    expect(writes.map(write => write.path)).toEqual([channelApi + '/conversations']);
    expect(unexpected).toEqual([]);
  });
}

for (const width of [360, 1280]) {
  test(`참고 자료 ${width}px · 대본 편집을 유지하고 소재별 요청과 양식을 분리한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { writes, unexpected } = await mockApi(page);
    const other = { ...content, contentId: randomUUID(), topic: { topicId: randomUUID(), title: '별 이야기' } };
    const next = { ...conversation, conversationId: randomUUID(), contentId: other.contentId };
    const followup = { ...messages[0], messageId: randomUUID(), seq: 3, text: '두 번째 요청' };
    const otherMessages = [
      { ...messages[0], messageId: randomUUID(), text: '별에 대한 요청' },
      { ...messages[1], messageId: randomUUID(), text: '# 별 이야기\n밤하늘의 별' },
    ];
    const forms = ['인터뷰', '해설'].map(name => ({
      templateId: randomUUID(), channelId: channel.channelId, name, version: 1, archivedAt: null,
      body: name + ' 양식 ' + '가'.repeat(100),
    }));
    await page.route('**' + channelApi + '/contents', route => route.fulfill({ json: { items: [content, other], nextCursor: null } }));
    await page.route('**/api/v1/contents/' + other.contentId, route => route.fulfill({ json: other }));
    await page.route('**' + channelApi + '/conversations?*', route => {
      const id = new URL(route.request().url()).searchParams.get('contentId');
      return route.fulfill({ json: { items: [conversation, next].filter(c => c.contentId === id), nextCursor: null } });
    });
    await page.route('**' + conversationApi, route => route.fulfill({ json: {
      conversation, messages: [...messages, followup], nextCursor: null,
    } }));
    await page.route('**/api/v1/conversations/' + next.conversationId, route => route.fulfill({ json: {
      conversation: next, messages: otherMessages, nextCursor: null,
    } }));
    await page.route('**' + channelApi + '/prompt-templates', route => route.fulfill({ json: { items: forms, nextCursor: null } }));
    for (const form of forms) {
      await page.route('**/api/v1/prompt-templates/' + form.templateId, route => route.fulfill({ json: form }));
    }
    const open = async (id: string) => {
      await page.getByRole('button', { name: '기존 대화에서 고르기' }).click();
      await page.getByLabel('콘텐츠 대화').selectOption(id);
      await page.getByRole('button', { name: '답변 2 검토하기' }).click();
      await page.getByRole('button', { name: '이전 요청과 양식 참고' }).click();
    };
    await page.goto(`/scripts?channel=${channel.channelId}&id=${content.contentId}`);
    await open(conversation.conversationId);
    const narration = page.getByRole('textbox', { name: '내레이션', exact: true });
    const title = page.getByLabel('대본 제목');
    const previous = page.getByRole('combobox', { name: '이전 요청', exact: true });
    const template = page.getByLabel('참고할 양식');
    await title.fill('수정한 제목');
    await narration.fill('수정한 문장');
    await previous.selectOption(messages[0].messageId);
    await expect(page.getByText(question, { exact: true })).toBeVisible();
    await template.selectOption(forms[0].templateId);
    await expect(page.getByText(forms[0].body)).toBeVisible();
    await previous.selectOption({ label: '요청 3 · 두 번째 요청' });
    await template.selectOption(forms[1].templateId);
    await expect(page.getByText(forms[1].body)).toBeVisible();
    await expect(page.getByText('두 번째 요청', { exact: true })).toBeVisible();
    await expect(title).toHaveValue('수정한 제목');
    await expect(narration).toHaveValue('수정한 문장');
    await expectNoOverflow(page);
    await topicPicker(page).selectOption(other.contentId);
    await open(next.conversationId);
    await expect(previous).toHaveValue('');
    await expect(previous).toContainText('별에 대한 요청');
    await expect(previous).not.toContainText('두 번째 요청');
    await expect(template).toHaveValue('');
    await expect(page.getByText(forms[1].body)).toHaveCount(0);
    await expect(narration).toHaveValue('밤하늘의 별');
    await expectNoOverflow(page);
    await topicPicker(page).selectOption(content.contentId);
    await expect(title).toHaveValue('수정한 제목');
    await expect(narration).toHaveValue('수정한 문장');
    expect(writes).toEqual([]);
    expect(unexpected).toEqual([]);
  });
}
