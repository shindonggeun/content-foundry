import { focusManager } from '@tanstack/react-query';
import { screen, waitFor, within } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import type { ContentState } from '@/api/contents';
import { ContentView } from '@/components/content-view';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));

const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const REVISION = `${VIEW}/revisions/3`;
const APPROVE = `POST /api/v1/revisions/${revision().revisionId}/script-approvals`;
const OLD = 'c'.repeat(64);
const NEW = 'd'.repeat(64);

function open() {
  const server = { hash: OLD, state: 'AWAITING_SCRIPT_REVIEW' as ContentState };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [VIEW]: () => reply(200, withScript('주제', { state: server.state })),
    [REVISION]: () => reply(200, { ...revision(), scriptSubjectHash: server.hash }),
    [`${VIEW}/revisions/2`]: () => reply(200, { ...revision(), revisionNo: 2 }),
    [APPROVE]: (init) => {
      if (JSON.parse(String(init.body)).subjectHash !== server.hash) return failure(409, 'APPROVAL_STALE');
      server.state = 'ASSETS_PENDING';
      return reply(201, {});
    },
  });
  const sent = () => api.callsTo(APPROVE).map(({ init }) => ({
    ...JSON.parse(String(init.body)), key: new Headers(init.headers).get('Idempotency-Key'),
  }));
  return { ...renderApp(<ContentView />), api, server, sent };
}

const opener = () => screen.findByRole('button', { name: '대본과 장면 승인' });
const confirmation = () => screen.queryByRole('group', { name: '대본과 장면 승인 확인' });
const submit = () => within(confirmation()!).getByRole('button', { name: '대본과 장면 승인' });

test('바뀐 것이 없으면 보내기 직전에 다시 읽은 해시로 한 번 승인한다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const reads = api.callsTo(REVISION).length;
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(api.callsTo(REVISION)).toHaveLength(reads + 1);
  expect(sent()).toMatchObject([{ decision: 'APPROVE', subjectVersion: 3, subjectHash: OLD }]);
});

test('확인하는 동안 연결이 바뀌면 보내지 않고 새 해시로 다시 확인받는다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  server.hash = NEW;
  await user.click(submit());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  screen.getByText(/승인할 대상이 바뀌었습니다/);
  screen.getByText(NEW);
  expect(confirmation()).toBeNull();
  expect(sent()).toHaveLength(0);

  await user.click(await opener());
  expect(sent()).toHaveLength(0);
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toMatchObject([{ subjectHash: NEW }]);
});

test('읽은 뒤 보내기 전에 바뀌어 409 가 나도 새로고침 없이 새 키로 다시 승인한다', async () => {
  const { user, api, server, sent } = open();
  await user.click(await opener());
  const read = api.routes[REVISION];
  api.routes[REVISION] = (init) => {
    const before = read(init);
    server.hash = NEW;
    api.routes[REVISION] = read;
    return before;
  };
  await user.click(submit());
  await screen.findByText(/승인할 대상이 바뀌었습니다/);
  expect(confirmation()).toBeNull();
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect([first.subjectHash, second.subjectHash]).toEqual([OLD, NEW]);
  expect(second.key).not.toBe(first.key);
});

test('최신 해시를 읽지 못하면 승인을 보내지 않고 다시 누를 수 있다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const read = api.routes[REVISION];
  api.routes[REVISION] = networkError;
  await user.click(submit());
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  expect(sent()).toHaveLength(0);
  api.routes[REVISION] = read;
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toHaveLength(1);
});

test('다른 화면에서 연결을 바꾸고 돌아오면 열어 둔 확인을 닫는다', async () => {
  const { user, server, sent } = open();
  await user.click(await opener());
  const now = Date.now();
  const clock = vi.spyOn(Date, 'now').mockReturnValue(now + 60_000);
  try {
    server.hash = NEW;
    focusManager.setFocused(false);
    focusManager.setFocused(true);
    await screen.findByText(NEW);
    await waitFor(() => expect(confirmation()).toBeNull());
    expect(sent()).toHaveLength(0);
  } finally {
    focusManager.setFocused(undefined);
    clock.mockRestore();
  }
});

test('409 뒤 대상을 다시 읽지 못하면 이유를 보이고 다시 읽은 뒤에만 승인할 수 있다', async () => {
  const { user, api, server, sent } = open();
  await user.click(await opener());
  const read = api.routes[REVISION];
  api.routes[REVISION] = (init) => {
    const before = read(init);
    server.hash = NEW;
    api.routes[REVISION] = () => failure(400, 'VALIDATION_FAILED');
    return before;
  };
  await user.click(submit());
  const again = await screen.findByRole('button', { name: '승인 대상 다시 읽기' });
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  api.routes[REVISION] = read;
  await user.click(again);
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent().map(({ subjectHash }) => subjectHash)).toEqual([OLD, NEW]);
});

test('409 뒤 다시 읽은 해시가 그대로여도 새 키로 승인할 수 있다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = () => {
    api.routes[APPROVE] = approve;
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(submit());
  await screen.findByText(/APPROVAL_STALE · 검수한 버전/);
  await waitFor(() => expect(confirmation()).not.toBeNull());
  await waitFor(() => expect(submit().getAttribute('aria-disabled')).toBe('false'));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect([first.subjectHash, second.subjectHash]).toEqual([OLD, OLD]);
  expect(second.key).not.toBe(first.key);
});

test('읽기에 실패한 채 탭을 떠났다가 돌아와도 승인을 저절로 보내지 않는다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const read = api.routes[REVISION];
  api.routes[REVISION] = () => {
    focusManager.setFocused(false);
    api.routes[REVISION] = read;
    return networkError();
  };
  try {
    await user.click(submit());
    await screen.findByText(/읽지 못해 실행하지 않았습니다/);
    focusManager.setFocused(true);
    await waitFor(() => expect(submit().getAttribute('aria-disabled')).toBe('false'));
    await new Promise((done) => setTimeout(done, 1500));
    expect(sent()).toHaveLength(0);
  } finally {
    focusManager.setFocused(undefined);
  }
});

const VOICE = { path: 'revisionId', reason: '앱이 음성을 만드는 방식인데 등록된 음색이 없습니다' };

test('음색이 없어 거절되면 제작 설정으로 안내하고, 고친 뒤 같은 확인에서 같은 키로 다시 승인한다', async () => {
  const { user, api, sent } = open();
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [VOICE]);
  await user.click(await opener());
  await user.click(submit());
  const notice = within(await screen.findByRole('alert'));
  notice.getByText(/등록된 음색이 없어 승인하지 못했습니다.*OWNER 만/);
  const link = notice.getByRole('link', { name: '제작 설정 열기 (새 창)' });
  // 같은 창이면 이 화면의 멱등 키를 잃는다
  expect(['href', 'target', 'rel'].map((name) => link.getAttribute(name))).toEqual([
    `/channels/settings?id=${CHANNEL_ID}`, '_blank', 'noopener',
  ]);
  expect(submit().getAttribute('aria-disabled')).toBe('false');
  expect(sent()).toHaveLength(1);

  api.routes[APPROVE] = approve;
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect(second).toEqual(first);
});

test.each([
  [422, 'UNPROCESSABLE_REQUEST', '/notes'],
  [400, 'VALIDATION_FAILED', 'revisionId'],
] as const)('%s %s(%s)는 음색 문제로 안내하지 않는다', async (status, code, path) => {
  const { user, api } = open();
  api.routes[APPROVE] = () => failure(status, code, [{ path, reason: '다른 이유' }]);
  await user.click(await opener());
  await user.click(submit());
  const notice = within(await screen.findByRole('alert'));
  notice.getByText(/다른 이유/);
  expect(notice.queryByText(/음색이 없어/)).toBeNull();
  expect(notice.queryByRole('link')).toBeNull();
});

const SETTINGS = `GET /api/v1/channels/${CHANNEL_ID}/production-settings`;
const voiceOf = (voiceSourceChosen: boolean, voiceSource: string, voiceId: string | null) => () =>
  reply(200, { channelId: CHANNEL_ID, voiceSourceChosen, settings: { voiceSource, voiceId, productionModePriority: ['IMAGE_CENTRIC'] } });
const fixedVoice = () => within(confirmation()!).getByText(/이 승인에 함께 고정될 음성/).textContent;

test.each([
  [false, 'SCENE_VIDEO', null, '장면 영상에 든 목소리 (고르지 않음, 음색이 없어 적용)'],
  [false, 'APP_SPEECH', 'fake-ko', '앱이 만드는 음성 · 음색 fake-ko (고르지 않음, 음색이 있어 적용)'],
  [true, 'SCENE_VIDEO', 'fake-ko', '장면 영상에 든 목소리'],
  [true, 'APP_SPEECH', null, '앱이 만드는 음성 · 음색 없음'],
])('승인을 확인할 때 고정될 음성을 보인다(고름 %s, %s, 음색 %s)', async (chosen, source, voiceId, text) => {
  const { user, api } = open();
  api.routes[SETTINGS] = voiceOf(chosen, source, voiceId);
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toBe(`이 승인에 함께 고정될 음성: ${text}`));
  within(confirmation()!).getByText(/바꾸려면 새로 승인해야 합니다/);
});

test('다른 창에서 설정을 바꾸고 돌아오면 고정될 음성을 새로 읽고, 그동안 앞의 값을 보이지 않는다', async () => {
  const { user, api } = open();
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', null);
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toContain('음색 없음'));
  let finish: (response: Response) => void = () => {};
  api.routes[SETTINGS] = () => new Promise((resolve) => (finish = resolve));
  try {
    focusManager.setFocused(false);
    focusManager.setFocused(true);
    await waitFor(() => expect(fixedVoice()).toContain('확인 중'));
    finish(voiceOf(true, 'APP_SPEECH', 'fake-ko')());
    await waitFor(() => expect(fixedVoice()).toContain('음색 fake-ko'));
  } finally {
    focusManager.setFocused(undefined);
  }
});

test('제작 설정을 읽지 못하면 확인할 수 없다고 알리고 승인은 막지 않는다', async () => {
  const { user, api, sent } = open();
  api.routes[SETTINGS] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toBe('이 승인에 함께 고정될 음성: 확인할 수 없음'));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toHaveLength(1);
});
