import { act, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { ProductionSettings, ProductionSettingsValues } from '@/api/client';
import { ChannelList } from '@/components/channel-list';
import { ProductionSettingsView } from '@/components/production-settings';
import { channel, failure, networkError, page, renderApp, reply, session, stubApi } from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));

const CHANNEL_ID = '3f0c2a10-1111-4222-8333-444455556666';
const SESSION = 'GET /api/v1/auth/session';
const LIST = 'GET /api/v1/channels';
const PATH = `/api/v1/channels/${CHANNEL_ID}/production-settings`;
const READ = `GET ${PATH}`;
const SAVE = `PUT ${PATH}`;
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

beforeEach(() => {
  search = `id=${CHANNEL_ID}`;
});

const DEFAULTS: ProductionSettingsValues = {
  voiceId: null,
  captionPresetId: 'default',
  targetDurationSeconds: 45,
  targetSceneCount: 8,
  productionModePriority: ['IMAGE_CENTRIC'],
  discoveryTime: null,
  dailyTopicCount: 1,
  defaultPublishTime: null,
};

const settings = (version: number, values: Partial<ProductionSettingsValues> = {}): ProductionSettings => ({
  channelId: CHANNEL_ID,
  version,
  usingDefaults: version === 1,
  updatedAt: '2026-10-01T03:04:05.123456Z',
  zoneId: 'Asia/Tokyo',
  settings: { ...DEFAULTS, ...values },
});

const input = (label: string) => screen.getByLabelText<HTMLInputElement>(label);
const type = (label: string, value: string) => fireEvent.change(input(label), { target: { value } });
const conflict = () => screen.findByRole('region', { name: '저장 충돌' });
const focusWindow = () => act(() => void window.dispatchEvent(new Event('visibilitychange')));

async function open(first = settings(2), save: () => Response | Promise<Response> = networkError) {
  const api = stubApi({
    [SESSION]: () => reply(200, session()),
    [LIST]: () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
    [READ]: () => reply(200, first),
    [SAVE]: save,
  });
  const app = renderApp(<ProductionSettingsView />);
  await screen.findByLabelText('목표 길이(초)');
  const press = (name: string) => app.user.click(screen.getByRole('button', { name }));
  const sent = () =>
    api.callsTo(SAVE).map(({ init }) => ({
      version: (init.headers as Record<string, string>)['If-Match'],
      body: JSON.parse(String(init.body)) as ProductionSettingsValues,
    }));
  return { ...app, api, press, sent };
}

describe('보기', () => {
  it('채널 목록의 링크는 이름에 slug 가 있고 그 채널의 설정으로 간다', async () => {
    stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => page(['history']) });
    renderApp(<ChannelList />);
    const link = await screen.findByRole('link', { name: 'history 제작 설정' });
    expect(link.getAttribute('href')).toBe('/channels/settings?id=id-history');
  });

  it('기본값이면 저장한 적이 없다고 알리고, 채널 이름과 시간대, 장면 평균 길이를 보인다', async () => {
    await open(settings(1));
    await screen.findByRole('heading', { name: '제작 설정 history' });
    screen.getByText('저장한 적이 없어 기본값입니다');
    screen.getByText(/OWNER 만/);
    screen.getByText(/장면 하나의 평균 5.63초/);
    expect(screen.getAllByText(/Asia\/Tokyo/)).toHaveLength(2);
    expect([input('음색 ID').value, input('소재 찾는 시각').value]).toEqual(['', '']);
  });

  it('목록에 없는 채널은 ID 를 보인다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => page([]), [READ]: () => reply(200, settings(2)) });
    renderApp(<ProductionSettingsView />);
    await screen.findByRole('heading', { name: `제작 설정 ${CHANNEL_ID}` });
    await waitFor(() => expect(api.callsTo(READ)).toHaveLength(1));
  });

  it('장면 평균이 3~15초를 벗어나면 저장하기 전에 알린다', async () => {
    const { sent } = await open();
    type('목표 장면 수', '2');
    screen.getByText('장면 하나의 평균이 3~15초여야 저장할 수 있습니다');
    expect(input('목표 장면 수').getAttribute('aria-invalid')).toBe('true');
    type('목표 장면 수', '3');
    expect(screen.queryByText('장면 하나의 평균이 3~15초여야 저장할 수 있습니다')).toBeNull();
    expect(sent()).toEqual([]);
  });

  it.each(['', 'id=../channels', 'id=3f0c2a10'])('주소의 "%s" 로는 요청하지 않는다', async (query) => {
    search = query;
    // 준비하지 않은 요청은 실패한다
    const api = stubApi({ [SESSION]: () => reply(200, session()) });
    renderApp(<ProductionSettingsView />);
    await screen.findByText(/채널을 찾을 수 없습니다/);
    expect(api.callsTo(LIST)).toHaveLength(0);
  });

  it('볼 수 없는 채널은 404 로만 보인다', async () => {
    stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => page([]), [READ]: () => failure(404, 'RESOURCE_NOT_FOUND') });
    renderApp(<ProductionSettingsView />);
    expect((await screen.findByRole('alert')).textContent).toContain('찾을 수 없습니다');
    expect(screen.queryByRole('button', { name: '저장' })).toBeNull();
  });
});

describe('저장', () => {
  it('모든 필드와 읽은 버전, CSRF 를 보내고 다음 저장은 새 버전으로 보낸다', async () => {
    const values: ProductionSettingsValues = {
      voiceId: 'fake-ko',
      captionPresetId: 'test-outline',
      targetDurationSeconds: 30,
      targetSceneCount: 6,
      productionModePriority: ['AI_VIDEO_INCLUDED', 'IMAGE_CENTRIC'],
      discoveryTime: '07:30',
      dailyTopicCount: 3,
      defaultPublishTime: '18:00',
    };
    const { api, press, sent } = await open(settings(1), () => reply(200, settings(2, values)));
    type('음색 ID', 'fake-ko');
    type('자막 프리셋 ID', 'test-outline');
    type('목표 길이(초)', '30');
    type('목표 장면 수', '6');
    type('제작 방식', 'AI_VIDEO_INCLUDED,IMAGE_CENTRIC');
    type('소재 찾는 시각', '07:30');
    type('하루 소재 수', '3');
    type('기본 공개 시각', '18:00');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(screen.queryByText('저장한 적이 없어 기본값입니다')).toBeNull();
    expect(sent()).toEqual([{ version: '"1"', body: values }]);
    expect(api.callsTo(SAVE)[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });

    // 비우면 null 이다
    for (const label of ['음색 ID', '소재 찾는 시각', '기본 공개 시각']) type(label, '');
    const cleared = { ...values, voiceId: null, discoveryTime: null, defaultPublishTime: null };
    api.routes[SAVE] = () => reply(200, settings(3, cleared));
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()[1]).toEqual({ version: '"2"', body: cleared });
  });

  it('연달아 제출해도 한 번만 보내고, 바꾼 것이 없으면 보내지 않는다', async () => {
    const { press, sent } = await open(settings(2), () => reply(200, settings(3, { dailyTopicCount: 2 })));
    await press('저장');
    screen.getByText('바꾼 값이 없어 저장하지 않았습니다');
    expect(sent()).toHaveLength(0);

    type('하루 소재 수', '2');
    const form = input('하루 소재 수').form!;
    fireEvent.submit(form);
    fireEvent.submit(form);
    await screen.findByText('저장했습니다');
    expect(sent()).toHaveLength(1);
  });

  it('403 이면 OWNER 만 저장할 수 있다고 알리고 고친 값을 남긴다', async () => {
    const { press } = await open(settings(2), () => failure(403, 'CHANNEL_ACCESS_DENIED'));
    type('하루 소재 수', '2');
    await press('저장');
    expect((await screen.findByRole('alert')).textContent).toContain('이 채널의 OWNER 만 저장할 수 있습니다');
    expect(input('하루 소재 수').value).toBe('2');
  });

  it('422 의 이유를 그 입력에 붙이고, 그 칸을 고치면 지운다', async () => {
    const { press } = await open(settings(2), () =>
      failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/captionPresetId', reason: '등록되지 않은 자막 프리셋입니다' }]),
    );
    type('자막 프리셋 ID', 'nope');
    await press('저장');
    await screen.findByRole('alert');
    const invalid = () => input('자막 프리셋 ID').getAttribute('aria-invalid');
    const reasons = input('자막 프리셋 ID')
      .getAttribute('aria-describedby')!
      .split(' ')
      .map((id) => document.getElementById(id)?.textContent);
    expect(reasons).toContain('등록되지 않은 자막 프리셋입니다');
    expect(invalid()).toBe('true');
    expect(input('목표 장면 수').getAttribute('aria-invalid')).toBe('false');
    type('자막 프리셋 ID', 'default');
    expect(invalid()).toBe('false');
  });

  it('저장하기 전에 시작한 조회가 늦게 끝나도 저장한 값을 덮지 않는다', async () => {
    const { api, press } = await open(settings(2), () => reply(200, settings(3, { dailyTopicCount: 2 })));
    type('하루 소재 수', '2');
    let finish: (response: Response) => void = () => {};
    api.routes[READ] = () => new Promise((resolve) => (finish = resolve));
    focusWindow();
    await waitFor(() => expect(api.callsTo(READ)).toHaveLength(2));
    await press('저장');
    await screen.findByText('저장했습니다');
    finish(reply(200, settings(2)));
    // 늦은 응답이 화면까지 올 시간을 준다
    await act(() => new Promise((done) => setTimeout(done, 50)));
    expect(input('하루 소재 수').value).toBe('2');
  });

  it('저장하는 동안에는 고칠 수 없고, 저장 버튼은 포커스를 잃지 않는다', async () => {
    let finish: (response: Response) => void = () => {};
    const { press } = await open(settings(2), () => new Promise((resolve) => (finish = resolve)));
    type('하루 소재 수', '2');
    await press('저장');
    const saving = await screen.findByRole('button', { name: '저장하는 중' });
    expect(input('목표 길이(초)').matches(':disabled')).toBe(true);
    expect(document.activeElement).toBe(saving);
    finish(reply(200, settings(3, { dailyTopicCount: 2 })));
    await screen.findByText('저장했습니다');
    expect(input('목표 길이(초)').matches(':disabled')).toBe(false);
  });

  it('응답이 늦는 사이 더 새로운 설정을 읽었으면 되돌리지 않고, 그 뒤 바뀐 값임을 알린다', async () => {
    let finish: (response: Response) => void = () => {};
    const { api, press } = await open(settings(2), () => new Promise((resolve) => (finish = resolve)));
    type('하루 소재 수', '2');
    await press('저장');
    api.routes[READ] = () => reply(200, settings(4, { dailyTopicCount: 3 }));
    focusWindow();
    await waitFor(() => expect(api.callsTo(READ)).toHaveLength(2));
    await act(() => new Promise((done) => setTimeout(done, 20)));
    finish(reply(200, settings(3, { dailyTopicCount: 2 })));
    await screen.findByText('저장했습니다. 그 뒤 다른 곳에서 바꾼 값을 보이고 있습니다');
    expect(input('하루 소재 수').value).toBe('3');
  });

  it('장면 수를 거절당한 뒤 목표 길이를 고치면 장면 수의 이유를 지운다', async () => {
    const { press } = await open(settings(2), () =>
      failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/targetSceneCount', reason: '맞지 않습니다' }]),
    );
    type('목표 장면 수', '10');
    await press('저장');
    await screen.findByRole('alert');
    const invalid = () => input('목표 장면 수').getAttribute('aria-invalid');
    expect(invalid()).toBe('true');
    type('목표 길이(초)', '60');
    expect(invalid()).toBe('false');
  });

  it('제작 방식을 거절한 이유도 그 칸에 붙인다', async () => {
    const { press } = await open(settings(2), () =>
      failure(400, 'VALIDATION_FAILED', [{ path: '/productionModePriority', reason: '쓸 수 없는 방식입니다' }]),
    );
    type('제작 방식', 'AI_VIDEO_INCLUDED');
    await press('저장');
    await screen.findByRole('alert');
    expect(input('제작 방식').getAttribute('aria-invalid')).toBe('true');
  });
});

describe('다른 곳에서 먼저 저장함', () => {
  const theirs = settings(3, { targetDurationSeconds: 60, dailyTopicCount: 3 });

  it('고친 것이 없으면 창에 돌아왔을 때 최신 값으로 바뀐다', async () => {
    const { api } = await open();
    api.routes[READ] = () => reply(200, theirs);
    focusWindow();
    await waitFor(() => expect(input('목표 길이(초)').value).toBe('60'));
    expect(screen.queryByRole('region', { name: '저장 충돌' })).toBeNull();
  });

  it('다른 곳에서 내 값과 같게 저장했으면 고르게 하지 않는다', async () => {
    const { api, press, sent } = await open();
    type('하루 소재 수', '3');
    api.routes[READ] = () => reply(200, settings(3, { dailyTopicCount: 3 }));
    focusWindow();
    await waitFor(() => expect(api.callsTo(READ)).toHaveLength(2));
    await act(() => new Promise((done) => setTimeout(done, 20)));
    expect(screen.queryByRole('region', { name: '저장 충돌' })).toBeNull();
    await press('저장');
    screen.getByText('바꾼 값이 없어 저장하지 않았습니다');
    expect(sent()).toHaveLength(0);
  });

  it('고치던 중이면 다시 읽은 뒤에도 처음 읽은 버전으로 보낸다', async () => {
    const { api, press, sent } = await open(settings(2), () => failure(409, 'VERSION_CONFLICT'));
    type('하루 소재 수', '2');
    api.routes[READ] = () => reply(200, theirs);
    focusWindow();
    await conflict();
    expect(input('하루 소재 수').value).toBe('2');
    await press('저장');
    await screen.findByText('HTTP 409 · VERSION_CONFLICT');
    expect(sent().map(({ version }) => version)).toEqual(['"2"']);
  });

  async function openConflict() {
    const app = await open(settings(2), () => failure(409, 'VERSION_CONFLICT'));
    type('하루 소재 수', '2');
    app.api.routes[READ] = () => reply(200, theirs);
    await app.press('저장');
    const items = within(await conflict()).getAllByRole('listitem').map(({ textContent }) => textContent);
    expect(items).toEqual(['목표 길이(초)최신 값: 60내 값: 45 (내가 고치지 않음)', '하루 소재 수최신 값: 3내 값: 2']);
    app.api.routes[SAVE] = () => reply(200, settings(4, { targetDurationSeconds: 60, dailyTopicCount: 2 }));
    return app;
  }

  it('409 면 두 값을 보이고, 내가 고친 값만 남긴 뒤 다시 눌러야 새 버전으로 보낸다', async () => {
    const { press, sent } = await openConflict();
    await press('내가 고친 값만 남기기');
    expect(screen.queryByRole('region', { name: '저장 충돌' })).toBeNull();
    expect(screen.queryByRole('alert')).toBeNull();
    expect([input('목표 길이(초)').value, input('하루 소재 수').value]).toEqual(['60', '2']);
    expect(sent()).toHaveLength(1);
    expect(document.activeElement).toBe(screen.getByRole('button', { name: '저장' }));

    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()[1]).toEqual({ version: '"3"', body: { ...theirs.settings, dailyTopicCount: 2 } });
  });

  it('최신 값으로 바꾸면 내 수정을 버리고 보내지 않는다', async () => {
    const { press, sent } = await openConflict();
    await press('최신 값으로 바꾸기');
    expect([input('목표 길이(초)').value, input('하루 소재 수').value]).toEqual(['60', '3']);
    expect(screen.queryByRole('alert')).toBeNull();
    await press('저장');
    expect(sent()).toHaveLength(1);
  });

  it('409 뒤 최신 값을 읽지 못하면 그 오류를 보이고, 다시 읽으면 충돌을 보인다', async () => {
    const { api, press } = await open(settings(2), () => failure(409, 'VERSION_CONFLICT'));
    type('하루 소재 수', '2');
    api.routes[READ] = () => failure(404, 'RESOURCE_NOT_FOUND');
    await press('저장');
    await screen.findByText('최신 설정을 읽지 못했습니다.');
    expect(screen.queryByText(/저장됐는지 알 수 없습니다/)).toBeNull();
    api.routes[READ] = () => reply(200, theirs);
    await press('최신 설정 다시 읽기');
    await conflict();
  });
});

describe('저장 응답을 잃음', () => {
  async function lose(after: () => Response | Promise<Response>) {
    const app = await open();
    type('하루 소재 수', '2');
    app.api.routes[READ] = after;
    await app.press('저장');
    return app;
  }

  it('다시 읽은 값이 보낸 값과 같으면 저장된 것으로 알린다', async () => {
    const { sent } = await lose(() => reply(200, settings(3, { dailyTopicCount: 2 })));
    await screen.findByText(/저장된 값이 보낸 값과 같습니다/);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(sent()).toHaveLength(1);
  });

  it('버전이 그대로면 저장되지 않았다고 알리고 자동으로 다시 보내지 않는다', async () => {
    const { sent } = await lose(() => reply(200, settings(2)));
    await screen.findByText(/다시 읽어 보니 저장되지 않았습니다/);
    expect(input('하루 소재 수').value).toBe('2');
    expect(sent()).toHaveLength(1);
  });

  it('다른 값으로 바뀌었으면 충돌을 보인다', async () => {
    await lose(() => reply(200, settings(3, { dailyTopicCount: 3 })));
    expect((await conflict()).textContent).toContain('최신 값: 3');
  });

  it('다시 읽지도 못하면 모른다고 알리고, 확인할 때까지 고치거나 다시 보내지 못한다', async () => {
    const { api, press, sent } = await lose(networkError);
    await screen.findByText(/저장됐는지 알 수 없습니다/, {}, RETRIED);
    expect(input('목표 길이(초)').matches(':disabled')).toBe(true);
    await press('저장');
    expect(sent()).toHaveLength(1);
    api.routes[READ] = () => reply(200, settings(3, { dailyTopicCount: 2 }));
    await press('최신 설정 다시 읽기');
    await screen.findByText(/저장된 값이 보낸 값과 같습니다/);
    expect(screen.queryByRole('alert')).toBeNull();
    expect(input('하루 소재 수').value).toBe('2');
    expect(input('목표 길이(초)').matches(':disabled')).toBe(false);
  });
});
