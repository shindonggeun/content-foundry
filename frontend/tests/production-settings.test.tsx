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
const PAUSES = 'GET /api/v1/admin/production-pauses';
const CHANGE = 'POST /api/v1/admin/production-pauses';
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

/** 서버처럼 고른 적이 없으면(values 에 voiceSource 가 없으면) 음색 유무로 읽은 방식을 답한다. */
const settings = (version: number, values: Partial<ProductionSettingsValues> = {}): ProductionSettings => ({
  channelId: CHANNEL_ID,
  version,
  usingDefaults: version === 1,
  voiceSourceChosen: values.voiceSource !== undefined,
  updatedAt: '2026-10-01T03:04:05.123456Z',
  zoneId: 'Asia/Tokyo',
  settings: { defaultVideoTool: 'MUSE', voiceSource: values.voiceId ? 'APP_SPEECH' : 'SCENE_VIDEO', ...DEFAULTS, ...values },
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
    [PAUSES]: () => reply(200, { active: [] }),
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
    const api = stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => page([]), [PAUSES]: () => reply(200, { active: [] }), [READ]: () => reply(200, settings(2)) });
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
  const values = { targetDurationSeconds: 60, dailyTopicCount: 3 };
  const theirs = settings(3, values);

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
    expect(sent()[1]).toEqual({ version: '"3"', body: { ...DEFAULTS, ...values, dailyTopicCount: 2 } });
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

describe('음성 방식', () => {
  const SCENE = '장면 영상에 든 목소리';
  const APP = '앱이 만드는 음성';
  const voices = () => within(screen.getByRole('radiogroup', { name: '음성 방식' }));
  const radio = (name: string) => voices().getByRole<HTMLInputElement>('radio', { name: new RegExp(`^${name}`) });
  const checked = () => [SCENE, APP].filter((name) => radio(name).checked);
  const status = () => voices().getByRole('status').textContent ?? '';
  const hintOf = (label: string) =>
    input(label).getAttribute('aria-describedby')!.split(' ').map((id) => document.getElementById(id)?.textContent).join('');
  const undo = () => voices().queryByRole('button', { name: '음성 방식 선택 취소' });

  it.each([
    [null, SCENE, '없어'],
    ['fake-ko', APP, '있어'],
  ])('고른 적이 없으면(음색 %s) 아무것도 고른 것으로 보이지 않고 지금 적용되는 방식임을 알린다', async (voiceId, name, has) => {
    await open(settings(2, { voiceId }));
    expect(checked()).toEqual([]);
    expect(status()).toContain(`아직 고르지 않았습니다. 음색이 ${has} 지금 적용되는 방식은 ‘${name}’입니다`);
    expect(status()).not.toContain('승인할 수 없습니다');
    voices().getByText(/기능은 아직 없습니다. 바꾼 값은 새로 승인하는 대본부터 적용됩니다. 이미 승인한 대본은.*콘텐츠 화면에서 대본을 고치지 않고 바꾼 음성으로 다시 승인/);
    voices().getByText(/영상 프롬프트는 아직 소리 없는 영상용/);
    screen.getByText(new RegExp(`음성 방식 고르지 않음 · 지금은 ${name}`));
  });

  it('고른 적이 없는 채널에서 음색을 적거나 비우면 저장 전에 방식이 따라 바뀐다고 알리고 방식은 보내지 않는다', async () => {
    const { press, sent } = await open(settings(2), () => reply(200, settings(3, { voiceId: 'fake-ko' })));
    expect(hintOf('음색 ID')).toContain('적으면 앱이 만드는 음성이 적용됩니다');
    type('음색 ID', 'fake-ko');
    expect(status()).toContain(`‘${SCENE}’ 대신 ‘${APP}’ 방식이 적용됩니다`);
    expect(hintOf('음색 ID')).toContain('비우면 장면 영상에 든 목소리가 적용됩니다');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()).toEqual([{ version: '"2"', body: { ...DEFAULTS, voiceId: 'fake-ko' } }]);
    expect(checked()).toEqual([]);
    expect(status()).toContain(`지금 적용되는 방식은 ‘${APP}’입니다`);
    type('음색 ID', '');
    expect(status()).toContain(`‘${APP}’ 대신 ‘${SCENE}’ 방식이 적용됩니다`);
  });

  it('지금 적용되는 방식을 골라도 저장할 변경이고, 고른 뒤 다른 설정만 바꾸면 방식을 보내지 않는다', async () => {
    const chosen = { voiceSource: 'SCENE_VIDEO' } as const;
    const { api, press, sent, user } = await open(settings(2), () => reply(200, settings(3, chosen)));
    await user.click(radio(SCENE));
    expect(checked()).toEqual([SCENE]);
    expect(status()).toContain('고르지 않은 상태로 되돌릴 수 없습니다');
    expect(hintOf('음색 ID')).toContain('음색을 쓰지 않습니다');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(checked()).toEqual([SCENE]);
    expect([status(), undo()]).toEqual(['', null]);

    type('하루 소재 수', '2');
    api.routes[SAVE] = () => reply(200, settings(4, { ...chosen, dailyTopicCount: 2 }));
    await press('저장');
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent()).toEqual([
      { version: '"2"', body: { ...DEFAULTS, ...chosen } },
      { version: '"3"', body: { ...DEFAULTS, dailyTopicCount: 2 } },
    ]);
  });

  it('저장하기 전에는 선택을 취소할 수 있고 초점을 잃지 않는다', async () => {
    const { press, sent, user } = await open();
    await user.click(radio(APP));
    await user.click(undo()!);
    expect([checked(), undo()]).toEqual([[], null]);
    expect(document.activeElement).toBe(radio(SCENE));
    await press('저장');
    screen.getByText('바꾼 값이 없어 저장하지 않았습니다');
    expect(sent()).toHaveLength(0);
  });

  it('고른 채널에서 취소하면 저장된 방식에 초점을 둬 Space 로 취소한 값이 다시 선택되지 않는다', async () => {
    const { user } = await open(settings(2, { voiceSource: 'APP_SPEECH', voiceId: 'fake-ko' }));
    await user.click(radio(SCENE));
    await user.click(undo()!);
    expect(document.activeElement).toBe(radio(APP));
    await user.keyboard(' ');
    expect([checked(), undo()]).toEqual([[APP], null]);
  });

  it('앱 음성을 골랐는데 음색이 없으면 승인할 수 없다고 알리되 저장은 막지 않는다', async () => {
    const chosen = { voiceSource: 'APP_SPEECH' } as const;
    const { press, sent, user } = await open(settings(2), () => reply(200, settings(3, chosen)));
    await user.click(radio(APP));
    expect(status()).toContain('음색을 정하거나 방식을 바꿀 때까지 대본을 승인할 수 없습니다');
    await press('저장');
    await screen.findByText('저장했습니다');
    expect(sent()[0].body).toEqual({ ...DEFAULTS, ...chosen });
    expect(status()).toContain('음색을 정하거나 방식을 바꿀 때까지 대본을 승인할 수 없습니다');
    screen.getByText('음색 선택 필요');
    expect(hintOf('음색 ID')).toContain('대본을 승인하지 않습니다');
    type('음색 ID', 'fake-ko');
    expect(status()).toBe('');
  });

  it('서버가 거절한 이유를 음성 방식에 붙인다', async () => {
    const { press, user } = await open(settings(2), () =>
      failure(400, 'VALIDATION_FAILED', [{ path: '/voiceSource', reason: '쓸 수 없는 방식입니다' }]),
    );
    await user.click(radio(APP));
    await press('저장');
    await screen.findByRole('alert');
    expect(screen.getByRole('radiogroup', { name: '음성 방식' }).getAttribute('aria-invalid')).toBe('true');
    voices().getByText('쓸 수 없는 방식입니다');
  });

  it.each([
    ['고른 것이 저장됐으면 같다고', { voiceSource: 'SCENE_VIDEO' }, 3, /저장된 값이 보낸 값과 같습니다/],
    // 값만 보면 저장된 것과 같다
    ['고른 것이 저장되지 않았으면 저장되지 않았다고', {}, 2, /다시 읽어 보니 저장되지 않았습니다/],
  ] as const)('응답을 잃은 뒤 %s 알린다', async (_, values, version, message) => {
    const { api, press, sent, user } = await open();
    await user.click(radio(SCENE));
    api.routes[READ] = () => reply(200, settings(version, values));
    await press('저장');
    await screen.findByText(message);
    expect(checked()).toEqual([SCENE]);
    expect(sent()).toHaveLength(1);
  });

  it('응답을 잃은 사이 다른 창이 다른 것만 바꿨으면 고르지 않은 방식을 저장된 것으로 읽지 않는다', async () => {
    const { api, press, user } = await open();
    await user.click(radio(SCENE));
    api.routes[READ] = () => reply(200, settings(3));
    await press('저장');
    expect((await conflict()).textContent).toContain(`음성 방식최신 값: 고르지 않음 (음색에 따라 정해짐)내 값: ${SCENE}`);
  });

  it('다른 창이 방식을 골랐으면 충돌에 보이고, 내가 고친 값만 남기면 그 방식을 보내지 않는다', async () => {
    const { api, press, sent } = await open(settings(2), () => failure(409, 'VERSION_CONFLICT'));
    type('하루 소재 수', '2');
    // 지금 적용되는 방식과 같은 것을 골랐어도 다르다
    api.routes[READ] = () => reply(200, settings(3, { voiceSource: 'SCENE_VIDEO' }));
    await press('저장');
    const items = within(await conflict()).getAllByRole('listitem').map(({ textContent }) => textContent);
    // 고치기 시작할 때의 방식을 지금 적용되는 것으로 적지 않는다. 알림 영역은 비어 있어도 남는다
    expect(status()).toBe('');
    expect(hintOf('음색 ID')).not.toContain('적용됩니다');
    expect(items).toEqual([
      `음성 방식최신 값: ${SCENE}내 값: 고르지 않음 (음색에 따라 정해짐) (내가 고치지 않음)`,
      '하루 소재 수최신 값: 1내 값: 2',
    ]);
    await press('내가 고친 값만 남기기');
    expect(checked()).toEqual([SCENE]);
    await press('저장');
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent()[1]).toEqual({ version: '"3"', body: { ...DEFAULTS, dailyTopicCount: 2 } });
  });

  it('둘 다 다른 방식을 골랐으면 두 이름을 보이고, 내 값을 남기면 다시 보낸다', async () => {
    const { api, press, sent, user } = await open(settings(2), () => failure(409, 'VERSION_CONFLICT'));
    await user.click(radio(APP));
    api.routes[READ] = () => reply(200, settings(3, { voiceSource: 'SCENE_VIDEO' }));
    await press('저장');
    expect((await conflict()).textContent).toContain(`음성 방식최신 값: ${SCENE}내 값: ${APP}`);
    await press('내가 고친 값만 남기기');
    expect(checked()).toEqual([APP]);
    await press('저장');
    await waitFor(() => expect(sent()).toHaveLength(2));
    expect(sent()[1]).toEqual({ version: '"3"', body: { ...DEFAULTS, voiceSource: 'APP_SPEECH' } });
  });
});

describe('자동 제작 일시 정지', () => {
  const target = { scope: 'CHANNEL', channelId: CHANNEL_ID };
  const button = (name: string) => screen.findByRole<HTMLButtonElement>('button', { name });
  const choose = (value: string) => fireEvent.change(screen.getByLabelText('변경 범위'), { target: { value } });
  const reason = (value: string) => fireEvent.change(screen.getByLabelText('변경 사유'), { target: { value } });

  it('관리자가 아니면 정지 범위를 요청하거나 변경 화면을 표시하지 않는다', async () => {
    const api = stubApi({
      [SESSION]: () => reply(200, session({ admin: false })),
      [LIST]: () => page([]),
      [READ]: () => reply(200, settings(2)),
    });
    renderApp(<ProductionSettingsView />);
    await screen.findByLabelText('목표 길이(초)');
    expect(api.callsTo(PAUSES)).toHaveLength(0);
    expect(screen.queryByText('자동 제작 일시 정지')).toBeNull();
  });

  it('영향을 확인하고 사유를 고른 뒤에만 전송하며 취소해도 작성 중인 설정은 유지한다', async () => {
    const { user, api } = await open();
    type('하루 소재 수', '3');
    await user.click(await button('이 채널 일시 정지'));
    screen.getByText(/이미 등록된 예약/);
    expect((await button('정지 확인')).disabled).toBe(true);
    reason('INCIDENT');
    await user.click(await button('취소'));
    expect(api.callsTo(CHANGE)).toHaveLength(0);
    expect(input('하루 소재 수').value).toBe('3');
    await user.click(await button('이 채널 일시 정지'));
    expect((await button('정지 확인')).disabled).toBe(true);
  });

  it('중복 클릭을 한 건으로 보내고 changed가 아닌 재조회 결과로 재개 버튼을 표시한다', async () => {
    const { api, user } = await open();
    let finish!: (response: Response) => void;
    api.routes[CHANGE] = () => new Promise(resolve => { finish = resolve; });
    await user.click(await button('이 채널 일시 정지'));
    reason('COST_REVIEW');
    const submit = await button('정지 확인');
    act(() => { submit.click(); submit.click(); });
    await screen.findByText('변경 결과를 확인하고 있습니다.');
    expect(api.callsTo(CHANGE)).toHaveLength(1);
    const { init } = api.callsTo(CHANGE)[0];
    expect(JSON.parse(String(init.body))).toEqual({ ...target, paused: true, reason: 'COST_REVIEW' });
    expect(init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1', 'Idempotency-Key': expect.stringMatching(/^[0-9a-f]{32}$/) });
    api.routes[PAUSES] = () => reply(200, { active: [target, { scope: 'GLOBAL' }] });
    finish(reply(200, { changed: false }));
    await user.click(await button('이 채널 재개'));
    screen.getByText(/다른 정지는 유지/);
    reason('RESOLVED');
    api.routes[CHANGE] = () => reply(200, { changed: true });
    api.routes[PAUSES] = () => reply(200, { active: [{ scope: 'GLOBAL' }] });
    await user.click(await button('재개 확인'));
    await screen.findByText('이 채널 · 정지 없음');
    screen.getByText('이 채널에 관련된 정지 범위 · 전체 채널');
    const resume = api.callsTo(CHANGE)[1].init;
    expect(JSON.parse(String(resume.body))).toEqual({ ...target, paused: false, reason: 'RESOLVED' });
    expect(new Headers(resume.headers).get('Idempotency-Key')).not.toBe(new Headers(init.headers).get('Idempotency-Key'));
  });

  it('다른 채널의 정지는 분리하고 거절되면 확인 전 상태를 유지한다', async () => {
    const { api, user } = await open();
    api.routes[PAUSES] = () => reply(200, { active: [{ scope: 'CHANNEL', channelId: 'other' }] });
    await user.click(await button('정지 상태 다시 확인'));
    await user.click(await button('이 채널 일시 정지'));
    reason('MAINTENANCE');
    api.routes[CHANGE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await user.click(await button('정지 확인'));
    await screen.findByText('서버가 변경을 거절했습니다.');
    screen.getByText('이 채널 · 정지 없음');
    expect(api.callsTo(CHANGE)).toHaveLength(1);
    expect(screen.queryByText('정지 확인')).toBeNull();
  });

  it('변경 권한이 사라지면 이전 정지 목록을 숨기고 관리자 세션을 다시 확인한다', async () => {
    const { api, user } = await open();
    api.routes[PAUSES] = () => reply(200, { active: [{ scope: 'PROVIDER', provider: 'EXAMPLE' }] });
    await user.click(await button('정지 상태 다시 확인'));
    await screen.findByText(/공급사 EXAMPLE/);
    await user.click(await button('이 채널 일시 정지'));
    reason('MAINTENANCE');
    api.routes[CHANGE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    api.routes[PAUSES] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    api.routes[SESSION] = () => reply(200, session({ admin: false }));
    await user.click(await button('정지 확인'));
    await waitFor(() => expect(screen.queryByText('자동 제작 일시 정지')).toBeNull());
    expect(screen.queryByText(/공급사 EXAMPLE/)).toBeNull();
    expect(api.callsTo(CHANGE)).toHaveLength(1);
  });

  it.each([
    ['GLOBAL', '전체 채널', { scope: 'GLOBAL' }],
    ['PUBLICATION', '전체 공개 작업', { scope: 'PUBLICATION' }],
    ['PROVIDER', '공급사 DEMO_1', { scope: 'PROVIDER', provider: 'DEMO_1' }],
  ] as const)('%s 범위로 바꾸면 이전 확인은 취소되고 필요한 식별자만 보낸다', async (scope, label, body) => {
    const { api, user } = await open();
    await user.click(await button('이 채널 일시 정지'));
    reason('INCIDENT');
    choose(scope);
    expect(screen.queryByText('정지 확인')).toBeNull();
    if (scope === 'PROVIDER') {
      const code = screen.getByLabelText(/공급사 코드/);
      fireEvent.change(code, { target: { value: 'a-b' } });
      expect(screen.queryByRole('button', { name: /일시 정지$/ })).toBeNull();
      fireEvent.change(code, { target: { value: 'DEMO_1' } });
    }
    await user.click(await button(label + ' 일시 정지'));
    reason('RIGHTS_REVIEW');
    api.routes[CHANGE] = () => reply(200, { changed: true });
    api.routes[PAUSES] = () => reply(200, { active: [body] });
    await user.click(await button('정지 확인'));
    await button(label + ' 재개');
    expect(JSON.parse(String(api.callsTo(CHANGE)[0].init.body))).toEqual({ ...body, paused: true, reason: 'RIGHTS_REVIEW' });
  });

  const waiting = [/시작하지 않습니다/, /실행 중인 작업은 중단하지 않고/, /그날은 건너뜁니다/, /7일 넘게 정지/];
  const starting = [/기다리던 작업.*확인 없이 시작/];
  it.each([
    ['CHANNEL', '이 채널', {}, [...waiting, /다른 채널의 작업도.*늦어질 수/], starting],
    ['GLOBAL', '전체 채널', {}, waiting, starting],
    ['PROVIDER', '공급사 DEMO_1', { provider: 'DEMO_1' }, [/이 공급사에 보내는 새 요청을 막/, /재시도를 다 쓰고 실패/], [/다시 요청을 보내고/]],
    ['PUBLICATION', '전체 공개 작업', {}, [/정지 상태만 기록/], [/상태만 바뀝니다/]],
  ] as const)('%s 범위에서 실제로 멈추는 것과 재개하면 시작되는 것만 확인 단계에 보인다', async (scope, label, extra, stop, resume) => {
    const { api, user } = await open();
    const shows = (expected: readonly RegExp[]) => {
      const lines = screen.getAllByRole('listitem').map((item) => item.textContent);
      expect(lines).toEqual(expected.map((pattern) => expect.stringMatching(pattern)));
    };
    await button('이 채널 일시 정지');
    screen.getByText(/멈추는 것은 범위마다 다르며/);
    choose(scope);
    if (scope === 'PROVIDER') fireEvent.change(screen.getByLabelText(/공급사 코드/), { target: { value: 'DEMO_1' } });
    await user.click(await button(label + ' 일시 정지'));
    shows(stop);
    await user.click(await button('취소'));

    api.routes[PAUSES] = () => reply(200, { active: [scope === 'CHANNEL' ? target : { scope, ...extra }] });
    await user.click(await button('정지 상태 다시 확인'));
    await user.click(await button(label + ' 재개'));
    shows(resume);
    screen.getByText(/실패한 작업은 저절로 다시 실행되지 않습니다/);
    expect(api.callsTo(CHANGE)).toHaveLength(0);
  });

  it('응답을 잃으면 재전송하지 않고 재조회하며 조회 실패 시 변경을 막는다', async () => {
    const { api, user } = await open();
    await user.click(await button('이 채널 일시 정지'));
    reason('INCIDENT');
    api.routes[CHANGE] = networkError;
    api.routes[PAUSES] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
    await user.click(await button('정지 확인'));
    await screen.findByText('현재 정지 상태를 확인할 수 없습니다.');
    expect(screen.queryByRole('button', { name: '이 채널 일시 정지' })).toBeNull();
    api.routes[PAUSES] = () => reply(200, { active: [target] });
    await user.click(await button('정지 상태 다시 확인'));
    await button('이 채널 재개');
    expect(api.callsTo(CHANGE)).toHaveLength(1);
  });
});
