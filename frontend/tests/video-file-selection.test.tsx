import { cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import SceneVideosPage from '@/app/scene-videos/page';
import type { Revision } from '@/api/contents';
import { suggestSceneMatches } from '@/video-import/matches';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import { failure, renderApp, reply, session, stubApi } from './helpers';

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

function open(overrides: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/video-tools': () => reply(200, []),
    [view]: () => reply(200, initialContent),
    [revisionRoute(initial)]: () => reply(200, initial),
    [promptRoute(initial, 0)]: () => prompt(initial, 0),
    [promptRoute(initial, 1)]: () => prompt(initial, 1),
    ...overrides,
  });
  const fetches = vi.spyOn(globalThis, 'fetch');
  renderApp(<SceneVideosPage />);
  return { ...api, fetches };
}

function mp4(name: string, modified = 1) {
  return new File(['video'], name, { type: 'video/mp4', lastModified: modified });
}

const picker = () => screen.findByLabelText<HTMLInputElement>('영상 파일 선택');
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
  expect(fetches.mock.calls).toHaveLength(6);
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
