import { focusManager } from '@tanstack/react-query';
import { act, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import type { NarrationPlan } from '@/api/revisions';
import { ContentView } from '@/components/content-view';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { ASSET_ID, channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));
afterEach(() => {
  focusManager.setFocused(undefined);
  vi.unstubAllGlobals();
});

const REVISION_ID = revision().revisionId;
const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const PLAN = `GET /api/v1/revisions/${REVISION_ID}/narration-plan`;
const NAME = '앱 음성으로 읽을 문구';
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

type Line = NarrationPlan['lines'][number];
const line = (lineNo: number, sceneId: string, text: string, values: Partial<Line> = {}): Line => ({
  lineNo, sceneId, displayText: `자막 ${text}`, narrationText: text, spokenText: text, audio: null, ...values,
});
const plan = (values: Partial<NarrationPlan> = {}): NarrationPlan => ({
  revisionId: REVISION_ID, approved: false, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', dictionaryVersion: 1, trackId: null, problems: [],
  lines: [
    line(1, 'scene-1', '1443년', { spokenText: '천사백사십삼 년' }),
    line(2, 'scene-1', '둘째\n줄', { audio: { assetId: ASSET_ID, durationMs: 1200 } }),
    line(3, 'scene-2', '백성을 위해'),
  ],
  ...values,
});

function open(answer: () => Response | Promise<Response>, archivedAt: string | null = null) {
  const server = { content: withScript('주제', { state: 'SCRIPT_READY', version: 4, archivedAt }) };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [VIEW]: () => reply(200, server.content),
    [`${VIEW}/revisions/3`]: () => reply(200, revision()),
    [PLAN]: answer,
  });
  const app = renderApp(<ContentView />);
  return { ...app, api, server, reads: () => api.callsTo(PLAN).length };
}
const toggle = () => screen.findByRole('button', { name: NAME });
const region = () => within(screen.getByRole('region', { name: NAME }));
const facts = (item: HTMLElement) => [...item.querySelectorAll('dl > div')].map((fact) => [...fact.children].map(({ textContent }) => textContent));

test('열 때만 읽고, 장면마다 줄의 자막과 읽는 문구를 보인다. 사전이 바꾼 줄은 대본의 문구도 보인다', async () => {
  const { user, reads } = open(() => reply(200, plan()));
  const button = await toggle();
  expect(button.getAttribute('aria-expanded')).toBe('false');
  expect(reads()).toBe(0);
  await user.click(button);
  const first = within(await screen.findByRole('list', { name: '장면 1의 줄' })).getAllByRole('listitem');
  expect(button.getAttribute('aria-expanded')).toBe('true');
  region().getByText(/^지금 제작 설정의 음성: 앱이 만드는 음성 · 음색 fake-ko\. 대본을 승인하기 전에/);
  expect(first.map(facts)).toEqual([
    [['자막', '자막 1443년'], ['대본에 적은 문구', '1443년'], ['읽는 문구', '천사백사십삼 년']],
    [['자막', '자막 둘째\n줄'], ['읽는 문구', '둘째\n줄']],
  ]);
  expect(region().getAllByText('발음 사전이 바꾼 줄')).toHaveLength(1);
  within(first[1]!).getByText(/만든 음성 1\.2초/);
  expect(region().getAllByRole('link', { name: /음성 파일/ }).map((link) => [link.getAttribute('aria-label'), link.getAttribute('href')]))
    .toEqual([['장면 1 2번째 줄 음성 파일 열기', `/files/view?id=${ASSET_ID}`]]);
  expect(within(region().getByRole('list', { name: '장면 2의 줄' })).getAllByRole('listitem')).toHaveLength(1);
  const dictionary = region().getByRole('link', { name: '발음 사전 열기 (새 창)' });
  expect([dictionary.getAttribute('href'), dictionary.getAttribute('target')]).toEqual([`/channels/pronunciation?id=${CHANNEL_ID}`, '_blank']);

  await user.click(button);
  expect(screen.queryByRole('region', { name: NAME })).toBeNull();
  await user.click(button);
  await screen.findByRole('list', { name: '장면 1의 줄' });
  expect(reads()).toBe(2);
});

test('보관한 콘텐츠에서도 승인한 음성으로 보인다', async () => {
  const { user } = open(() => reply(200, plan({ approved: true })), '2026-10-04T03:04:05Z');
  await user.click(await toggle());
  await screen.findByText(/^승인한 음성: 앱이 만드는 음성 · 음색 fake-ko\. 읽는 문구는 승인한 뒤에도/);
});

test('장면 영상의 목소리를 쓰면 해당 없음만 알린다', async () => {
  const problems = [{ sceneSeq: null, lineNo: null, reason: '음성 방식이 다릅니다' }];
  const { user } = open(() => reply(200, plan({ voiceSource: 'SCENE_VIDEO', voiceId: null, problems, lines: [] })));
  await user.click(await toggle());
  await screen.findByText(/^지금 제작 설정의 음성: 장면 영상에 든 목소리.*해당하지 않습니다/);
  expect(region().queryByText(/음성 방식이 다릅니다|만들 수 없는 이유/)).toBeNull();
  expect(region().queryByRole('alert')).toBeNull();
  expect(region().queryByRole('list')).toBeNull();
  expect(region().queryByRole('link')).toBeNull();
});

test('만들 수 없는 이유를 장면과 줄 번호로 모두 보인다', async () => {
  let problems = [
    { sceneSeq: 1, lineNo: 2, reason: '자막에 빈 줄이 있습니다' },
    { sceneSeq: 2, lineNo: null, reason: '짝지을 수 없습니다' },
    { sceneSeq: null, lineNo: null, reason: '대본 전체는 200줄까지입니다' },
  ];
  const { user } = open(() => reply(200, plan({ problems, lines: [] })));
  await user.click(await toggle());
  await screen.findByRole('heading', { name: '앱 음성으로 만들 수 없는 이유' });
  const items = () => region().getAllByRole('listitem').map(({ textContent }) => textContent);
  expect(items()).toEqual(['장면 1 · 2번째 줄: 자막에 빈 줄이 있습니다', '장면 2: 짝지을 수 없습니다', '대본 전체는 200줄까지입니다']);
  expect(region().queryByText(/더 있을 수 있습니다|다른 이유가 나올/)).toBeNull();

  problems = Array.from({ length: 100 }, (_, index) => ({ sceneSeq: 1, lineNo: index + 1, reason: '빈 줄' }));
  await user.click(region().getByRole('button', { name: '문구 다시 읽기' }));
  await region().findByText(/더 있을 수 있습니다/);
  expect(items()).toHaveLength(100);

  problems = [{ sceneSeq: null, lineNo: null, reason: '음색을 고르지 않았습니다' }];
  await user.click(region().getByRole('button', { name: '문구 다시 읽기' }));
  await region().findByText('고친 뒤 다시 읽으면 다른 이유가 나올 수 있습니다.');
});

test('창으로 돌아오면 앞 내용을 둔 채 다시 읽고, 실패하면 앞 내용이라고 알린다', async () => {
  let answer = (): Response | Promise<Response> => reply(200, plan());
  const { user } = open(() => answer());
  await user.click(await toggle());
  await screen.findByText('천사백사십삼 년');
  let finish: (answer: Response) => void = () => {};
  answer = () => new Promise((resolve) => { finish = resolve; });
  const comeBack = () => act(async () => {
    focusManager.setFocused(false);
    focusManager.setFocused(true);
  });
  await comeBack();
  await region().findByText('문구를 다시 읽는 중입니다');
  region().getByText('천사백사십삼 년');
  await act(async () => finish(reply(200, plan({ lines: [line(1, 'scene-1', '1443년', { spokenText: '일사사삼 년' })] }))));
  await region().findByText('일사사삼 년');

  answer = networkError;
  await comeBack();
  await waitFor(() => region().getByText(/아래는 앞서 읽은 내용입니다/), RETRIED);
  region().getByText('일사사삼 년');
});

test('진행 알림이 새 버전을 먼저 알려 화면이 다시 그려져도 연 채로 새로 읽는다', async () => {
  const sources: EventTarget[] = [];
  vi.stubGlobal('EventSource', class extends EventTarget {
    static CLOSED = 2;
    readyState = 1;
    constructor() { super(); sources.push(this); }
    close() {}
  });
  let approved = false;
  const { user, api, server } = open(() => reply(200, plan({ approved })));
  await user.click(await toggle());
  await screen.findByText(/^지금 제작 설정의 음성/);
  approved = true;
  let finish = () => {};
  api.routes[VIEW] = () => new Promise((resolve) => { finish = () => resolve(reply(200, server.content)); });
  server.content = { ...server.content, version: 5, state: 'ASSETS_PENDING' };
  await act(async () => void sources.at(-1)!.dispatchEvent(
    new MessageEvent('snapshot', { data: JSON.stringify({ contentId: CONTENT_ID, version: 5, jobs: {} }) })));
  await screen.findByText('최신 콘텐츠를 불러오는 중입니다');
  expect(screen.queryByRole('region', { name: NAME })).toBeNull();
  await act(async () => finish());
  await screen.findByText(/^승인한 음성/);
  expect(screen.queryByText(/^지금 제작 설정의 음성/)).toBeNull();
});

test('버전이 바뀐 뒤 읽지 못하면 앞 버전의 내용을 남기지 않는다', async () => {
  let failed = false;
  const { user, client, server } = open(() => failed ? failure(422, 'UNPROCESSABLE_REQUEST') : reply(200, plan()));
  await user.click(await toggle());
  await screen.findByText('천사백사십삼 년');
  failed = true;
  server.content = { ...server.content, version: 5 };
  await act(() => client.invalidateQueries({ queryKey: ['content'] }));
  await region().findByRole('alert');
  expect(region().queryByText('천사백사십삼 년')).toBeNull();
});

test('읽지 못하면 이유를 보이고 다시 시도한다', async () => {
  let failed = true;
  const { user, reads } = open(() => failed ? failure(422, 'UNPROCESSABLE_REQUEST') : reply(200, plan()));
  await user.click(await toggle());
  await region().findByRole('alert');
  expect(reads()).toBe(1);
  failed = false;
  await user.click(region().getByRole('button', { name: '문구 다시 시도' }));
  expect(document.activeElement).toBe(screen.getByRole('region', { name: NAME }));
  await region().findByText('천사백사십삼 년');
  expect(region().queryByRole('alert')).toBeNull();
});

test('404 면 저절로 되풀이하지 않고, 새로 고침하면 콘텐츠를 다시 읽는다', async () => {
  let missing = false;
  const { user, api, reads } = open(() => missing ? failure(404, 'RESOURCE_NOT_FOUND') : reply(200, plan()));
  await user.click(await toggle());
  await screen.findByText('천사백사십삼 년');
  missing = true;
  await user.click(region().getByRole('button', { name: '문구 다시 읽기' }));
  await region().findByText(/대본이 바뀌었거나.*권한이 없어졌을 수/);
  expect(region().queryByRole('link', { name: /발음 사전/ })).toBeNull();
  expect(region().queryByText('천사백사십삼 년')).toBeNull();
  const before = api.callsTo(VIEW).length;
  expect(reads()).toBe(2);
  api.routes[VIEW] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(region().getByRole('button', { name: '콘텐츠 새로 고침' }));
  await waitFor(() => expect(screen.queryByRole('region', { name: NAME })).toBeNull());
  expect(api.callsTo(VIEW)).toHaveLength(before + 1);
  expect(reads()).toBeLessThanOrEqual(3);
});
