import { focusManager } from '@tanstack/react-query';
import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, test, vi } from 'vitest';
import type { components } from '@/api/schema.gen';
import type { Content } from '@/api/conversations';
import { ContentView } from '@/components/content-view';
import { CONTENT_ID, revision, TOPIC_ID, withScript } from './content-helpers';
import { channel, CHANNEL_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(`id=${CONTENT_ID}`) }));
afterEach(() => focusManager.setFocused(undefined));

type Again = components['schemas']['ScriptReapproval'];
type Item = Pick<components['schemas']['ScriptDecision'], 'approvalId' | 'decision' | 'subjectHash' | 'notes' | 'decidedAt'>;

const REVISION_ID = revision().revisionId;
const VIEW = `GET /api/v1/contents/${CONTENT_ID}`;
const REVISION = `${VIEW}/revisions/3`;
const DECIDE = `POST /api/v1/revisions/${REVISION_ID}/script-approvals`;
const READ = DECIDE.replace('POST', 'GET');
const EVIDENCE = '연결한 조사 회차에 유효한 근거 승인이 없습니다';
const PROBLEM = '앱이 음성을 만드는 방식인데 등록된 음색이 없습니다. 제작 설정에서 음색을 고르거나 음성 방식을 바꿔 주세요';
const AT = '2026-10-04T03:04:05Z';
const [OLD, NEW] = ['c'.repeat(64), 'd'.repeat(64)];

const voiceChanged = (values: Partial<Again> = {}): Again => ({
  reason: 'VOICE_CHANGED', productionSettingsVersion: 7, voiceSource: 'APP_SPEECH', voiceId: 'fake-ko', problem: null, ...values,
});
const noApproval = (values: Partial<Again> = {}) => voiceChanged({ reason: 'NO_EFFECTIVE_APPROVAL', ...values });

/** 결정 목록과 재승인의 판정은 서버처럼 한다. 결정하면 상태와 버전이 바뀌고 다시 승인할 것이 없어진다. */
function open(again: Again | null, values: Partial<Content> = {}, routes: Parameters<typeof stubApi>[0] = {}) {
  const server = {
    again, hash: OLD, items: [{ approvalId: 'approval-1', decision: 'APPROVE', subjectHash: OLD, notes: null, decidedAt: AT }] as Item[],
    content: withScript('주제', { state: 'RENDER_READY', version: 4, ...values }),
  };
  const save = (decision: Item['decision'], notes: string | null = null) => {
    const approvalId = `approval-${server.items.length + 1}`;
    server.items = [{ approvalId, decision, subjectHash: server.hash, notes, decidedAt: AT }, ...server.items];
    server.again = null;
    server.content = { ...server.content, version: server.content.version + 1, state: decision === 'APPROVE' ? 'ASSETS_PENDING' : 'SCRIPT_READY' };
    return { approvalId };
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [`GET /api/v1/channels/${CHANNEL_ID}/production-settings`]: () => failure(404, 'RESOURCE_NOT_FOUND'),
    [VIEW]: () => reply(200, server.content),
    [REVISION]: () => reply(200, { ...revision(), scriptSubjectHash: server.hash }),
    [READ]: () => reply(200, { items: server.items, effectiveApprovalId: null, reapproval: server.again }),
    [DECIDE]: (init) => {
      const body = JSON.parse(String(init.body));
      if (body.subjectHash !== server.hash || body.productionSettingsVersion !== server.again?.productionSettingsVersion) {
        return failure(409, 'APPROVAL_STALE');
      }
      return reply(201, save(body.decision, body.notes));
    },
    ...routes,
  });
  const app = renderApp(<ContentView />);
  return {
    ...app, api, server, save,
    sent: () => api.callsTo(DECIDE).map(({ init }) => ({
      key: new Headers(init.headers).get('Idempotency-Key'), csrf: new Headers(init.headers).get('X-CSRF-Token'), body: JSON.parse(String(init.body)),
    })),
    reload: () => act(() => app.client.invalidateQueries({ queryKey: ['content'] })),
  };
}

const region = () => screen.findByRole('region', { name: '대본 다시 승인' });
const gone = () => waitFor(() => expect(screen.queryByRole('region', { name: '대본 다시 승인' })).toBeNull());
const group = (name: string) => screen.getByRole('group', { name: `${name} 확인` });
const press = (name: string) => screen.findByRole('button', { name });
const submit = (name: string) => within(group(name)).getByRole('button', { name });
const comeBack = () => act(async () => {
  focusManager.setFocused(false);
  focusManager.setFocused(true);
});
const APPROVE = '대본 다시 승인';
const REJECT = '대본 반려';

test('음성이 바뀌었으면 이유와 고정될 음성을 보이고, 본 설정의 버전으로 다시 승인만 하게 한다', async () => {
  const { user, api, sent } = open(voiceChanged());
  const again = within(await region());
  again.getByText(/음성 방식이나 음색이 바뀌었거나, 앞 승인에 음성이 적혀 있지 않습니다.*앞 승인에 적힌 음성을 그대로 쓰고, 적혀 있지 않으면 음성과 제작 계획을 만들 수 없습니다/);
  again.getByText('앱이 만드는 음성 · 음색 fake-ko');
  expect(screen.queryByRole('button', { name: REJECT })).toBeNull();
  // 제작 설정을 따로 읽지 않는다
  expect(api.callsTo(`GET /api/v1/channels/${CHANNEL_ID}/production-settings`)).toHaveLength(0);

  await user.click(await press(APPROVE));
  const confirm = within(group(APPROVE));
  confirm.getByText(/‘파일 준비 중’ 단계로 돌아가고/);
  confirm.getByText(/앞 승인으로 만든 작업은 이어지지 않습니다.*이미 보낸 요청은 끝까지 갑니다/);
  confirm.getByText(/‘차단됨’으로 남습니다.*취소하고, 결과를 모르는 작업은 대조를 마쳐야 콘텐츠를 보관할 수 있습니다/);
  expect(sent()).toHaveLength(0);
  await user.click(submit(APPROVE));
  await screen.findByText('파일 준비 중');
  await waitFor(() => expect(within(screen.getByRole('region', { name: APPROVE })).getByRole('status').textContent).toMatch(/^대본을 다시 승인했습니다/));
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  expect(document.activeElement).toBe(await region());
  expect(sent()).toMatchObject([{ csrf: 'csrf-1' }]);
  expect(sent()[0]!.body).toEqual({ decision: 'APPROVE', subjectVersion: 3, subjectHash: OLD, productionSettingsVersion: 7, lastDecisionId: 'approval-1' });
});

test('제작 계획보다 위에 있다', async () => {
  open(voiceChanged(), { state: 'ASSETS_PENDING' });
  const plan = await screen.findByRole('region', { name: '제작 계획 미리보기' });
  expect((await region()).compareDocumentPosition(plan) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
});

test('다시 승인할 것이 없으면 구역도 해시 조회도 없다', async () => {
  const { api } = open(null);
  await waitFor(() => expect(api.callsTo(READ)).toHaveLength(1));
  await screen.findByText('한글의 탄생');
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
  // 대본 글을 읽은 한 번뿐이다
  expect(api.callsTo(REVISION)).toHaveLength(1);
});

test.each([
  [{ state: 'UPLOAD_PRIVATE_PENDING' }],
  [{ state: 'RENDER_READY', archivedAt: '2026-10-05T00:00:00Z' }],
  [{ state: 'RENDER_READY', currentRevision: null }],
] as [Partial<Content>][])('다시 승인할 수 없는 콘텐츠는 묻지 않는다 %o', async (values) => {
  const { api } = open(voiceChanged(), values);
  await screen.findByText('마지막 변경');
  await screen.findByText(/대본 다시 시도|한글의 탄생|아직 대본이 없습니다/);
  expect(api.callsTo(READ)).toHaveLength(0);
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
});

test.each([
  ['SCRIPT_READY', '대본 검수 요청'],
  ['AWAITING_SCRIPT_REVIEW', '승인 전 확인'],
] as const)('%s 에서는 마지막 반려만 확인하고 다시 승인하게 하지 않는다', async (state, name) => {
  const { api } = open(voiceChanged(), { state });
  await waitFor(() => expect(api.callsTo(READ)).toHaveLength(1));
  await screen.findByRole('region', { name });
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
});

test('유효한 승인이 없으면 알리고, 확인할 영향과 메모를 받아 반려한다', async () => {
  const { user, sent } = open(noApproval({ voiceSource: 'SCENE_VIDEO', voiceId: null }));
  const again = within(await region());
  again.getByText(/지금 유효한 승인이 없습니다.*까닭은 이 화면에서 알 수 없습니다/);
  again.getByText('장면 영상에 든 목소리');
  again.getByText(/서버가 사실을 확인하지 않습니다.*승인하는 사람이/);
  expect(again.queryByRole('link')).toBeNull();
  await press(APPROVE);
  await user.click(await press(REJECT));
  within(group(REJECT)).getByText(/승인하려면 대본 아래에서 검수를 먼저 요청해야 합니다/);
  const notes = screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)');
  // 서버는 NFC 가 아닌 글을 거절한다. macOS 에서 붙여 넣은 한글은 풀어져 있을 수 있다
  await user.type(notes, '  도입이 깁니다 '.normalize('NFD'));
  await user.click(submit(REJECT));
  await screen.findByText('대본 준비됨');
  within(await region()).getByText(/^대본을 반려했습니다.*대본 아래에서 검수를 다시 요청할 수 있습니다/);
  expect(document.activeElement).toBe(await region());
  expect(sent()[0]!.body).toEqual({
    decision: 'REJECT', subjectVersion: 3, subjectHash: OLD, productionSettingsVersion: 7, lastDecisionId: 'approval-1', notes: '도입이 깁니다',
  });
});

test.each([[false], [true]])('반려한 뒤 검수를 다시 요청했으면 다시 요청하라는 안내를 남기지 않는다(응답 유실 %s)', async (lost) => {
  const { user, api, client, server, save } = open(noApproval());
  if (lost) {
    api.routes[DECIDE] = () => {
      save('REJECT');
      return networkError();
    };
  }
  await user.click(await press(REJECT));
  await user.click(submit(REJECT));
  await screen.findByText(/검수를 다시 요청할 수 있습니다/);
  server.content = { ...server.content, version: 6, state: 'AWAITING_SCRIPT_REVIEW' };
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await screen.findByText('1차 확인 대기');
  await waitFor(() => expect(screen.queryByRole('region', { name: APPROVE })).toBeNull());

  // 승인된 뒤 결정 목록이 다 온 뒤에도 지난 반려를 다시 알리지 않는다
  const reads = api.callsTo(READ).length;
  save('APPROVE');
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await screen.findByText('파일 준비 중');
  await waitFor(() => expect(api.callsTo(READ).length).toBeGreaterThan(reads));
  await act(() => client.refetchQueries({ queryKey: ['script-reapproval'] }));
  expect(screen.queryByRole('region', { name: APPROVE })).toBeNull();
});

test.each([[true], [false]])('보내지 않았다는 안내는 검수를 거쳐 승인된 뒤에 남지 않는다(검수 대기를 봄 %s)', async (seen) => {
  const { user, client, server, save } = open(noApproval());
  const reload = () => act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await user.click(await press(APPROVE));
  save('REJECT', '남의 반려');
  await user.click(submit(APPROVE));
  await screen.findByText('대본 준비됨');
  await screen.findByText(/^보내지 않았습니다/);
  server.content = { ...server.content, version: 6, state: 'AWAITING_SCRIPT_REVIEW' };
  if (seen) {
    reload();
    await screen.findByText('1차 확인 대기');
    await waitFor(() => expect(screen.queryByText(/^보내지 않았습니다/)).toBeNull());
  }
  save('APPROVE');
  reload();
  await screen.findByText('파일 준비 중');
  await act(() => client.refetchQueries({ queryKey: ['script-reapproval'] }));
  expect(screen.queryByText(/^보내지 않았습니다/)).toBeNull();
});

test('보내기 직전에 이미 검수를 다시 기다리면 보내지 않았다는 안내를 승인된 뒤까지 남기지 않는다', async () => {
  const { user, client, server, save } = open(noApproval());
  await user.click(await press(APPROVE));
  save('REJECT', '남의 반려');
  server.content = { ...server.content, version: 6, state: 'AWAITING_SCRIPT_REVIEW' };
  await user.click(submit(APPROVE));
  await screen.findByText('1차 확인 대기');
  await screen.findByText('반려 메모: 남의 반려');
  await waitFor(() => expect(screen.queryByRole('region', { name: APPROVE })).toBeNull());
  save('APPROVE');
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await screen.findByText('파일 준비 중');
  await act(() => client.refetchQueries({ queryKey: ['script-reapproval'] }));
  expect(screen.queryByText(/^보내지 않았습니다/)).toBeNull();
});

test('응답을 잃은 결정을 확인하지 못한 채 검수를 새로 기다리면 알리고, 콘텐츠가 또 바뀌면 지운다. 반려 메모는 남긴다', async () => {
  const { user, api, client, server, save } = open(noApproval());
  const [view, read] = [api.routes[VIEW]!, api.routes[READ]!];
  const reload = () => act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  api.routes[DECIDE] = () => {
    api.routes[VIEW] = api.routes[READ] = () => failure(400, 'VALIDATION_FAILED');
    return networkError();
  };
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '도입이 깁니다');
  await user.click(submit(REJECT));
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  save('REJECT', '남의 반려');
  server.content = { ...server.content, version: 6, state: 'AWAITING_SCRIPT_REVIEW' };
  Object.assign(api.routes, { [VIEW]: view, [READ]: read });
  reload();
  await screen.findByText('1차 확인 대기');
  within(await region()).getByText(/^앞에서 보낸 결정의 결과는 확인하지 못했습니다. 지금은 콘텐츠가 대본 검수를 새로 기다리고 있습니다/);

  save('APPROVE');
  server.again = noApproval();
  reload();
  await screen.findByText('파일 준비 중');
  await waitFor(() => expect(screen.queryByText(/결과는 확인하지 못했습니다/)).toBeNull());
  await user.click(await press(REJECT));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('도입이 깁니다');
});

test('응답을 잃은 반려가 저장된 것을 확인했으면 메모를 지우고, 검수를 다시 기다려도 확인하지 못했다고 하지 않는다', async () => {
  const { user, api, client, server, save } = open(noApproval());
  api.routes[DECIDE] = () => {
    save('REJECT', '도입이 깁니다');
    return networkError();
  };
  const reload = () => act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '도입이 깁니다');
  await user.click(submit(REJECT));
  await screen.findByText(/같은 결정\(반려\)이 저장돼 있습니다/);
  server.content = { ...server.content, version: 6, state: 'AWAITING_SCRIPT_REVIEW' };
  reload();
  await screen.findByText('1차 확인 대기');
  await waitFor(() => expect(screen.queryByRole('region', { name: APPROVE })).toBeNull());
  save('APPROVE');
  server.again = noApproval();
  reload();
  // 검수를 기다리는 동안에는 첫 검수의 반려가 보인다
  await screen.findByText('파일 준비 중');
  await user.click(await press(REJECT));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('');
});

test('검수를 기다리는 것을 보지 못한 채 승인됐으면, 결정 목록을 읽는 동안 지난 반려를 알리지 않는다', async () => {
  const { user, api, client, save } = open(noApproval());
  await user.click(await press(REJECT));
  await user.click(submit(REJECT));
  await screen.findByText(/^대본을 반려했습니다.*검수를 다시 요청할 수 있습니다/);
  save('APPROVE');
  api.routes[READ] = () => new Promise(() => {});
  act(() => void client.invalidateQueries({ queryKey: ['content'] }));
  await screen.findByText('파일 준비 중');
  expect(screen.queryByText(/대본을 반려했습니다/)).toBeNull();
});

test('메모를 비우거나 빈칸만 적으면 보내지 않는다', async () => {
  const { user, sent } = open(noApproval());
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '   ');
  await user.click(submit(REJECT));
  await screen.findByText(/^대본을 반려했습니다/);
  expect(sent()[0]!.body).not.toHaveProperty('notes');
});

test('연결한 근거에 유효한 승인이 없으면 이유와 근거 링크를 보이고 반려만 하게 한다', async () => {
  const { user, sent } = open(noApproval({ voiceSource: 'SCENE_VIDEO', voiceId: null, problem: EVIDENCE }));
  const again = within(await region());
  again.getByText(EVIDENCE);
  again.getByText(/근거 화면에서 승인할 수 있는지 확인하고 승인하세요.*최근 회차를 승인해도 이 이유는 남습니다/);
  expect(again.getByRole('link', { name: '연결한 근거 확인하기' }).getAttribute('href')).toBe(`/topics/research?id=${TOPIC_ID}&content=${CONTENT_ID}`);
  // 장면 영상의 목소리를 쓰면 음색은 이유가 될 수 없다
  expect(again.queryByRole('link', { name: /제작 설정/ })).toBeNull();
  expect(again.queryByRole('button', { name: APPROVE })).toBeNull();
  await user.click(await press(REJECT));
  await user.click(submit(REJECT));
  await screen.findByText(/^대본을 반려했습니다/);
  expect(sent()).toMatchObject([{ body: { decision: 'REJECT' } }]);
});

test('앱이 만드는 음성이면 근거와 음성 가운데 무엇이 이유인지 단정하지 않고 두 화면을 함께 안내한다', async () => {
  open(noApproval({ problem: EVIDENCE }));
  const again = within(await region());
  again.getByText(EVIDENCE);
  again.getByRole('link', { name: '연결한 근거 확인하기' });
  again.getByRole('link', { name: '제작 설정 열기 (새 창)' });
});

test('등록된 음색이 없으면 이유와 제작 설정 링크를 보이고 반려만 하게 한다', async () => {
  open(noApproval({ voiceId: null, problem: PROBLEM }));
  const again = within(await region());
  again.getByText(PROBLEM);
  again.getByText('앱이 만드는 음성 · 음색 없음');
  again.getByText(/OWNER 만/);
  const link = again.getByRole('link', { name: '제작 설정 열기 (새 창)' });
  expect(['href', 'target', 'rel'].map((name) => link.getAttribute(name))).toEqual([`/channels/settings?id=${CHANNEL_ID}`, '_blank', 'noopener']);
  again.getByRole('button', { name: REJECT });
  expect(again.queryByRole('button', { name: APPROVE })).toBeNull();
});

test('제작 설정을 고치고 돌아오면 다시 읽어 승인할 수 있다', async () => {
  const { server } = open(voiceChanged({ voiceId: null, problem: PROBLEM }));
  await screen.findByText(PROBLEM);
  server.again = voiceChanged({ productionSettingsVersion: 8 });
  await comeBack();
  await press(APPROVE);
  screen.getByText(/확인할 내용이 바뀌었습니다/);
  expect(screen.queryByText(PROBLEM)).toBeNull();
});

test.each([
  ['해시', (server: ReturnType<typeof open>['server']) => (server.hash = NEW)],
  ['까닭', (server) => (server.again = noApproval())],
  ['설정 버전', (server) => (server.again = voiceChanged({ productionSettingsVersion: 8 }))],
  ['음성 방식', (server) => (server.again = voiceChanged({ voiceSource: 'SCENE_VIDEO' }))],
  ['음색', (server) => (server.again = voiceChanged({ voiceId: 'fake-en' }))],
] as [string, (server: ReturnType<typeof open>['server']) => unknown][])('확인한 뒤 %s 이(가) 바뀌면 보내지 않고 다시 확인받는다', async (_, change) => {
  const { user, server, sent } = open(voiceChanged());
  await user.click(await press(APPROVE));
  change(server);
  await user.click(submit(APPROVE));
  await screen.findByText(/바뀌어 실행하지 않았습니다/);
  screen.getByText(/확인할 내용이 바뀌었습니다/);
  expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await press(APPROVE));
  const { productionSettingsVersion } = server.again!;
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(sent()).toMatchObject([{ body: { subjectHash: server.hash, productionSettingsVersion } }]);
});

test('확인한 뒤 승인할 수 없게 됐으면 보내지 않고 이유를 보인다', async () => {
  const { user, server, sent } = open(noApproval());
  await user.click(await press(APPROVE));
  server.again = noApproval({ problem: EVIDENCE });
  await user.click(submit(APPROVE));
  await screen.findByText(EVIDENCE);
  screen.getByText(/바뀌어 실행하지 않았습니다/);
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  expect(sent()).toHaveLength(0);
});

test('보내기 직전에 다시 승인할 것이 없어졌으면 보내지 않고 이유를 남긴다', async () => {
  const { user, save, sent } = open(voiceChanged());
  await user.click(await press(APPROVE));
  save('APPROVE');
  await user.click(submit(APPROVE));
  await screen.findByText(/^보내지 않았습니다.*다른 사람이 먼저 결정했거나/);
  await screen.findByText('파일 준비 중');
  expect(document.activeElement).toBe(await region());
  expect(sent()).toHaveLength(0);
});

test('최신 내용을 읽지 못하면 보내지 않는다', async () => {
  const { user, api, sent } = open(voiceChanged());
  await user.click(await press(APPROVE));
  api.routes[READ] = networkError;
  await user.click(submit(APPROVE));
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  expect(sent()).toHaveLength(0);
});

test('응답을 잃었는데 저장되지 않았으면 같은 내용은 같은 키로, 바뀐 내용은 새 키로 보낸다', async () => {
  const { user, api, server, sent } = open(noApproval());
  const decide = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => failure(500, 'INTERNAL_ERROR');
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/같은 내용으로 다시 누르면/);
  // 사람이 누르기 전에는 다시 보내지 않는다
  expect(sent()).toHaveLength(1);
  await waitFor(() => expect(submit(APPROVE).getAttribute('aria-disabled')).toBe('false'));
  await user.click(submit(APPROVE));
  await waitFor(() => expect(sent()).toHaveLength(2));
  await waitFor(() => expect(submit(APPROVE).getAttribute('aria-disabled')).toBe('false'));
  api.routes[DECIDE] = decide;
  server.again = noApproval({ productionSettingsVersion: 8 });
  await comeBack();
  await screen.findByText(/확인할 내용이 바뀌었습니다/);
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  const [first, second, third] = sent();
  expect(second).toEqual(first);
  expect(third!.key).not.toBe(first!.key);
});

test.each(['APPROVE', 'REJECT'] as const)('응답을 잃었지만 저장됐으면 다시 읽어 결과를 보인다 (%s)', async (decision) => {
  const { user, api, save, sent } = open(noApproval());
  api.routes[DECIDE] = () => {
    save(decision);
    return networkError();
  };
  const name = decision === 'APPROVE' ? APPROVE : REJECT;
  await user.click(await press(name));
  await user.click(submit(name));
  await screen.findByText(new RegExp(`같은 결정\\(${decision === 'APPROVE' ? '승인' : '반려'}\\)이 저장돼 있습니다. 다른 사람이 한 결정인지는 알 수 없습니다. 콘텐츠는`));
  expect(screen.queryByRole('button', { name })).toBeNull();
  expect(document.activeElement).toBe(await region());
  expect(sent()).toHaveLength(1);
});

test('응답을 잃은 뒤 저장되지 않은 채 다시 승인할 것이 없어지면 저장됐다고 하지 않는다', async () => {
  const { user, api, server } = open(voiceChanged());
  api.routes[DECIDE] = () => {
    server.again = null;
    return networkError();
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/보낸 결정은 저장돼 있지 않고/);
  expect(screen.queryByText(/다시 승인했습니다/)).toBeNull();
});

test.each(['APPROVAL_STALE', 'CONTENT_STATE_CONFLICT'] as const)('%s 면 다시 읽고, 이유를 남긴 채 처음부터 확인받는다', async (code) => {
  const { user, api, server, sent } = open(noApproval());
  const decide = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => {
    server.content = { ...server.content, version: 5 };
    return failure(409, code);
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(new RegExp(`· ${code}$`));
  await screen.findByText(/진행 버전 5/);
  screen.getByText(new RegExp(`· ${code}$`));
  expect(screen.getAllByRole('alert')).toHaveLength(1);
  api.routes[DECIDE] = decide;
  await user.click(await press(APPROVE));
  expect(sent()).toHaveLength(1);
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(screen.queryByText(new RegExp(code))).toBeNull();
  expect(sent()[1]!.key).not.toBe(sent()[0]!.key);
});

test('거절된 뒤 구역의 내용이 사라져도 이유가 남고 초점이 그리로 간다', async () => {
  const { user, api, server } = open(voiceChanged());
  api.routes[DECIDE] = () => {
    server.again = null;
    return failure(409, 'CONTENT_STATE_CONFLICT');
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/· CONTENT_STATE_CONFLICT$/);
  await waitFor(() => expect(screen.queryByRole('button', { name: APPROVE })).toBeNull());
  expect(document.activeElement).toBe(await region());
});

test('REVIEWER 가 아니면 이유를 알리고 두 결정을 모두 거둔다', async () => {
  const { user, api } = open(noApproval());
  api.routes[DECIDE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/REVIEWER 이상만 할 수 있습니다/);
  for (const name of [APPROVE, REJECT]) expect(screen.queryByRole('button', { name })).toBeNull();
});

test('422 면 이유를 남기고 다시 읽는다', async () => {
  const { user, api, server } = open(voiceChanged());
  api.routes[DECIDE] = () => {
    server.again = voiceChanged({ voiceId: null, problem: PROBLEM, productionSettingsVersion: 8 });
    return failure(422, 'UNPROCESSABLE_REQUEST', [{ path: 'revisionId', reason: '음색 없음' }]);
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(PROBLEM);
  screen.getByText(/· UNPROCESSABLE_REQUEST$/);
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
});

test.each([READ, DECIDE])('볼 수 없으면 콘텐츠를 가린다 (%s)', async (route) => {
  const { user, api, client } = open(voiceChanged());
  const button = await press(APPROVE);
  api.routes[route] = () => failure(404, 'RESOURCE_NOT_FOUND');
  if (route === READ) await act(() => client.invalidateQueries({ queryKey: ['script-reapproval'] }));
  else {
    await user.click(button);
    await user.click(submit(APPROVE));
  }
  await screen.findByText('콘텐츠를 볼 수 없습니다');
});

test('다시 승인할 것이 있는지 읽지 못하면 알리고 다시 확인하게 한다', async () => {
  const { user, api } = open(null, {}, { [READ]: () => failure(400, 'VALIDATION_FAILED') });
  await screen.findByText('대본을 다시 승인해야 하는지 확인하지 못했습니다.');
  api.routes[READ] = () => reply(200, { items: [], effectiveApprovalId: null, reapproval: voiceChanged() });
  await user.click(await press('다시 확인'));
  await press(APPROVE);
  expect(screen.queryByRole('alert')).toBeNull();
});

test('콘텐츠의 버전이 바뀌면 다시 읽는다', async () => {
  const { server, reload } = open(null);
  await screen.findByText('한글의 탄생');
  server.again = voiceChanged();
  server.content = { ...server.content, version: 5 };
  await reload();
  await region();
  server.again = null;
  server.content = { ...server.content, version: 6 };
  await reload();
  await gone();
});

const lose = ({ api, save }: ReturnType<typeof open>, ...saved: [] | Parameters<typeof save>) => {
  api.routes[DECIDE] = () => {
    if (saved.length) save(...(saved as Parameters<typeof save>));
    return networkError();
  };
};
const signalTo = () => {
  const sources: EventTarget[] = [];
  vi.stubGlobal('EventSource', class extends EventTarget {
    static CLOSED = 2;
    readyState = 1;
    constructor() { super(); sources.push(this); }
    close() {}
  });
  return (version: number) => act(async () => void sources.at(-1)!.dispatchEvent(
    new MessageEvent('snapshot', { data: JSON.stringify({ contentId: CONTENT_ID, version, jobs: {} }) })));
};

test.each([
  ['종류', () => ({ decision: 'APPROVE' })],
  ['메모', () => ({ notes: '다른 메모' })],
  ['해시', () => ({ subjectHash: NEW })],
] as [string, () => Partial<Item>][])('응답을 잃은 사이 저장된 결정의 %s 이(가) 다르면 보낸 결정이라 하지 않는다', async (_, other) => {
  const view = open(noApproval());
  const { user, api, server, save } = view;
  api.routes[DECIDE] = () => {
    save('REJECT', '도입이 깁니다');
    server.items = [{ ...server.items[0]!, ...other() }, ...server.items.slice(1)];
    return networkError();
  };
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '도입이 깁니다');
  await user.click(submit(REJECT));
  await screen.findByText(/보낸 결정은 저장돼 있지 않고/);
  expect(screen.queryByText(/같은 결정/)).toBeNull();
});

test('응답을 잃은 결정이 저장된 뒤 다른 결정이 더 있어도 저장됐다고 알린다', async () => {
  const view = open(noApproval());
  const { user, api, save } = view;
  api.routes[DECIDE] = () => {
    save('APPROVE');
    save('REJECT', '남의 반려');
    return networkError();
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/같은 결정\(승인\)이 저장돼 있습니다.*그 뒤에 다른 결정이 더 있습니다/);
  expect(screen.queryByText(/단계부터 다시 진행합니다/)).toBeNull();
});

test('보내기 전에 있던 같은 결정은 보낸 결정으로 보지 않는다', async () => {
  const { user, api, server } = open(noApproval());
  api.routes[DECIDE] = () => {
    server.again = null;
    return networkError();
  };
  // approval-1 이 같은 해시의 승인이다
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/보낸 결정은 저장돼 있지 않고/);
});

test('목록이 보내기 전의 결정까지 닿지 않으면 저장되지 않았다고 하지 않는다', async () => {
  const { user, api, server } = open(noApproval());
  api.routes[DECIDE] = () => {
    server.again = null;
    server.items = Array.from({ length: 100 }, (_, at) => ({ approvalId: `later-${at}`, decision: 'REJECT', subjectHash: OLD, notes: null, decidedAt: AT }));
    return networkError();
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/저장됐는지 확인할 수 없습니다/);
  expect(screen.queryByText(/저장돼 있지 않고/)).toBeNull();
});

test('응답을 잃은 결정이 저장된 뒤 다시 승인할 것이 생기면 새 키로 보낸다', async () => {
  const view = open(noApproval());
  const { user, api, server, sent } = view;
  const decide = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => {
    view.save('APPROVE');
    // 승인이 다시 무효가 됐다. 앞의 키로 보내면 지난 응답만 받는다
    server.again = noApproval();
    server.content = { ...server.content, state: 'RENDER_READY' };
    return networkError();
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/같은 결정\(승인\)이 저장돼 있습니다/);
  api.routes[DECIDE] = decide;
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  const [first, second] = sent();
  // 앞의 결정이 저장돼 마지막 결정이 달라졌다. 그 밖의 내용은 같다
  expect(first!.body.lastDecisionId).toBe('approval-1');
  expect(second!.body).toEqual({ ...first!.body, lastDecisionId: 'approval-2' });
  expect(second!.key).not.toBe(first!.key);
});

test('저장한 뒤 다른 사람이 다시 결정하면 지난 결과를 거둔다', async () => {
  const { user, server, save, reload } = open(noApproval());
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  save('APPROVE');
  server.again = voiceChanged({ productionSettingsVersion: 9 });
  await reload();
  await press(APPROVE);
  expect(screen.queryByText(/^대본을 다시 승인했습니다/)).toBeNull();
});

test('저장한 직후 설정이 또 바뀌어도 저장됐다고 알리고 다시 승인하게 한다', async () => {
  const { user, api, server, save, sent } = open(voiceChanged());
  api.routes[DECIDE] = () => {
    const saved = save('APPROVE');
    server.again = voiceChanged({ productionSettingsVersion: 8, voiceId: 'fake-en' });
    return reply(201, saved);
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  screen.getByText('앱이 만드는 음성 · 음색 fake-en');
  await press(APPROVE);
  expect(sent()).toHaveLength(1);
});

test('저장한 뒤 다시 읽기 전에는 앞의 조회로 같은 것을 다시 누르게 하지 않는다', async () => {
  const { user, api } = open(voiceChanged());
  const button = await press(APPROVE);
  await user.click(button);
  const [read, view] = [api.routes[READ]!, api.routes[VIEW]!];
  const decide = api.routes[DECIDE]!;
  const pending: (() => void)[] = [];
  const hold = (route: typeof read): typeof read => (init) => new Promise((done) => pending.push(async () => done(await route(init))));
  api.routes[DECIDE] = (init) => {
    api.routes[READ] = hold(read);
    api.routes[VIEW] = hold(view);
    return decide(init);
  };
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  api.routes[READ] = read;
  api.routes[VIEW] = view;
  await act(async () => pending.forEach((finish) => finish()));
  await screen.findByText('파일 준비 중');
});

test('보내지 않았다는 말은 다시 승인할 것이 다시 보이면 지난 이야기라 지운다', async () => {
  const { user, server, save, reload } = open(voiceChanged());
  await user.click(await press(APPROVE));
  save('APPROVE');
  await user.click(submit(APPROVE));
  await screen.findByText(/^보내지 않았습니다/);
  server.again = voiceChanged({ productionSettingsVersion: 8 });
  await comeBack();
  await press(APPROVE);
  server.again = null;
  server.content = { ...server.content, version: 9 };
  await reload();
  await gone();
});

test('REVIEWER 가 아니라는 이유는 콘텐츠를 다시 읽거나 진행 신호로 구역이 새로 생겨도 남는다', async () => {
  const signal = signalTo();
  const { user, api, server } = open(noApproval());
  api.routes[DECIDE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/REVIEWER 이상만 할 수 있습니다/);
  server.content = { ...server.content, version: 6 };
  await signal(6);
  await screen.findByText(/진행 버전 6/);
  await screen.findByText(/REVIEWER 이상만 할 수 있습니다/);
  for (const name of [APPROVE, REJECT]) expect(screen.queryByRole('button', { name })).toBeNull();
});

test('확인하는 동안 진행 신호로 버전이 바뀌면 확인이 닫힌 까닭을 알리고, 다시 확인받아 승인한다', async () => {
  const signal = signalTo();
  const { user, api, server, sent } = open(voiceChanged());
  await user.click(await press(APPROVE));
  expect(screen.queryByText(/확인할 내용이 바뀌었습니다/)).toBeNull();
  const view = api.routes[VIEW]!;
  let finish = () => {};
  api.routes[VIEW] = (init) => new Promise((done) => (finish = async () => done(await view(init))));
  server.content = { ...server.content, version: 6, state: 'REVIEW_REQUIRED' };
  await signal(6);
  await screen.findByText('최신 콘텐츠를 불러오는 중입니다');
  api.routes[VIEW] = view;
  await act(async () => finish());
  await screen.findByText(/확인할 내용이 바뀌었습니다/);
  expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(screen.queryByText(/확인할 내용이 바뀌었습니다/)).toBeNull();
  expect(sent()).toHaveLength(1);
});

test('바뀌었다고 알릴 자리는 비어 있을 때도 있다', async () => {
  open(voiceChanged());
  expect(within(await region()).getByRole('status').textContent).toBe('');
});

test.each([
  ['CSRF_TOKEN_INVALID', 403, true],
  ['INTERNAL_ERROR', 500, true],
  ['APPROVAL_STALE', 409, false],
  ['UNPROCESSABLE_REQUEST', 422, false],
] as const)('응답을 잃은 뒤 다시 누른 요청이 %s 로 거절되면 같은 키를 쓰는지 가른다', async (code, status, same) => {
  const view = open(noApproval());
  const { user, api, sent } = view;
  const decide = api.routes[DECIDE]!;
  const again = async () => {
    if (!screen.queryByRole('group', { name: `${APPROVE} 확인` })) await user.click(await press(APPROVE));
    await waitFor(() => expect(submit(APPROVE).getAttribute('aria-disabled')).toBe('false'));
    await user.click(submit(APPROVE));
  };
  lose(view);
  await again();
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  api.routes[DECIDE] = () => failure(status, code);
  await again();
  await screen.findByText(new RegExp(`· ${code}$`));
  api.routes[DECIDE] = decide;
  await again();
  await screen.findByText(/^대본을 다시 승인했습니다/);
  const [first, second, third] = sent();
  expect(second).toEqual(first);
  if (same) expect(third).toEqual(first);
  else expect(third!.key).not.toBe(first!.key);
});

test('응답을 잃은 뒤 다른 내용이 409 로 거절돼도 앞에서 보낸 결정의 결과를 계속 확인한다', async () => {
  const view = open(noApproval());
  const { user, api, server, save, sent } = view;
  lose(view);
  await user.click(await press(REJECT));
  await user.click(submit(REJECT));
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  // 승인을 누른 사이 앞의 반려가 저장됐다
  api.routes[DECIDE] = () => {
    save('REJECT');
    return failure(409, 'CONTENT_STATE_CONFLICT');
  };
  server.again = noApproval();
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/같은 결정\(반려\)이 저장돼 있습니다/);
  expect(sent()).toHaveLength(2);
});

test('반려의 응답을 잃고 다시 읽기도 실패하면 알리고 다시 확인하게 한다', async () => {
  const view = open(noApproval());
  const { user, api, save } = view;
  const read = api.routes[READ]!;
  api.routes[DECIDE] = () => {
    save('REJECT');
    api.routes[READ] = () => failure(400, 'VALIDATION_FAILED');
    return networkError();
  };
  await user.click(await press(REJECT));
  await user.click(submit(REJECT));
  await screen.findByText('보낸 결정이 저장됐는지 확인하지 못했습니다.');
  screen.getByText('대본 준비됨');
  api.routes[READ] = read;
  await user.click(await press('다시 확인'));
  await screen.findByText(/같은 결정\(반려\)이 저장돼 있습니다/);
});

test('409 뒤 버전과 내용이 그대로여도 확인을 처음부터 받는다', async () => {
  const { user, api, sent } = open(voiceChanged());
  api.routes[DECIDE] = () => failure(409, 'APPROVAL_STALE');
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/· APPROVAL_STALE$/);
  await waitFor(() => expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull());
  await press(APPROVE);
  expect(sent()).toHaveLength(1);
});

test('반려를 보내는 동안 승인을 감추고 메모를 고치지 못하게 한다', async () => {
  const { user, api } = open(noApproval());
  let finish: (response: Response) => void = () => {};
  api.routes[DECIDE] = () => new Promise((done) => (finish = done));
  await user.click(await press(REJECT));
  const notes = screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)');
  await user.type(notes, '메모');
  screen.getByRole('button', { name: APPROVE });
  await user.click(submit(REJECT));
  await waitFor(() => expect(api.callsTo(DECIDE)).toHaveLength(1));
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  expect(notes.readOnly).toBe(true);
  await act(async () => finish(failure(400, 'VALIDATION_FAILED')));
  await press(APPROVE);
  expect(notes.readOnly).toBe(false);
});

test('승인을 보내는 동안 반려를 감춘다', async () => {
  const { user, api } = open(noApproval());
  let finish: (response: Response) => void = () => {};
  api.routes[DECIDE] = () => new Promise((done) => (finish = done));
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await waitFor(() => expect(api.callsTo(DECIDE)).toHaveLength(1));
  expect(screen.queryByRole('button', { name: REJECT })).toBeNull();
  await act(async () => finish(failure(400, 'VALIDATION_FAILED')));
  await press(REJECT);
});

test('사람이 다른 곳으로 옮긴 초점은 구역이 사라져도 빼앗지 않는다', async () => {
  const { user, server, reload } = open(voiceChanged());
  await user.click(await press(APPROVE));
  // 누른 곳에 초점을 받을 것이 없어도 이 구역을 떠난 것이다
  await user.click(screen.getByRole('heading', { level: 1 }));
  expect(document.activeElement).toBe(document.body);
  server.again = null;
  server.content = { ...server.content, version: 5 };
  await reload();
  await gone();
  await screen.findByText('한글의 탄생');
  expect(document.activeElement).toBe(document.body);
});

test('새 버전의 대본에는 앞 버전의 결과와 메모를 잇지 않는다', async () => {
  const next = { ...withScript('').currentRevision!, revisionId: '9d8c7b6a-5555-4666-8777-eeeeffff0000', revisionNo: 4 };
  const { user, api, server, reload } = open(noApproval(), {}, {
    [`${VIEW}/revisions/4`]: () => reply(200, { ...revision(), ...next }),
    [`GET /api/v1/revisions/${next.revisionId}/script-approvals`]: () => reply(200, { items: [], effectiveApprovalId: null, reapproval: noApproval() }),
  });
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '앞 메모');
  api.routes[DECIDE] = networkError;
  await user.click(submit(REJECT));
  await screen.findByText(/처리됐는지 알 수 없습니다/);
  server.content = { ...server.content, version: 8, currentRevision: next };
  await reload();
  await waitFor(() => expect(api.callsTo(`${VIEW}/revisions/4`)).not.toHaveLength(0));
  await user.click(await press(REJECT));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('');
  expect(within(await region()).getByRole('status').textContent).toBe('');
});

test('새 버전의 대본으로 바뀌면 앞 버전을 승인한 결과를 거둔다', async () => {
  const next = { ...withScript('').currentRevision!, revisionId: '9d8c7b6a-5555-4666-8777-eeeeffff0000', revisionNo: 4 };
  const { user, server, reload } = open(voiceChanged(), {}, {
    [`${VIEW}/revisions/4`]: () => reply(200, { ...revision(), ...next }),
    [`GET /api/v1/revisions/${next.revisionId}/script-approvals`]: () => reply(200, { items: [], effectiveApprovalId: null, reapproval: null }),
  });
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  server.content = { ...server.content, version: 8, state: 'SCRIPT_READY', currentRevision: next };
  await reload();
  await gone();
});

test('보관한 채널이면 거절 이유도 감춘다', async () => {
  const { user, api, client } = open(voiceChanged());
  api.routes[DECIDE] = () => failure(409, 'CONTENT_STATE_CONFLICT');
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/· CONTENT_STATE_CONFLICT$/);
  api.routes['GET /api/v1/channels'] = () =>
    reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID, archivedAt: '2026-10-05T00:00:00Z' }], nextCursor: null });
  await act(() => client.invalidateQueries({ queryKey: ['channels'] }));
  await screen.findByText(/보관한 채널입니다/);
  await gone();
});

const other = (approvalId: string, notes: string | null, decision: Item['decision'] = 'REJECT'): Item =>
  ({ approvalId, decision, subjectHash: OLD, notes, decidedAt: AT });

test.each([
  ['승인', other('a-1', null, 'APPROVE'), /^이 버전은 .*에 승인됐습니다/, null],
  ['메모가 있는 승인', other('a-1', '음성만 다시 확인', 'APPROVE'), /에 승인됐습니다/, '승인 메모: 음성만 다시 확인'],
  ['반려', other('a-1', '도입이 깁니다'), /^이 버전은 .*에 반려됐습니다/, '반려 메모: 도입이 깁니다'],
  ['메모가 없는 반려', other('a-1', null), /에 반려됐습니다/, '반려 메모: 없음'],
] as const)('결정하기 전에 마지막 결정(%s)과 시각, 메모를 보인다', async (_, last, text, notes) => {
  const { server, reload } = open(noApproval());
  server.items = [last, other('a-0', '지난 메모')];
  await reload();
  const again = within(await region());
  await waitFor(() => expect(again.getByText(text).textContent).toContain('2026. 10. 4.'));
  if (notes) again.getByText(notes);
  else expect(again.queryByText(/메모:/)).toBeNull();
  expect(again.queryByText(/지난 메모/)).toBeNull();
});

test.each([[APPROVE, 'APPROVE'], [REJECT, 'REJECT']])('결정이 없으면 없다고 보이고 %s 에 null 을 넣어 보낸다', async (name, decision) => {
  const { user, server, sent } = open(noApproval());
  server.items = [];
  await user.click(await press(name));
  within(await region()).getByText('이 버전에는 아직 승인이나 반려가 없습니다.');
  await user.click(submit(name));
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(sent()[0]!.body).toEqual({ decision, subjectVersion: 3, subjectHash: OLD, productionSettingsVersion: 7, lastDecisionId: null });
});

test.each([[APPROVE], [REJECT]])('확인하는 사이 다른 결정만 생겨도 %s 을(를) 보내지 않고, 새 메모를 보인 뒤 그 ID 로 다시 확인받는다', async (name) => {
  const { user, server, sent } = open(noApproval());
  await user.click(await press(name));
  server.items = [other('a-9', '연도를 확인하세요'), ...server.items];
  await user.click(submit(name));
  await screen.findByText('반려 메모: 연도를 확인하세요');
  await screen.findByText(/확인할 내용이 바뀌었습니다/);
  expect(screen.queryByRole('group', { name: `${name} 확인` })).toBeNull();
  expect(sent()).toHaveLength(0);
  await user.click(await press(name));
  await user.click(submit(name));
  await waitFor(() => expect(sent()).toMatchObject([{ body: { lastDecisionId: 'a-9' } }]));
});

test('다시 읽은 뒤에 생긴 결정은 보지 않았으므로 화면에 보인 ID 를 보내고, 409 뒤 새 결정을 보고 새 키로 보낸다', async () => {
  const { user, api, server, sent } = open(noApproval());
  const decide = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => {
    server.items = [other('a-9', '연도를 확인하세요'), ...server.items];
    return failure(409, 'APPROVAL_STALE');
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText('반려 메모: 연도를 확인하세요');
  screen.getByText(/결정을 저장하지 않았습니다/);
  expect(screen.queryByRole('group', { name: `${APPROVE} 확인` })).toBeNull();
  expect(sent()).toHaveLength(1);
  api.routes[DECIDE] = decide;
  await user.click(await press(APPROVE));
  expect(sent()).toHaveLength(1);
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  const [first, second] = sent();
  expect([first!.body.lastDecisionId, second!.body.lastDecisionId]).toEqual(['approval-1', 'a-9']);
  expect(second!.key).not.toBe(first!.key);
});

test('보내기 직전의 이력을 화면이 그리기 전이어도 그린 값을 보낸다', async () => {
  const { user, api, client, server, sent } = open(noApproval());
  await user.click(await press(APPROVE));
  const read = api.routes[READ]!;
  api.routes[READ] = (init) => {
    const response = read(init);
    // 비교를 마친 뒤 보내기 전에 다른 조회가 캐시를 먼저 바꾼 때다
    const key = client.getQueryCache().findAll({ queryKey: ['script-reapproval'] })[0]!.queryKey;
    const stop = client.getQueryCache().subscribe(({ type, query }) => {
      const data = query.state.data as { items: Item[] } | undefined;
      if (type !== 'updated' || query.queryKey !== key || query.state.fetchStatus !== 'idle' || !data) return;
      stop();
      query.state.data = { ...data, items: [other('a-9', null), ...data.items] };
    });
    return response;
  };
  await user.click(submit(APPROVE));
  await waitFor(() => expect(sent()).toHaveLength(1));
  expect(sent()[0]!.body.lastDecisionId).toBe('approval-1');
  expect(server.items).toHaveLength(2);
});

test('보내기 직전에 이력을 읽지 못하면 null 로 보내지 않는다', async () => {
  const { user, api, sent } = open(noApproval());
  await user.click(await press(APPROVE));
  api.routes[READ] = () => failure(400, 'VALIDATION_FAILED');
  await user.click(submit(APPROVE));
  await screen.findByText(/읽지 못해 실행하지 않았습니다/);
  expect(sent()).toHaveLength(0);
});

test('이력을 처음부터 읽지 못하면 결정하게 하지 않는다', async () => {
  open(noApproval(), {}, { [READ]: () => failure(400, 'VALIDATION_FAILED') });
  await screen.findByText(/다시 승인해야 하는지 확인하지 못했습니다/);
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  expect(screen.queryByRole('button', { name: REJECT })).toBeNull();
});

/** 결정을 409 로 거절하고, 그 뒤의 이력 조회는 answer 가 답한다. */
const refuseThen = (view: ReturnType<typeof open>, answer: () => Response | Promise<Response>) => {
  const { api, server } = view;
  const [decide, read] = [api.routes[DECIDE]!, api.routes[READ]!];
  api.routes[DECIDE] = () => {
    server.items = [other('a-9', '연도를 확인하세요'), ...server.items];
    api.routes[READ] = answer;
    return failure(409, 'APPROVAL_STALE');
  };
  return () => Object.assign(api.routes, { [DECIDE]: decide, [READ]: read });
};
const noDecisions = () => {
  expect(screen.queryByRole('button', { name: APPROVE })).toBeNull();
  expect(screen.queryByRole('button', { name: REJECT })).toBeNull();
  expect(screen.queryByText(/^이 버전은 /)).toBeNull();
};

test('409 뒤 이력을 다시 읽는 동안 옛 결정과 버튼을 감추고, 읽은 뒤 새 결정을 보고 결정하게 한다', async () => {
  const view = open(noApproval());
  const { user, api, sent } = view;
  let finish: (response: Response) => void = () => {};
  const restore = refuseThen(view, () => new Promise((done) => (finish = done)));
  await user.click(await press(REJECT));
  await user.type(screen.getByLabelText('반려 메모 (선택)'), '쓰던 메모');
  await user.click(submit(REJECT));
  await screen.findByText('결정 이력을 다시 읽고 있습니다');
  screen.getByText(/결정을 저장하지 않았습니다/);
  noDecisions();
  restore();
  await act(async () => finish(await api.routes[READ]!({})));
  await screen.findByText('반려 메모: 연도를 확인하세요');
  expect(screen.queryByText('결정 이력을 다시 읽고 있습니다')).toBeNull();
  await user.click(await press(REJECT));
  expect(screen.getByLabelText<HTMLTextAreaElement>('반려 메모 (선택)').value).toBe('쓰던 메모');
  expect(sent()).toHaveLength(1);
});

test('409 뒤 이력을 읽지 못하면 알리고 다시 읽은 뒤에만 결정하게 한다', async () => {
  const view = open(noApproval());
  const { user, api, sent } = view;
  const restore = refuseThen(view, () => failure(400, 'VALIDATION_FAILED'));
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/다시 승인해야 하는지 확인하지 못했습니다/);
  expect(screen.queryByText('결정 이력을 다시 읽고 있습니다')).toBeNull();
  noDecisions();
  // 다시 읽기가 또 실패해도 막히지 않는다
  await user.click(await press('다시 확인'));
  await user.click(await press('다시 확인'));
  noDecisions();
  // 내용이 그대로여도 새로 읽었으면 연다
  const { items } = view.server;
  restore();
  view.server.items = items.slice(1);
  await user.click(await press('다시 확인'));
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(sent()).toHaveLength(2);
  expect(api.callsTo(DECIDE)).toHaveLength(2);
});

test.each([[false], [true]])('화면으로 돌아와 이력을 다시 읽는 동안에는 버튼을 감추지 않는다(앞의 거절 %s)', async (refused) => {
  const view = open(noApproval());
  const { user, api } = view;
  if (refused) {
    const restore = refuseThen(view, api.routes[READ]! as () => Response);
    await user.click(await press(APPROVE));
    await user.click(submit(APPROVE));
    await screen.findByText('반려 메모: 연도를 확인하세요');
    restore();
  }
  await user.click(await press(APPROVE));
  const reads = api.callsTo(READ).length;
  api.routes[READ] = () => new Promise(() => {});
  await comeBack();
  await waitFor(() => expect(api.callsTo(READ)).toHaveLength(reads + 1));
  group(APPROVE);
  screen.getByText(/^이 버전은 /);
  expect(screen.queryByText('결정 이력을 다시 읽고 있습니다')).toBeNull();
});

test('재인증을 거친 뒤에도 화면에 보인 마지막 결정의 ID 를 보낸다', async () => {
  const enrolled = (csrf: string) => () => reply(200, { ...session(), csrfToken: csrf, mfa: { enrolled: true, pending: false, verifiedAt: null } });
  const { user, api, sent } = open(noApproval(), {}, { 'GET /api/v1/auth/session': enrolled('csrf-1') });
  const decide = api.routes[DECIDE]!;
  api.routes[DECIDE] = () => failure(403, 'RECENT_MFA_REQUIRED');
  api.routes['POST /api/v1/auth/mfa/verify'] = () => {
    api.routes['GET /api/v1/auth/session'] = enrolled('csrf-2');
    api.routes[DECIDE] = decide;
    return enrolled('csrf-2')();
  };
  await user.click(await press(APPROVE));
  await user.click(submit(APPROVE));
  await user.type(await screen.findByLabelText('인증 코드'), '000001');
  await user.click(await press(`확인하고 ${APPROVE}`));
  await screen.findByText(/^대본을 다시 승인했습니다/);
  expect(sent().map(({ csrf, body }) => [csrf, body.lastDecisionId])).toEqual([['csrf-1', 'approval-1'], ['csrf-2', 'approval-1']]);
});

test('메모는 다듬은 글자 수로 세고, 넘으면 알리고 보내지 않는다', async () => {
  const { user, sent } = open(noApproval());
  await user.click(await press(REJECT));
  // 풀어진 한글과 이모지는 화면의 길이로 세면 서버보다 많다
  fireEvent.change(screen.getByLabelText('반려 메모 (선택)'), { target: { value: ` ${'각'.repeat(1998).normalize('NFD')}\t😀 ` } });
  expect(screen.queryByText(/자입니다\. 줄여야/)).toBeNull();
  expect(submit(REJECT).getAttribute('aria-disabled')).toBe('false');
  fireEvent.change(screen.getByLabelText('반려 메모 (선택)'), { target: { value: `${'각'.repeat(1999)}😀나` } });
  screen.getByText('지금 2001자입니다. 줄여야 반려할 수 있습니다.');
  await user.click(submit(REJECT));
  expect(sent()).toHaveLength(0);
  fireEvent.change(screen.getByLabelText('반려 메모 (선택)'), { target: { value: ` ${'각'.repeat(1998).normalize('NFD')}\t😀 ` } });
  await user.click(submit(REJECT));
  await waitFor(() => expect(sent()).toHaveLength(1));
  // 서버는 탭을 거절한다
  expect(sent()[0]!.body.notes).toBe(`${'각'.repeat(1998)} 😀`);
});
