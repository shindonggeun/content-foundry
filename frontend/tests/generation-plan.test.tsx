import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import type { ErrorCode, Session } from '@/api/client';
import type { GenerationPlanOption, GenerationPlanPreview } from '@/api/generation-plans';
import type { Content } from '@/api/conversations';
import { ContentView } from '@/components/content-view';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));
afterEach(() => void vi.useRealTimers());

const REVISION_ID = revision().revisionId;
const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const PLANS = `POST /api/v1/revisions/${REVISION_ID}/generation-plans`;
const DECISIONS = `GET /api/v1/revisions/${REVISION_ID}/script-approvals`;
const HOUR = 3_600_000;
const inFuture = (ms = HOUR) => new Date(Date.now() + ms).toISOString();

const video = (values: Partial<GenerationPlanOption> = {}): GenerationPlanOption => ({
  mode: 'AI_VIDEO_INCLUDED', videoSeconds: 15, imageCount: 5, speechCharacters: 1300,
  videoCreditsUsd: '1.05', imageCreditsUsd: '0.265', refusal: null, planHash: 'a'.repeat(64), expiresAt: inFuture(), ...values,
});
const image = (values: Partial<GenerationPlanOption> = {}): GenerationPlanOption => ({
  ...video(), mode: 'IMAGE_CENTRIC', videoSeconds: 0, imageCount: 8, videoCreditsUsd: '0', imageCreditsUsd: '0.424', ...values,
});
const no = (refusal: GenerationPlanOption['refusal']) => ({ refusal, planHash: null, expiresAt: null });

const plans = (values: Partial<GenerationPlanPreview> = {}): GenerationPlanPreview => ({
  revisionId: REVISION_ID, contentVersion: 4, scriptApprovalId: '11111111-2222-4333-8444-555555555555',
  selectedMode: 'IMAGE_CENTRIC', plans: [video(no('EXHAUSTED')), image()], ...values,
});

function open(answer: () => Response | Promise<Response>, values: Partial<Content> = {}, user: Partial<Session['user']> = {}) {
  const server = { content: withScript('주제', { state: 'ASSETS_PENDING', version: 4, ...values }) };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session(user)),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [`GET /api/v1/channels/${CHANNEL_ID}/production-settings`]: () => failure(404, 'RESOURCE_NOT_FOUND'),
    [VIEW]: () => reply(200, server.content),
    [`${VIEW}/revisions/3`]: () => reply(200, revision()),
    [`${VIEW}/revisions/2`]: () => reply(200, { ...revision(), revisionNo: 2 }),
    [DECISIONS]: () => reply(200, { items: [], effectiveApprovalId: null, reapproval: null }),
    [PLANS]: answer,
  });
  const app = renderApp(<ContentView />);
  return {
    ...app, api, server,
    sent: () => api.callsTo(PLANS).map(({ init }) => new Headers(init.headers)),
    reload: () => act(() => app.client.invalidateQueries({ queryKey: ['content'] })),
  };
}

const region = () => screen.findByRole('region', { name: '제작 계획 미리보기' });
const card = (name: string) => within(screen.getByRole('heading', { name }).closest('li')!);
const checkButton = async () => within(await region()).getByRole('button', { name: /예상 사용량 확인|다시 확인/ });
const errorCode = (code: ErrorCode) => screen.findByText(new RegExp(`· ${code}$`));

test('승인한 현재 대본이 있을 때만 구역을 보이고 누르기 전에는 보내지 않는다', async () => {
  const { sent, server, reload } = open(() => reply(200, plans()));
  within(await region()).getByText('이 결과는 제작 승인이나 한도 예약이 아니며, 제작을 시작하지 않습니다.');
  expect(screen.queryByRole('button', { name: /제작 승인|제작 시작/ })).toBeNull();
  expect(sent()).toHaveLength(0);
  for (const [version, values] of [{ state: 'AWAITING_SCRIPT_REVIEW' }, { state: 'RENDER_READY' }, { currentRevision: null }].entries()) {
    server.content = withScript('주제', { state: 'ASSETS_PENDING', version: 5 + version, ...values } as Partial<Content>);
    await reload();
    await waitFor(() => expect(screen.queryByRole('region', { name: '제작 계획 미리보기' })).toBeNull());
  }
  server.content = withScript('주제', { state: 'ASSETS_PENDING', version: 9, archivedAt: '2026-10-05T00:00:00Z' });
  await reload();
  await screen.findByText(/보관한 콘텐츠입니다/);
  expect(screen.queryByRole('region', { name: '제작 계획 미리보기' })).toBeNull();
});

test('본문 없이 콘텐츠 버전과 토큰을 보내고 두 안을 응답 순서대로 구별해 보인다', async () => {
  const { user, api, sent } = open(() => reply(200, plans()));
  await user.click(await checkButton());
  await screen.findByText('한도에 맞는 안 중 대본을 승인할 때의 우선순위가 가장 높은 안: 이미지 중심');
  expect(api.callsTo(PLANS)[0]!.init.body).toBeUndefined();
  expect([sent()[0]!.get('If-Match'), sent()[0]!.get('X-CSRF-Token')]).toEqual(['"4"', 'csrf-1']);
  expect(within(await region()).getAllByRole('heading', { level: 3 }).map((node) => node.textContent)).toEqual(['AI 영상 포함', '이미지 중심']);
  const refused = card('AI 영상 포함');
  for (const text of ['한도 부족', '예상 사용량이 남은 한도보다 많습니다.', '15초', '5장', '약 1,300자', '최대 1.05 USD', '최대 0.265 USD']) refused.getByText(text);
  expect(refused.queryByText('만료')).toBeNull();
  const fits = card('이미지 중심');
  for (const text of ['확인한 때 한도에 맞음', '0초', '8장', '쓰지 않음(0)', '최대 0.424 USD', '만료']) fits.getByText(text);
  screen.getByText(/더하지 않습니다\. 음성 글자 수는 상한이 아니라 어림값이고, 장면 영상의 목소리를 쓰는 채널도/);
  screen.getByText(/이 기기에서 결과를 받은 시각/);
  // 해시는 사람에게 뜻이 없고, 두 계정의 크레딧은 더하지 않는다
  expect((await region()).textContent).not.toMatch(/a{64}|1\.315/);
});

test('모르는 크레딧은 0 이 아니라 알 수 없음이고 긴 소수도 그대로 보인다', async () => {
  const { user } = open(() => reply(200, plans({
    selectedMode: null,
    plans: [video({ ...no('CONFIGURATION_MISSING'), videoCreditsUsd: null, imageCreditsUsd: null }),
      image({ ...no('EXHAUSTED'), imageCreditsUsd: '12345678901234567890.123456789' })],
  })));
  await user.click(await checkButton());
  await screen.findByText('한도에 맞는다고 확인된 안이 없습니다. 안마다 이유를 확인하세요.');
  expect(card('AI 영상 포함').getAllByText('알 수 없음')).toHaveLength(2);
  card('이미지 중심').getByText('최대 12345678901234567890.123456789 USD');
});

const refusals = [
  ['CONFIGURATION_MISSING', '서버 설정 필요', /서버 관리자/, false], ['PRICE_UNAVAILABLE', '가격 확인 안 됨', /서버 관리자/, false],
  ['INVALID_DEMAND', '계산할 수 없음', /서버 관리자/, false], ['ACCOUNT_MISMATCH', '계정 설정 오류', /서버 관리자/, false],
  ['ACCOUNT_DISABLED', '계정 꺼짐', /서버 관리자/, false], ['POOL_MISMATCH', '한도 설정 오류', /서버 관리자/, false],
  ['POOL_INACTIVE', '한도 기간 아님', /서버에 지정한 한도도 새 기간의 것으로/, true], ['POOL_BLOCKED', '한도 차단됨', /‘한도’ 화면/, true],
  ['OBSERVATION_MISSING', '한도를 모름', /남은 양을 보고 ‘한도’ 화면에 입력/, true],
  ['OBSERVATION_STALE', '한도를 모름', /남은 양을 다시 입력/, true],
  ['OBSERVATION_FUTURE', '한도를 모름', /그 시각이 지난 뒤/, true], ['EXHAUSTED', '한도 부족', /앱의 상한/, true],
] as const;

test.each(refusals)('거절 사유 %s 의 이유와 할 일을 보인다', async (code, kind, todo, quotas) => {
  const { user } = open(() => reply(200, plans({ selectedMode: null, plans: [video(no(code)), image(no(code))] })));
  await user.click(await checkButton());
  await screen.findByText(/확인된 안이 없습니다/);
  card('이미지 중심').getByText(kind);
  card('이미지 중심').getByText(todo);
  expect(screen.queryByText(new RegExp(code))).toBeNull();
  expect(screen.queryByText('확인한 때 한도에 맞음')).toBeNull();
  const link = screen.queryByRole('link', { name: '한도 화면 열기' });
  expect(link?.getAttribute('href') ?? null).toBe(quotas ? '/quotas' : null);
});

test('관리자가 아니면 한도 화면 링크를 보이지 않는다', async () => {
  const { user } = open(() => reply(200, plans()), {}, { admin: false });
  await user.click(await checkButton());
  await screen.findByText('한도 부족');
  screen.getByText(/관리자가 ‘한도’ 화면에서/);
  expect(screen.queryByRole('link', { name: '한도 화면 열기' })).toBeNull();
});

test('영상 장면이 없거나 길이가 벗어난 것은 서버 설정이 아니라 대본에서 고친다', async () => {
  let answer = video({ ...no('INVALID_DEMAND'), videoSeconds: 0, videoCreditsUsd: '0' });
  const { user } = open(() => reply(200, plans({ plans: [answer, image()] })));
  await user.click(await checkButton());
  await screen.findByText(/3~15초를 벗어났습니다/);
  answer = video({ ...no('INVALID_DEMAND'), videoCreditsUsd: null, imageCreditsUsd: null });
  await user.click(await checkButton());
  await screen.findByText(/3~15초를 벗어났습니다/);
  card('AI 영상 포함').getByText('15초');
  answer = video(no('INVALID_DEMAND'));
  await user.click(await checkButton());
  await screen.findByText('계산할 수 없음');
});

test('모르는 사유와 만료 없는 충족안은 가능하다고 보이지 않는다', async () => {
  const { user } = open(() => reply(200, plans({
    selectedMode: 'IMAGE_CENTRIC', plans: [video(no('NEW_REASON' as 'EXHAUSTED')), image({ expiresAt: null })],
  })));
  await user.click(await checkButton());
  await screen.findByText(/모르는 사유입니다: NEW_REASON/);
  card('이미지 중심').getByText('확인할 수 없음');
  expect(screen.queryByText(/확인한 때|가장 높은 안/)).toBeNull();
});

test('한도에 맞지만 우선순위에 없는 안은 고를 안이 없는 것과 구별한다', async () => {
  const { user } = open(() => reply(200, plans({ selectedMode: null })));
  await user.click(await checkButton());
  await screen.findByText(/한도에 맞는 안\(이미지 중심\)이 대본을 승인할 때의 채널 제작 우선순위에 없습니다/);
  screen.getByText(/제작 우선순위만 바꾼 것은 고치지 않고 다시 승인할 수 없습니다/);
  card('이미지 중심').getByText('확인한 때 한도에 맞음');
  expect(screen.queryByText(/확인된 안이 없습니다|가장 높은 안/)).toBeNull();
});

test('화면을 켜 둔 사이 만료 시각이 지나면 안마다 가능 표시를 거둔다', async () => {
  const { user } = open(() => reply(200, plans({ plans: [video({ expiresAt: inFuture(2 * HOUR) }), image({ expiresAt: inFuture() })] })));
  const button = await checkButton();
  vi.useFakeTimers({ now: Date.now(), toFake: ['Date', 'setInterval', 'clearInterval'] });
  await user.click(button);
  await screen.findByText(/가장 높은 안: 이미지 중심/);
  act(() => void vi.advanceTimersByTime(HOUR - 5000));
  card('이미지 중심').getByText('확인한 때 한도에 맞음');
  act(() => void vi.advanceTimersByTime(6000));
  card('이미지 중심').getByText('만료됨, 다시 확인');
  card('AI 영상 포함').getByText('확인한 때 한도에 맞음');
  screen.getByText('한도에 맞던 결과가 만료됐습니다. 다시 확인하세요.');
  expect(screen.queryByText(/가장 높은 안/)).toBeNull();
});

test('이미 만료된 결과를 받으면 처음부터 만료로 보인다', async () => {
  const { user } = open(() => reply(200, plans({ plans: [video(no('EXHAUSTED')), image({ expiresAt: inFuture(-1) })] })));
  await user.click(await checkButton());
  // 다음 초에 바뀌기를 기다리지 않는다
  await screen.findByRole('heading', { name: '이미지 중심' });
  card('이미지 중심').getByText('만료됨, 다시 확인');
});

test('연달아 눌러도 한 번만 보내고 다시 확인할 때는 새 키를 쓴다', async () => {
  let release!: () => void;
  const { user, sent } = open(() => new Promise((resolve) => { release = () => resolve(reply(200, plans())); }));
  const button = await checkButton();
  act(() => { button.click(); button.click(); });
  await screen.findByText('예상 사용량을 확인하고 있습니다');
  await user.click(button);
  expect(sent()).toHaveLength(1);
  release();
  await screen.findByText(/가장 높은 안/);
  expect(document.activeElement).toBe(button);
  await user.click(await checkButton());
  // 앞의 결과를 새 결과처럼 보이지 않는다
  expect(screen.queryByText(/가장 높은 안/)).toBeNull();
  release();
  await screen.findByText(/가장 높은 안/);
  const [first, second] = sent().map((headers) => headers.get('Idempotency-Key'));
  expect(first).toBeTruthy();
  expect(second).not.toBe(first);
});

test.each([
  ['응답을 잃으면', networkError],
  ['서버가 처리하지 못했으면', () => failure(500, 'INTERNAL_ERROR')],
])('%s 자동으로 다시 보내지 않고 다시 누르면 같은 키로 묻는다', async (_, broken) => {
  let answer: () => Response | Promise<Response> = broken;
  const { user, sent } = open(() => answer());
  await user.click(await checkButton());
  await screen.findByText(/앞서 보낸 요청의 결과를 확인합니다/);
  expect(sent()).toHaveLength(1);
  answer = () => reply(200, plans());
  await user.click(await checkButton());
  await screen.findByText(/그 뒤에 바뀐 한도가 들어 있지 않을 수 있습니다/);
  await user.click(await checkButton());
  await waitFor(() => expect(sent()).toHaveLength(3));
  await screen.findByText(/가장 높은 안/);
  expect(screen.queryByText(/그 뒤에 바뀐 한도가 들어 있지 않을 수 있습니다/)).toBeNull();
  const [first, second, third] = sent().map((headers) => headers.get('Idempotency-Key'));
  expect(second).toBe(first);
  expect(third).not.toBe(first);
});

test('응답을 잃은 뒤 서버가 이유를 밝혀 거절했거나 버전이 바뀌었으면 새 키로 보낸다', async () => {
  const { user, api, server, sent, reload } = open(networkError);
  await user.click(await checkButton());
  await screen.findByText(/앞서 보낸 요청의 결과를 확인합니다/);
  api.routes[PLANS] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await checkButton());
  await screen.findByText(/EDITOR 이상만/);
  api.routes[PLANS] = networkError;
  await user.click(await checkButton());
  await screen.findByText(/앞서 보낸 요청의 결과를 확인합니다/);
  server.content = { ...server.content, version: 5 };
  await reload();
  await waitFor(() => expect(screen.queryByText(/앞서 보낸 요청의 결과를 확인합니다/)).toBeNull());
  await user.click(await checkButton());
  await screen.findByText(/앞서 보낸 요청의 결과를 확인합니다/);
  const [lost, denied, retried, changed] = sent().map((headers) => headers.get('Idempotency-Key'));
  expect(denied).toBe(lost);
  expect(new Set([lost, retried, changed]).size).toBe(3);
});

test('새 버전에서 응답을 잃은 뒤 옛 버전의 응답을 늦게 잃어도 새 버전의 키를 지킨다', async () => {
  const waiting: ((response: Promise<Response>) => void)[] = [];
  const { user, server, sent, reload } = open(() => new Promise((resolve) => void waiting.push(resolve)));
  await user.click(await checkButton());
  server.content = { ...server.content, version: 5 };
  await reload();
  await waitFor(async () => expect((await checkButton()).textContent).toBe('예상 사용량 확인'));
  await user.click(await checkButton());
  await act(async () => waiting[1]!(networkError()));
  await act(async () => waiting[0]!(networkError()));
  await user.click(await checkButton());
  const keys = sent().map((headers) => headers.get('Idempotency-Key'));
  expect(keys[2]).toBe(keys[1]);
});

test('채널을 잠깐 확인하지 못해 구역이 가려졌다 돌아와도 그사이 온 결과를 보인다', async () => {
  let release!: () => void;
  const { user, api, client, sent } = open(() => new Promise((resolve) => { release = () => resolve(reply(200, plans())); }));
  await user.click(await checkButton());
  const channels = api.routes['GET /api/v1/channels']!;
  api.routes['GET /api/v1/channels'] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await act(() => client.invalidateQueries({ queryKey: ['channels'] }));
  await waitFor(() => expect(screen.queryByRole('region', { name: '제작 계획 미리보기' })).toBeNull());
  await act(async () => release());
  api.routes['GET /api/v1/channels'] = channels;
  await act(() => client.invalidateQueries({ queryKey: ['channels'] }));
  await screen.findByText(/가장 높은 안/);
  expect((await checkButton()).getAttribute('aria-disabled')).toBe('false');
  expect(sent()).toHaveLength(1);
});

test.each([{ revisionId: 'other' }, { contentVersion: 5 }])('보낸 것과 다른 대상의 응답은 쓰지 않는다 %o', async (values) => {
  const { user } = open(() => reply(200, plans(values)));
  await user.click(await checkButton());
  await screen.findByText(/지금 콘텐츠의 버전과 달라 쓰지 않았습니다/);
  expect(screen.queryByText(/가장 높은 안|확인한 때/)).toBeNull();
});

test('콘텐츠 버전이 바뀌면 앞의 결과를 지우고 새 버전으로 보낸다', async () => {
  const { user, server, sent, reload } = open(() => reply(200, plans({ contentVersion: server.content.version })));
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  server.content = { ...server.content, version: 5 };
  await reload();
  await waitFor(() => expect(screen.queryByText(/가장 높은 안/)).toBeNull());
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  expect(sent().map((headers) => headers.get('If-Match'))).toEqual(['"4"', '"5"']);
});

test.each([
  ['결과', () => reply(200, plans())],
  ['거절', () => failure(409, 'VERSION_CONFLICT')],
])('보내는 중에 버전이 바뀌면 늦은 %s은 새 대상의 것으로 보이지 않고 새로 확인할 수 있다', async (_, late) => {
  const waiting: ((response: Response) => void)[] = [];
  const { user, server, sent, reload } = open(() => new Promise((resolve) => void waiting.push(resolve)));
  await user.click(await checkButton());
  server.content = { ...server.content, version: 5 };
  await reload();
  await waitFor(async () => expect((await checkButton()).textContent).toBe('예상 사용량 확인'));
  await user.click(await checkButton());
  expect(sent()).toHaveLength(2);
  await act(async () => waiting[0]!(late()));
  screen.getByText('예상 사용량을 확인하고 있습니다');
  expect(screen.queryByText(/가장 높은 안|VERSION_CONFLICT/)).toBeNull();
  await user.click(within(await region()).getByRole('button'));
  expect(sent()).toHaveLength(2);
  await act(async () => waiting[1]!(reply(200, plans({ contentVersion: 5 }))));
  await screen.findByText(/가장 높은 안/);
});

test.each(['VERSION_CONFLICT', 'APPROVAL_STALE', 'CONTENT_STATE_CONFLICT'] as const)('%s 는 콘텐츠를 다시 읽고 이유를 남긴다', async (code) => {
  const { user, api, server, sent } = open(() => failure(409, code));
  const button = await checkButton();
  const reads = api.callsTo(VIEW).length;
  server.content = { ...server.content, version: 5 };
  await user.click(button);
  await errorCode(code);
  await waitFor(() => expect(api.callsTo(VIEW)).toHaveLength(reads + 1));
  await screen.findByText(/진행 버전 5/);
  await errorCode(code);
  expect(sent()).toHaveLength(1);
  expect(screen.queryAllByText(/대본을 고치지 않고 그곳에서 다시 승인할 수 있습니다/)).toHaveLength(code === 'APPROVAL_STALE' ? 1 : 0);
  // 대본 버전은 그대로라 검수 비교를 다시 띄우지 않는다
  expect(screen.queryByText(/검수한 버전/)).toBeNull();
  api.routes[PLANS] = () => reply(200, plans({ contentVersion: 5 }));
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  expect(screen.queryByText(new RegExp(code))).toBeNull();
});

test.each([
  ['새 버전으로 나아가면', { version: 6, state: 'RENDER_READY' }],
  ['다시 승인받으면', { version: 7 }],
  ['보관하면', { archivedAt: '2026-10-05T00:00:00Z' }],
] as [string, Partial<Content>][])('거절 이유는 다시 읽은 콘텐츠가 그 뒤 %s 지운다', async (_, next) => {
  const { user, server, reload } = open(() => failure(409, 'APPROVAL_STALE'));
  const button = await checkButton();
  server.content = { ...server.content, version: 5 };
  await user.click(button);
  await screen.findByText(/진행 버전 5/);
  await reload();
  await errorCode('APPROVAL_STALE');
  server.content = { ...server.content, ...next };
  await reload();
  await waitFor(() => expect(screen.queryByText(/APPROVAL_STALE/)).toBeNull());
});

test('다시 읽기에 실패해도 거절 이유는 다음에 읽은 콘텐츠까지 남는다', async () => {
  const { user, api, server, reload } = open(() => failure(409, 'VERSION_CONFLICT'));
  const button = await checkButton();
  const read = api.routes[VIEW]!;
  api.routes[VIEW] = () => failure(422, 'UNPROCESSABLE_REQUEST');
  await user.click(button);
  await errorCode('UNPROCESSABLE_REQUEST');
  api.routes[VIEW] = read;
  server.content = { ...server.content, version: 5 };
  await reload();
  await screen.findByText(/진행 버전 5/);
  await errorCode('VERSION_CONFLICT');
});

test('거절된 뒤 누른 버튼이 사라지면 남은 이유로 초점을 옮긴다', async () => {
  const { user, server } = open(() => failure(409, 'CONTENT_STATE_CONFLICT'));
  const button = await checkButton();
  server.content = { ...server.content, version: 5, state: 'RENDER_READY' };
  await user.click(button);
  await screen.findByText('렌더 준비됨');
  await errorCode('CONTENT_STATE_CONFLICT');
  expect(screen.queryByRole('button', { name: '예상 사용량 확인' })).toBeNull();
  expect(document.activeElement).toBe(await region());
});

test('누른 버튼이 구역과 함께 사라지면 대본으로 초점을 옮긴다', async () => {
  const { user, server, reload } = open(() => reply(200, plans()));
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  server.content = { ...server.content, version: 5, state: 'RENDER_READY' };
  await reload();
  await screen.findByText('렌더 준비됨');
  expect(document.activeElement?.id).toBe('script');
});

test('읽기만 했거나 누른 뒤 떠난 사람의 초점은 옮기지 않는다', async () => {
  const { user, server, reload } = open(() => reply(200, plans()));
  await region();
  const change = async (version: number, state: Content['state'], name: string) => {
    server.content = { ...server.content, version, state };
    await reload();
    await screen.findByText(name);
    await screen.findByText(new RegExp(`진행 버전 ${version}`));
  };
  await change(5, 'RENDER_READY', '렌더 준비됨');
  expect(document.activeElement).toBe(document.body);
  await change(6, 'ASSETS_PENDING', '파일 준비 중');
  await user.click(await checkButton());
  // 빈 곳을 눌러 버튼을 떠났다
  await user.click(document.body);
  await change(7, 'RENDER_READY', '렌더 준비됨');
  expect(document.activeElement).toBe(document.body);
});

test('버튼이 남아 있으면 버전이 바뀌어도 초점을 옮기지 않는다', async () => {
  const { server, reload } = open(() => reply(200, plans()));
  const button = await checkButton();
  // iOS 는 버튼을 눌러도 초점을 주지 않는다
  await act(async () => button.click());
  server.content = { ...server.content, version: 5 };
  await reload();
  await screen.findByText(/진행 버전 5/);
  expect(document.activeElement).toBe(document.body);
});

test.each([
  ['ASSETS_PENDING', () => screen.getByRole('button', { name: '예상 사용량 확인' })],
  ['RENDER_READY', () => document.getElementById('script')],
] as const)('진행 신호로 화면을 새로 그려 버튼이 사라져도 누른 사람의 초점을 잇는다 (%s)', async (state, target) => {
  const sources: EventTarget[] = [];
  vi.stubGlobal('EventSource', class extends EventTarget {
    static CLOSED = 2;
    readyState = 1;
    constructor() { super(); sources.push(this); }
    close() {}
  });
  const { user, server } = open(() => reply(200, plans()));
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  server.content = { ...server.content, version: 5, state };
  const signal = (version: number) => act(async () => void sources.at(-1)!.dispatchEvent(
    new MessageEvent('snapshot', { data: JSON.stringify({ contentId: CONTENT_ID, version, jobs: {} }) })));
  await signal(5);
  await waitFor(() => expect(screen.queryByText('최신 콘텐츠를 불러오는 중입니다')).toBeNull());
  expect(document.activeElement).toBe(target());
});

test('EDITOR 가 아니면 이유를 알리고, 볼 수 없으면 콘텐츠를 가린다', async () => {
  const { user, api } = open(() => failure(403, 'CHANNEL_ACCESS_DENIED'));
  await user.click(await checkButton());
  await screen.findByText(/이 채널의 EDITOR 이상만 확인할 수 있습니다/);
  api.routes[PLANS] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(await checkButton());
  await screen.findByText('콘텐츠를 볼 수 없습니다');
  expect(screen.queryByText('한글의 탄생')).toBeNull();
});

test('401 이면 콘텐츠를 가리지 않고 세션부터 다시 확인한다', async () => {
  const { user, api } = open(() => failure(401, 'AUTHENTICATION_REQUIRED'));
  await user.click(await checkButton());
  await errorCode('AUTHENTICATION_REQUIRED');
  await waitFor(() => expect(api.callsTo('GET /api/v1/auth/session')).toHaveLength(2));
  expect(screen.queryByText('콘텐츠를 볼 수 없습니다')).toBeNull();
});

test('토큰이 바뀌었으면 세션을 다시 읽고 사람이 다시 누를 때 새 토큰으로 보낸다', async () => {
  const { user, api, sent } = open(() => failure(403, 'CSRF_TOKEN_INVALID'));
  const button = await checkButton();
  api.routes['GET /api/v1/auth/session'] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
  await user.click(button);
  await errorCode('CSRF_TOKEN_INVALID');
  await waitFor(() => expect(api.callsTo('GET /api/v1/auth/session')).toHaveLength(2));
  expect(sent()).toHaveLength(1);
  api.routes[PLANS] = () => reply(200, plans());
  await user.click(await checkButton());
  await screen.findByText(/가장 높은 안/);
  expect(sent()[1]!.get('X-CSRF-Token')).toBe('csrf-2');
});
