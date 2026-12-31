import { QueryClientProvider } from '@tanstack/react-query';
import { act, cleanup, fireEvent, renderHook, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import type { Asset, AssetUploadCreate } from '@/api/client';
import type { VideoInput } from '@/api/scene-video-links';
import SceneVideosPage from '@/app/scene-videos/page';
import { sha256Hex } from '@/files/hash';
import { createQueryClient, sessionQuery } from '@/session/session';
import { useLinks } from '@/video-import/use-links';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { asset, CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/scene-videos',
  useSearchParams: () => new URLSearchParams(window.location.search),
}));

const script = revision();
const view = `/api/v1/contents/${CONTENT_ID}`;
const base = `/api/v1/revisions/${script.revisionId}`;
const CREATE = 'POST /api/v1/assets/uploads';
const LIST = `GET /api/v1/channels/${CHANNEL_ID}/assets?kind=VIDEO`;
const IDS = [1, 2, 3].map(n => `7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f7${n}`);
const put = (n: number) => `PUT ${IDS[n]}`;
const complete = (n: number) => `POST /api/v1/assets/${IDS[n]}/complete`;
const link = (n: number) => `PUT ${base}/scenes/${script.scenes[n].sceneId}/video`;
const uploadOf = (n: number) => [CREATE, put(n), complete(n)];

// FolderWatch가 완료로 판별하는 가장 작은 MP4. 파일마다 본문이 달라 해시도 다르다.
const uint32 = (value: number) => String.fromCharCode(0, 0, 0, value);
const box = (type: string, payload: string) => uint32(8 + payload.length) + type + payload;
function movie(data: string) {
  const table = box('stsz', uint32(0) + uint32(0) + uint32(1) + uint32(data.length));
  const track = box('trak', box('mdia', box('minf', box('stbl', table))));
  return box('ftyp', 'isom0000') + box('mdat', data) + box('moov', box('mvhd', 'head') + track);
}
const clip = (name: string, bytes = movie(name.slice(0, 1)), modified = 1) =>
  new File([bytes], name, { type: 'video/mp4', lastModified: modified });

/** 서버로 간 쓰기 요청을 보낸 순서대로 둔다. */
let writes: string[];
let transfers: Transfer[];
let holdTransfers: boolean;
let shapes: Record<string, { width?: number; seconds?: number; broken?: boolean }>;
let nextScan: (() => void) | undefined;

class Transfer {
  upload = {};
  onload?: () => void;
  onabort?: () => void;
  onerror?: () => void;
  status = 204;
  aborted = false;
  assetId = '';
  constructor() { transfers.push(this); }
  open(_method: string, path: string) { this.assetId = path.split('/')[4]; }
  headers: Record<string, string> = {};
  setRequestHeader(name: string, value: string) { this.headers[name] = value; }
  send() {
    writes.push(`PUT ${this.assetId}`);
    if (!holdTransfers) queueMicrotask(() => this.onload?.());
  }
  abort() {
    this.aborted = true;
    this.onabort?.();
  }
}

beforeEach(() => {
  writes = [];
  transfers = [];
  holdTransfers = false;
  shapes = {};
  nextScan = undefined;
  window.history.replaceState(null, '', `/scene-videos?id=${CONTENT_ID}`);
  vi.stubGlobal('XMLHttpRequest', Transfer);
  vi.stubGlobal('URL', Object.assign(class extends URL {}, {
    createObjectURL: (file: File) => file.name, revokeObjectURL: () => {},
  }));
  const names = new WeakMap<HTMLMediaElement, string>();
  const shape = (element: HTMLMediaElement) => shapes[names.get(element) ?? ''] ?? {};
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
  vi.spyOn(HTMLMediaElement.prototype, 'src', 'set').mockImplementation(function (this: HTMLMediaElement, name) {
    names.set(this, name);
    queueMicrotask(() => this.dispatchEvent(new Event(shape(this).broken ? 'error' : 'loadedmetadata')));
  });
  vi.spyOn(HTMLMediaElement.prototype, 'duration', 'get')
    .mockImplementation(function (this: HTMLMediaElement) { return shape(this).seconds ?? 6; });
  vi.spyOn(HTMLVideoElement.prototype, 'videoWidth', 'get')
    .mockImplementation(function (this: HTMLVideoElement) { return shape(this).width ?? 1080; });
  vi.spyOn(HTMLVideoElement.prototype, 'videoHeight', 'get').mockReturnValue(1920);
  // 2초 감시 간격만 붙잡아 두고 scan()이 필요할 때 넘긴다.
  const timeout = window.setTimeout;
  vi.spyOn(window, 'setTimeout').mockImplementation(((run: () => void, delay?: number) => {
    if (delay !== 2000) return timeout(run, delay);
    nextScan = run;
    return 0;
  }) as typeof window.setTimeout);
});

afterEach(() => {
  cleanup();
  Reflect.deleteProperty(navigator, 'locks');
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

function mockFolder() {
  const files = new Map<string, File>();
  const read = vi.fn();
  const mutate = vi.fn();
  const permission = vi.fn(async (): Promise<PermissionState> => 'granted');
  vi.stubGlobal('showDirectoryPicker', async () => ({
    name: '장면', queryPermission: permission, removeEntry: mutate, remove: mutate, move: mutate,
    async *values() {
      for (const [name, file] of files) {
        yield {
          kind: 'file', name, createWritable: mutate, remove: mutate, move: mutate,
          getFile: async () => { read(name); return file; },
        };
      }
    },
  }));
  return {
    read, mutate, permission, files,
    save: (...added: File[]) => added.forEach(file => files.set(file.name, file)),
  };
}

function mockServer() {
  const assets: Asset[] = [];
  const links = new Map<number, VideoInput>();
  const logged = (route: string, respond: (init: RequestInit) => Response) =>
    [route, (init: RequestInit) => { writes.push(route); return respond(init); }] as const;
  const status = () => {
    const response = reply(200, {
      revisionId: script.revisionId, remainingScenes: script.scenes.length - links.size,
      scenes: script.scenes.map(({ sceneId, seq, durationMs }, i) => {
        const video = links.get(i);
        return { sceneId, seq, durationMs, ready: !!video, video: video ? { ...video, includeSourceAudio: false } : null };
      }),
    });
    response.headers.set('ETag', `"${links.size + 1}"`);
    return response;
  };
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/video-tools': () => reply(200, []),
    [`GET ${view}`]: () => reply(200, withScript('한글')),
    [`GET ${view}/revisions/${script.revisionNo}`]: () => reply(200, script),
    [`GET ${base}/scene-videos`]: status,
    [LIST]: () => reply(200, { items: assets.filter(item => item.status === 'READY'), nextCursor: null }),
    ...Object.fromEntries([
      logged(CREATE, init => {
        const body = JSON.parse(String(init.body)) as AssetUploadCreate;
        const created = asset({ ...body, assetId: IDS[assets.length], status: 'PENDING', uploaded: false });
        assets.push(created);
        return reply(201, created);
      }),
      ...IDS.map((assetId, n) => logged(complete(n), () => {
        const found = assets.find(item => item.assetId === assetId)!;
        Object.assign(found, { status: 'READY', uploaded: true });
        return reply(200, found);
      })),
      ...script.scenes.map((_, n) => logged(link(n), init => {
        links.set(n, JSON.parse(String(init.body)) as VideoInput);
        return status();
      })),
    ]),
    ...Object.fromEntries(IDS.map(assetId => [`GET /api/v1/assets/${assetId}`,
      () => reply(200, assets.find(item => item.assetId === assetId))])),
  });
  return { ...api, assets };
}

/** 다음 검사를 끝까지 돌린다. 새로 저장된 파일은 세 번째 검사에서 완료로 본다. */
async function scan(times = 1) {
  for (let i = 0; i < times; i++) {
    await waitFor(() => expect(nextScan).toBeDefined());
    const run = nextScan!;
    nextScan = undefined;
    await act(async () => run());
  }
  await waitFor(() => expect(nextScan).toBeDefined());
}

async function watch() {
  await screen.findByText('남은 장면 2개');
  // 앞서 연 화면이 남긴 예약을 새 폴더의 첫 검사로 착각하지 않는다.
  nextScan = undefined;
  fireEvent.click(screen.getByRole('button', { name: '영상 폴더 선택' }));
  await waitFor(() => expect(nextScan).toBeDefined());
}

type LockRequest = (name: string, options: LockOptions, run: () => Promise<unknown>) => Promise<unknown>;
const stubLocks = (request: LockRequest) =>
  Object.defineProperty(navigator, 'locks', { configurable: true, value: { request } });

const row = (name: string) => within(screen.getByRole('listitem', { name }));
const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }));
const confirmButton = () => screen.getByRole<HTMLButtonElement>('button', { name: '확인하고 연결' });
const uploaded = (name: string) => waitFor(() => expect(row(name).getByRole('status').textContent).toBe('업로드 완료'));
function describe(name: string) {
  fireEvent.change(row(name).getByLabelText(`${name} 제작 도구`), { target: { value: 'MUSE' } });
  fireEvent.change(row(name).getByLabelText(`${name} 워터마크`), { target: { value: 'no' } });
}

it('폴더에서 찾은 영상은 확인 없이 한 번만 올리고 연결은 확인한 뒤에만 보낸다', async () => {
  const folder = mockFolder();
  const { callsTo } = mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await uploaded('a.mp4');
  expect(writes).toEqual(uploadOf(0));
  for (const headers of [callsTo(CREATE)[0].init.headers, transfers[0].headers, callsTo(complete(0))[0].init.headers]) {
    expect(headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
  }
  expect(confirmButton().disabled).toBe(true);
  await scan(5);
  expect(writes).toEqual(uploadOf(0));

  describe('a.mp4');
  fireEvent.click(confirmButton());
  await screen.findByText('장면 1 연결 완료');
  expect(writes).toEqual([...uploadOf(0), link(0)]);
  expect(JSON.parse(String(callsTo(link(0))[0].init.body))).toMatchObject({ assetId: IDS[0], tool: 'MUSE' });
  await scan(3);
  expect(writes).toHaveLength(4);
  expect(folder.mutate).not.toHaveBeenCalled();
});

it('임시 파일과 덜 쓰인 영상은 올리지 않고 다 쓰인 뒤 한 번만 올린다', async () => {
  const folder = mockFolder();
  mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4', movie('abcd').slice(0, -4)), clip('b.mp4.crdownload'));
  await scan(5);
  expect(writes).toEqual([]);
  folder.save(clip('a.mp4', movie('abcd'), 2));
  await scan(3);
  await uploaded('a.mp4');
  await scan(3);
  expect(writes).toEqual(uploadOf(0));
});

it('비영상 파일은 읽거나 올리지 않고 폴더를 고치지 않는다', async () => {
  const folder = mockFolder();
  mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('memo.txt'), clip('photo.png'), clip('setup.exe'), clip('b.part'));
  await scan(5);
  expect(folder.read).not.toHaveBeenCalled();
  expect(screen.queryAllByRole('listitem', { name: /memo|photo|setup|part/ })).toEqual([]);
  expect(writes).toEqual([]);
  expect(folder.mutate).not.toHaveBeenCalled();
});

it('다른 탭이 먼저 올린 같은 영상은 다시 접수하지 않는다', async () => {
  const folder = mockFolder();
  const { assets } = mockServer();
  const file = clip('a.mp4');
  const hash = await sha256Hex(file, () => {}, new AbortController().signal);
  const request = vi.fn(async (_name: string, _options: LockOptions, run: () => Promise<unknown>) => {
    // 차례를 기다리는 사이 다른 탭이 업로드를 끝냈다.
    assets.push(asset({
      assetId: IDS[2], channelId: CHANNEL_ID, kind: 'VIDEO', mediaType: 'video/mp4', durationMs: 6000,
      sha256: hash, sizeBytes: file.size,
    }));
    return run();
  });
  stubLocks(request);
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(file);
  await scan(3);
  await uploaded('a.mp4');
  expect(request).toHaveBeenCalledTimes(1);
  expect(request.mock.calls[0][0]).toContain(CHANNEL_ID);
  expect(writes).toEqual([]);
});

it('서버에 이미 있는 영상은 접수하지 않고 완료로 표시한다', async () => {
  const folder = mockFolder();
  const { assets } = mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await uploaded('a.mp4');
  expect(assets).toHaveLength(1);

  // 화면을 다시 열면 이전 업로드 기억은 없고 서버의 해시만 남는다.
  cleanup();
  writes = [];
  folder.files.clear();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('copy.mp4', movie('a')));
  await scan(3);
  await uploaded('copy.mp4');
  expect(writes).toEqual([]);
});

it('하나가 실패해도 나머지를 올리고 다시 올리기를 누른 항목만 같은 키로 이어 보낸다', async () => {
  const folder = mockFolder();
  const { routes, callsTo } = mockServer();
  const accept = routes[CREATE];
  let failed = false;
  routes[CREATE] = init => {
    if (failed) return accept(init);
    failed = true;
    writes.push('실패한 접수');
    return failure(503, 'INTERNAL_ERROR');
  };
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await uploaded('b.mp4');
  expect(row('a.mp4').getByRole('status').textContent).toMatch(/^올리지 못했습니다/);
  expect(screen.queryByRole('button', { name: 'b.mp4 다시 올리기' })).toBeNull();
  await scan(5);
  expect(writes).toEqual(['실패한 접수', ...uploadOf(0)]);

  click('a.mp4 다시 올리기');
  await uploaded('a.mp4');
  expect(writes).toEqual(['실패한 접수', ...uploadOf(0), ...uploadOf(1)]);
  const [first, , again] = callsTo(CREATE).map(({ init }) => init);
  expect(again.body).toBe(first.body);
  expect(again.headers).toEqual(first.headers);

  describe('a.mp4');
  describe('b.mp4');
  fireEvent.click(confirmButton());
  await screen.findByText('남은 장면 0개');
  expect(writes.slice(7)).toEqual([link(0), link(1)]);
});

it('비율이나 길이가 맞지 않거나 빈 장면이 없으면 올리지 않고 순서가 바뀌어 맞으면 올린다', async () => {
  shapes = { 'a.mp4': { width: 1920 }, 'b.mp4': { seconds: 5 } };
  const folder = mockFolder();
  mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'), clip('c.mp4'));
  await scan(5);
  for (const name of ['a.mp4', 'b.mp4', 'c.mp4']) {
    expect(row(name).getByRole('status').textContent).toMatch(/자동으로 올리지 않았습니다/);
  }
  expect(writes).toEqual([]);

  // b는 5초라 장면 1(4.5초)에만 맞고, c는 빈 자리가 생겨야 배치된다.
  click('a.mp4 목록에서 빼기');
  await uploaded('b.mp4');
  await uploaded('c.mp4');
  expect(writes).toEqual([...uploadOf(0), ...uploadOf(1)]);
});

it('올리는 동안 정보를 고칠 수 있고 항목을 빼면 그 업로드만 멈추고 다음 것을 올린다', async () => {
  const folder = mockFolder();
  mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));
  expect(row('a.mp4').getByRole('status').textContent).toBe('올리는 중…');
  expect(row('b.mp4').getByRole('status').textContent).toBe('자동 업로드 대기 중…');
  describe('a.mp4');
  describe('b.mp4');
  expect(row('b.mp4').getByLabelText<HTMLSelectElement>('b.mp4 제작 도구').matches(':disabled')).toBe(false);
  expect(confirmButton().disabled).toBe(true);
  const hint = screen.getByText('자동 업로드가 끝나면 연결할 수 있습니다.');
  expect(confirmButton().getAttribute('aria-describedby')).toBe(hint.id);

  holdTransfers = false;
  click('a.mp4 목록에서 빼기');
  expect(transfers[0].aborted).toBe(true);
  await uploaded('b.mp4');
  expect(writes).toEqual([CREATE, put(0), ...uploadOf(1)]);
  expect(confirmButton().disabled).toBe(false);
  expect(confirmButton().hasAttribute('aria-describedby')).toBe(false);
});

it('교체하면 이전 업로드를 멈추고 직접 고른 새 파일은 확인 전에 올리지 않는다', async () => {
  const folder = mockFolder();
  mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));
  fireEvent.change(row('a.mp4').getByLabelText('a.mp4 교체'), { target: { files: [clip('new.mp4')] } });
  fireEvent.change(screen.getByLabelText('영상 파일 선택'), { target: { files: [clip('own.mp4')] } });
  expect(transfers[0].aborted).toBe(true);
  await scan(3);
  for (const name of ['new.mp4', 'own.mp4']) expect(row(name).queryByRole('status')).toBeNull();
  expect(writes).toEqual([CREATE, put(0)]);
});

it('감시를 중지하면 진행 중 업로드를 멈추고 남은 항목은 확인한 뒤에만 올린다', async () => {
  const folder = mockFolder();
  const { callsTo } = mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));
  click('폴더 감시 중지');
  expect(transfers[0].aborted).toBe(true);
  for (const name of ['a.mp4', 'b.mp4']) await waitFor(() => expect(row(name).queryByRole('status')).toBeNull());
  expect(screen.queryByRole('button', { name: /다시 올리기/ })).toBeNull();
  expect(writes).toEqual([CREATE, put(0)]);

  // 중단한 파일은 접수해 둔 같은 임시 파일로 이어 간다.
  holdTransfers = false;
  describe('a.mp4');
  describe('b.mp4');
  await waitFor(() => expect(confirmButton().disabled).toBe(false));
  fireEvent.click(confirmButton());
  await screen.findByText('남은 장면 0개');
  expect(callsTo(CREATE)).toHaveLength(2);
  expect(writes).toEqual([CREATE, put(0), put(0), complete(0), link(0), ...uploadOf(1), link(1)]);
});

it('다른 탭의 차례를 기다리다 감시를 중지하면 실패로 표시하지 않고 올리지 않는다', async () => {
  const folder = mockFolder();
  mockServer();
  const request = vi.fn((_name: string, { signal }: LockOptions) => new Promise((_, reject) => {
    signal!.addEventListener('abort', () => reject(signal!.reason));
  }));
  stubLocks(request);
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await waitFor(() => expect(request).toHaveBeenCalledTimes(1));
  click('폴더 감시 중지');
  await waitFor(() => expect(row('a.mp4').queryByRole('status')).toBeNull());
  expect(writes).toEqual([]);
});

it('화면을 떠나면 진행 중 업로드를 멈추고 다음 파일을 올리지 않는다', async () => {
  const folder = mockFolder();
  mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));
  cleanup();
  expect(transfers[0].aborted).toBe(true);
  await act(async () => nextScan?.());
  expect(writes).toEqual([CREATE, put(0)]);
});

it('권한이 회수되면 찾아 둔 영상만 마저 올리고 폴더를 다시 고르면 새 영상을 올린다', async () => {
  const folder = mockFolder();
  mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));

  folder.permission.mockResolvedValue('prompt');
  folder.save(clip('b.mp4'));
  const run = nextScan!;
  nextScan = undefined;
  await act(async () => run());
  await screen.findByText(/권한을 확인하고 폴더를 다시/);
  expect(nextScan).toBeUndefined();
  expect(transfers[0].aborted).toBe(false);
  holdTransfers = false;
  await act(async () => transfers[0].onload?.());
  await uploaded('a.mp4');
  expect(writes).toEqual(uploadOf(0));

  folder.permission.mockResolvedValue('granted');
  click('영상 폴더 선택');
  await waitFor(() => expect(nextScan).toBeDefined());
  folder.save(clip('c.mp4'));
  await scan(3);
  await uploaded('c.mp4');
  expect(writes).toEqual([...uploadOf(0), ...uploadOf(1)]);
  expect(screen.queryByRole('listitem', { name: 'b.mp4' })).toBeNull();
});

it('권한이 회수돼도 남은 자동 업로드를 한 번에 중지할 수 있다', async () => {
  const folder = mockFolder();
  mockServer();
  holdTransfers = true;
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await waitFor(() => expect(transfers).toHaveLength(1));
  expect(screen.queryByRole('button', { name: '자동 업로드 중지' })).toBeNull();
  folder.permission.mockResolvedValue('prompt');
  await act(async () => nextScan!());
  await screen.findByText(/권한을 확인하고 폴더를 다시/);

  click('자동 업로드 중지');
  expect(transfers[0].aborted).toBe(true);
  for (const name of ['a.mp4', 'b.mp4']) await waitFor(() => expect(row(name).queryByRole('status')).toBeNull());
  expect(screen.queryByRole('button', { name: '자동 업로드 중지' })).toBeNull();
  expect(document.activeElement).toBe(screen.getByRole('button', { name: '영상 폴더 선택' }));
  expect(writes).toEqual([CREATE, put(0)]);
});

it('편집 권한이 거부되면 대기열을 멈추고 다시 올리기가 성공하면 이어 간다', async () => {
  const folder = mockFolder();
  const { routes, callsTo } = mockServer();
  const accept = routes[CREATE];
  routes[CREATE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  renderApp(<SceneVideosPage />);
  await watch();
  const reads = callsTo(`GET ${view}`).length;
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await screen.findByText(/올리지 못했습니다\. 로그인과 채널 편집 권한/);
  // 업로드 전 확인 한 번과 거부 뒤 다시 읽기 한 번
  expect(callsTo(`GET ${view}`)).toHaveLength(reads + 2);
  await scan(3);
  expect(callsTo(CREATE)).toHaveLength(1);
  expect(row('b.mp4').getByRole('status').textContent).toMatch(/자동 업로드를 멈췄습니다/);
  expect(row('b.mp4').getByRole('button', { name: 'b.mp4 다시 올리기' })).toBeTruthy();

  routes[CREATE] = accept;
  click('a.mp4 다시 올리기');
  await uploaded('a.mp4');
  await uploaded('b.mp4');
  expect(writes).toEqual([...uploadOf(0), ...uploadOf(1)]);
});

it('멈춘 동안 확인으로 올리다 실패한 항목은 대기열이 재개돼도 스스로 다시 올리지 않는다', async () => {
  const folder = mockFolder();
  const { routes, callsTo } = mockServer();
  const accept = routes[CREATE];
  routes[CREATE] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await screen.findByText(/자동 업로드를 멈췄습니다/);
  routes[CREATE] = () => failure(503, 'INTERNAL_ERROR');
  describe('b.mp4');
  fireEvent.click(confirmButton());
  expect((await row('b.mp4').findByRole('alert')).textContent).toMatch(/처리 결과를 확인하지 못했습니다/);
  // 같은 이유를 업로드 상태로 한 번 더 알리지 않는다.
  expect(row('b.mp4').queryByRole('status')).toBeNull();

  routes[CREATE] = accept;
  await waitFor(() => expect(confirmButton().disabled).toBe(false));
  click('a.mp4 다시 올리기');
  await uploaded('a.mp4');
  await scan(3);
  expect(callsTo(CREATE)).toHaveLength(3);
  expect(writes).toEqual(uploadOf(0));
});

it('연결이 권한 거부로 끝나면 이후 찾은 영상도 스스로 올리지 않는다', async () => {
  const folder = mockFolder();
  const { routes } = mockServer();
  routes[link(0)] = () => failure(403, 'CHANNEL_ACCESS_DENIED');
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await uploaded('a.mp4');
  describe('a.mp4');
  fireEvent.click(confirmButton());
  await screen.findByText('로그인과 채널 편집 권한을 확인하세요.');
  folder.save(clip('b.mp4'));
  await scan(3);
  await screen.findByText(/자동 업로드를 멈췄습니다/);
  expect(writes).toEqual(uploadOf(0));
});

it('CSRF 토큰만 바뀐 거절은 대기열을 멈추지 않는다', async () => {
  const folder = mockFolder();
  const { routes } = mockServer();
  const accept = routes[CREATE];
  routes[CREATE] = () => {
    routes[CREATE] = accept;
    return failure(403, 'CSRF_TOKEN_INVALID');
  };
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await uploaded('b.mp4');
  expect(row('a.mp4').getByRole('button', { name: 'a.mp4 다시 올리기' })).toBeTruthy();
  expect(writes).toEqual(uploadOf(0));
});

it('잠금이 늦게 풀려도 다음 항목을 올리고 그사이 중지해도 끝난 업로드는 완료로 둔다', async () => {
  const folder = mockFolder();
  mockServer();
  const releases: (() => void)[] = [];
  stubLocks(async (_name, _options, run) => {
    const result = await run();
    await new Promise<void>(resolve => releases.push(resolve));
    return result;
  });
  // 렌더와 effect가 모두 끝난 다음 매크로태스크에서 푼다.
  const release = async (n: number) => {
    await waitFor(() => expect(releases).toHaveLength(n));
    await act(async () => { await new Promise(resolve => setTimeout(resolve, 20)); });
    return () => act(async () => releases[n - 1]());
  };
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'), clip('b.mp4'));
  await scan(3);
  await (await release(1))();
  await uploaded('a.mp4');
  const last = await release(2);
  click('폴더 감시 중지');
  await last();
  await uploaded('b.mp4');
  expect(writes).toEqual([...uploadOf(0), ...uploadOf(1)]);
});

it('다른 탭이 올리는 중이어도 이미 올린 영상은 기다리지 않고 연결한다', async () => {
  const folder = mockFolder();
  mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  await uploaded('a.mp4');
  const request = vi.fn(() => new Promise(() => {}));
  stubLocks(request);
  describe('a.mp4');
  fireEvent.click(confirmButton());
  await screen.findByText('장면 1 연결 완료');
  expect(request).not.toHaveBeenCalled();
});

it('최신 대본을 확인하지 못한 동안 올리지 않고 다시 읽으면 올린다', async () => {
  const folder = mockFolder();
  const { routes, callsTo } = mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  const read = routes[`GET ${view}`];
  routes[`GET ${view}`] = () => failure(503, 'INTERNAL_ERROR');
  click('최신 상태 불러오기');
  await screen.findByText(/마지막으로 읽은 버전의 제안/, undefined, { timeout: 4000 });
  const reads = callsTo(`GET ${view}`).length;
  folder.save(clip('a.mp4'));
  await scan(5);
  expect(row('a.mp4').getByRole('status').textContent).toBe('최신 대본을 확인한 뒤 자동으로 올립니다.');
  expect(callsTo(`GET ${view}`)).toHaveLength(reads);
  expect(writes).toEqual([]);
  routes[`GET ${view}`] = read;
  click('다시 불러오기');
  await uploaded('a.mp4');
  expect(writes).toEqual(uploadOf(0));
});

it('올리기 직전에 현재 대본이 바뀌었으면 아무것도 보내지 않는다', async () => {
  const folder = mockFolder();
  const { routes, callsTo } = mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  const reads = callsTo(`GET ${view}`).length;
  const current = withScript('한글');
  routes[`GET ${view}`] = () => reply(200, {
    ...current, currentRevision: { ...current.currentRevision, revisionId: 'c14b3f76-1f46-4caf-8f9c-39e0f34bd4f2' },
  });
  folder.save(clip('a.mp4'));
  await scan(2);
  await act(async () => nextScan!());
  await waitFor(() => expect(callsTo(`GET ${view}`).length).toBeGreaterThan(reads + 1));
  await waitFor(() => expect(screen.queryByLabelText('영상 파일 선택')).toBeNull());
  expect(writes).toEqual([]);
});

// 화면 전체는 사용자가 바뀌면 다시 만들어진다. 그 전에 나갈 수 있는 요청을 막는 확인만 따로 본다.
it.each([
  ['접수', LIST, []], ['전송', CREATE, [CREATE]], ['확정', put(0), [CREATE, put(0)]],
])('%s 전에 세션 사용자가 바뀌면 이후 요청을 보내지 않는다', async (_step, route, sent) => {
  const { routes } = mockServer();
  const client = createQueryClient();
  client.setQueryData(sessionQuery.queryKey, session());
  const switchUser = () => client.setQueryData(sessionQuery.queryKey, session({ userId: 'user-2' }));
  if (route in routes) {
    const respond = routes[route];
    routes[route] = init => { switchUser(); return respond(init); };
  } else {
    holdTransfers = true;
  }
  const { result } = renderHook(() => useLinks('user-1', CONTENT_ID, script.revisionId), {
    wrapper: ({ children }) => <QueryClientProvider client={client}>{children}</QueryClientProvider>,
  });
  const file = clip('a.mp4');
  await act(async () => {
    const sending = result.current.upload({ id: 1, file, identity: 'a', media: { width: 1080, height: 1920, durationMs: 6000 } });
    if (holdTransfers) {
      await vi.waitFor(() => expect(writes).toContain(put(0)));
      switchUser();
      transfers[0].onload?.();
    }
    await sending;
  });
  expect(result.current.uploaded[1]?.state).toBe('failed');
  expect(result.current.paused).toBe(true);
  expect(writes).toEqual(sent);
});

it('미리보기를 열지 못한 영상은 올리지 않고 그 이유를 알린다', async () => {
  shapes = { 'a.mp4': { broken: true } };
  const folder = mockFolder();
  mockServer();
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(4);
  await row('a.mp4').findByText('영상 크기와 길이를 확인할 수 없어 자동으로 올리지 않았습니다.');
  expect(writes).toEqual([]);
});

it.each(['전송', '확정'])('%s 응답을 잃으면 다시 올리기가 접수한 파일을 이어 보낸다', async step => {
  const folder = mockFolder();
  const { routes, callsTo, assets } = mockServer();
  const finish = routes[complete(0)];
  if (step === '전송') holdTransfers = true;
  else routes[complete(0)] = () => {
    assets[0].uploaded = true;
    writes.push('잃은 확정');
    throw new TypeError('응답 유실');
  };
  renderApp(<SceneVideosPage />);
  await watch();
  folder.save(clip('a.mp4'));
  await scan(3);
  if (step === '전송') {
    await waitFor(() => expect(transfers).toHaveLength(1));
    await act(async () => transfers[0].onerror?.());
  }
  await screen.findByText(/올리지 못했습니다\. 처리 결과를 확인하지 못했습니다/);
  holdTransfers = false;
  routes[complete(0)] = finish;
  click('a.mp4 다시 올리기');
  await uploaded('a.mp4');
  expect(callsTo(CREATE)).toHaveLength(1);
  expect(writes).toEqual([CREATE, put(0), step === '전송' ? put(0) : '잃은 확정', complete(0)]);
});
