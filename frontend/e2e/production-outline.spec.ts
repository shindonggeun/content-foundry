import { randomUUID } from 'node:crypto';
import { expect, test, type Page } from '@playwright/test';
import { expectNoOverflow, logIn, newSlug } from './support';

async function openPaste(page: Page) {
  await logIn(page, '/scripts');
  const session = await page.request.get('/api/v1/auth/session');
  const { csrfToken } = await session.json();
  async function create(path: string, data?: object) {
    const response = await page.request.post('/api/v1/' + path, {
      headers: { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': randomUUID() }, data,
    });
    expect(response.status()).toBe(201);
    return response.json();
  }
  const { channelId } = await create('channels', { slug: newSlug(), locale: 'ko-KR', zoneId: 'Asia/Seoul' });
  const { topicId } = await create(`channels/${channelId}/topics`, { title: '지구 관측' });
  const { contentId } = await create(`topics/${topicId}/contents`);
  await page.reload();
  await page.getByRole('combobox', { name: '채널', exact: true }).selectOption(channelId);
  await page.getByRole('combobox', { name: '소재', exact: true }).selectOption(contentId);
  await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
  return contentId;
}

const durations = [8, 5, 5, 6, 8, 6, 9, 9, 9, 7, 7];
const time = (n: number) => new Date(n * 1000).toISOString().slice(14, 19);
const narration = (n: number) => `관측 지점 ${n}에서 지구를 봅니다.\n바다가 보입니다.`;
const common = '9:16 · 1080×1920 · 30fps · 목표 79초\n남색과 금빛을 사용하고 위성 디자인을 동일하게 유지한다.';
const visual = (n: number) => `푸른 바다 위의 위성 ${n}호를 따라 카메라가 이동한다.`;
const outline = [
  '## 제목 후보', '- 우주에서 바라본 지구', '## 공통 제작 지침', common,
  ...durations.map((seconds, index) => {
    const start = durations.slice(0, index).reduce((a, b) => a + b, 0);
    return [
      `### SCENE ${String(index + 1).padStart(2, '0')} | ${time(start)}~${time(start + seconds)}`,
      `**나레이션:** ${narration(index + 1)}`, `**영상:** ${visual(index + 1)}`, `**강조 자막:** 관측점 ${index + 1}번`,
      `**효과음 및 전환:** 바람 소리 ${index + 1}번 · 전환 ${index + 1}번`,
    ].join('\n');
  }),
].join('\n\n');

for (const width of [360, 1280]) {
  test(`제작안 ${width}px · 원문을 보존하고 계획 시간과 읽을 문장만 대본에 반영한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const contentId = await openPaste(page);
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    const preview = page.getByRole('region', { name: '제작안 미리보기' });
    await raw.fill('SCENE 01 | 00:00~\n영상: 하늘\nSCENE 01 | 00:08~00:10\n내레이션: 달');
    await expect(preview.getByRole('status')).toBeVisible();
    await expect(preview.getByText('확인된 계획 시간')).toBeVisible();
    if (width === 360) {
      await raw.selectText();
      await raw.evaluate((field, source) => {
        const clipboardData = new DataTransfer();
        clipboardData.setData('text/plain', source);
        field.dispatchEvent(new ClipboardEvent('paste', { bubbles: true, cancelable: true, clipboardData }));
      }, outline.replaceAll('\n', '\r\n'));
    } else await raw.fill(outline);
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    await expect(preview.getByText('전체 추정 낭독 시간')).toBeVisible();
    await expect(preview.getByText('우주에서 바라본 지구')).toBeVisible();
    await preview.getByText('공통 제작 지침').click();
    await expect(preview.getByText('9:16 · 1080×1920 · 30fps')).toBeVisible();
    await preview.getByText('연출 정보', { exact: true }).first().click();
    await expect(preview.getByText('바람 소리').first()).toBeVisible();
    await expect(preview.getByRole('heading', { name: /^장면 / })).toHaveCount(11);
    await expectNoOverflow(page);
    await preview.getByRole('button', { name: '다음 · 장면 검토하기' }).click();
    const title = page.getByRole('textbox', { name: '대본 제목', exact: true });
    await expect(title).toHaveValue('지구 관측');
    await title.fill('내가 정한 제목');
    await page.reload();
    await expect(raw).toHaveValue(outline);
    await expect(title).toHaveValue('내가 정한 제목');
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    const saved = page.waitForResponse(response => response.request().method() === 'PATCH' &&
      new URL(response.url()).pathname === `/api/v1/contents/${contentId}`);
    await page.getByRole('button', { name: '새 버전으로 저장', exact: true }).click();
    const response = await saved;
    expect(response.status()).toBe(200);
    expect(response.request().postDataJSON()).toEqual({
      title: '내가 정한 제목',
      scenes: durations.map((seconds, i) => ({
        narration: narration(i + 1), caption: narration(i + 1), durationMs: seconds * 1000,
        imagePrompt: null, videoPrompt: null,
      })),
    });
    const revision = await page.request.get(`/api/v1/contents/${contentId}/revisions/1`);
    expect(revision.status()).toBe(200);
    expect((await revision.json()).scenes).toMatchObject(durations.map((seconds, i) => ({
      narration: narration(i + 1), durationMs: seconds * 1000,
    })));
    await expect(raw).toHaveValue(outline);
    await expectNoOverflow(page);
  });
}

for (const width of [360, 1280]) {
  test(`장면별 연출 ${width}px · 공통 스타일을 유지하고 선택한 장면의 지시만 복사한다`, async ({ page }) => {
    await page.setViewportSize({ width, height: 800 });
    const channelId = randomUUID();
    const contentId = randomUUID();
    const at = '2026-12-30T00:00:00Z';
    const channel = { channelId, slug: 'outline', locale: 'ko-KR', zoneId: 'Asia/Seoul', createdAt: at };
    const content = {
      contentId, channelId, topic: { topicId: randomUUID(), title: '지구 관측' },
      state: 'DRAFT', version: 1, currentRevision: null, createdAt: at, updatedAt: at,
    };
    const responses = new Map<string, unknown>([
      ['/api/v1/auth/session', {
        user: { userId: randomUUID(), loginId: 'local', admin: false }, csrfToken: 'local',
        expiresAt: new Date(Date.now() + 3600000).toISOString(), mfa: { enrolled: false, pending: false, verifiedAt: null },
      }],
      ['/api/v1/channels', { items: [channel], nextCursor: null }],
      [`/api/v1/channels/${channelId}/contents`, { items: [content], nextCursor: null }],
      [`/api/v1/contents/${contentId}`, content],
    ]);
    const unexpected: string[] = [];
    await page.route('**/api/v1/**', route => {
      const request = route.request();
      const path = new URL(request.url()).pathname;
      if (request.method() === 'GET' && responses.has(path)) return route.fulfill({ json: responses.get(path) });
      unexpected.push(request.method() + ' ' + path);
      return route.abort();
    });
    await page.addInitScript(() => {
      let copied = '';
      Object.defineProperty(navigator, 'clipboard', { value: {
        writeText: async (value: string) => { copied = value; },
        readText: async () => copied,
      } });
    });
    await page.goto(`/scripts?channel=${channelId}&id=${contentId}`);
    await page.getByRole('button', { name: '대본 붙여넣기', exact: true }).click();
    const raw = page.getByRole('textbox', { name: '대본 원문', exact: true });
    await raw.fill(outline);
    const preview = page.getByRole('region', { name: '제작안 미리보기' });
    await expect(preview.getByText('79초', { exact: true })).toBeVisible();
    const directions = preview.getByText('연출 정보', { exact: true });
    await expect(directions).toHaveCount(11);

    async function copy(label: string, n: number) {
      const field = preview.getByRole('textbox', { name: label + ' 프롬프트', exact: true });
      const text = await field.inputValue();
      await preview.getByRole('button', { name: label + ' 프롬프트 복사', exact: true }).click();
      expect(await page.evaluate(() => navigator.clipboard.readText())).toBe(text);
      expect(text).toContain(common);
      expect(text).toContain(visual(n));
      if (label === '영상') expect(text).toContain(`이 장면의 계획 시간은 ${durations[n - 1]}초다.`);
      for (let i = 1; i <= 11; i++) if (i !== n) expect(text).not.toContain(visual(i));
      expect(text).not.toMatch(/관측점|바람 소리|전환|관측 지점|우주에서 바라본 지구/);
      return text;
    }

    for (const n of [1, 7, 11]) {
      await directions.nth(n - 1).click();
      await expect(preview.getByText(`관측점 ${n}번`, { exact: true })).toBeVisible();
      await expect(preview.getByText(`바람 소리 ${n}번 · 전환 ${n}번`)).toBeVisible();
      await expect(preview.getByRole('heading', { name: '후반 작업' })).toHaveCount(1);
      expect(await copy('시작 이미지', n)).toContain('참조 이미지');
      expect(await copy('영상', n)).toContain('시작 프레임');
      await expectNoOverflow(page);
      await preview.getByRole('button', { name: '텍스트로 영상 만들기' }).click();
      expect(await copy('영상', n)).not.toContain('시작 프레임');
      await expectNoOverflow(page);
    }
    await expect(raw).toHaveValue(outline);
    expect(unexpected).toEqual([]);
  });
}
