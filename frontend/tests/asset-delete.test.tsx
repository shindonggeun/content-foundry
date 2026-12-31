import { act, screen, waitFor, within } from '@testing-library/react';
import { useState } from 'react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import type { Asset } from '@/api/client';
import { AssetView } from '@/components/asset-view';
import { FileLibrary } from '@/components/file-library';
import { replaceSession } from '@/session/session';
import { asset, ASSET_ID, CHANNEL_ID, EVIDENCE_ID, failure, networkError, renderApp, reply, session, stubApi, TRACK_ID } from './helpers';

let search = '';
vi.mock('next/navigation', () => ({ usePathname: () => '/', useSearchParams: () => new URLSearchParams(search) }));

const ASSET = `GET /api/v1/assets/${ASSET_ID}`;
const DELETE = `DELETE /api/v1/assets/${ASSET_ID}`;
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/assets`;
const USAGE = `GET /api/v1/channels/${CHANNEL_ID}/storage-usage`;
const NOTE = '쓰지 않는 그림';

/** 보관함과 파일 화면을 오간다. 캐시는 둘이 함께 쓴다. */
function Screens() {
  const [at, setAt] = useState<'file' | 'library'>('library');
  const go = (next: typeof at) => () => {
    search = `id=${next === 'file' ? ASSET_ID : CHANNEL_ID}`;
    setAt(next);
  };
  return (
    <>
      <button type="button" onClick={go('library')}>보관함으로</button>
      <button type="button" onClick={go('file')}>파일로</button>
      {at === 'file' ? <AssetView /> : <FileLibrary />}
    </>
  );
}

let deleted = false;
beforeEach(() => {
  search = `id=${CHANNEL_ID}`;
  deleted = false;
});

const button = (name: string) => screen.findByRole('button', { name });

const erase = () => {
  deleted = true;
  return reply(204);
};

async function open() {
  const file = asset({ channelId: CHANNEL_ID, sourceNote: NOTE, sizeBytes: 2048 });
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [], nextCursor: null }),
    'GET /api/v1/channels?archived=true': () => reply(200, { items: [], nextCursor: null }),
    [ASSET]: () => (deleted ? failure(404, 'RESOURCE_NOT_FOUND') : reply(200, file)),
    [`${ASSET}/content`]: () => new Response('x', { status: 206 }),
    [LIST]: () => reply(200, { items: deleted ? [] : [file], nextCursor: null }),
    [USAGE]: () => reply(200, { fileCount: deleted ? 0 : 1, totalBytes: deleted ? 0 : 2048, byKind: [] }),
    [DELETE]: erase,
  });
  const app = renderApp(<Screens />);
  await screen.findByText('전체 1개, 2KiB');
  await screen.findByText(NOTE);
  await app.user.click(await button('파일로'));
  await screen.findByRole('link', { name: '내려받기' });
  return { api, ...app };
}

async function remove(respond: (routes: Parameters<typeof stubApi>[0]) => Response | Promise<Response>) {
  const app = await open();
  app.api.routes[DELETE] = () => respond(app.api.routes);
  await app.user.click(await button('파일 지우기'));
  await app.user.click(await button('파일 지우기'));
  return app;
}

describe('확인', () => {
  it('무엇을 지우고 되돌릴 수 없는지 알리고, 취소하면 보내지 않는다', async () => {
    const { api, user } = await open();
    await user.click(await button('파일 지우기'));
    const text = screen.getByRole('group', { name: '파일 지우기 확인' }).textContent;
    for (const part of [NOTE, '2KiB', '되돌릴 수 없습니다', '저장 용량에서 바로 빠집니다', '쓰이는 곳이 있으면']) {
      expect(text).toContain(part);
    }
    await user.click(await button('취소'));
    await button('파일 지우기');
    expect(api.callsTo(DELETE)).toHaveLength(0);
  });

  it.each<[Partial<Asset>, boolean]>([
    [{ sourceMode: 'LOCAL' }, true],
    [{ sourceMode: 'OFFICIAL_API' }, true],
    [{ status: 'PENDING', readyAt: null }, false],
  ])('%j 파일에는 버튼이 없다', async (values, explained) => {
    search = `id=${ASSET_ID}`;
    stubApi({
      'GET /api/v1/auth/session': () => reply(200, session()),
      [ASSET]: () => reply(200, asset(values)),
      [`${ASSET}/content`]: () => new Response('x', { status: 206 }),
    });
    renderApp(<AssetView />);
    await screen.findByText('image/png');
    expect(screen.queryByRole('button', { name: '파일 지우기' })).toBeNull();
    expect(screen.queryByText('앱이 만든 파일은 여기서 지울 수 없습니다') !== null).toBe(explained);
  });
});

describe('지운 뒤', () => {
  it('결과로 초점을 옮기고, 보관함으로 돌아가면 지운 파일 없이 다시 읽는다', async () => {
    const { api, user } = await remove(erase);
    const title = await screen.findByRole('heading', { name: '파일을 지웠습니다' });
    expect(document.activeElement).toBe(title);
    expect(screen.getByRole('link', { name: '이 채널의 파일 보관함' }).getAttribute('href')).toBe(`/channels/files?id=${CHANNEL_ID}`);
    const [{ init }] = api.callsTo(DELETE);
    expect(init.headers).toEqual({ 'X-CSRF-Token': 'csrf-1' });
    expect(init.body).toBeUndefined();
    expect(api.callsTo(ASSET)).toHaveLength(1);

    await user.click(await button('보관함으로'));
    expect(screen.queryByText(NOTE)).toBeNull();
    expect(screen.queryByText('전체 1개, 2KiB')).toBeNull();
    await screen.findByText('확정한 파일이 없습니다');
    await screen.findByText('전체 0개, 0B');
    expect(api.callsTo(ASSET)).toHaveLength(1);
  });

  it('보내는 동안 겹쳐 눌러도 한 번 보내고, 보관함으로 옮긴 뒤 끝나도 떠 있는 목록을 다시 읽는다', async () => {
    let answer = () => {};
    const { api, user } = await remove(() => new Promise((resolve) => (answer = () => resolve(erase()))));
    await user.click(await button('보내는 중'));
    expect(api.callsTo(DELETE)).toHaveLength(1);
    await user.click(await button('보관함으로'));
    await screen.findByText(NOTE);
    await act(async () => answer());
    await screen.findByText('확정한 파일이 없습니다');
    await screen.findByText('전체 0개, 0B');
  });

  it('404 면 지웠다고 하지 않고 없는 파일로 끝낸다', async () => {
    const { user } = await remove(() => {
      deleted = true;
      return failure(404, 'RESOURCE_NOT_FOUND');
    });
    await screen.findByRole('heading', { name: '파일이 없습니다' });
    screen.getByText('이미 지워졌거나 볼 권한이 없습니다.');
    expect(screen.queryByText(/지웠습니다/)).toBeNull();
    await user.click(await button('보관함으로'));
    expect(screen.queryByText(NOTE)).toBeNull();
  });
});

describe('쓰이는 파일', () => {
  const [A, B] = [TRACK_ID, EVIDENCE_ID];
  const IN_USE = '쓰이는 곳';
  const UNVERIFIED = '썼는지 확인할 수 없는 곳';
  const KINDS: [kind: string, group: string, name: string, path?: string][] = [
    ['SCENE_VIDEO', IN_USE, '장면 영상'],
    ['MUSIC', IN_USE, '음악으로 등록', '/sounds/view'],
    ['EFFECT', IN_USE, '효과음으로 등록', '/sounds/view'],
    ['RIGHTS_EVIDENCE', IN_USE, '음악·효과음의 권리 증빙'],
    ['SOUND_PLAN', IN_USE, '대본의 소리 계획'],
    ['NARRATION_LINE', IN_USE, '줄 음성'],
    ['CLAIM_EVIDENCE', IN_USE, '조사 근거 자료'],
    ['RENDER_OUTPUT', IN_USE, '완성본'],
    ['SCRIPT_APPROVAL_CONTEXT', IN_USE, '이 파일을 쓰는 대본의 승인'],
    ['APPROVED_CONTENT_CONTEXT', IN_USE, '승인된 콘텐츠', '/contents/view'],
    ['PUBLISHED_CONTENT_CONTEXT', IN_USE, '공개한 콘텐츠', '/contents/view'],
    ['SOMETHING_NEW', IN_USE, '그 밖의 사용처'],
    ['ACTIVE_RENDER', UNVERIFIED, '끝나지 않은 최종 합성 작업', '/jobs/view'],
    ['RENDER_INPUT_UNVERIFIED', UNVERIFIED, '이 파일을 올린 뒤 만든 완성본'],
    ['APPROVED_MEDIA_UNVERIFIED', UNVERIFIED, '이 파일을 올린 뒤 합성·검수·공개 단계에 들어간 콘텐츠', '/contents/view'],
  ];
  /** 서버는 확인할 수 없는 종류마다 최근 하나만 준다. */
  const idsOf = (group: string) => (group === IN_USE ? [A, B] : [A]);
  const inUse = (...found: [kind: string, id: string][]) =>
    failure(409, 'ASSET_STATE_CONFLICT', found.map(([kind, id]) => ({ path: `/references/${kind}`, reason: id })));

  it('모든 종류를 두 묶음에 우리말 이름으로 보이고, 열 수 있는 것만 링크한다', async () => {
    await remove(() => inUse(...KINDS.flatMap(([kind, group]) => idsOf(group).map((id): [string, string] => [kind, id]))));
    const box = await screen.findByRole('alert');
    expect(box.textContent).toContain('지우지 않았습니다. 파일은 그대로 있습니다');
    for (const title of [IN_USE, UNVERIFIED]) {
      const items = within(within(box).getByRole('list', { name: title })).getAllByRole('listitem');
      const expected = KINDS.filter(([, group]) => group === title);
      expect(items).toHaveLength(expected.length);
      expected.forEach(([, , name, path], index) => {
        const text = items[index].textContent;
        expect(text).toContain(name + (title === IN_USE ? ' 2건' : ''));
        if (title === UNVERIFIED) expect(text).not.toMatch(/\d건/);
        const links = within(items[index]).queryAllByRole('link').map((link) => link.getAttribute('href'));
        expect(links).toEqual(path ? idsOf(title).map((id) => `${path}?id=${id}`) : []);
      });
    }
    const names = within(box).getAllByRole('link').map((link) => link.textContent);
    expect(names).toContain('음악 2 열기');
    expect(new Set(names).size).toBe(names.length);
    for (const raw of [A, B, 'SOMETHING_NEW', 'ASSET_STATE_CONFLICT']) expect(box.textContent).not.toContain(raw);
  });

  it('ID 가 UUID 가 아니면 링크하지 않고, 다시 지우면 앞의 사용처가 사라진다', async () => {
    const { api, user } = await remove(() => inUse(['MUSIC', '../channels']));
    const box = await screen.findByRole('alert');
    expect(box.textContent).toContain('음악으로 등록 1건');
    expect(within(box).queryByRole('link')).toBeNull();
    expect(screen.queryByRole('list', { name: UNVERIFIED })).toBeNull();

    api.routes[DELETE] = () => new Promise(() => {});
    await user.click(await button('파일 지우기'));
    await user.click(await button('파일 지우기'));
    await button('보내는 중');
    expect(screen.queryByRole('alert')).toBeNull();
  });
});

describe('거절', () => {
  it.each([
    ['details 없는 409', () => failure(409, 'ASSET_STATE_CONFLICT'), 'ASSET_STATE_CONFLICT 설명'],
    ['403', () => failure(403, 'CHANNEL_ACCESS_DENIED'), '채널 소유자에게 요청하세요'],
  ])('%s 이면 이유를 알리고 파일을 다시 확인하지 않는다', async (_, respond, text) => {
    const { api } = await remove(respond);
    expect((await screen.findByRole('alert')).textContent).toContain(text);
    expect(api.callsTo(ASSET)).toHaveLength(1);
    await button('파일 지우기');
  });
});

it('503 이면 서버의 다시 시도 문구 대신 저절로 지워지지 않는다고 알리고, 다시 누르면 안내를 지운다', async () => {
  const body = { code: 'STORAGE_UNAVAILABLE', message: '지금 파일을 처리할 수 없습니다. 잠시 뒤 다시 시도합니다', traceId: 'trace-1', details: [] };
  const { api, user } = await remove(() => reply(503, body));
  const text = (await screen.findByRole('alert')).textContent;
  expect(text).toContain('지우지 않았습니다. 파일은 그대로 있습니다');
  expect(text).toContain('파일 삭제를 켜지 않은 상태입니다. 나중에 저절로 지워지지 않습니다');
  expect(screen.queryByText(/다시 시도합니다/)).toBeNull();
  expect([api.callsTo(DELETE).length, api.callsTo(ASSET).length]).toEqual([1, 1]);
  expect(document.activeElement).toBe(await button('파일 지우기'));

  api.routes[DELETE] = erase;
  await user.click(await button('파일 지우기'));
  await user.click(await button('파일 지우기'));
  await screen.findByRole('heading', { name: '파일을 지웠습니다' });
  expect(screen.queryByRole('alert')).toBeNull();
});

describe('응답을 잃으면 지우는 요청은 한 번만 보내고 파일을 한 번 읽는다', () => {
  it('파일이 없으면 지워졌거나 권한이 없어졌다고 알린다', async () => {
    const { api } = await remove(() => {
      deleted = true;
      return networkError();
    });
    await screen.findByRole('heading', { name: '파일이 더는 조회되지 않습니다' });
    screen.getByText('응답은 받지 못했습니다. 파일이 지워졌거나 볼 권한이 없어졌습니다.');
    expect([api.callsTo(DELETE).length, api.callsTo(ASSET).length]).toEqual([1, 2]);
  });

  it('남아 있으면 다시 지워도 된다고 알린다', async () => {
    const { api } = await remove(() => failure(500, 'INTERNAL_ERROR'));
    expect((await screen.findByRole('alert')).textContent).toContain('지금은 파일이 남아 있습니다. 다시 지워도 두 번 지워지지 않습니다');
    expect([api.callsTo(DELETE).length, api.callsTo(ASSET).length]).toEqual([1, 2]);
  });

  it('확인도 못 하면 그렇다고 알린다', async () => {
    const { api } = await remove((routes) => {
      routes[ASSET] = networkError;
      return networkError();
    });
    expect((await screen.findByRole('alert')).textContent).toContain('파일이 남아 있는지도 확인하지 못했습니다');
    expect([api.callsTo(DELETE).length, api.callsTo(ASSET).length]).toEqual([1, 2]);
  });

  it('세션이 끝났으면 다시 로그인하게 한다', async () => {
    const { api } = await remove((routes) => {
      routes[ASSET] = routes['GET /api/v1/auth/session'] = () => failure(401, 'AUTHENTICATION_REQUIRED');
      return networkError();
    });
    await screen.findByRole('heading', { name: /로그인/ });
    expect(api.callsTo(DELETE)).toHaveLength(1);
  });

  it('그사이 다른 사용자로 바뀌었으면 그 사용자의 목록을 건드리지 않는다', async () => {
    let lose = () => {};
    const { api, client } = await remove(() => new Promise((_, reject) => (lose = () => reject(new TypeError('끊김')))));
    const other = session({ userId: 'user-2' });
    api.routes['GET /api/v1/auth/session'] = () => reply(200, other);
    // 사용자가 바뀌면 화면을 새로 그려 보관함부터 시작한다
    search = `id=${CHANNEL_ID}`;
    act(() => replaceSession(client, other));
    await screen.findByText('전체 1개, 2KiB');
    await screen.findByText(NOTE);
    const reads = api.callsTo(LIST).length;
    const reset = vi.spyOn(client, 'resetQueries');
    deleted = true;
    await act(async () => lose());
    await waitFor(() => expect(reset).toHaveBeenCalledTimes(4));
    await act(async () => {});
    screen.getByText(NOTE);
    expect(api.callsTo(LIST)).toHaveLength(reads);
  });
});
