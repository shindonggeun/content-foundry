import { randomUUID } from 'node:crypto';
import { expect, test } from '@playwright/test';
import { expectNoOverflow } from './support';

for (const width of [360, 1280]) {
  test(`${width}px GPT 작업실에서 고른 답변을 조사 회차로 저장한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const userId = randomUUID();
    const channelId = randomUUID();
    const conversationId = randomUUID();
    const topicId = randomUUID();
    const createdAt = new Date().toISOString();
    const csrfToken = 'b'.repeat(64);
    const title = '도시에서는왜별이잘안보일까'.repeat(6);
    const conversation = { conversationId, channelId, contentId: null, title: '별 조사', createdBy: userId, messageCount: 4,
      createdAt, lastMessageAt: createdAt };
    const message = (seq: number, text: string) => ({ messageId: randomUUID(), seq, text, createdAt, template: null,
      role: seq % 2 ? 'USER' : 'ASSISTANT', answer: seq % 2 ? null : { state: 'COMPLETED', reason: null, provider: 'CHATGPT',
        model: 'gpt-test', omittedMessages: 0, stopRequested: false, finishedAt: createdAt, importedFrom: null } });
    const messages = [message(1, '조사해 줘'), message(2, '{"claims":[{"statement":"먼저 찾은 주장"}]}'),
      message(3, '더 찾아 줘'), message(4, '{"claims":[{"statement":"나중에 찾은 주장"}]}')];
    const keys: string[] = [];
    await page.route('**/api/v1/**', async route => {
      const request = route.request();
      const url = new URL(request.url());
      const path = url.pathname.slice('/api/v1'.length);
      const list = (...items: unknown[]) => route.fulfill({ json: { items, nextCursor: null } });
      if (path === '/auth/session') return route.fulfill({ json: {
        user: { userId, loginId: 'tester', admin: false },
        mfa: { enrolled: false, pending: false }, csrfToken, expiresAt: new Date(Date.now() + 3600000).toISOString(),
      } });
      if (path === '/channels') return list(...(url.searchParams.has('archived') ? [] : [{ channelId, slug: 'stars', name: '별 채널', createdAt }]));
      if (path === `/channels/${channelId}/conversations`) return list(conversation);
      if (path === `/channels/${channelId}/contents` || path === `/channels/${channelId}/prompt-templates`) return list();
      if (path === `/channels/${channelId}/writing-style`) return route.fulfill({ json: { channelId, version: 0, tone: '', audience: '', bannedPhrases: [] } });
      if (path === `/channels/${channelId}/topic-candidates`) {
        expect(url.searchParams.get('status')).toBe('SELECTED');
        return list({ candidateId: randomUUID(), channelId, question: title, status: 'SELECTED', topicId });
      }
      if (path === `/conversations/${conversationId}`) return route.fulfill({ json: { conversation, messages, nextCursor: null } });
      if (path === `/conversations/${conversationId}/prompt-export`) {
        return route.fulfill({ json: { text: '프롬프트\n', question: null, omittedMessages: 0, outputRule: '형식' } });
      }
      if (path === `/conversations/${conversationId}/research-drafts`) {
        expect(request.method()).toBe('POST');
        expect(request.headers()['x-csrf-token']).toBe(csrfToken);
        keys.push(request.headers()['idempotency-key']);
        const body = request.postDataJSON() as { messageId: string };
        if (keys.length === 1) {
          expect(body).toEqual({ messageId: messages[3].messageId, topicId });
          return route.fulfill({ status: 422, json: { code: 'UNPROCESSABLE_REQUEST', message: '저장할 수 없습니다', traceId: 'test',
            details: [{ path: '/answer/claims/0/evidence/1/url', reason: '이 대화에서 읽은 원문이 아닙니다' }] } });
        }
        expect(body).toEqual({ messageId: messages[1].messageId, topicId });
        return route.fulfill({ status: 201, json: { topicId, researchRevision: 2, claimCount: 1, evidenceCount: 3, carriedEvidenceCount: 1 } });
      }
      return route.fulfill({ status: 404 });
    });

    await page.goto(`/channels/conversations?id=${channelId}&draft=1`);
    await page.getByLabel('작업할 대화').selectOption(conversationId);
    const panel = page.getByRole('region', { name: '조사 회차로 저장' });
    const save = panel.getByRole('button', { name: '조사 회차로 저장' });
    await expect(panel.getByLabel('저장할 주제')).toHaveValue('');
    await expect(save).toBeDisabled();
    await panel.getByLabel('저장할 주제').selectOption(topicId);
    // 고르지 않은 채 다시 읽은 새 답변은 확인받기 전에 저장하지 않는다
    messages.push(message(5, '한 번 더'), message(6, '{"claims":[{"statement":"다시 읽어 들어온 주장"}]}'));
    await page.evaluate(() => window.dispatchEvent(new Event('visibilitychange')));
    await expect(panel.getByText(/저장할 답변이 바뀌었습니다/)).toBeVisible();
    await expect(save).toBeDisabled();
    expect((await panel.getByRole('button', { name: '이 답변으로 계속' }).boundingBox())!.height).toBeGreaterThanOrEqual(44);
    await expectNoOverflow(page);
    await page.getByLabel('저장할 답변').selectOption(messages[3].messageId);
    expect(keys).toHaveLength(0);
    await save.click();
    await expect(panel.getByText('주장 1 · 근거 2 · 원문 주소')).toBeVisible();
    await expect(panel.getByText('이 대화에서 읽은 원문이 아닙니다')).toBeVisible();
    await expectNoOverflow(page);

    await page.getByLabel('저장할 답변').selectOption(messages[1].messageId);
    await expect(panel.getByRole('alert')).toHaveCount(0);
    await save.click();
    await expect(panel.getByText('조사 회차 2 저장 · 주장 1개 · 근거 3개')).toBeVisible();
    await expect(panel.getByText(/이전 반박 근거 1개를 이어 붙였습니다/)).toBeVisible();
    await expect(save).toBeDisabled();
    const link = panel.getByRole('link', { name: '근거 확인' });
    await expect(link).toHaveAttribute('href', `/topics/research?id=${topicId}&revision=2`);
    for (const target of [link, save, panel.getByLabel('저장할 주제')]) {
      expect((await target.boundingBox())!.height).toBeGreaterThanOrEqual(44);
    }
    await expectNoOverflow(page);
    expect(new Set(keys).size).toBe(2);
  });
}
