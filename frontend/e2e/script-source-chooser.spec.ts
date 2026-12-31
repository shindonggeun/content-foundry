import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import type { Content, Conversation, ConversationDetail, DraftSave, Message } from '../src/api/conversations';
import type { Revision } from '../src/api/contents';
import { expectNoOverflow, newSlug, openLoggedIn } from './support';

async function fixtureApi(page: Page) {
  const session = await page.request.get('/api/v1/auth/session');
  expect(session.status()).toBe(200);
  const { csrfToken } = await session.json() as { csrfToken: string };
  const post = async <T>(path: string, data?: object): Promise<T> => {
    const response = await page.request.post(path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status(), path).toBe(201);
    return await response.json() as T;
  };
  const channel = async (name: string) => (await post<{ channelId: string }>('/api/v1/channels', {
    slug: newSlug(), name, locale: 'ko-KR', zoneId: 'Asia/Seoul',
  })).channelId;
  const content = async (channelId: string, title: string) => {
    const { topicId } = await post<{ topicId: string }>(`/api/v1/channels/${channelId}/topics`, { title });
    return await post<Content>(`/api/v1/topics/${topicId}/contents`);
  };
  const conversation = (target: Content) => post<Conversation>(`/api/v1/channels/${target.channelId}/conversations`, {
    contentId: target.contentId,
  });
  const answer = async (thread: Conversation, question: string, text: string) =>
    (await post<{ answer: Message }>(`/api/v1/conversations/${thread.conversationId}/imports`, {
      question, answer: text, format: 'TEXT', importedFrom: 'OTHER',
    })).answer;

  return { csrfToken, channel, content, conversation, answer };
}

async function fixtures(page: Page) {
  const { csrfToken, channel, content, conversation, answer } = await fixtureApi(page);
  const own = await channel('대본 선택 채널');
  const foreign = await channel('다른 채널');
  const target = await content(own, '달 관측 대본');
  const other = await content(own, '같은 채널의 다른 소재');
  const unrelated = await content(foreign, '다른 채널의 소재');
  const thread = await conversation(target);
  const older = await answer(thread, '이전 달 관측 요청', '# 먼저 받은 달빛 대본\n\n망원경으로 바다를 봅니다.');
  const newer = await answer(thread, '새 달 관측 요청', '최신 답변은 분화구를 설명합니다.');
  await answer(await conversation(other), '다른 소재 대화', '다른 소재에만 속한 글입니다.');
  await answer(await conversation(unrelated), '다른 채널 대화', '다른 채널에만 속한 글입니다.');
  return { csrfToken, target, other, unrelated, thread, older, newer };
}

for (const width of [360, 1280]) {
  test(`대본 출처 선택 ${width}px · 이전 답변을 편집해 원래 출처와 함께 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page);
    const { csrfToken, target, other, unrelated, thread, older, newer } = await fixtures(page);
    const contentApi = `/api/v1/contents/${target.contentId}`;
    const threadApi = `/api/v1/conversations/${thread.conversationId}`;
    const draftApi = threadApi + '/drafts';
    const reads: URL[] = [];
    page.on('request', request => {
      const url = new URL(request.url());
      if (request.method() === 'GET' && /^\/api\/v1\/channels\/[^/]+\/conversations$/.test(url.pathname)) reads.push(url);
    });

    await page.route(url => url.pathname === threadApi, route => {
      const url = new URL(route.request().url());
      url.searchParams.set('limit', '2');
      return route.continue({ url: url.href });
    });
    await page.goto(`/contents/view?id=${target.contentId}`);
    await page.getByRole('link', { name: '대본 쓰기', exact: true }).click();
    await expect(page.getByRole('combobox', { name: '채널', exact: true })).toHaveValue(target.channelId);
    await expect(page.getByRole('combobox', { name: '소재', exact: true })).toHaveValue(target.contentId);
    await expect(page.getByRole('button', { name: '대본 붙여넣기', exact: true })).toBeVisible();
    await expect(page.getByRole('button', { name: '앱에서 바로', exact: true })).toBeVisible();
    await page.getByRole('button', { name: '기존 대화에서 고르기', exact: true }).click();
    const conversations = page.getByRole('combobox', { name: '콘텐츠 대화', exact: true });
    await conversations.selectOption(thread.conversationId);
    await expect(conversations.getByRole('option', { name: /다른 소재 대화|다른 채널 대화/ })).toHaveCount(0);
    const answer = (message: Message) => page.getByRole('button', { name: `답변 ${message.seq} 검토하기`, exact: true });
    const chooseOlderAnswer = () => answer(older).click();
    await expect(answer(newer)).toBeVisible();
    await expect(answer(older)).toHaveCount(0);
    await page.getByRole('button', { name: '이전 답변 더 보기', exact: true }).click();
    await expect(answer(older)).toBeVisible();
    await chooseOlderAnswer();

    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    const lines = page.getByRole('textbox', { name: '내레이션', exact: true }).first();
    const save = page.getByRole('button', { name: '답변을 초안으로 저장', exact: true });
    const revisedTitle = '오래된 답변을 편집한 달 대본';
    const revisedLine = '망원경으로 달의 바다를 찾아봅니다.';
    await expect(title).toHaveValue('먼저 받은 달빛 대본');
    await title.fill(revisedTitle);
    await lines.fill(revisedLine);
    await expectNoOverflow(page);
    await page.getByRole('button', { name: '다른 답변 고르기', exact: true }).click();
    await expect(save).toHaveCount(0);
    await chooseOlderAnswer();
    await expect(title).toHaveValue(revisedTitle);
    await expect(lines).toHaveValue(revisedLine);
    await page.goto('/channels');
    await page.goBack();
    await expect(title).toHaveValue(revisedTitle);
    await expect(lines).toHaveValue(revisedLine);

    const seen: { body: DraftSave; key: string | undefined; ifMatch: string | undefined }[] = [];
    await page.route('**' + draftApi, async route => {
      const request = route.request();
      const headers = request.headers();
      seen.push({ body: request.postDataJSON() as DraftSave, key: headers['idempotency-key'], ifMatch: headers['if-match'] });
      if (width === 360 && seen.length === 1) {
        const committed = await route.fetch();
        expect(committed.status()).toBe(201);
        return route.fulfill({
          status: 503,
          json: { code: 'INTERNAL_ERROR', message: '테스트 저장 응답 유실', traceId: 'fake-draft', details: [] },
        });
      }
      return route.continue();
    });
    const waitForSave = () => page.waitForResponse(response =>
      new URL(response.url()).pathname === draftApi && response.request().method() === 'POST');
    let expectedRevision = 1;
    let followingVersion = target.version;
    if (width === 1280) {
      const competing = await page.request.patch(contentApi, {
        headers: { 'X-CSRF-Token': csrfToken, 'If-Match': `"${target.version}"` },
        data: { title: '먼저 저장한 대본', scenes: [{ durationMs: 5000, narration: '달을 봅니다.', caption: '달' }] },
      });
      expect(competing.status()).toBe(200);
      followingVersion = (await competing.json() as Content).version;
      expectedRevision = 2;
    }

    const failed = waitForSave();
    await save.click();
    expect((await failed).status()).toBe(width === 360 ? 503 : 409);
    await expect(title).toHaveValue(revisedTitle);
    await expect(lines).toHaveValue(revisedLine);
    if (width === 1280) {
      await page.getByRole('button', { name: '최신 대본 확인', exact: true }).click();
      await page.getByRole('button', { name: '최신 버전을 기준으로 편집 계속', exact: true }).click();
      await expect(title).toHaveValue(revisedTitle);
    } else {
      await page.reload();
      await expect(title).toHaveValue(revisedTitle);
      await expect(lines).toHaveValue(revisedLine);
    }

    const saved = waitForSave();
    if (width === 360) await page.getByRole('button', { name: '같은 저장 다시 확인', exact: true }).click();
    else await save.click();
    expect((await saved).status()).toBe(201);
    await expect(page.getByRole('link', { name: '저장한 대본 검수하기', exact: true }))
      .toHaveAttribute('href', `/contents/view?id=${target.contentId}#script`);
    expect(seen).toHaveLength(2);
    expect(seen[0].key).toBeTruthy();
    expect(seen[1].key).toBeTruthy();
    expect(seen[0].ifMatch).toBe(`"${target.version}"`);
    expect(seen[1].ifMatch).toBe(`"${followingVersion}"`);
    if (width === 360) expect(seen[1].key).toBe(seen[0].key);
    else expect(seen[1].key).not.toBe(seen[0].key);
    expect(seen[1].body).toEqual(seen[0].body);
    expect(seen[1].body).toMatchObject({
      contentId: target.contentId, messageId: older.messageId,
      draft: { title: revisedTitle, scenes: [{ narration: revisedLine }] },
    });

    const current = await page.request.get(contentApi);
    expect(current.status()).toBe(200);
    expect((await current.json() as Content).currentRevision?.revisionNo).toBe(expectedRevision);
    const response = await page.request.get(`${contentApi}/revisions/${expectedRevision}`);
    expect(response.status()).toBe(200);
    const revision = await response.json() as Revision;
    expect(revision.source).toMatchObject({ conversationId: thread.conversationId, messageId: older.messageId, importedFrom: 'OTHER' });
    expect(revision.scenes[0].narration).toBe(revisedLine);
    const original = await page.request.get(threadApi);
    expect(original.status()).toBe(200);
    const originalThread = await original.json() as ConversationDetail;
    expect(originalThread.messages.find(message => message.messageId === older.messageId)?.text).toBe(older.text);
    for (const item of [other, unrelated]) {
      const untouched = await page.request.get(`/api/v1/contents/${item.contentId}`);
      expect(untouched.status()).toBe(200);
      expect((await untouched.json() as Content).currentRevision).toBeNull();
    }
    expect(reads.length).toBeGreaterThan(0);
    expect(reads.every(url => url.pathname === `/api/v1/channels/${target.channelId}/conversations` &&
      url.searchParams.get('contentId') === target.contentId)).toBe(true);
    await expectNoOverflow(page);
  });
}

for (const width of [360, 1280]) {
  const failure = width === 360 ? '저장 응답을 잃어도' : '저장이 충돌해도';
  test(`앱 답변 ${width}px · ${failure} 편집값과 가짜 공급사 출처를 지켜 저장하고 검수로 안내한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page);
    const api = await fixtureApi(page);
    const channelId = await api.channel('앱 답변 검증 채널');
    const target = await api.content(channelId, '앱에서 대본 쓰기');
    const contentApi = `/api/v1/contents/${target.contentId}`;
    await page.goto(`/contents/view?id=${target.contentId}`);
    await page.getByRole('link', { name: '대본 쓰기', exact: true }).click();
    await page.getByRole('button', { name: '앱에서 바로', exact: true }).click();
    const question = page.getByRole('textbox', { name: '직접 쓴 요청', exact: true });
    await question.fill('별을 관측하는 대본을 써 주세요.');
    await page.getByRole('button', { name: 'GPT로 보내기', exact: true }).click();
    await expect(page.getByRole('heading', { name: /답변 검토/ })).toBeVisible();
    const input = page.getByRole('textbox', { name: '내레이션', exact: true }).first();
    await expect(input).toHaveValue(/가짜 공급사의 답변/);
    const narration = '별을 찾으려면 하늘이 어두워질 때까지 기다립니다.';
    await input.fill(narration);

    const sent: { body: DraftSave; key?: string; ifMatch?: string; conversation?: string }[] = [];
    await page.route('**/api/v1/conversations/*/drafts', async route => {
      const request = route.request();
      const headers = request.headers();
      sent.push({
        body: request.postDataJSON() as DraftSave, key: headers['idempotency-key'], ifMatch: headers['if-match'],
        conversation: new URL(request.url()).pathname.split('/').at(-2),
      });
      if (width === 1280 || sent.length > 1) return route.continue();
      // 서버에는 저장하고 응답만 잃는다.
      expect((await route.fetch()).status()).toBe(201);
      return route.abort('connectionreset');
    });
    let following = target.version;
    if (width === 1280) {
      const competing = await page.request.patch(contentApi, {
        headers: { 'X-CSRF-Token': api.csrfToken, 'If-Match': `"${target.version}"` },
        data: { title: '먼저 저장한 대본', scenes: [{ durationMs: 5000, narration: '달을 봅니다.', caption: '달' }] },
      });
      expect(competing.status()).toBe(200);
      following = (await competing.json() as Content).version;
    }
    const save = page.getByRole('button', { name: '답변을 초안으로 저장', exact: true });
    await save.click();
    if (width === 360) {
      await expect(page.getByText(/저장 결과를 확인하지 못했습니다/)).toBeVisible();
      await expectNoOverflow(page);
      await page.reload();
      await expect(input).toHaveValue(narration);
      expect(sent).toHaveLength(1);
      await page.getByRole('button', { name: '같은 저장 다시 확인', exact: true }).click();
    } else {
      await page.getByRole('button', { name: '최신 대본 확인', exact: true }).click();
      await expect(input).toHaveValue(narration);
      await expect(save).toBeDisabled();
      await expectNoOverflow(page);
      await page.getByRole('button', { name: '최신 버전을 기준으로 편집 계속', exact: true }).click();
      await expect(input).toHaveValue(narration);
      await save.click();
    }
    await expect(page.getByRole('link', { name: '저장한 대본 검수하기', exact: true }))
      .toHaveAttribute('href', `/contents/view?id=${target.contentId}#script`);
    await expect(question).toHaveValue('별을 관측하는 대본을 써 주세요.');
    await expectNoOverflow(page);

    const [first, second] = sent;
    expect(sent).toHaveLength(2);
    expect(second.body).toEqual(first.body);
    expect([first.ifMatch, second.ifMatch]).toEqual([`"${target.version}"`, `"${following}"`]);
    expect(first.key).toBeTruthy();
    if (width === 360) expect(second.key).toBe(first.key);
    else expect(second.key).not.toBe(first.key);
    expect(first.body).toMatchObject({ contentId: target.contentId, draft: { scenes: [{ narration }] } });

    const revisionNo = width === 360 ? 1 : 2;
    const current = await page.request.get(contentApi);
    expect((await current.json() as Content).currentRevision?.revisionNo).toBe(revisionNo);
    const saved = await page.request.get(`${contentApi}/revisions/${revisionNo}`);
    expect(saved.status()).toBe(200);
    const revision = await saved.json() as Revision;
    expect(revision.scenes[0].narration).toBe(narration);
    expect(revision.source).toMatchObject({
      conversationId: first.conversation, messageId: first.body.messageId, provider: 'FAKE', importedFrom: null,
    });
  });
}

for (const width of [360, 1280]) {
  test(`요청 복원 ${width}px · 새로고침, 앱 전환과 뒤로 가기에서 소재별로 분리한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    await openLoggedIn(page);
    const api = await fixtureApi(page);
    const channel = await api.channel('요청 복원');
    const first = await api.content(channel, '첫 소재');
    const second = await api.content(channel, '둘째 소재');
    const foreign = await api.content(await api.channel('다른 채널'), '다른 소재');
    const url = (item: Content) => `/scripts?channel=${item.channelId}&id=${item.contentId}`;
    const request = page.getByRole('textbox', { name: '직접 쓴 요청', exact: true });
    const direct = page.getByRole('button', { name: '앱에서 바로', exact: true });
    const sent: string[] = [];
    page.on('request', req => {
      if (req.method() === 'POST' && /\/(messages|drafts|imports)$/.test(req.url())) sent.push(req.url());
    });
    await page.goto(url(first));
    await direct.click();
    await request.fill('첫 요청은 따로 보관');
    await page.reload();
    await expect(request).toHaveValue('첫 요청은 따로 보관');
    await page.getByRole('combobox', { name: '소재', exact: true }).selectOption(second.contentId);
    await expect(request).toHaveCount(0);
    await direct.click();
    await expect(request).toHaveValue('');
    await request.fill('둘째 요청');
    await page.goBack();
    await expect(request).toHaveValue('첫 요청은 따로 보관');
    await page.goto('/scripts');
    await expect(request).toHaveValue('첫 요청은 따로 보관');
    const other = await page.context().newPage();
    await other.goto(new URL(url(foreign), page.url()).href);
    await other.getByRole('button', { name: '앱에서 바로' }).click();
    const foreignRequest = other.getByRole('textbox', { name: '직접 쓴 요청' });
    await expect(foreignRequest).toHaveValue('');
    await foreignRequest.fill('타 채널 요청');
    await page.bringToFront();
    await expect(request).toHaveValue('첫 요청은 따로 보관');
    await page.reload();
    await expect(request).toHaveValue('첫 요청은 따로 보관');
    await other.close();
    await page.goto(url(second));
    await expect(request).toHaveValue('둘째 요청');
    await page.getByRole('button', { name: '요청 유지하고 붙여넣기로 계속' }).click();
    const original = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await original.fill('외부에서 받은 대본');
    await page.reload();
    await expect(original).toHaveValue('외부에서 받은 대본');
    await page.getByRole('button', { name: '요청으로 돌아가기' }).click();
    await expect(request).toHaveValue('둘째 요청');
    await expectNoOverflow(page);
    expect(sent).toEqual([]);
  });
}

for (const width of [360, 1280]) {
  test(`붙여넣기 참고 ${width}px · 원문과 장면 편집은 복원하고 다른 소재로 참고 선택을 넘기지 않는다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const at = '2026-12-01T00:00:00Z';
    const user = { userId: randomUUID(), loginId: 'writer-test', admin: false };
    const channelId = randomUUID();
    const channel = { channelId, slug: 'paste-test', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at };
    const contents = ['달', '별'].map(title => ({
      contentId: randomUUID(), channelId, topic: { topicId: randomUUID(), title },
      state: 'DRAFT', version: 1, currentRevision: null, createdAt: at, updatedAt: at,
    }));
    const threads = contents.map(item => ({
      conversationId: randomUUID(), channelId, contentId: item.contentId, createdBy: user.userId,
      title: item.topic.title + ' 대화', messageCount: 1, createdAt: at, lastMessageAt: at,
    }));
    const requests = contents.map(item => ({
      messageId: randomUUID(), role: 'USER', seq: 1, text: item.topic.title + ' 관측 요청', createdAt: at,
      answer: null, template: null,
    }));
    const template = {
      templateId: randomUUID(), channelId, version: 1, name: '관측 양식', archivedAt: null, body: '{{대상}}의 움직임을 설명하세요.',
    };
    const channelApi = '/api/v1/channels/' + channelId;
    const responses = new Map<string, unknown>([
      ['/api/v1/auth/session', {
        user, csrfToken: 'local', expiresAt: new Date(Date.now() + 3600000).toISOString(),
        mfa: { enrolled: false, pending: false, verifiedAt: null },
      }],
      ['/api/v1/channels', { items: [channel], nextCursor: null }],
      [channelApi + '/contents', { items: contents, nextCursor: null }],
      [channelApi + '/prompt-templates', { items: [template], nextCursor: null }],
      ['/api/v1/prompt-templates/' + template.templateId, template],
    ]);
    contents.forEach((item, index) => {
      responses.set('/api/v1/contents/' + item.contentId, item);
      responses.set(channelApi + '/conversations?contentId=' + item.contentId, { items: threads, nextCursor: null });
      responses.set('/api/v1/conversations/' + threads[index].conversationId, {
        conversation: threads[index], messages: [requests[index]], nextCursor: null,
      });
    });
    const unexpected: string[] = [];
    await page.route('**/api/v1/**', route => {
      const request = route.request();
      const url = new URL(request.url());
      const path = url.pathname + url.search;
      if (request.method() === 'GET' && responses.has(path)) return route.fulfill({ json: responses.get(path) });
      unexpected.push(request.method() + ' ' + path);
      return route.abort();
    });

    await page.goto(`/scripts?channel=${channelId}&id=${contents[0].contentId}`);
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    const narration = page.getByRole('textbox', { name: '내레이션', exact: true });
    const caption = page.getByRole('textbox', { name: '자막', exact: true });
    const details = page.getByText('자막·길이 조정', { exact: true });
    const toggle = page.getByRole('button', { name: '이전 요청과 양식 참고' });
    const conversation = page.getByRole('combobox', { name: '참고할 대화' });
    const request = page.getByRole('combobox', { name: '이전 요청' });
    const form = page.getByRole('combobox', { name: '참고할 양식' });
    const picker = page.getByRole('combobox', { name: '소재', exact: true });
    const paste = page.getByRole('button', { name: '대본 붙여넣기', exact: true });
    const original = JSON.stringify({
      title: '달 관측', scenes: [{ narration: '하늘을 봅니다.', caption: '하늘', durationMs: 5000 }],
    }, null, 2);
    await paste.click();
    await raw.fill(original);
    await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    await title.fill('고친 제목');
    await narration.fill('고친 문장');
    await details.click();
    await caption.fill('고친 자막');
    const expectDraft = async () => {
      await expect(raw).toHaveValue(original);
      await expect(title).toHaveValue('고친 제목');
      await expect(narration).toHaveValue('고친 문장');
      await expect(caption).toHaveValue('고친 자막');
    };
    await toggle.click();
    await conversation.selectOption(threads[0].conversationId);
    await expect(conversation).not.toContainText(threads[1].title);
    await request.selectOption(requests[0].messageId);
    await form.selectOption(template.templateId);
    await expect(page.getByText(template.body, { exact: true })).toBeVisible();
    await expect(page.getByText(requests[0].text, { exact: true })).toBeVisible();
    await expectNoOverflow(page);
    await toggle.click();
    await expect(form).toHaveCount(0);
    await expectDraft();

    await toggle.click();
    await conversation.selectOption(threads[0].conversationId);
    await request.selectOption(requests[0].messageId);
    await form.selectOption(template.templateId);
    await picker.selectOption(contents[1].contentId);
    await paste.click();
    await expect(raw).toHaveValue('');
    await raw.fill('별을 봅니다.');
    await page.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    await toggle.click();
    await expect(conversation).toContainText(threads[1].title);
    await expect(conversation).not.toContainText(threads[0].title);
    await expect(conversation).toHaveValue('');
    await expect(form).toHaveValue('');
    await expect(page.getByText(template.body, { exact: true })).toHaveCount(0);
    await conversation.selectOption(threads[1].conversationId);
    await expect(request).toHaveValue('');
    await expect(request).toContainText(requests[1].text);
    await expect(request).not.toContainText(requests[0].text);
    await expect(narration).toHaveValue('별을 봅니다.');
    await expectNoOverflow(page);
    await picker.selectOption(contents[0].contentId);
    await expect(narration).toHaveValue('고친 문장');
    await details.click();
    await expectDraft();
    await expect(toggle).toHaveAttribute('aria-expanded', 'false');
    expect(unexpected).toEqual([]);
  });
}
