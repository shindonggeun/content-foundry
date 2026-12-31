import { focusManager } from '@tanstack/react-query';
import { act, screen, waitFor, within } from '@testing-library/react';
import { expect, test, vi } from 'vitest';
import type { ContentState } from '@/api/contents';
import { ContentView } from '@/components/content-view';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));

const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const REVISION = `${VIEW}/revisions/3`;
const APPROVE = `POST /api/v1/revisions/${revision().revisionId}/script-approvals`;
const DECISIONS = APPROVE.replace('POST', 'GET');
const OLD = 'c'.repeat(64);
const NEW = 'd'.repeat(64);

const SETTINGS = `GET /api/v1/channels/${CHANNEL_ID}/production-settings`;
const voiceOf = (voiceSourceChosen: boolean, voiceSource: string, voiceId: string | null, version = 1) => () =>
  reply(200, { channelId: CHANNEL_ID, version, voiceSourceChosen, settings: { voiceSource, voiceId, productionModePriority: ['IMAGE_CENTRIC'] } });

function open() {
  const server = { hash: OLD, state: 'AWAITING_SCRIPT_REVIEW' as ContentState, version: 1, items: [] as object[] };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [VIEW]: () => reply(200, withScript('주제', { state: server.state, version: server.version })),
    [REVISION]: () => reply(200, { ...revision(), scriptSubjectHash: server.hash }),
    [`${VIEW}/revisions/2`]: () => reply(200, { ...revision(), revisionNo: 2 }),
    [SETTINGS]: voiceOf(true, 'SCENE_VIDEO', null),
    [DECISIONS]: () => reply(200, { items: server.items, effectiveApprovalId: null, reapproval: null }),
    [APPROVE]: (init) => {
      const body = JSON.parse(String(init.body));
      if (body.subjectHash !== server.hash) return failure(409, 'APPROVAL_STALE');
      server.state = body.decision === 'APPROVE' ? 'ASSETS_PENDING' : 'SCRIPT_READY';
      server.version++;
      server.items = [{
        approvalId: `saved-${server.version}`, decision: body.decision, subjectHash: body.subjectHash, notes: body.notes ?? null, decidedAt: '2026-10-05T03:04:05Z',
      }, ...server.items];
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
  // 결정이 없는 것을 봤다는 null 도 보낸다. 빼면 서버가 비교하지 않는다
  expect(sent()).toEqual([{
    decision: 'APPROVE', subjectVersion: 3, subjectHash: OLD, productionSettingsVersion: 1, lastDecisionId: null, key: expect.any(String),
  }]);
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

const comeBack = () => {
  focusManager.setFocused(false);
  focusManager.setFocused(true);
};

test('음색이 없어 거절되면 제작 설정으로 안내하고, 고치고 돌아오면 바뀐 음성을 새 키로 다시 확인받는다', async () => {
  const { user, api, sent } = open();
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', null, 4);
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [VOICE]);
  await user.click(await opener());
  await user.click(submit());
  const notice = within(await screen.findByRole('alert'));
  notice.getByText(/등록된 음색이 없어 승인하지 못했습니다/);
  notice.getByText(/OWNER 만/);
  const link = notice.getByRole('link', { name: '제작 설정 열기 (새 창)' });
  expect(['href', 'target', 'rel'].map((name) => link.getAttribute(name))).toEqual([
    `/channels/settings?id=${CHANNEL_ID}`, '_blank', 'noopener',
  ]);

  api.routes[APPROVE] = approve;
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', 'fake-ko', 5);
  try {
    comeBack();
    await screen.findByText(/승인할 대상이 바뀌었습니다/);
    expect(confirmation()).toBeNull();
    await user.click(await opener());
    await waitFor(() => expect(fixedVoice()).toContain('음색 fake-ko'));
    await user.click(submit());
    await screen.findByText('파일 준비 중');
  } finally {
    focusManager.setFocused(undefined);
  }
  const [first, second] = sent();
  expect([first, second].map((body) => body.productionSettingsVersion)).toEqual([4, 5]);
  expect(second.key).not.toBe(first.key);
});

test('응답을 잃은 뒤 대상이 그대로면 같은 키로 다시 보낸다', async () => {
  const { user, api, sent } = open();
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = approve;
  await waitFor(() => expect(submit().getAttribute('aria-disabled')).toBe('false'));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect(second).toEqual(first);
});

test('확인하는 동안 제작 설정이 바뀌면 보내지 않고 바뀐 음성과 버전으로 다시 확인받는다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', 'fake-ko', 2);
  await user.click(submit());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  screen.getByText(/승인할 대상이 바뀌었습니다/);
  expect(confirmation()).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toContain('음색 fake-ko'));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toMatchObject([{ productionSettingsVersion: 2 }]);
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
  within(confirmation()!).getByText(/음성 방식이나 음색을 바꿨으면 .*대본을 고치지 않고 다시 승인할 수 있습니다. 제작 우선순위 같은 다른 설정만 바꾼 것은 다시 승인할 수 없습니다/);
});

test('돌아오면 고정될 음성을 새로 읽고, 그동안 앞의 값을 보이지도 보내지도 않는다', async () => {
  const { user, api, sent } = open();
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', null);
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toContain('음색 없음'));
  let finish: (response: Response) => void = () => {};
  api.routes[SETTINGS] = () => new Promise((resolve) => (finish = resolve));
  try {
    comeBack();
    await waitFor(() => expect(fixedVoice()).toContain('확인 중'));
    // 음성이 보이지 않는 동안에는 누르지 못한다
    expect(submit().getAttribute('aria-disabled')).toBe('true');
    await user.click(submit());
    finish(voiceOf(true, 'APP_SPEECH', null)());
    await waitFor(() => expect(fixedVoice()).toContain('음색 없음'));
    expect(sent()).toHaveLength(0);
  } finally {
    focusManager.setFocused(undefined);
  }
});

test('제작 설정을 읽지 못하면 확인할 수 없다고 알리고 승인은 막지 않는다', async () => {
  const { user, api, sent } = open();
  api.routes[SETTINGS] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toBe(
    '이 승인에 함께 고정될 음성: 확인할 수 없음. 승인하면 그때 서버에 저장된 제작 설정의 음성이 그대로 고정됩니다.',
  ));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toHaveLength(1);
  expect(sent()[0]).not.toHaveProperty('productionSettingsVersion');
});

test('제작 설정을 처음 읽기 전에는 승인 버튼이 없고, 읽은 것을 바뀐 것으로 알리지 않는다', async () => {
  const { api } = open();
  let finish: (response: Response) => void = () => {};
  api.routes[SETTINGS] = () => new Promise((resolve) => (finish = resolve));
  await screen.findByText(OLD);
  await waitFor(() => expect(api.callsTo(SETTINGS)).not.toHaveLength(0));
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  finish(voiceOf(true, 'SCENE_VIDEO', null)());
  await opener();
  expect(screen.queryByText(/승인할 대상이 바뀌었습니다/)).toBeNull();
});

const NEXT = { ...withScript('').currentRevision!, revisionId: '9d8c7b6a-5555-4666-8777-eeeeffff0000', revisionNo: 4 };

test.each([
  ['다른 사람이 먼저 승인했으면', { state: 'ASSETS_PENDING' }],
  ['새 버전이 저장됐으면', { currentRevision: NEXT }],
] as const)('보내기 직전에 %s 보내지 않고 콘텐츠를 다시 읽어 이유를 남긴다', async (_, values) => {
  const { user, api, sent } = open();
  api.routes[`${VIEW}/revisions/4`] = () => reply(200, { ...revision(), ...NEXT });
  await user.click(await opener());
  const reads = api.callsTo(VIEW).length;
  api.routes[VIEW] = () => reply(200, withScript('주제', { state: 'AWAITING_SCRIPT_REVIEW', version: 2, ...values }));
  await user.click(submit());
  await screen.findByText(/^보내지 않음 · 검수한 버전 3 → 현재 버전 [34] · 승인을 보내기 전에 콘텐츠가 바뀌었습니다/);
  await screen.findByText(/진행 버전 2/);
  // 보내기 직전에 한 번, 화면이 다시 한 번 읽는다
  expect(api.callsTo(VIEW)).toHaveLength(reads + 2);
  expect(confirmation()).toBeNull();
  expect(sent()).toHaveLength(0);
});

test('보내기 직전에 콘텐츠를 읽지 못하면 보내지 않고, 화면의 콘텐츠는 그대로 둔다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  const read = api.routes[VIEW];
  api.routes[VIEW] = networkError;
  await user.click(submit());
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  expect(screen.getAllByRole('alert')).toHaveLength(1);
  expect(sent()).toHaveLength(0);
  api.routes[VIEW] = read;
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toHaveLength(1);
});

test('보내기 직전의 콘텐츠 조회가 화면이 읽던 조회를 멈추지 않는다', async () => {
  const { user, api, client, sent } = open();
  await user.click(await opener());
  const read = api.routes[VIEW];
  let finish = () => {};
  api.routes[VIEW] = (init) => {
    api.routes[VIEW] = read;
    return new Promise((done) => (finish = async () => done(await read(init))));
  };
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await waitFor(() => expect(api.routes[VIEW]).toBe(read));
  const reading = api.callsTo(VIEW).at(-1)!.init.signal!;
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = (init) => {
    expect(reading.aborted).toBe(false);
    return approve(init);
  };
  await user.click(submit());
  await waitFor(() => expect(sent()).toHaveLength(1));
  await act(async () => finish());
  await screen.findByText('파일 준비 중');
});

test('앞서 시작한 조회에 합류하지 않고 보내기 직전에 새로 읽는다', async () => {
  const { user, api, client, server, sent } = open();
  await user.click(await opener());
  const read = api.routes[REVISION];
  const before = read({} as RequestInit);
  let finish = () => {};
  api.routes[REVISION] = () => {
    api.routes[REVISION] = read;
    return new Promise((done) => (finish = async () => done(await before)));
  };
  act(() => void client.invalidateQueries({ queryKey: ['content-revision'] }));
  await waitFor(() => expect(api.routes[REVISION]).toBe(read));
  // 앞의 조회는 바뀌기 전의 해시를 들고 있다
  server.hash = NEW;
  await user.click(submit());
  await act(async () => finish());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  await screen.findByText(NEW);
  expect(sent()).toHaveLength(0);
});

test('한 번 읽은 제작 설정을 다시 읽지 못하면 앞의 버전을 보내지 않고 다시 확인받는다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  api.routes[SETTINGS] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(submit());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  expect(sent()).toHaveLength(0);
  await user.click(await opener());
  await waitFor(() => expect(fixedVoice()).toContain('확인할 수 없음'));
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toHaveLength(1);
  expect(sent()[0]).not.toHaveProperty('productionSettingsVersion');
});

test('보내기 직전에 설정을 다시 읽는 동안에는 확인한 음성을 그대로 보인다', async () => {
  const { user, api } = open();
  await user.click(await opener());
  let finish = () => {};
  const read = api.routes[SETTINGS];
  api.routes[SETTINGS] = (init) => new Promise((done) => (finish = async () => done(await read(init))));
  const reads = api.callsTo(SETTINGS).length;
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(SETTINGS)).toHaveLength(reads + 1));
  expect(fixedVoice()).toBe('이 승인에 함께 고정될 음성: 장면 영상에 든 목소리');
  await act(async () => finish());
  await screen.findByText('파일 준비 중');
});

const decision = (approvalId: string, notes: string | null, values = {}) =>
  ({ approvalId, decision: 'REJECT', subjectHash: OLD, notes, decidedAt: '2026-10-04T03:04:05Z', ...values });
const history = (...items: object[]) => () => reply(200, { items, effectiveApprovalId: null, reapproval: null });

test('다시 요청된 대본은 승인하기 전에 마지막 반려와 메모를 보인다', async () => {
  const { api } = open();
  api.routes[DECISIONS] = history(decision('a-2', '도입이 깁니다'), decision('a-1', '지난 메모'));
  await screen.findByText('반려 메모: 도입이 깁니다');
  screen.getByText(/에 반려됐습니다. 그 뒤 고치지 않고 다시 검수를 요청했습니다/);
  expect(screen.queryByText(/지난 메모|다시 요청할 수도 있습니다|승인할 대상이 바뀌었습니다/)).toBeNull();
  await opener();
});

test('반려된 뒤 해시가 달라졌으면 고치지 않았다고 하지 않는다', async () => {
  const { api, server } = open();
  server.hash = NEW;
  api.routes[DECISIONS] = history(decision('a-1', '주장 연결을 고치세요'));
  await screen.findByText(/그 뒤 글은 그대로지만 주장 연결이나 근거 승인이 바뀌었고, 다시 검수를 요청했습니다/);
  expect(screen.queryByText(/고치지 않고 다시 검수를/)).toBeNull();
});

test('확인을 연 뒤 반려되고 다시 요청됐으면 보내지 않고, 새 메모를 보이고 새로 확인받는다', async () => {
  const { user, api, sent } = open();
  await user.click(await opener());
  api.routes[DECISIONS] = history(decision('a-1', '연도를 확인하세요'));
  await user.click(submit());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  await screen.findByText('반려 메모: 연도를 확인하세요');
  screen.getByText(/승인할 대상이 바뀌었습니다.*다른 결정이 있었을 수 있으니/);
  expect(confirmation()).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toMatchObject([{ lastDecisionId: 'a-1' }]);
});

test('결정이 달라졌으면 응답을 잃은 승인의 키를 다시 쓰지 않는다', async () => {
  const { user, api, sent } = open();
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = approve;
  api.routes[DECISIONS] = history(decision('a-1', null));
  await user.click(submit());
  await screen.findByText('반려 메모: 없음');
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect(second.key).not.toBe(first.key);
});

test('승인 이력을 처음 읽기 전에는 승인할 수 없고, 읽은 것을 바뀐 것으로 알리지 않는다', async () => {
  const { api } = open();
  let finish: (response: Response) => void = () => {};
  api.routes[DECISIONS] = () => new Promise((resolve) => (finish = resolve));
  await screen.findByText('이 버전에 앞서 내린 결정을 확인하고 있습니다');
  await waitFor(() => expect(api.callsTo(SETTINGS)).not.toHaveLength(0));
  await screen.findByText(/첫 버전입니다|버전 2 이후 변경 사항/);
  expect(buttons()).toEqual([]);
  finish(history(decision('a-1', '메모'))());
  await opener();
  screen.getByText('반려 메모: 메모');
  expect(screen.queryByText(/승인할 대상이 바뀌었습니다/)).toBeNull();
});

test('승인 이력을 읽지 못하면 알리고 승인하지 못하게 하며, 다시 읽으면 승인할 수 있다', async () => {
  const { user, api, sent } = open();
  const read = api.routes[DECISIONS];
  api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
  await screen.findByText(/앞서 내린 결정을 확인하지 못해 승인하거나 반려할 수 없습니다/);
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  api.routes[DECISIONS] = read;
  await user.click(screen.getByRole('button', { name: '승인 이력 다시 읽기' }));
  await user.click(await opener());
  expect(screen.queryByText(/승인할 대상이 바뀌었습니다/)).toBeNull();

  // 한 번 읽은 뒤에도 보내기 직전에 읽지 못하면 보내지 않는다
  api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
  await user.click(submit());
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  await screen.findByText(/앞서 내린 결정을 확인하지 못해 승인하거나 반려할 수 없습니다/);
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  expect(sent()).toHaveLength(0);
});

test('보내기 직전에 이력이 또 바뀌어도 사람이 누를 때 보인 마지막 결정의 ID 를 보낸다', async () => {
  const { user, api, client, sent } = open();
  const shown = decision('a-2', '도입이 깁니다');
  api.routes[DECISIONS] = history(shown);
  await user.click(await opener());
  const read = api.routes[VIEW];
  let finish: () => void = () => {};
  api.routes[VIEW] = (init) => new Promise((resolve) => (finish = () => resolve(read(init) as Response)));
  const reads = api.callsTo(DECISIONS).length;
  await user.click(submit());
  await waitFor(() => expect(api.callsTo(DECISIONS)).toHaveLength(reads + 1));
  // 견줄 이력을 읽은 뒤, 콘텐츠를 기다리는 사이 새 결정이 캐시에 들어왔다. 본 것을 보내야 서버가 거절한다
  await waitFor(() => expect(client.isFetching({ queryKey: ['script-decisions'] })).toBe(0));
  act(() => void client.setQueriesData({ queryKey: ['script-decisions'] }, { items: [decision('a-3', '새 메모'), shown] }));
  api.routes[VIEW] = read;
  await act(async () => finish());
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(sent()).toMatchObject([{ lastDecisionId: 'a-2' }]);
});

test('마지막 결정이 승인이면 승인이라고 보이고 그 ID 를 보낸다', async () => {
  const { user, api, sent } = open();
  api.routes[DECISIONS] = history(decision('a-2', null, { decision: 'APPROVE' }), decision('a-1', '지난 메모'));
  await screen.findByText(/^이 버전은 .*에 승인됐습니다/);
  expect(screen.queryByText(/메모/)).toBeNull();
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  expect(sent()).toMatchObject([{ lastDecisionId: 'a-2' }]);
});

test('결정이 없으면 없다고 보인다', async () => {
  open();
  await opener();
  screen.getByText('이 버전에는 아직 승인이나 반려가 없습니다.');
});

test('409 뒤 이력을 다시 읽기 전에는 승인을 열지 않고, 새 메모를 보인 뒤 사람이 누르면 새 키와 새 ID 로 보낸다', async () => {
  const { user, api, sent } = open();
  const approve = api.routes[APPROVE];
  let finish: (response: Response) => void = () => {};
  api.routes[APPROVE] = () => {
    api.routes[DECISIONS] = () => new Promise((resolve) => (finish = resolve));
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await opener());
  const reads = api.callsTo(DECISIONS).length;
  await user.click(submit());
  await screen.findByText(/^APPROVAL_STALE · 검수한 버전 3/);
  // 보내기 직전에 한 번, 거절된 뒤 한 번
  await waitFor(() => expect(api.callsTo(DECISIONS)).toHaveLength(reads + 2));
  await act(async () => new Promise((done) => setTimeout(done, 50)));
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  api.routes[APPROVE] = approve;
  api.routes[DECISIONS] = history(decision('a-9', '연도를 확인하세요'));
  await act(async () => finish(api.routes[DECISIONS]!({}) as Response));
  await screen.findByText('반려 메모: 연도를 확인하세요');
  const again = await opener();
  expect(confirmation()).toBeNull();
  expect(sent()).toHaveLength(1);
  await user.click(again);
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect([first.lastDecisionId, second.lastDecisionId]).toEqual([null, 'a-9']);
  expect(second.key).not.toBe(first.key);
});

test('409 뒤 이력을 읽지 못하면 승인을 막고, 다시 읽은 뒤에만 연다', async () => {
  const { user, api, sent } = open();
  const [approve, read] = [api.routes[APPROVE], api.routes[DECISIONS]];
  api.routes[APPROVE] = () => {
    api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/앞서 내린 결정을 확인하지 못해 승인하거나 반려할 수 없습니다/);
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  api.routes[APPROVE] = approve;
  api.routes[DECISIONS] = read;
  await user.click(screen.getByRole('button', { name: '승인 이력 다시 읽기' }));
  // 확인한 것이 그대로면 확인 단계가 남아 있다. 저절로 보내지는 않는다
  await waitFor(() => expect(confirmation()).not.toBeNull());
  expect(sent()).toHaveLength(1);
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect(second.key).not.toBe(first.key);
});

test('응답을 잃은 승인을 그대로 다시 누르면 같은 키와 같은 ID 로 보낸다', async () => {
  const { user, api, sent } = open();
  api.routes[DECISIONS] = history(decision('a-1', '메모'));
  const approve = api.routes[APPROVE];
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = approve;
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second] = sent();
  expect(second).toEqual(first);
  expect(first.lastDecisionId).toBe('a-1');
});

const APPROVED = () => reply(200, withScript('주제', { state: 'ASSETS_PENDING', version: 2 }));

test('응답을 잃은 뒤 콘텐츠가 바뀌어 있으면 앞의 승인이 저장됐을 수 있다고 알린다', async () => {
  const { user, api, sent } = open();
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[VIEW] = APPROVED;
  await user.click(submit());
  await screen.findByText(/^보내지 않음.*응답을 받지 못한 앞의 승인이 저장됐거나, 다른 사람이 결정했거나/);
  expect(sent()).toHaveLength(1);
});

test.each([[409, 'APPROVAL_STALE'], [422, 'UNPROCESSABLE_REQUEST']] as const)('앞의 승인을 다시 보내 %s 로 거절됐으면 저장됐을 수 있다고 하지 않는다', async (status, code) => {
  const { user, api, sent } = open();
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = () => failure(status, code);
  await user.click(submit());
  await screen.findAllByText(new RegExp(code));
  await waitFor(() => expect(confirmation()).not.toBeNull());
  api.routes[VIEW] = APPROVED;
  await user.click(submit());
  await screen.findByText(/^보내지 않음.*승인을 보내기 전에 콘텐츠가 바뀌었습니다. 다른 사람이 먼저/);
  expect(sent()).toHaveLength(2);
});

test('다른 대상의 승인이 거절돼도 응답을 잃은 앞의 승인은 저장됐을 수 있다고 알린다', async () => {
  const { user, api } = open();
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[DECISIONS] = history(decision('a-1', '메모'));
  await user.click(submit());
  await screen.findByText('반려 메모: 메모');
  api.routes[APPROVE] = () => failure(409, 'APPROVAL_STALE');
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/^APPROVAL_STALE · 검수한 버전 3/);
  await waitFor(() => expect(confirmation()).not.toBeNull());
  api.routes[VIEW] = APPROVED;
  await user.click(submit());
  await screen.findByText(/^보내지 않음.*응답을 받지 못한 앞의 승인이 저장됐거나/);
});

test('409 와 함께 해시가 바뀌어도 이력을 다시 읽기 전에는 승인을 열지 않는다', async () => {
  const { user, api, server } = open();
  let finish: () => void = () => {};
  api.routes[APPROVE] = () => {
    server.hash = NEW;
    api.routes[DECISIONS] = () => new Promise((done) => (finish = () => done(history(decision('a-9', '연도를 확인하세요'))() as Response)));
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await opener());
  await user.click(submit());
  // 승인할 대상은 이미 새 해시로 바뀌었다
  await screen.findByText(NEW);
  await screen.findByText(/승인할 대상이 바뀌었습니다/);
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  await act(async () => finish());
  await screen.findByText('반려 메모: 연도를 확인하세요');
  await opener();
});

const REJECT = '대본 반려';
const rejecter = () => screen.findByRole('button', { name: REJECT });
const rejecting = () => screen.queryByRole('group', { name: `${REJECT} 확인` });
const reject = () => within(rejecting()!).getByRole('button', { name: REJECT });
const memo = () => screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)');
const buttons = () => ['대본과 장면 승인', REJECT].filter((name) => screen.queryAllByRole('button', { name }).length);
const asking = () => screen.findByRole('region', { name: '대본 검수 요청' });
const reload = (client: ReturnType<typeof open>['client']) => act(() => client.invalidateQueries({ queryKey: ['content'] }));

test('반려하면 본 값과 다듬은 메모를 한 번 보내고, 검수 요청 구역이 방금의 반려를 보이며 초점을 받는다', async () => {
  const { user, api, sent } = open();
  await user.click(await rejecter());
  within(rejecting()!).getByText(/‘대본 준비됨’으로 돌아갑니다. 반려한 뒤 다시 승인하려면 대본 아래에서 검수를 먼저 요청해야 합니다/);
  expect(memo().maxLength).toBe(2000);
  await user.type(memo(), '  도입이 깁니다 '.normalize('NFD'));
  const reads = api.callsTo(SETTINGS).length;
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  const region = within(await asking());
  await region.findByText('반려 메모: 도입이 깁니다');
  region.getByRole('button', { name: '대본 검수 요청' });
  expect(document.activeElement).toBe(await asking());
  expect(buttons()).toEqual([]);
  expect(screen.queryByRole('alert')).toBeNull();
  // 설정이 바뀌었다고 반려가 거절되지 않게 버전을 보내지 않는다
  expect(sent()).toEqual([{
    decision: 'REJECT', subjectVersion: 3, subjectHash: OLD, lastDecisionId: null, notes: '도입이 깁니다', key: expect.any(String),
  }]);
  expect(api.callsTo(SETTINGS)).toHaveLength(reads);
});

test('메모가 없으면 빼고, 보인 마지막 결정의 ID 를 보낸다', async () => {
  const { user, server, sent } = open();
  server.items = [decision('a-1', '지난 메모')];
  await user.click(await rejecter());
  await user.type(memo(), '   ');
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  expect(sent()).toEqual([{ decision: 'REJECT', subjectVersion: 3, subjectHash: OLD, lastDecisionId: 'a-1', key: expect.any(String) }]);
});

test('반려한 뒤 이력을 새로 읽기 전에 지난 반려를 방금의 반려처럼 보이지 않는다', async () => {
  const { user, api, server } = open();
  server.items = [decision('a-1', '지난 메모')];
  const read = api.routes[DECISIONS]!;
  await user.click(await rejecter());
  await user.type(memo(), '새 메모');
  const decide = api.routes[APPROVE]!;
  let finish: () => void = () => {};
  api.routes[APPROVE] = (init) => {
    api.routes[DECISIONS] = () => new Promise((done) => (finish = () => done(read({}) as Response)));
    return decide(init);
  };
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  await asking();
  expect(screen.queryByText(/지난 메모/)).toBeNull();
  await act(async () => finish());
  await screen.findByText('반려 메모: 새 메모');
});

test.each<[string, string, () => Response | Promise<Response>]>([
  ['제작 설정을 읽지 못해', SETTINGS, () => failure(400, 'VALIDATION_FAILED')],
  ['제작 설정을 아직 읽는 중이어', SETTINGS, () => new Promise(() => {})],
  ['이전 버전을 읽지 못해', `${VIEW}/revisions/2`, () => failure(400, 'VALIDATION_FAILED')],
])('%s도 반려할 수 있다', async (_, route, answer) => {
  const { user, api, sent } = open();
  api.routes[route] = answer;
  await user.click(await rejecter());
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  expect(sent()).toMatchObject([{ decision: 'REJECT' }]);
});

test('확인하는 동안 제작 설정이 바뀌어도 반려의 확인을 닫지 않는다', async () => {
  const { user, api, sent } = open();
  await opener();
  await user.click(await rejecter());
  api.routes[SETTINGS] = voiceOf(true, 'APP_SPEECH', 'fake-ko', 2);
  try {
    await act(async () => comeBack());
    await screen.findByText(/승인할 대상이 바뀌었습니다/);
  } finally {
    focusManager.setFocused(undefined);
  }
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  expect(sent()).toHaveLength(1);
});

test('마지막 결정을 읽지 못하면 반려도 막는다', async () => {
  const { user, api, sent } = open();
  const read = api.routes[DECISIONS]!;
  api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
  await screen.findByText(/확인하지 못해 승인하거나 반려할 수 없습니다/);
  expect(buttons()).toEqual([]);
  api.routes[DECISIONS] = read;
  await user.click(screen.getByRole('button', { name: '승인 이력 다시 읽기' }));
  await user.click(await rejecter());
  api.routes[DECISIONS] = () => failure(400, 'VALIDATION_FAILED');
  await user.click(reject());
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  expect(sent()).toHaveLength(0);
});

test('보관한 콘텐츠와 검수를 기다리지 않는 콘텐츠에는 반려가 없다', async () => {
  const { api, client } = open();
  await rejecter();
  api.routes[VIEW] = () => reply(200, withScript('주제', { state: 'AWAITING_SCRIPT_REVIEW', archivedAt: '2026-10-05T00:00:00Z' }));
  await reload(client);
  await waitFor(() => expect(buttons()).toEqual([]));
  api.routes[VIEW] = () => reply(200, withScript('주제', { state: 'SCRIPT_READY', version: 2 }));
  await reload(client);
  await asking();
  expect(buttons()).toEqual([]);
});

test.each<[string, (server: ReturnType<typeof open>['server']) => void, RegExp]>([
  ['해시', (server) => void (server.hash = NEW), /승인할 대상이 바뀌었습니다/],
  ['마지막 결정', (server) => void (server.items = [decision('a-9', '다른 사람의 메모')]), /반려 메모: 다른 사람의 메모/],
])('반려를 확인하는 동안 %s 이(가) 바뀌면 보내지 않고, 메모를 둔 채 다시 확인받는다', async (_, change, shown) => {
  const { user, server, sent } = open();
  await user.click(await rejecter());
  await user.type(memo(), '쓰던 메모');
  change(server);
  await user.click(reject());
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  await screen.findByText(shown);
  expect(rejecting()).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await rejecter());
  expect(memo().value).toBe('쓰던 메모');
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  expect(sent()).toHaveLength(1);
});

test('반려를 보내기 직전에 검수가 끝나 있으면 보내지 않고 반려라고 알린다', async () => {
  const { user, api, sent } = open();
  await user.click(await rejecter());
  api.routes[VIEW] = APPROVED;
  await user.click(reject());
  await screen.findByText(/^보내지 않음.*· 반려를 보내기 전에 콘텐츠가 바뀌었습니다. 다른 사람이 먼저 결정했거나/);
  expect(sent()).toHaveLength(0);
});

test('취소해도 쓰던 메모가 남는다', async () => {
  const { user } = open();
  await user.click(await rejecter());
  await user.type(memo(), '쓰던 메모');
  await user.click(within(rejecting()!).getByRole('button', { name: '취소' }));
  expect(rejecting()).toBeNull();
  await user.click(await rejecter());
  expect(memo().value).toBe('쓰던 메모');
});

test('반려를 보내는 동안 두 번 눌러도 하나만 보내고, 승인을 감추고 메모를 고치지 못하게 한다', async () => {
  const { user, api, sent } = open();
  let finish: (response: Response) => void = () => {};
  api.routes[APPROVE] = () => new Promise((done) => (finish = done));
  await user.click(await opener());
  await user.click(await rejecter());
  await user.type(memo(), '메모');
  const send = reject();
  await user.dblClick(send);
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(buttons()).toEqual([]);
  screen.getByRole('button', { name: '보내는 중' });
  expect(memo().readOnly).toBe(true);
  await act(async () => finish(failure(400, 'VALIDATION_FAILED')));
  await waitFor(() => expect(buttons()).toEqual(['대본과 장면 승인', REJECT]));
  expect(memo().readOnly).toBe(false);
  expect(sent()).toHaveLength(1);
});

test('승인을 보내는 동안 반려를 감춘다', async () => {
  const { user, api, sent } = open();
  let finish: (response: Response) => void = () => {};
  api.routes[APPROVE] = () => new Promise((done) => (finish = done));
  await user.click(await opener());
  await user.click(submit());
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(buttons()).toEqual([]);
  await act(async () => finish(failure(400, 'VALIDATION_FAILED')));
  await rejecter();
});

test('응답을 잃은 반려는 저절로 보내지 않고, 같은 내용이면 같은 키로, 메모를 고치면 새 키로 보낸다', async () => {
  const { user, api, sent } = open();
  const decide = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(await rejecter());
  await user.type(memo(), '도입이 깁니다');
  await user.click(reject());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  expect(sent()).toHaveLength(1);
  await user.click(reject());
  await waitFor(() => expect(sent()).toHaveLength(2));
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = decide;
  await user.type(memo(), '. 줄이세요');
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  const [first, second, third] = sent();
  expect(second).toEqual(first);
  expect(third).toMatchObject({ notes: '도입이 깁니다. 줄이세요' });
  expect(third.key).not.toBe(first.key);
});

test.each([
  [['REJECT'], '반려를', '반려가'], [['APPROVE', 'REJECT'], '반려를', '승인이나 반려가'], [['REJECT', 'APPROVE'], '승인을', '승인이나 반려가'],
] as const)('응답을 잃은 %s 뒤 콘텐츠가 바뀌어 있으면 무엇이 저장됐을 수 있는지 가른다', async (lost, now, before) => {
  const { user, api, sent } = open();
  api.routes[APPROVE] = networkError;
  const press = async (kind: string) => {
    const [button, send] = kind === 'REJECT' ? [rejecting() ? null : await rejecter(), reject] : [confirmation() ? null : await opener(), submit];
    if (button) await user.click(button);
    await waitFor(() => expect(send().getAttribute('aria-disabled')).toBe('false'));
    await user.click(send());
  };
  for (const kind of lost) {
    await press(kind);
    await screen.findAllByText(/처리됐는지 알 수 없습니다/);
  }
  await waitFor(() => expect(sent()).toHaveLength(lost.length));
  api.routes[VIEW] = APPROVED;
  await press(lost.at(-1)!);
  await screen.findByText(new RegExp(`· ${now} 보내기 전에 콘텐츠가 바뀌었습니다. 응답을 받지 못한 앞의 ${before} 저장됐거나, 다른 사람이 결정했거나`));
  expect(new Set(sent().map(({ key }) => key)).size).toBe(lost.length);
});

test('승인의 응답을 잃은 뒤 반려가 거절돼도 승인은 같은 키로 보낸다', async () => {
  const { user, api, sent } = open();
  const decide = api.routes[APPROVE]!;
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(submit());
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[APPROVE] = () => failure(409, 'APPROVAL_STALE');
  await user.click(await rejecter());
  await user.click(reject());
  await screen.findByText(/^APPROVAL_STALE · 검수한 버전 3/);
  api.routes[APPROVE] = decide;
  await waitFor(() => expect(confirmation()).not.toBeNull());
  await user.click(submit());
  await screen.findByText('파일 준비 중');
  const [first, second, third] = sent();
  expect(second).toMatchObject({ decision: 'REJECT' });
  expect(second.key).not.toBe(first.key);
  expect(third).toEqual(first);
});

test('반려가 409 로 거절되면 이력을 다시 읽을 때까지 둘 다 막고, 메모를 둔 채 새 키와 새 ID 로 보낸다', async () => {
  const { user, api, server, sent } = open();
  const [decide, read] = [api.routes[APPROVE]!, api.routes[DECISIONS]!];
  let finish: () => void = () => {};
  api.routes[APPROVE] = () => {
    server.items = [decision('a-9', '다른 사람의 메모')];
    api.routes[DECISIONS] = () => new Promise((done) => (finish = () => done(read({}) as Response)));
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await rejecter());
  await user.type(memo(), '쓰던 메모');
  await user.click(reject());
  await screen.findByText(/^APPROVAL_STALE · 검수한 버전 3/);
  await act(async () => new Promise((done) => setTimeout(done, 50)));
  expect(buttons()).toEqual([]);
  Object.assign(api.routes, { [APPROVE]: decide, [DECISIONS]: read });
  await act(async () => finish());
  await screen.findByText('반려 메모: 다른 사람의 메모');
  expect(sent()).toHaveLength(1);
  await user.click(await rejecter());
  expect(memo().value).toBe('쓰던 메모');
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  const [first, second] = sent();
  expect([first.lastDecisionId, second.lastDecisionId]).toEqual([null, 'a-9']);
  expect(second.key).not.toBe(first.key);
});

test('409 뒤 새 버전으로 바뀌어도 쓰던 메모가 남는다', async () => {
  const { user, api } = open();
  api.routes[`${VIEW}/revisions/4`] = () => reply(200, { ...revision(), ...NEXT });
  api.routes[DECISIONS.replace(revision().revisionId, NEXT.revisionId)] = history();
  await user.click(await rejecter());
  await user.type(memo(), '쓰던 메모');
  api.routes[APPROVE] = () => {
    api.routes[VIEW] = () => reply(200, withScript('주제', { state: 'AWAITING_SCRIPT_REVIEW', version: 2, currentRevision: NEXT }));
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(reject());
  await screen.findByText('버전 4 검수');
  expect(rejecting()).toBeNull();
  await user.click(await rejecter());
  expect(memo().value).toBe('쓰던 메모');
});

test('권한이 없으면 둘 다 감춘다', async () => {
  const { user, api } = open();
  api.routes[APPROVE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await rejecter());
  await user.click(reject());
  await screen.findByText('권한이 없습니다');
  expect(buttons()).toEqual([]);
});

test('저장한 뒤 콘텐츠를 다시 읽지 못하면 이력이 바뀌어도 다시 누르게 하지 않는다', async () => {
  const { user, api, client } = open();
  const decide = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    api.routes[VIEW] = () => failure(400, 'VALIDATION_FAILED');
    return decide(init);
  };
  await user.click(await rejecter());
  await user.click(reject());
  await waitFor(() => expect(buttons()).toEqual([]));
  await act(() => client.invalidateQueries({ queryKey: ['script-decisions'] }));
  await screen.findByText(/반려 메모: 없음/);
  expect(buttons()).toEqual([]);
});

const again = async ({ server, client }: ReturnType<typeof open>) => {
  server.state = 'AWAITING_SCRIPT_REVIEW';
  server.version++;
  await reload(client);
};

test('반려한 메모는 다시 검수할 때 남지 않는다', async () => {
  const view = open();
  const { user } = view;
  await user.click(await rejecter());
  await user.type(memo(), '도입이 깁니다');
  await user.click(reject());
  await screen.findByText('대본 준비됨');
  await again(view);
  await user.click(await rejecter());
  expect(memo().value).toBe('');
});

test.each([[true, ''], [false, '도입이 깁니다']])('응답을 잃은 반려가 저장됐으면(%s) 그 메모를 지우고, 저장되지 않았으면 남긴다', async (saved, left) => {
  const view = open();
  const { user, api, server } = view;
  const decide = api.routes[APPROVE]!;
  api.routes[APPROVE] = (init) => {
    void decide(init);
    if (!saved) server.items = [decision('a-9', '다른 사람의 메모')];
    return networkError();
  };
  await user.click(await rejecter());
  await user.type(memo(), '도입이 깁니다');
  await user.click(reject());
  // 저장된 결정이 보여 따로 알릴 것이 없다
  await screen.findByText(saved ? '반려 메모: 도입이 깁니다' : '반려 메모: 다른 사람의 메모');
  await again(view);
  await user.click(await rejecter());
  await waitFor(() => expect(memo().value).toBe(left));

  // 지난 검수에서 잃은 응답을 이번 검수의 것으로 말하지 않는다
  server.state = 'ASSETS_PENDING';
  server.version++;
  await user.click(reject());
  await screen.findByText(/· 반려를 보내기 전에 콘텐츠가 바뀌었습니다. 다른 사람이 먼저/);
});

test('409 뒤 제작 설정이 늦게 읽혀도 반려를 연다', async () => {
  const { user, api } = open();
  api.routes[APPROVE] = () => {
    api.routes[SETTINGS] = () => new Promise(() => {});
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await rejecter());
  await user.click(reject());
  await screen.findByText(/^APPROVAL_STALE · 검수한 버전 3/);
  await waitFor(() => expect(buttons()).toContain(REJECT));
});

test('둘 다 응답을 잃어도 저마다 앞의 키로 다시 보낸다', async () => {
  const { user, api, sent } = open();
  api.routes[APPROVE] = networkError;
  await user.click(await opener());
  await user.click(await rejecter());
  for (const [at, send] of [submit, reject, reject, submit].entries()) {
    await waitFor(() => expect(send().getAttribute('aria-disabled')).toBe('false'));
    await user.click(send());
    await waitFor(() => expect(sent()).toHaveLength(at + 1));
    await waitFor(() => expect(buttons()).toHaveLength(2));
  }
  const [approve, rejection, ...rest] = sent();
  expect(rest).toEqual([rejection, approve]);
  expect(rejection.key).not.toBe(approve.key);
});
