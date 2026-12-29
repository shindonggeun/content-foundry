import { act, screen, waitFor, within } from '@testing-library/react';
import { useSyncExternalStore } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset, StorageUsage } from '@/api/client';
import { AssetView } from '@/components/asset-view';
import { ChannelList } from '@/components/channel-list';
import { FileLibrary } from '@/components/file-library';
import { useImports } from '@/files/imports';
import {
  asset,
  ASSET_ID,
  CHANNEL_ID,
  channel,
  failure,
  networkError,
  page,
  renderApp,
  reply,
  session,
  stubApi,
} from './helpers';

// 화면이 주소를 바꾸면 Next 처럼 다시 그린다
const listeners = new Set<() => void>();
const replaceState = window.history.replaceState.bind(window.history);
vi.spyOn(window.history, 'replaceState').mockImplementation((...state) => {
  replaceState(...state);
  listeners.forEach((listener) => listener());
});
const visit = (search: string) => replaceState(null, '', `/channels/files?${search}`);
const subscribe = (listener: () => void) => {
  listeners.add(listener);
  return () => void listeners.delete(listener);
};
vi.mock('next/navigation', () => ({
  usePathname: () => '/',
  useSearchParams: () => new URLSearchParams(useSyncExternalStore(subscribe, () => window.location.search)),
}));
beforeEach(() => visit(`id=${CHANNEL_ID}`));

const SESSION = 'GET /api/v1/auth/session';
const CHANNELS = 'GET /api/v1/channels';
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/assets`;
const USAGE = `GET /api/v1/channels/${CHANNEL_ID}/storage-usage`;
// 조회는 응답이 없으면 한 번 자동으로 다시 묻는다
const RETRIED = { timeout: 3000 };

const files = (items: Asset[], nextCursor: string | null = null) => reply(200, { items, nextCursor });
const usage = (values: Partial<Record<Asset['kind'], [number, number]>> = {}): StorageUsage => {
  const byKind = (['VIDEO', 'AUDIO', 'IMAGE', 'CAPTION'] as const).map((kind) => {
    const [fileCount, totalBytes] = values[kind] ?? [0, 0];
    return { kind, fileCount, totalBytes };
  });
  return {
    fileCount: byKind.reduce((sum, of) => sum + of.fileCount, 0),
    totalBytes: byKind.reduce((sum, of) => sum + of.totalBytes, 0),
    byKind,
  };
};
const base = () => ({
  [SESSION]: () => reply(200, session()),
  [CHANNELS]: () => reply(200, { items: [{ ...channel('history'), channelId: CHANNEL_ID }], nextCursor: null }),
});
const open = (routes: Parameters<typeof stubApi>[0] = {}) => {
  const api = stubApi({ ...base(), [LIST]: () => files([]), [USAGE]: () => reply(200, usage()), ...routes });
  return { api, ...renderApp(<FileLibrary />) };
};

const group = (name: string) => within(screen.getByRole('group', { name }));
const pressed = (name: string) =>
  group(name)
    .getAllByRole('button', { pressed: true })
    .map((button) => button.textContent);

describe('거르기', () => {
  it('누른 조합을 주소에 담고 그 조건으로 요청한다', async () => {
    const routes = Object.fromEntries(
      ['', '?kind=AUDIO', '?kind=AUDIO&rightsStatus=CLEARED', '?rightsStatus=CLEARED'].map((query) => [
        `${LIST}${query}`,
        () => files([asset({ sourceNote: `목록${query}` })]),
      ]),
    );
    const { api, user } = open(routes);
    await screen.findByText('목록');

    const press = async (name: string, button: string, address: string, query: string) => {
      await user.click(group(name).getByRole('button', { name: button }));
      expect(window.location.search).toBe(`?id=${CHANNEL_ID}${address}`);
      await screen.findByText(`목록${query}`);
      expect(api.callsTo(`${LIST}${query}`).length).toBeGreaterThan(0);
    };
    await press('종류', '음성', '&kind=AUDIO', '?kind=AUDIO');
    await press('이용 권리', '이용 권리 확인됨', '&kind=AUDIO&rights=CLEARED', '?kind=AUDIO&rightsStatus=CLEARED');
    expect([pressed('종류'), pressed('이용 권리')]).toEqual([['음성'], ['이용 권리 확인됨']]);
    await press('종류', '전체', '&rights=CLEARED', '?rightsStatus=CLEARED');
    await press('이용 권리', '전체', '', '');
  });

  it('다시 그리기 전에 연달아 눌러도 앞의 선택이 남는다', async () => {
    const { api } = open({ [`${LIST}?kind=AUDIO&rightsStatus=CLEARED`]: () => files([asset()]) });
    await screen.findByText('확정한 파일이 없습니다');
    act(() => {
      group('종류').getByRole('button', { name: '음성' }).click();
      group('이용 권리').getByRole('button', { name: '이용 권리 확인됨' }).click();
    });
    await screen.findByText('직접 그림');
    expect(api.callsTo(`${LIST}?kind=AUDIO&rightsStatus=CLEARED`)).toHaveLength(1);
  });

  it.each<[string, string, string, string]>([
    ['&kind=IMAGE&rights=NOT_PUBLISHABLE', '?kind=IMAGE&rightsStatus=NOT_PUBLISHABLE', '이미지', '공개할 수 없음'],
    ['&kind=CAPTION', '?kind=CAPTION', '자막', '전체'],
    ['&rights=REVIEW_REQUIRED', '?rightsStatus=REVIEW_REQUIRED', '전체', '이용 권리 확인 안 됨'],
    ['&kind=constructor&rights=cleared', '', '전체', '전체'],
    ['&kind=&rights=EXPIRED', '', '전체', '전체'],
  ])('주소의 %s 는 %s 로 요청한다', async (address, query, kind, rights) => {
    visit(`id=${CHANNEL_ID}${address}`);
    const { api } = open({ [`${LIST}${query}`]: () => files([asset()]) });
    await screen.findByText('직접 그림');
    expect(api.callsTo(`${LIST}${query}`)).toHaveLength(1);
    expect([pressed('종류'), pressed('이용 권리')]).toEqual([[kind], [rights]]);
  });

  it('채널 ID 가 아니면 요청하지 않는다', async () => {
    visit('id=history');
    const { api } = open();
    await screen.findByText('채널을 찾을 수 없습니다. 주소를 확인하세요');
    expect(api.callsTo(LIST)).toHaveLength(0);
  });

  it('빈 목록은 거르는 중인지에 따라 다르게 말한다', async () => {
    const { user } = open({ [`${LIST}?kind=VIDEO`]: () => files([]), [`${LIST}?rightsStatus=CLEARED`]: () => files([]) });
    await screen.findByText('확정한 파일이 없습니다');
    await user.click(group('종류').getByRole('button', { name: '영상' }));
    await screen.findByText('조건에 맞는 파일이 없습니다');
    expect(screen.queryByText('확정한 파일이 없습니다')).toBeNull();
    await user.click(group('종류').getByRole('button', { name: '전체' }));
    await screen.findByText('확정한 파일이 없습니다');
    await user.click(group('이용 권리').getByRole('button', { name: '이용 권리 확인됨' }));
    await screen.findByText('조건에 맞는 파일이 없습니다');
  });
});

describe('목록', () => {
  it('파일의 값을 보이고 내용은 받지 않는다', async () => {
    const audio = asset({ assetId: 'audio', kind: 'AUDIO', mediaType: 'audio/wav', sizeBytes: 2048, durationMs: 1500, sourceNote: null });
    const { api } = open({ [LIST]: () => files([audio]) });
    const file = within(await screen.findByRole('listitem'));
    for (const text of ['음성', 'audio/wav', '2KiB', '1.5초']) file.getByText(text);
    expect(file.getByText('확정').querySelector('time')?.getAttribute('datetime')).toBe(audio.readyAt);
    expect(screen.getByRole('link', { name: '출처 메모 없음 열기' }).getAttribute('href')).toBe('/files/view?id=audio');
    expect(api.callsTo(`GET /api/v1/assets/audio/content`)).toHaveLength(0);
    expect(document.querySelector('img, audio, video')).toBeNull();
  });

  it('항목마다 권리 상태를 구분한다', async () => {
    const statuses: [Asset['rightsStatus'], string][] = [
      ['REVIEW_REQUIRED', '이용 권리 확인 안 됨'],
      ['CLEARED', '이용 권리 확인됨'],
      ['NOT_PUBLISHABLE', '공개할 수 없음'],
    ];
    open({ [LIST]: () => files(statuses.map(([rightsStatus]) => asset({ assetId: rightsStatus, rightsStatus }))) });
    await screen.findByText('불러온 파일 3개');
    const items = screen.getAllByRole('listitem').map((item) => within(item));
    statuses.forEach(([, label], index) => items[index].getByText(label));
  });

  it('권리를 확인한 음성에만 기한이 반영되지 않는다고 적고, 안내와 링크는 늘 있다', async () => {
    const of = (sourceNote: string, values: Partial<Asset>) => asset({ assetId: sourceNote, sourceNote, ...values });
    open({
      [LIST]: () =>
        files([
          of('확인한 음성', { kind: 'AUDIO', rightsStatus: 'CLEARED' }),
          of('확인 안 한 음성', { kind: 'AUDIO' }),
          of('확인한 이미지', { kind: 'IMAGE', rightsStatus: 'CLEARED' }),
        ]),
    });
    await screen.findByText('확인한 음성');
    const noted = screen.getAllByRole('listitem').map((item) => within(item).queryByText('이용 기한은 반영되지 않습니다') !== null);
    expect(noted).toEqual([true, false, false]);
    screen.getByText(/이용 기한이 지났는지는 이용 권리에 반영되지 않습니다/);
    expect(screen.getByRole('link', { name: '음악과 효과음' }).getAttribute('href')).toBe(`/channels/sounds?id=${CHANNEL_ID}`);
  });

  it('거르기를 유지한 채 더 보고, 실패하면 앞 목록을 남긴다', async () => {
    visit(`id=${CHANNEL_ID}&kind=IMAGE`);
    const first = `${LIST}?kind=IMAGE`;
    const more = `${LIST}?kind=IMAGE&cursor=a%2Bb%3D`;
    const { api, user } = open({ [first]: () => files([asset({ sourceNote: '첫째' })], 'a+b=') });
    await screen.findByText('첫째');
    const result = screen.getByText('불러온 파일 1개, 더 있습니다');
    expect(result.getAttribute('role')).toBe('status');

    api.routes[more] = () => failure(400, 'VALIDATION_FAILED');
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByRole('alert');
    screen.getByText('첫째');
    expect(screen.queryByRole('button', { name: '다시 시도' })).toBeNull();

    api.routes[more] = () => files([asset({ assetId: 'second', sourceNote: '둘째' })]);
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByText('둘째');
    screen.getByText('첫째');
    // 같은 요소의 글자가 바뀌어야 읽는다
    expect(result.textContent).toBe('불러온 파일 2개');
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });
});

describe('저장 용량', () => {
  const KIB = 1024;

  it('거르기와 상관없이 전체와 종류별로 0 인 종류까지 보인다', async () => {
    visit(`id=${CHANNEL_ID}&kind=IMAGE`);
    const used = usage({ VIDEO: [3, 1536 * KIB * KIB], AUDIO: [2, 1023 * KIB * KIB], IMAGE: [1, 512] });
    open({ [`${LIST}?kind=IMAGE`]: () => files([]), [USAGE]: () => reply(200, used) });
    const section = within(await screen.findByRole('region', { name: '저장 용량' }));
    section.getByRole('heading', { name: '채널 전체 저장 용량' });
    section.getByText('전체 6개, 2.5GiB');
    const rows = section.getAllByRole('term').map((term) => `${term.textContent} ${term.nextElementSibling?.textContent}`);
    expect(rows).toEqual(['영상 3개, 1.5GiB', '음성 2개, 1,023MiB', '이미지 1개, 512B', '자막 0개, 0B']);
    section.getByText('확정한 파일만 셉니다. 올리는 중인 파일은 들어가지 않습니다');
  });

  it('용량 조회가 실패해도 목록은 보이고 다시 시도할 수 있다', async () => {
    const { api, user } = open({ [LIST]: () => files([asset()]), [USAGE]: networkError });
    await screen.findByRole('alert', undefined, RETRIED);
    screen.getByText('직접 그림');
    expect(screen.queryByRole('region', { name: '저장 용량' })).toBeNull();
    api.routes[USAGE] = () => reply(200, usage());
    await user.click(screen.getByRole('button', { name: '저장 용량 다시 시도' }));
    await screen.findByText('전체 0개, 0B');
    expect(screen.queryByRole('alert')).toBeNull();
  });

  it('목록 조회가 실패해도 용량은 보이고 다시 시도할 수 있다', async () => {
    const { api, user } = open({ [LIST]: networkError });
    await screen.findByRole('alert', undefined, RETRIED);
    screen.getByText('전체 0개, 0B');
    api.routes[LIST] = () => files([asset()]);
    await user.click(screen.getByRole('button', { name: '다시 시도' }));
    await screen.findByText('직접 그림');
  });

  it('둘 다 404 면 오류를 한 번만 보이고 다시 시도를 두지 않는다', async () => {
    const missing = () => failure(404, 'RESOURCE_NOT_FOUND');
    const { api } = open({ [LIST]: missing, [USAGE]: missing });
    await screen.findByRole('alert');
    await waitFor(() => expect(screen.queryByText(/불러오는 중/)).toBeNull());
    expect(screen.getAllByRole('alert')).toHaveLength(1);
    expect(screen.queryByRole('button', { name: /다시 시도/ })).toBeNull();
    expect([api.callsTo(LIST).length, api.callsTo(USAGE).length]).toEqual([1, 1]);
  });
});

describe('들어오는 길', () => {
  it('채널마다 이름에 slug 가 있는 링크가 있다', async () => {
    stubApi({ ...base(), [CHANNELS]: () => page(['history', 'science']) });
    renderApp(<ChannelList />);
    const link = await screen.findByRole('link', { name: 'science 파일 보관함' });
    expect(link.getAttribute('href')).toBe('/channels/files?id=id-science');
  });

  it('파일 화면에서 그 파일의 채널 보관함으로 간다', async () => {
    visit(`id=${ASSET_ID}`);
    stubApi({
      ...base(),
      [`GET /api/v1/assets/${ASSET_ID}`]: () => reply(200, asset({ channelId: CHANNEL_ID })),
      [`GET /api/v1/assets/${ASSET_ID}/content`]: () => new Response('x', { status: 206 }),
    });
    renderApp(<AssetView />);
    const link = await screen.findByRole('link', { name: '이 채널의 파일 보관함' });
    expect(link.getAttribute('href')).toBe(`/channels/files?id=${CHANNEL_ID}`);
  });
});

function Import() {
  const { add } = useImports();
  const file = new File(['abc'], 'scene.png');
  const upload = { kind: 'IMAGE' as const, mediaType: 'image/png', sourceNote: '새 파일' };
  return (
    <button type="button" onClick={() => add([{ file, upload, channel: { channelId: CHANNEL_ID, slug: 'history' } }])}>
      뒤에서 가져오기
    </button>
  );
}

it('보는 동안 가져오기가 끝나면 목록과 용량을 다시 읽는다', async () => {
  const api = stubApi({
    ...base(),
    [LIST]: () => files([]),
    [USAGE]: () => reply(200, usage()),
    'POST /api/v1/assets/uploads': () => reply(201, asset({ channelId: CHANNEL_ID, sourceNote: '새 파일' })),
  });
  const { user } = renderApp(
    <>
      <FileLibrary />
      <Import />
    </>,
  );
  await screen.findByText('확정한 파일이 없습니다');
  await screen.findByText('전체 0개, 0B');

  api.routes[LIST] = () => files([asset({ sourceNote: '새 파일' })]);
  api.routes[USAGE] = () => reply(200, usage({ IMAGE: [1, 3] }));
  await user.click(screen.getByRole('button', { name: '뒤에서 가져오기' }));
  await screen.findByText('새 파일');
  await screen.findByText('전체 1개, 3B');
});
