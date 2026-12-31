import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow } from './support';

const at = '2026-12-01T00:00:00Z';
const question = '도시에서는 왜 별이 잘 안 보일까?';
const memo = '가로등을 끈 마을과 비교하기';
const request = '믿을 만한 원문을 찾아 근거와 함께 정리해 줘';
const html = '<img src="https://tracker.example/x.png" onerror="window.hacked = 1">';
const statement = `인공 조명이 밤하늘을 밝힌다 ${html}`;

/** 저장한 순서대로만 다음 응답이 생기는 가짜 서버. 정하지 않은 쓰기는 실패시킨다. */
async function serve(page: Page) {
  const [userId, channelId, candidateId, topicId, conversationId, answerId] = Array.from({ length: 6 }, () => randomUUID());
  const csrfToken = 'c'.repeat(64);
  const answerText = JSON.stringify({ claims: [{ statement }] });
  const writes: string[] = [];
  const messages: object[] = [];
  let status = '';
  let talking = false;
  let saved = false;

  const candidate = () => ({
    candidateId, channelId, question, memo, status, topicId: status === 'SELECTED' ? topicId : null,
    score: { version: 'v1', points: 0, knownMaximum: 0, components: [] }, createdAt: at, updatedAt: at, selectedAt: null,
  });
  const conversation = () => ({
    conversationId, channelId, contentId: null, title: messages.length ? '별 조사' : null, createdBy: userId,
    messageCount: messages.length, createdAt: at, lastMessageAt: null,
  });
  const research = () => ({ researchRevision: 1, checkedAt: at, omittedRefutationCount: 0, omittedRefutations: [], claims: [{
    claimId: randomUUID(), version: 1, statement, scope: '도시', type: 'FACT', verificationStatus: 'UNAVAILABLE', evidence: [{
      sourceVersionId: randomUUID(), locator: '셋째 문단', relation: 'SUPPORTS', url: 'https://source.example/night',
      provider: 'HTTP', versionNo: 1, fetchedAt: at, review: null,
    }],
  }] });

  const outside: string[] = [];
  // 나중에 등록한 규칙이 먼저 걸린다. 화면과 API 말고는 아무 데도 보내지 않는다
  await page.route('**/*', route => {
    const url = new URL(route.request().url());
    if (url.origin === 'http://127.0.0.1:3000') return route.continue();
    outside.push(url.href);
    return route.abort();
  });
  await page.route('**/api/v1/**', route => {
    const sent = route.request();
    const url = new URL(sent.url());
    const path = url.pathname.slice('/api/v1'.length);
    const reply = (json: unknown, code = 200) => route.fulfill({ status: code, json });
    const list = (...items: unknown[]) => reply({ items, nextCursor: null });
    if (sent.method() === 'GET') {
      if (path === '/auth/session') return reply({
        user: { userId, loginId: 'tester', admin: false }, mfa: { enrolled: false, pending: false },
        csrfToken, expiresAt: new Date(Date.now() + 3600000).toISOString(),
      });
      if (path === '/channels') return list(...(url.searchParams.has('archived') ? [] : [{ channelId, slug: 'stars', name: '별 채널', createdAt: at }]));
      if (path === `/channels/${channelId}/topic-candidates`) {
        const wanted = url.searchParams.get('status');
        return list(...(status && (!wanted || wanted === status) ? [candidate()] : []));
      }
      if (path === `/topic-candidates/${candidateId}`) return reply({ candidate: candidate(), signals: [] });
      if (path === `/channels/${channelId}/conversations`) return list(...(talking ? [conversation()] : []));
      if (path === `/conversations/${conversationId}`) return reply({ conversation: conversation(), messages, nextCursor: null });
      if (path === `/conversations/${conversationId}/prompt-export`) {
        expect(['SCRIPT_DRAFT', 'RESEARCH_DRAFT']).toContain(url.searchParams.get('format'));
        return reply({ text: '프롬프트\n', question: null, omittedMessages: 0, outputRule: `형식 ${url.searchParams.get('format')}` });
      }
      if (path === `/channels/${channelId}/writing-style`) return reply({ channelId, version: 0, tone: '', audience: '', bannedPhrases: [] });
      if (path === `/topics/${topicId}/research`) return reply(saved
        ? { topicId, latestRevision: 1, research: research() } : { topicId, latestRevision: null, research: null });
      if (/\/(contents|prompt-templates|topic-sources|discovery-runs)$/.test(path)) return list();
      return reply({ code: 'RESOURCE_NOT_FOUND', message: '없음', details: [], traceId: 'test' }, 404);
    }

    expect(sent.method()).toBe('POST');
    expect(sent.headers()['x-csrf-token']).toBe(csrfToken);
    expect(sent.headers()['idempotency-key']).toBeTruthy();
    const step = path.split('/').at(-1)!;
    writes.push(step);
    if (path === `/channels/${channelId}/topic-candidates`) {
      expect(sent.postDataJSON()).toMatchObject({ kind: 'IDEA', question, memo });
      status = 'OPEN';
      return reply({ merged: false, candidate: candidate() }, 201);
    }
    if (path === `/topic-candidates/${candidateId}/select`) {
      status = 'SELECTED';
      return reply(candidate());
    }
    if (path === `/channels/${channelId}/conversations`) {
      talking = true;
      return reply(conversation(), 201);
    }
    if (path === `/conversations/${conversationId}/messages`) {
      const { text } = sent.postDataJSON() as { text: string };
      expect(text).toContain(request);
      expect(text).toContain('형식 RESEARCH_DRAFT');
      const userMessage = { messageId: randomUUID(), seq: 1, role: 'USER', text, createdAt: at, answer: null, template: null };
      const answer = { state: 'COMPLETED', reason: null, provider: 'CHATGPT', model: 'gpt-test', omittedMessages: 0,
        stopRequested: false, finishedAt: at, importedFrom: null };
      const message = { messageId: answerId, seq: 2, role: 'ASSISTANT', text: answerText, createdAt: at, answer, template: null };
      messages.push(userMessage, message);
      const streaming = { ...message, text: '', answer: { ...answer, state: 'STREAMING', finishedAt: null } };
      const event = (name: string, data: object) => `event: ${name}\ndata: ${JSON.stringify(data)}\n\n`;
      return route.fulfill({ contentType: 'text/event-stream',
        body: event('accepted', { userMessage, answer: streaming }) + event('finished', { message }) });
    }
    if (path === `/conversations/${conversationId}/research-drafts`) {
      expect(sent.postDataJSON()).toEqual({ messageId: answerId, topicId });
      saved = true;
      return reply({ topicId, researchRevision: 1, claimCount: 1, evidenceCount: 1, carriedEvidenceCount: 0 }, 201);
    }
    return route.abort();
  });
  return { channelId, candidateId, topicId, conversationId, writes, outside };
}

for (const width of [360, 1280]) {
  test(`${width}px 메모를 저장하고 GPT 조사를 시작해 근거를 확인한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const { channelId, candidateId, topicId, conversationId, writes, outside } = await serve(page);

    await page.goto(`/ideas?id=${channelId}`);
    const note = page.getByLabel('아이디어 메모');
    await note.fill(`${question}\n${memo}`);
    await page.getByRole('button', { name: '후보로 저장' }).click();
    const review = page.getByRole('region', { name: '후보 상세' });
    await expect(review.getByRole('link', { name: '근거 확인' })).toHaveCount(0);
    await review.getByRole('button', { name: '선택', exact: true }).click();
    // 아직 조사하지 않은 주제는 빈 근거로 보이지 않는다
    await review.getByRole('link', { name: '근거 확인' }).click();
    await expect(page).toHaveURL(`/topics/research?id=${topicId}&candidate=${candidateId}`);
    await expect(page.getByText('아직 이 주제를 조사한 적이 없습니다.')).toBeVisible();
    await expectNoOverflow(page);
    await page.goBack();

    await page.getByLabel('후보 상태').selectOption('SELECTED');
    await page.getByRole('button', { name: new RegExp(question.slice(0, -1)) }).click();
    await review.getByRole('button', { name: '메모로 가져오기' }).click();
    await expect(note).toHaveValue(`${question}\n${memo}`);
    await page.getByRole('button', { name: 'GPT 초안 열기' }).click();
    await expect(page).toHaveURL(`/conversations/view?id=${conversationId}`);
    await expect(page.getByLabel('메시지')).toHaveValue(`${question}\n${memo}`);
    await expectNoOverflow(page);

    await page.getByRole('link', { name: '대화 목록' }).click();
    await page.getByRole('link', { name: '프롬프트와 초안 작업실' }).click();
    await page.getByLabel('작업할 대화').selectOption(conversationId);
    await page.getByLabel('답변 형식').selectOption('RESEARCH_DRAFT');
    await page.getByLabel('직접 쓴 요청').fill(`${question}\n${memo}\n${request}`);
    expect(writes).toEqual(['topic-candidates', 'select', 'conversations']);
    await page.getByRole('button', { name: 'GPT로 보내기' }).click();

    const panel = page.getByRole('region', { name: '조사 회차로 저장' });
    await expect(panel.getByText(/저장할 답변 · 2번째 메시지/)).toBeVisible();
    await expect(page.getByLabel('답변 형식')).toHaveValue('RESEARCH_DRAFT');
    await panel.getByLabel('저장할 주제').selectOption(topicId);
    await expectNoOverflow(page);
    // 답변을 받은 것만으로는 저장하지 않는다
    expect(writes.at(-1)).toBe('messages');
    await panel.getByRole('button', { name: '조사 회차로 저장' }).click();
    await expect(panel.getByText('조사 회차 1 저장 · 주장 1개 · 근거 1개')).toBeVisible();

    await panel.getByRole('link', { name: '근거 확인' }).click();
    await expect(page).toHaveURL(`/topics/research?id=${topicId}&revision=1`);
    await expect(page.getByRole('heading', { name: '주장 1 원문 대조 전' })).toBeVisible();
    await expect(page.getByRole('region', { name: '주장 목록' }).getByText(statement)).toBeVisible();
    await expect(page.getByText('검토 전', { exact: true })).toBeVisible();
    await expect(page.getByRole('link', { name: 'source.example' })).toHaveAttribute('href', 'https://source.example/night');
    await expectNoOverflow(page);

    expect(writes).toEqual(['topic-candidates', 'select', 'conversations', 'messages', 'research-drafts']);
    await expect(page.getByRole('main').locator('script, img, iframe')).toHaveCount(0);
    expect(await page.evaluate(() => 'hacked' in window)).toBe(false);
    expect(outside).toEqual([]);
  });
}
