import { cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import SceneVideosPage from '@/app/scene-videos/page';
import type { Revision } from '@/api/contents';
import { suggestSceneMatches } from '@/video-import/matches';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import type { VideoInput } from '@/api/scene-video-links';
import { asset, ASSET_ID, CHANNEL_ID, failure, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/scene-videos',
  useSearchParams: () => new URLSearchParams(window.location.search),
}));

const initial = revision();
const initialContent = withScript('한글');
const view = `GET /api/v1/contents/${CONTENT_ID}`;
const revisionRoute = (script: Revision) => `${view}/revisions/${script.revisionNo}`;
const promptRoute = (script: Revision, index: number) =>
  `GET /api/v1/revisions/${script.revisionId}/scenes/${script.scenes[index].sceneId}/video-prompt`;

const createPreview = vi.fn((file: File) => `blob:test/${file.name}`);
const releasePreview = vi.fn();

beforeEach(() => {
  window.history.replaceState(null, '', `/scene-videos?id=${CONTENT_ID}`);
  createPreview.mockClear();
  releasePreview.mockClear();
  vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {});
  vi.stubGlobal('URL', Object.assign(class extends URL {}, {
    createObjectURL: createPreview, revokeObjectURL: releasePreview,
  }));
});

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
  vi.unstubAllGlobals();
});

function prompt(script: Revision, index: number) {
  const scene = script.scenes[index];
  const response = reply(200, {
    selection: { sceneId: scene.sceneId, tool: index ? 'GOOGLE_FLOW' : 'MUSE', version: index, settingsVersion: 3 },
    text: '장면 영상 설명', problem: null, durationMs: scene.durationMs, aspectRatio: '9:16', audio: false,
  });
  response.headers.set('ETag', `"3-${index}"`);
  return response;
}

const statusPath = 'GET /api/v1/revisions/' + initial.revisionId + '/scene-videos';
const linkPath = (index: number) => 'PUT /api/v1/revisions/' + initial.revisionId + '/scenes/' + initial.scenes[index].sceneId + '/video';
const list = 'GET /api/v1/channels/' + CHANNEL_ID + '/assets?kind=VIDEO';
const create = 'POST /api/v1/assets/uploads';
const complete = 'POST /api/v1/assets/' + ASSET_ID + '/complete';
type VoiceSource = 'APP_SPEECH' | 'SCENE_VIDEO';
function readiness(links: Record<number, VideoInput> = {}, version = 3, script = initial, voiceSource: VoiceSource = 'APP_SPEECH') {
  const response = reply(200, {
    revisionId: script.revisionId, voiceSource, remainingScenes: script.scenes.length - Object.keys(links).length,
    scenes: script.scenes.map(({ sceneId, durationMs, seq }, i) => ({
      sceneId, seq, durationMs, ready: !!links[i], video: links[i] ? { hasAudio: false, voiceChecked: false, ...links[i], includeSourceAudio: false } : null,
    })),
  });
  response.headers.set('ETag', '"' + version + '"');
  return response;
}

function open(overrides: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/video-tools': () => reply(200, []),
    [view]: () => reply(200, initialContent),
    [revisionRoute(initial)]: () => reply(200, initial),
    [promptRoute(initial, 0)]: () => prompt(initial, 0),
    [promptRoute(initial, 1)]: () => prompt(initial, 1),
    [statusPath]: () => readiness(),
    [list]: () => reply(200, { items: [], nextCursor: null }),
    ...overrides,
  });
  const fetches = vi.spyOn(globalThis, 'fetch');
  renderApp(<SceneVideosPage />);
  return { ...api, fetches };
}

function mp4(name: string, modified = 1) {
  return new File(['video'], name, { type: 'video/mp4', lastModified: modified });
}

async function picker() {
  await screen.findByText(/남은 장면 [0-9]+개/);
  return screen.getByLabelText<HTMLInputElement>('영상 파일 선택');
}
const change = (input: HTMLInputElement, files: File[]) => fireEvent.change(input, { target: { files } });
const row = (name: string) => within(screen.getByRole('listitem', { name }));
const control = (name: string, word: string) => row(name).getByRole('button', { name: `${name} ${word}` });

it('연결된 장면을 빼고 앞 장면부터 파일 순서대로 제안한다', () => {
  const scenes = [
    { sceneId: 'later', seq: 3 }, { sceneId: 'linked', seq: 1 }, { sceneId: 'next', seq: 2 },
  ];
  const suggestions = suggestSceneMatches(['third.mp4', 'first.mp4', 'excess.mp4'], scenes, new Set(['linked']));
  expect(suggestions.map(({ file, scene }) => [file, scene?.sceneId ?? null])).toEqual([
    ['third.mp4', 'next'], ['first.mp4', 'later'], ['excess.mp4', null],
  ]);
  expect(scenes.map(scene => scene.seq)).toEqual([3, 1, 2]);
});

it('직접 고른 MP4의 순서를 유지하고 도구 선택과 무관하게 미리보기와 임시 제안을 표시한다', async () => {
  const { callsTo, fetches } = open();
  const field = await picker();
  expect(field.multiple).toBe(true);
  expect(field.accept).toBe('.mp4,video/mp4');
  const second = mp4('second.mp4');
  const first = mp4('first.MP4');
  const excess = mp4('excess.mp4');
  const unsupported = new File(['other'], 'photo.png', { type: 'image/png' });
  change(field, [second, unsupported, first, second, excess, new File([], 'empty.mp4')]);

  expect(row('second.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();
  expect(row('first.MP4').getByText('장면 2에 임시 배치 제안')).toBeTruthy();
  expect(row('excess.mp4').getByText('배치할 장면 없음')).toBeTruthy();
  const alert = screen.getByRole('alert');
  expect(alert.textContent).toMatch(/photo\.png.*MP4/);
  expect(alert.textContent).toMatch(/second\.mp4.*이미 목록/);
  expect(alert.textContent).toMatch(/empty\.mp4.*빈 파일/);
  const preview = row('second.mp4').getByLabelText('second.mp4 미리보기');
  expect(preview.getAttribute('src')).toBe('blob:test/second.mp4');
  expect(createPreview.mock.calls.flat()).toEqual([second, first, excess]);

  fireEvent.click(control('excess.mp4', '위로 이동'));
  expect(row('excess.mp4').getByText('장면 2에 임시 배치 제안')).toBeTruthy();
  expect(row('first.MP4').getByText('배치할 장면 없음')).toBeTruthy();
  expect(createPreview).toHaveBeenCalledTimes(3);
  expect(releasePreview).not.toHaveBeenCalled();
  expect(callsTo(view)).toHaveLength(1);
  expect(callsTo(revisionRoute(initial))).toHaveLength(1);
  expect(fetches.mock.calls).toHaveLength(7);
  expect(fetches.mock.calls.every(([, options]) => !options?.method || options.method === 'GET')).toBe(true);
});

it('교체할 수 없는 파일은 기존 후보를 유지하고, 교체와 제거에서만 이전 미리보기를 해제한다', async () => {
  open();
  const field = await picker();
  change(field, [mp4('alpha.mp4'), mp4('beta.mp4')]);
  const replace = row('alpha.mp4').getByLabelText<HTMLInputElement>('alpha.mp4 교체');
  change(replace, [new File(['wrong'], 'wrong.pdf')]);
  expect(row('alpha.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();
  expect(releasePreview).not.toHaveBeenCalled();

  change(replace, [mp4('new.mp4')]);
  expect(row('new.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();
  expect(releasePreview).toHaveBeenCalledWith('blob:test/alpha.mp4');
  expect(releasePreview).not.toHaveBeenCalledWith('blob:test/beta.mp4');
  fireEvent.click(control('new.mp4', '목록에서 빼기'));
  expect(releasePreview).toHaveBeenCalledWith('blob:test/new.mp4');
  expect(row('beta.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();
  cleanup();
  expect(releasePreview).toHaveBeenCalledWith('blob:test/beta.mp4');
});

it('도구 조회 실패는 장면 순서를 바꾸지 않고 최신 대본이 바뀌면 이전 파일과 제안을 비운다', async () => {
  const { routes } = open({ [promptRoute(initial, 0)]: () => failure(404, 'RESOURCE_NOT_FOUND') });
  change(await picker(), [mp4('local.mp4')]);
  expect(row('local.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();

  const next = { ...initial, revisionId: 'c14b3f76-1f46-4caf-8f9c-39e0f34bd4f2', revisionNo: 4 };
  routes[view] = () => reply(200, {
    ...initialContent, currentRevision: { ...initialContent.currentRevision, revisionId: next.revisionId, revisionNo: next.revisionNo },
  });
  routes['GET /api/v1/revisions/' + next.revisionId + '/scene-videos'] = () => readiness({}, 4, next);
  routes[revisionRoute(next)] = () => reply(200, next);
  routes[promptRoute(next, 0)] = () => prompt(next, 0);
  routes[promptRoute(next, 1)] = () => prompt(next, 1);
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await waitFor(() => expect(screen.queryByRole('listitem', { name: 'local.mp4' })).toBeNull());
  expect(await picker()).toBeTruthy();
  expect(releasePreview).toHaveBeenCalledWith('blob:test/local.mp4');
});

it('잠시 조회에 실패해도 고른 파일이 남고 대본 접근이 거부되면 비운다', async () => {
  const { routes } = open();
  change(await picker(), [mp4('local.mp4')]);
  routes[view] = () => failure(503, 'INTERNAL_ERROR');
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await screen.findByText(/마지막으로 읽은 버전의 제안/, undefined, { timeout: 4000 });
  expect(row('local.mp4').getByText('장면 1에 임시 배치 제안')).toBeTruthy();
  expect(releasePreview).not.toHaveBeenCalled();

  routes[view] = () => failure(404, 'RESOURCE_NOT_FOUND');
  fireEvent.click(screen.getByRole('button', { name: '다시 불러오기' }));
  await waitFor(() => expect(screen.queryByLabelText('영상 파일 선택')).toBeNull());
  expect(releasePreview).toHaveBeenCalledWith('blob:test/local.mp4');
});

it('현재 대본이 없으면 영상 파일을 선택하지 않는다', async () => {
  const { callsTo } = open({ [view]: () => reply(200, content('한글')) });
  await screen.findByText('저장한 대본이 없습니다. 대본을 먼저 저장하세요.');
  expect(screen.queryByLabelText('영상 파일 선택')).toBeNull();
  expect(callsTo(revisionRoute(initial))).toHaveLength(0);
});

const input: VideoInput = {
  assetId: ASSET_ID, width: 1080, height: 1920, durationMs: 6000, visibleWatermark: false, tool: 'MUSE',
};
const video = asset({
  channelId: CHANNEL_ID, kind: 'VIDEO', mediaType: 'video/mp4', durationMs: 6000,
  sha256: 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad',
});
const clip = (name = 'a.mp4', bytes = 'abc') => new File([bytes], name, { type: 'video/mp4' });
const confirm = () => screen.getByRole<HTMLButtonElement>('button', { name: '확인하고 연결' });
function measure(name: string, width = 1080, duration = 6, height = 1920) {
  const element = row(name).getByLabelText(name + ' 미리보기');
  Object.defineProperties(element, {
    videoWidth: { value: width, configurable: true }, videoHeight: { value: height, configurable: true },
    duration: { value: duration, configurable: true },
  });
  fireEvent.loadedMetadata(element);
  fireEvent.change(row(name).getByLabelText(name + ' 제작 도구'), { target: { value: 'MUSE' } });
}
function watermark(name: string, value = 'no') {
  fireEvent.change(row(name).getByLabelText(name + ' 워터마크'), { target: { value } });
}

it('조회 실패나 누락된 ETag는 빈 장면으로 간주하지 않는다', async () => {
  open({ [statusPath]: () => reply(200, { revisionId: initial.revisionId, scenes: [] }) });
  await screen.findByText('장면 연결 상태를 확인하지 못했습니다.');
  change(screen.getByLabelText('영상 파일 선택'), [clip()]);
  expect(row('a.mp4').getByText('배치할 장면 없음')).toBeTruthy();
});

it('잘못된 형식과 비율, 짧은 파일, 워터마크 미확인을 연결하지 않는다', async () => {
  const { callsTo } = open();
  change(await picker(), [new File(['abc'], 'wrong.mp4', { type: 'image/png' }), clip()]);
  expect(screen.getByRole('alert').textContent).toContain('wrong.mp4');
  measure('a.mp4', 1920);
  expect(screen.getByText(/비율이 세로 9:16이 아닙니다/)).toBeTruthy();
  measure('a.mp4', 1080, 4);
  expect(screen.getByText(/영상이 장면보다 0.5초 짧습니다/)).toBeTruthy();
  measure('a.mp4');
  expect(confirm().disabled).toBe(true);
  watermark('a.mp4');
  expect(confirm().disabled).toBe(false);
  expect(callsTo(create)).toHaveLength(0);
  expect(callsTo(linkPath(0))).toHaveLength(0);
});

it('길이와 비율이 함께 맞지 않으면 바꿀 값을 모두 알리고 맞는 파일로 교체하면 지운다', async () => {
  open();
  change(await picker(), [clip()]);
  measure('a.mp4', 1920, 4, 1080);
  const wrong = row('a.mp4').getByText(/가로 영상입니다/).textContent;
  expect(wrong).toMatch(/비율을 세로 9:16으로 바꿔 다시 만드세요/);
  expect(wrong).toMatch(/영상이 장면보다 0.5초 짧습니다. 4.5초 이상으로 다시 만드세요/);
  expect(wrong).toMatch(/클립을 나눠 만들고 편집기에서 이어/);
  change(row('a.mp4').getByLabelText('a.mp4 교체'), [clip('b.mp4', 'def')]);
  measure('b.mp4');
  expect(row('b.mp4').queryByText(/다시 만드세요/)).toBeNull();
});

it('맞는 파일과 함께 확인한 짧은 영상은 한 번만 안내하고 맞는 장면으로 옮기면 지운다', async () => {
  const { callsTo } = open({
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => readiness({ 0: input }, 4),
  });
  change(await picker(), [clip(), clip('b.mp4', 'def'), clip('c.mp4', 'ghi')]);
  measure('a.mp4'); watermark('a.mp4');
  measure('b.mp4', 1080, 1); watermark('b.mp4');
  fireEvent.click(confirm());
  await screen.findByText('장면 1 연결 완료');
  expect(row('b.mp4').getAllByText(/영상이 장면보다/)).toHaveLength(1);
  fireEvent.click(control('b.mp4', '아래로 이동'));
  expect(row('b.mp4').getByText('배치할 장면 없음')).toBeTruthy();
  expect(row('b.mp4').queryByText(/영상이 장면보다/)).toBeNull();
  expect(callsTo(create)).toHaveLength(0);
});

it.each([
  ['clip.MOV', 'video/quicktime'], ['clip.mov', ''], ['clip.mp4', 'video/quicktime'],
])('MOV 파일 %s (%s)은 목록에 넣지 않고 MP4를 고르는 방법을 알린다', async (name, type) => {
  open();
  change(await picker(), [new File(['abc'], name, { type })]);
  expect(screen.getByRole('alert').textContent).toContain(`${name} · MOV는 받지 않습니다. 원본 MP4를 고르거나`);
  expect(screen.queryByRole('listitem', { name })).toBeNull();
  expect(screen.getByText(/원본 MP4를 파일 앱에 저장한 뒤 파일 앱에서 고르세요/)).toBeTruthy();
});

it('Google Flow로 만든 파일을 고르면 워터마크 칸에 한국 영상 안내를 잇는다', async () => {
  open();
  change(await picker(), [clip()]);
  measure('a.mp4');
  const field = row('a.mp4').getByLabelText('a.mp4 워터마크');
  expect(field.getAttribute('aria-describedby')).toBeNull();
  fireEvent.change(row('a.mp4').getByLabelText('a.mp4 제작 도구'), { target: { value: 'GOOGLE_FLOW' } });
  const hint = document.getElementById(field.getAttribute('aria-describedby') ?? '');
  expect(hint?.textContent).toMatch(/한국에서 만든 Flow 영상에는 화면에 보이는 워터마크가 붙을 수 있습니다/);
  fireEvent.change(row('a.mp4').getByLabelText('a.mp4 제작 도구'), { target: { value: 'MUSE' } });
  expect(field.getAttribute('aria-describedby')).toBeNull();
});

it('페이지를 넘겨 같은 해시의 확정 파일을 찾고 이름만 다른 중복을 거절한다', async () => {
  const { callsTo } = open({
    [list]: () => reply(200, { items: [], nextCursor: 'next' }),
    [list + '&cursor=next']: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => readiness({ 0: input }, 4),
  });
  change(await picker(), [clip(), clip('copy.mp4')]);
  for (const name of ['a.mp4', 'copy.mp4']) { measure(name); watermark(name); }
  fireEvent.click(confirm());
  await screen.findByText(/같은 영상이 이미/);
  expect(callsTo(create)).toHaveLength(0);
  expect(callsTo(linkPath(1))).toHaveLength(0);
  const request = callsTo(linkPath(0))[0].init;
  expect(request.headers).toMatchObject({ 'If-Match': '"3"', 'X-CSRF-Token': 'csrf-1' });
  expect(JSON.parse(String(request.body))).toEqual(input);
});

const otherInput = { ...input, assetId: '1c2d3e4f-2222-4333-8444-555566667777', visibleWatermark: true };
const second = asset({
  ...video, assetId: otherInput.assetId, sha256: 'cb8379ac2098aa165029e3938a51da0bcecfc008fd6795f401178647f96c5b34',
});

it('같은 확인에서 첫 연결 응답의 ETag로 두 번째 연결을 요청한다', async () => {
  const { callsTo } = open({
    [list]: () => reply(200, { items: [{ ...video, uploaded: false }, second], nextCursor: null }),
    [linkPath(0)]: () => readiness({ 0: input }, 7),
    [linkPath(1)]: () => readiness({ 0: input, 1: otherInput }, 8),
  });
  change(await picker(), [clip(), clip('b.mp4', 'def')]);
  measure('a.mp4'); watermark('a.mp4');
  measure('b.mp4'); watermark('b.mp4', 'yes');
  fireEvent.click(confirm());
  await screen.findByText('남은 장면 0개');
  expect(callsTo(linkPath(1))[0].init.headers).toMatchObject({ 'If-Match': '"7"' });
  expect(callsTo(create)).toHaveLength(0);
});

it('첫 파일 연결이 실패해도 다음 파일을 연결하고 실패만 새 ETag로 재시도한다', async () => {
  const other = otherInput;
  const { callsTo, routes } = open({
    [list]: () => reply(200, { items: [video, second], nextCursor: null }),
    [linkPath(0)]: () => failure(422, 'UNPROCESSABLE_REQUEST'),
    [linkPath(1)]: () => readiness({ 1: other }, 4),
  });
  change(await picker(), [clip(), clip('b.mp4', 'def')]);
  measure('a.mp4'); watermark('a.mp4');
  measure('b.mp4'); watermark('b.mp4', 'yes');
  fireEvent.click(confirm());
  await screen.findByText('장면 2 연결 완료');
  expect(JSON.parse(String(callsTo(linkPath(1))[0].init.body))).toEqual(other);
  routes[statusPath] = () => readiness({ 1: other }, 4);
  routes[linkPath(0)] = () => readiness({ 0: input, 1: other }, 5);
  fireEvent.click(screen.getByRole('button', { name: '실패한 항목만 재시도' }));
  await screen.findByText('남은 장면 0개');
  expect(callsTo(linkPath(1))).toHaveLength(1);
  expect(callsTo(linkPath(0))[1].init.headers).toMatchObject({ 'If-Match': '"4"' });
});

it('이미 연결된 장면을 건너뛰고 충돌 뒤 다른 사용자의 연결을 덮어쓰지 않는다', async () => {
  const other = { ...input, assetId: '1c2d3e4f-2222-4333-8444-555566667777' };
  let conflict = false;
  const { callsTo } = open({
    [statusPath]: () => conflict ? readiness({ 0: other, 1: other }, 5) : readiness({ 0: other }),
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(1)]: () => { conflict = true; return failure(409, 'VERSION_CONFLICT'); },
  });
  change(await picker(), [clip()]);
  expect(row('a.mp4').getByText('장면 2에 임시 배치 제안')).toBeTruthy();
  measure('a.mp4'); watermark('a.mp4');
  fireEvent.click(confirm());
  await screen.findByText('남은 장면 0개');
  expect(row('a.mp4').getByText('배치할 장면 없음')).toBeTruthy();
  expect(callsTo(linkPath(0))).toHaveLength(0);
  expect(callsTo(linkPath(1))).toHaveLength(1);
});

it('타 채널 임시 파일에 본문을 보내거나 연결하지 않는다', async () => {
  const { callsTo } = open({
    [create]: () => reply(201, { ...video, channelId: ASSET_ID, status: 'PENDING', uploaded: false }),
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4');
  fireEvent.click(confirm());
  await screen.findByText(/현재 채널에서 파일이나 대본/);
  expect(callsTo(complete)).toHaveLength(0);
  expect(callsTo(linkPath(0))).toHaveLength(0);
});

it('본문을 보낸 임시 파일은 확정 실패 뒤 상태를 조회하고 확정부터 재시도한다', async () => {
  const pending = { ...video, status: 'PENDING', uploaded: true };
  const { callsTo, routes } = open({
    [create]: () => reply(201, pending),
    ['GET /api/v1/assets/' + ASSET_ID]: () => reply(200, pending),
    [complete]: () => failure(503, 'INTERNAL_ERROR'),
    [linkPath(0)]: () => readiness({ 0: input }, 4),
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4');
  fireEvent.click(confirm());
  await screen.findByText(/처리 결과를 확인하지 못했습니다/);
  expect(callsTo(linkPath(0))).toHaveLength(0);
  routes[complete] = () => reply(200, video);
  fireEvent.click(screen.getByRole('button', { name: '실패한 항목만 재시도' }));
  await screen.findByText('장면 1 연결 완료');
  expect(callsTo(create)).toHaveLength(1);
  expect(callsTo(complete)).toHaveLength(2);
});

it('연결 응답만 잃었으면 서버에서 같은 연결을 확인하고 다음 파일의 배치를 지킨다', async () => {
  const { callsTo, routes } = open({
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => {
      routes[statusPath] = () => readiness({ 0: input }, 4);
      throw new TypeError('응답 유실');
    },
  });
  change(await picker(), [clip(), clip('b.mp4', 'def')]);
  measure('a.mp4'); watermark('a.mp4');
  fireEvent.click(confirm());
  await waitFor(() => expect(screen.queryByLabelText('a.mp4 미리보기')).toBeNull());
  expect(row('b.mp4').getByText('장면 2에 임시 배치 제안')).toBeTruthy();
  expect(callsTo(linkPath(0))).toHaveLength(1);
  expect(callsTo(linkPath(1))).toHaveLength(0);
});

it('연결 도중 404를 받으면 대본을 다시 조회하고 다음 파일을 보내지 않는다', async () => {
  const { callsTo } = open({
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => failure(404, 'RESOURCE_NOT_FOUND'),
  });
  change(await picker(), [clip(), clip('b.mp4', 'def')]);
  for (const name of ['a.mp4', 'b.mp4']) { measure(name); watermark(name); }
  fireEvent.click(confirm());
  await screen.findByText(/현재 채널에서 파일이나 대본/);
  expect(callsTo(view)).toHaveLength(3);
  expect(callsTo(create)).toHaveLength(0);
});

it('폴더 선택은 명시적으로 시작하고 권한이 끊겨도 직접 고를 수 있다', async () => {
  const choose = vi.fn(async () => ({
    name: '장면', queryPermission: async () => 'denied', async *values() { yield { kind: 'directory' }; },
  }));
  vi.stubGlobal('showDirectoryPicker', choose);
  const { callsTo } = open();
  const field = await picker();
  expect(choose).not.toHaveBeenCalled();
  fireEvent.click(screen.getByRole('button', { name: '영상 폴더 선택' }));
  await screen.findByText(/권한을 확인하고 폴더를 다시/);
  expect(choose).toHaveBeenCalledWith({ mode: 'read', startIn: 'downloads' });
  expect(screen.getByRole('button', { name: '영상 폴더 선택' })).toBeTruthy();
  change(field, [clip()]);
  expect(row('a.mp4').getByText(/장면 1에/)).toBeTruthy();
  expect(callsTo(create)).toHaveLength(0);
});

it('폴더 선택 미지원 환경에서는 직접 선택을 안내한다', async () => {
  vi.stubGlobal('showDirectoryPicker', undefined);
  open();
  const field = await picker();
  expect(screen.queryByRole('button', { name: '영상 폴더 선택' })).toBeNull();
  expect(screen.getByText(/폴더 감시를 지원하지/)).toBeTruthy();
  change(field, [clip()]);
  expect(row('a.mp4').getByText(/장면 1에/)).toBeTruthy();
});

const voiced = (links: Record<number, VideoInput> = {}, version = 3) => readiness(links, version, initial, 'SCENE_VIDEO');
const voiceField = (name: string) => row(name).getByLabelText<HTMLSelectElement>(name + ' 영상의 목소리');
const listen = (name: string, value: string) => fireEvent.change(voiceField(name), { target: { value } });

it('앱 음성을 쓰는 대본에서는 목소리를 묻지도 보내지도 않는다', async () => {
  const { callsTo } = open({
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => readiness({ 0: input }, 4),
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4');
  expect(row('a.mp4').queryByLabelText('a.mp4 영상의 목소리')).toBeNull();
  fireEvent.click(confirm());
  expect((await screen.findByText('장면 1 연결 완료')).parentElement?.textContent).not.toContain('목소리');
  expect(JSON.parse(String(callsTo(linkPath(0))[0].init.body))).toEqual(input);
});

it.each([
  ['checked', { hasAudio: true, voiceChecked: true }, '목소리 확인함'],
  ['sound', { hasAudio: true, voiceChecked: false }, '목소리 확인 전'],
  ['none', { hasAudio: false, voiceChecked: false }, '소리 없음 또는 확인 전'],
])('영상의 목소리를 쓰는 대본은 확인 결과(%s)를 고른 뒤에만 함께 보낸다', async (value, fields, saved) => {
  const { callsTo } = open({
    [statusPath]: () => voiced(),
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => voiced({ 0: { ...input, ...fields } }, 4),
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4');
  expect(row('a.mp4').getByText(/첫 줄\s+둘째 줄/)).toBeTruthy();
  expect(confirm().disabled).toBe(true);
  listen('a.mp4', value);
  fireEvent.click(confirm());
  expect((await screen.findByText('장면 1 연결 완료')).parentElement?.textContent).toContain(saved);
  expect(JSON.parse(String(callsTo(linkPath(0))[0].init.body))).toEqual({ ...input, ...fields });
});

it('들은 파일을 다른 장면으로 옮기면 확인을 거두고, 제자리로 돌아오면 되살린다', async () => {
  open({ [statusPath]: () => voiced() });
  change(await picker(), [clip(), clip('b.mp4', 'def')]);
  listen('a.mp4', 'checked');
  listen('b.mp4', 'none');
  fireEvent.click(control('a.mp4', '아래로 이동'));
  expect(row('a.mp4').getByText('장면 2에 임시 배치 제안')).toBeTruthy();
  expect(voiceField('a.mp4').value).toBe('');
  expect(voiceField('b.mp4').value).toBe('none');
  fireEvent.click(control('a.mp4', '위로 이동'));
  expect(voiceField('a.mp4').value).toBe('checked');
});

it('연결하기 전에 음성 방식이 바뀌면 ETag 가 같아도 멈추고 목소리를 묻는다', async () => {
  const { callsTo, routes } = open({ [list]: () => reply(200, { items: [video], nextCursor: null }) });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4');
  routes[statusPath] = () => voiced();
  fireEvent.click(confirm());
  await screen.findByText(/연결 상태가 변경되었습니다/);
  expect(voiceField('a.mp4').value).toBe('');
  expect(confirm().disabled).toBe(true);
  expect(callsTo(linkPath(0))).toHaveLength(0);
});

it('목소리 확인이 저장되지 않은 응답은 연결 완료로 보지 않는다', async () => {
  const { routes } = open({
    [statusPath]: () => voiced(),
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => { routes[statusPath] = () => voiced({ 0: input }, 4); return voiced({ 0: input }, 4); },
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4'); listen('a.mp4', 'checked');
  fireEvent.click(confirm());
  await screen.findByText('다음 연결 전에 최신 장면 배치를 확인하세요.');
  expect(screen.getByRole('listitem', { name: 'a.mp4' })).toBeTruthy();
});

it('서버가 목소리 확인을 거절하면 형식 안내 대신 그 이유를 보인다', async () => {
  const reason = '소리가 없는 영상의 목소리는 확인할 수 없습니다';
  open({
    [statusPath]: () => voiced(),
    [list]: () => reply(200, { items: [video], nextCursor: null }),
    [linkPath(0)]: () => reply(422, {
      code: 'UNPROCESSABLE_REQUEST', message: '거절', traceId: 'trace-1', details: [{ path: '/voiceChecked', reason }],
    }),
  });
  change(await picker(), [clip()]);
  measure('a.mp4'); watermark('a.mp4'); listen('a.mp4', 'checked');
  fireEvent.click(confirm());
  expect(await row('a.mp4').findByText(reason)).toBeTruthy();
});
