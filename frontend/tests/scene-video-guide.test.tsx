import { cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, beforeEach, expect, it, vi } from 'vitest';
import SceneVideoPage from '@/app/scene-videos/page';
import { getSceneVideoPrompt, type SceneVideoPrompt } from '@/api/video-tools';
import type { components } from '@/api/schema.gen';
import { scriptOf } from '@/contents/revisions';
import { forgetDrafts, readDraft, writeDraft } from '@/conversations/drafts';
import { addHandoff, handoffKey } from '@/prompts/outline-handoff';
import { voiceKey } from '@/video-tools/voice-length';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import { ASSET_ID, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/scene-videos',
  useSearchParams: () => new URLSearchParams(window.location.search),
}));
afterEach(() => forgetDrafts());
beforeEach(() => window.history.replaceState(null, '', `/scene-videos?id=${CONTENT_ID}`));

type Prompt = SceneVideoPrompt;
type Tool = components['schemas']['VideoToolInfo'];
const tools: Tool[] = [
  { tool: 'MUSE', name: 'Muse', manual: true, enabled: true, openUrl: 'https://www.meta.ai/',
    minDurationMs: 4000, maxDurationMs: 30000, aspectRatios: ['9:16'] },
  { tool: 'GOOGLE_FLOW', name: 'Google Flow', manual: true, enabled: true, openUrl: 'https://labs.google/fx/tools/flow',
    minDurationMs: 4000, maxDurationMs: 8000, aspectRatios: ['9:16'] },
  { tool: 'SELF_HOSTED', name: '자체 모델 서버', manual: false, enabled: false, openUrl: null,
    minDurationMs: null, maxDurationMs: null, aspectRatios: [] },
];
const script = revision();
const scenes = script.scenes.map((scene, i) => ({ ...scene, sceneId: `aaaabbbb-1111-4222-8333-44445555666${i}` }));
const view = `GET /api/v1/contents/${CONTENT_ID}`;
const path = (i: number) => `/api/v1/revisions/${script.revisionId}/scenes/${scenes[i].sceneId}`;
const get = (i: number) => `GET ${path(i)}/video-prompt`;
const put = (i: number) => `PUT ${path(i)}/video-tool`;
function prompt(i: number, version = 0, values: Partial<Prompt> = {}) {
  const body: Prompt = {
    selection: { sceneId: scenes[i].sceneId, tool: version ? 'GOOGLE_FLOW' : 'MUSE', version, settingsVersion: 3 },
    text: '서버에서 받은 설명', problem: null, durationMs: scenes[i].durationMs, aspectRatio: '9:16', audio: false, ...values,
  };
  const response = reply(200, body);
  response.headers.set('ETag', `"3-${version}"`);
  return response;
}

const links = `GET /api/v1/revisions/${script.revisionId}/scene-videos`;
/** remakes 를 주지 않으면 그 값을 모르는 이전 API 의 응답이다. */
function progress(ids: (string | null)[], remaining = ids.filter(id => !id).length, etag = '"3"', remakes?: boolean[]) {
  const response = reply(200, {
    revisionId: script.revisionId, remainingScenes: remaining,
    scenes: scenes.map(({ sceneId, seq, durationMs }, i) => ({
      sceneId, seq, durationMs, ready: !!ids[i], ...(remakes && { remake: remakes[i] }),
      video: ids[i] ? {
        assetId: ids[i], width: 1080, height: 1920, durationMs, tool: 'GOOGLE_FLOW',
        visibleWatermark: true, includeSourceAudio: false,
      } : null,
    })).reverse(),
  });
  response.headers.set('ETag', etag);
  return response;
}

function openGuide(routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/video-tools': () => reply(200, tools),
    [view]: () => reply(200, withScript('한글')),
    [`${view}/revisions/3`]: () => reply(200, { ...script, scenes }),
    [links]: () => progress([null, null]),
    [get(0)]: () => prompt(0),
    [get(1)]: () => prompt(1),
    ...routes,
  });
  return { ...api, ...renderApp(<SceneVideoPage />) };
}

const picker = () => screen.findByRole('combobox', { name: '이 장면의 영상 도구' });
const copy = /프롬프트 복사하고/;

it('서버가 설명을 차단하면 원래 장면 설명으로 대신 복사하지 않는다', async () => {
  const problem = '주소나 인증 정보 없이 장면 설명만 적어 주세요';
  openGuide({ [get(0)]: () => prompt(0, 0, { text: null, problem }) });
  await screen.findByText(problem);
  expect(screen.getByRole('button', { name: copy }).hasAttribute('disabled')).toBe(true);
  expect(screen.queryByRole('link', { name: /직접 열기/ })).toBeNull();
});

it('도구별 길이 제한을 적용하고 꺼진 도구를 선택할 수 없다', async () => {
  openGuide({
    [`${view}/revisions/3`]: () => reply(200, { ...script, scenes: [{ ...scenes[0], durationMs: 9000 }, scenes[1]] }),
    [get(0)]: () => prompt(0, 0, { durationMs: 9000 }),
  });
  const select = await picker() as HTMLSelectElement;
  await waitFor(() => expect(select.querySelector<HTMLOptionElement>('[value=GOOGLE_FLOW]')?.disabled).toBe(true));
  expect(select.querySelector<HTMLOptionElement>('[value=SELF_HOSTED]')?.disabled).toBe(true);
  expect(select.querySelector<HTMLOptionElement>('[value=MUSE]')?.disabled).toBe(false);
});

it('다른 기기에서 변경한 선택과 충돌하면 새 버전으로 자동 덮어쓰지 않는다', async () => {
  const { user, callsTo } = openGuide({ [put(0)]: () => failure(409, 'VERSION_CONFLICT') });
  await user.selectOptions(await picker(), 'GOOGLE_FLOW');
  await user.click(screen.getByRole('button', { name: '이 장면에 적용' }));
  await waitFor(() => expect(callsTo(put(0))).toHaveLength(1));
  const { init } = callsTo(put(0))[0];
  expect(new Headers(init.headers).get('If-Match')).toBe('"3-0"');
  expect(new Headers(init.headers).get('X-CSRF-Token')).toBe('csrf-1');
  expect(JSON.parse(String(init.body))).toEqual({ tool: 'GOOGLE_FLOW' });
  await screen.findByRole('alert');
  expect(callsTo(put(0))).toHaveLength(1);
  expect(callsTo(put(1))).toHaveLength(0);
});

it('저장된 대본이 없으면 장면 API를 호출하지 않는다', async () => {
  const { callsTo } = openGuide({ [view]: () => reply(200, content('한글')) });
  await screen.findByText(/대본.*저장|저장.*대본/);
  expect(callsTo(get(0))).toHaveLength(0);
  expect(screen.queryByRole('button', { name: copy })).toBeNull();
});

it('전체 적용이 일부만 성공하면 저장된 선택과 실패한 장면을 구분한다', async () => {
  let first = 0;
  const { user, callsTo } = openGuide({
    [get(0)]: () => prompt(0, first),
    [put(0)]: () => prompt(0, ++first),
    [put(1)]: () => failure(403, 'CHANNEL_ACCESS_DENIED'),
  });
  const all = await screen.findByRole('combobox', { name: '전체 장면의 영상 도구' });
  await user.selectOptions(all, 'GOOGLE_FLOW');
  await user.click(screen.getByRole('button', { name: '전체 장면에 적용' }));
  await waitFor(() => expect(callsTo(put(1))).toHaveLength(1));
  expect(callsTo(put(0))).toHaveLength(1);
  expect((await screen.findByRole('alert')).textContent).toMatch(/장면 2.*권한/);
  await waitFor(() => expect((screen.getByRole('combobox', { name: '이 장면의 영상 도구' }) as HTMLSelectElement).value)
    .toBe('GOOGLE_FLOW'));
});

it('버전이나 장면 식별자가 누락되거나 다른 장면의 응답이면 사용하지 않는다', async () => {
  const missingTag = prompt(0);
  missingTag.headers.delete('ETag');
  const { routes } = stubApi({ [get(0)]: () => missingTag });
  const load = () => getSceneVideoPrompt(script.revisionId, scenes[0].sceneId, new AbortController().signal);
  await expect(load()).rejects.toThrow();
  routes[get(0)] = () => prompt(1);
  await expect(load()).rejects.toThrow();
});

it('다른 앱에서 돌아오면 서버의 최신 선택을 읽고 이전 프롬프트를 교체한다', async () => {
  const { routes, callsTo } = openGuide();
  await screen.findByRole('button', { name: '프롬프트 복사하고 Muse 열기' });
  routes[get(0)] = () => prompt(0, 1, { text: '새로 받은 장면 설명' });
  window.dispatchEvent(new Event('focus'));
  await screen.findByRole('button', { name: '프롬프트 복사하고 Flow 열기' });
  expect(screen.queryByRole('button', { name: '프롬프트 복사하고 Muse 열기' })).toBeNull();
  expect(callsTo(put(0))).toHaveLength(0);
});

it('ETag가 같아도 음성 방식이 바뀌면 고치던 이전 문구를 새 문구로 바꾼다', async () => {
  let values: Partial<Prompt> = { text: '무음 설명' };
  openGuide({ [get(0)]: () => prompt(0, 0, values) });
  const field = () => screen.findByRole<HTMLTextAreaElement>('textbox', { name: '영상 프롬프트' });
  fireEvent.change(await field(), { target: { value: '고치던 무음 설명' } });
  values = { text: '목소리 설명', audio: true };
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await screen.findByText(/목소리를 넣어 만드세요/);
  expect((await field()).value).toBe('목소리 설명');

  // Flow 는 목소리를 넣지 못해 audio 는 false 이고 문구가 없다. 무음으로 돌아오면 빈 글이 남지 않아야 한다.
  values = { text: null, problem: '이 장면의 도구를 Muse로 바꿔 주세요' };
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await screen.findByText('이 장면의 도구를 Muse로 바꿔 주세요');
  values = { text: '무음 설명' };
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await screen.findByText(/무음으로 만드세요/);
  expect((await field()).value).toBe('무음 설명');
});

it('허용된 도구 주소와 다르면 새 탭이나 직접 링크로 열지 않는다', async () => {
  openGuide({ 'GET /api/v1/video-tools': () => reply(200, [
    { ...tools[0], openUrl: 'https://www.meta.ai.example.org/' }, tools[1],
  ]) });
  const launch = await screen.findByRole('button', { name: copy });
  expect(launch.hasAttribute('disabled')).toBe(true);
  expect(screen.queryByRole('link', { name: /직접 열기/ })).toBeNull();
});

it('클립보드 쓰기가 거절되면 외부 탭을 열지 않고 수동 복사를 안내한다', async () => {
  const { user } = openGuide();
  const open = vi.fn();
  vi.stubGlobal('open', open);
  vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValueOnce(new Error('denied'));
  await user.click(await screen.findByRole('button', { name: '프롬프트 복사하고 Muse 열기' }));
  await screen.findByText(/복사하지 못했습니다/);
  expect(open).not.toHaveBeenCalled();
  expect(screen.getByRole('link', { name: /Muse 직접 열기/ }).getAttribute('href')).toBe('https://www.meta.ai/');
});

it('첫 장면에서 채널 권한이 거부되면 나머지 장면은 저장하지 않는다', async () => {
  const { user, callsTo } = openGuide({ [put(0)]: () => failure(403, 'CHANNEL_ACCESS_DENIED') });
  const all = await screen.findByRole('combobox', { name: '전체 장면의 영상 도구' });
  await user.selectOptions(all, 'GOOGLE_FLOW');
  await user.click(screen.getByRole('button', { name: '전체 장면에 적용' }));
  await screen.findByText(/장면 2.*건너뛰었습니다/);
  expect(callsTo(put(1))).toHaveLength(0);
});

const sceneButton = (seq: number) => screen.getByRole('button', { name: '장면 ' + seq });
const preview = '장면 1 연결 영상';
const nav = () => within(screen.getByRole('navigation', { name: '장면 목록' }));

it('장면 ID로 연결 상태를 맞추고 선택한 장면의 자막과 내레이션 옆에 영상만 표시한다', async () => {
  const { callsTo } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  const player = await screen.findByLabelText<HTMLVideoElement>(preview);
  expect(player.getAttribute('src')).toBe('/api/v1/assets/' + ASSET_ID + '/content');
  expect(player.controls && player.playsInline).toBe(true);
  expect(sceneButton(1).textContent).toContain('가져옴');
  expect(sceneButton(2).textContent).toContain('만들 차례');
  expect(nav().getByRole('status').textContent).toBe('남은 장면 1개');
  const details = player.closest('section')!;
  expect(details.textContent).toContain(scenes[0].caption);
  expect(details.textContent).toContain(scenes[0].narration);
  expect(details.textContent).toContain('워터마크 있음');
  expect(callsTo(links)).toHaveLength(1);
});

it.each([
  ['값이 없는 이전 API', undefined, ['만들 차례', '만들 차례'], null],
  ['푼 장면이 없는 응답', [false, false], ['만들 차례', '만들 차례'], null],
  ['첫 장면을 푼 응답', [true, false], ['다시 만들기', '만들 차례'], '1개(장면 1)'],
  ['두 장면을 푼 응답', [true, true], ['다시 만들기', '다시 만들기'], '2개(장면 1, 2)'],
] as const)('%s의 빈 장면 상태와 이유를 서버 값으로 보인다', async (_, remakes, states, listed) => {
  openGuide({ [links]: () => progress([null, null], 2, '"3"', remakes && [...remakes]) });
  await waitFor(() => expect(nav().getByRole('status').textContent).toBe('남은 장면 2개'));
  states.forEach((state, i) => expect(document.getElementById(`progress-${i + 1}`)?.textContent).toBe(state));
  expect(nav().queryByText(/다시 만들 장면/)?.textContent ?? null)
    .toBe(listed && `이 가운데 다시 만들 장면 ${listed} · 영상 연결을 푼 뒤 새 영상을 연결하지 않았습니다.`);
});

it('최신 상태와 앱 복귀에서 서버의 연결 변경을 반영한다', async () => {
  const { routes, user, callsTo } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  await screen.findByLabelText(preview);
  routes[links] = () => progress([null, null]);
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await waitFor(() => expect(nav().getByRole('status').textContent).toBe('남은 장면 2개'));
  expect(screen.queryByLabelText(preview)).toBeNull();
  routes[links] = () => progress([ASSET_ID, ASSET_ID]);
  window.dispatchEvent(new Event('focus'));
  await screen.findByLabelText(preview);
  expect(nav().getByRole('status').textContent).toBe('남은 장면 0개');
  expect(callsTo(links)).toHaveLength(3);
});

it('재생 오류가 나도 연결 상태와 자막을 보존하고 영상만 다시 연다', async () => {
  const { user, callsTo } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  const player = await screen.findByLabelText(preview);
  fireEvent.error(player);
  expect(screen.getByText('연결 영상을 재생할 수 없습니다.')).toBeTruthy();
  expect(sceneButton(1).textContent).toContain('가져옴');
  expect(screen.getByText(scenes[0].caption)).toBeTruthy();
  await user.click(screen.getByRole('button', { name: '미리보기 다시 시도' }));
  expect(screen.getByLabelText(preview)).not.toBe(player);
  expect(callsTo(links)).toHaveLength(1);
});

it('연결 조회 실패 시 이전 미리보기를 숨기고 빈 장면으로 표시하지 않는다', async () => {
  const { routes, user } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  await screen.findByLabelText(preview);
  routes[links] = () => failure(404, 'RESOURCE_NOT_FOUND');
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await waitFor(() => expect(sceneButton(1).textContent).toContain('확인 불가'));
  expect(screen.queryByLabelText(preview)).toBeNull();
  expect(nav().queryByText('만들 차례')).toBeNull();
  expect(screen.getByText(scenes[0].caption)).toBeTruthy();
});

it.each([
  ['잘못된 파일 식별자', '../outside', 1],
  ['장면 수 불일치', ASSET_ID, 0],
] as const)('%s인 응답으로 영상을 요청하지 않는다', async (_, id, remaining) => {
  openGuide({ [links]: () => progress([id, null], remaining) });
  await screen.findByText(/연결 상태를 확인할 수 없습니다/);
  expect(screen.queryByLabelText(preview)).toBeNull();
  expect(sceneButton(1).textContent).toContain('확인 불가');
});

it('대본 조회 오류에서 다시 불러올 때 같은 버전의 연결도 함께 확인한다', async () => {
  const { routes, user } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  await screen.findByLabelText(preview);
  routes[view] = () => failure(503, 'INTERNAL_ERROR');
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  const retry = await screen.findByRole('button', { name: '다시 불러오기' }, { timeout: 4000 });
  routes[view] = () => reply(200, withScript('한글'));
  routes[links] = () => progress([null, null]);
  await user.click(retry);
  await waitFor(() => expect(nav().getByRole('status').textContent).toBe('남은 장면 2개'));
  expect(screen.queryByLabelText(preview)).toBeNull();
});

const missing = '장면에 영상 또는 이미지 설명을 적어 주세요';
const plain = scenes.map(scene => ({ ...scene, imagePrompt: null, videoPrompt: null }));
const plan = [
  '공통 지침: 1080×1920 남색', 'SCENE 01 | 00:00~00:08 | 바다', '내레이션: 하나', '영상: 파도를 따라간다', '강조 자막: 파도',
  'SCENE 01 | 00:08~00:10', '내레이션: 둘', '영상: 산을 비춘다', '효과음: 바람',
].join('\n');
function handoff(saved: typeof script.scenes = plain, links = [[0], [1]], owner = CONTENT_ID, userId = 'user-1', source = plan) {
  writeDraft(userId, handoffKey(owner), addHandoff('', source, scriptOf({ ...script, scenes: saved }),
    links.map(outline => ({ label: '', outline }))));
}
const openPlain = (routes: Parameters<typeof stubApi>[0] = {}, saved: typeof script.scenes = plain) => openGuide({
  [`${view}/revisions/3`]: () => reply(200, { ...script, scenes: saved }),
  [get(0)]: () => prompt(0, 0, { text: null, problem: missing }),
  [get(1)]: () => prompt(1, 0, { text: null, problem: missing }),
  ...routes,
});
// 흉내 낸 useSearchParams 는 주소가 바뀐 것을 모르므로 화면으로 돌아온 것처럼 다시 그린다.
async function openSecond(user: ReturnType<typeof openGuide>['user']) {
  await user.click(sceneButton(2));
  window.dispatchEvent(new Event('focus'));
  await screen.findByRole('heading', { name: /^장면 2/ });
}
const video = () => screen.findByRole<HTMLTextAreaElement>('textbox', { name: '영상 프롬프트' });
const imported = () => within(screen.getByRole('region', { name: '가져온 제작안' }));
const filled = '가져온 제작안의 공통 지침과 이 장면의 영상 지시로 채웠습니다.';

it('제작안의 공통 지침과 고른 장면의 지시만 채우고 저장한 길이를 쓴다', async () => {
  handoff();
  const { user } = openPlain();
  let text = (await video()).value;
  expect(text).toContain('1080×1920 남색');
  expect(text).toContain('파도를 따라간다');
  expect(text).toContain('계획 시간은 4.5초다');
  expect(text).not.toContain('산을 비춘다');
  screen.getByText(filled);
  expect(screen.queryByText(missing)).toBeNull();
  expect(screen.getByRole('link', { name: /Muse 직접 열기/ }).getAttribute('href')).toBe('https://www.meta.ai/');
  imported().getByText('장면 01 · 바다');
  imported().getByText('제작안 계획 8초 · 저장한 장면 4.5초');
  imported().getByText(/길이가 다릅니다/);
  imported().getByText('파도');
  await user.click(screen.getByRole('button', { name: '영상 프롬프트 복사' }));
  expect(await navigator.clipboard.readText()).toBe(text);
  await user.click(screen.getByRole('button', { name: '이미지 먼저 만들기' }));
  expect(screen.getByRole<HTMLTextAreaElement>('textbox', { name: '시작 이미지 프롬프트' }).value).toContain('파도를 따라간다');
  expect(screen.getByRole('button', { name: '이미지 프롬프트 복사' }).hasAttribute('disabled')).toBe(false);
  expect((await video()).value).toContain('시작 프레임');

  await openSecond(user);
  text = (await video()).value;
  expect(text).toContain('산을 비춘다');
  expect(text).not.toContain('파도');
  imported().getByText('바람');
  expect(imported().queryByText('파도')).toBeNull();
});

it('ETag가 같은 채 Flow의 목소리 방식이 무음으로 바뀌면 제작안 초안을 채운다', async () => {
  handoff();
  let problem = '이 장면의 도구를 Muse로 바꿔 주세요';
  openPlain({ [get(0)]: () => prompt(0, 1, { text: null, problem }) });
  await screen.findByText(problem);
  expect(screen.queryByRole('textbox', { name: '영상 프롬프트' })).toBeNull();
  problem = missing;
  fireEvent.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  expect((await video()).value).toContain('파도를 따라간다');
});

it('나눈 장면은 같은 지시를, 합친 장면은 두 지시를 순서대로 쓰고 추가한 장면은 직접 입력한다', async () => {
  handoff(plain, [[0], [0, 1]]);
  const { user } = openPlain();
  await video();
  imported().getByText('나눈 장면이 같은 지시를 함께 씁니다. 필요한 부분만 남기세요.');
  await openSecond(user);
  expect((await video()).value).toContain('파도를 따라간다\n산을 비춘다');
  imported().getByText('제작안 계획 10초 · 저장한 장면 6초');
  cleanup();
  window.history.replaceState(null, '', `/scene-videos?id=${CONTENT_ID}`);
  handoff(plain, [[], [0]]);
  openPlain();
  await waitFor(() => imported().getByText('이 장면은 연결된 제작안이 없습니다.'));
});

it('저장한 설명은 제작안으로 덮지 않고 제작안은 참고로만 보인다', async () => {
  const saved = [{ ...plain[0], videoPrompt: '저장한 장면' }, plain[1]];
  handoff(saved);
  openPlain({ [get(0)]: () => prompt(0, 0, { text: '서버가 만든 저장한 장면' }) }, saved);
  expect((await video()).value).toBe('서버가 만든 저장한 장면');
  expect(screen.queryByText(filled)).toBeNull();
  imported().getByText('파도를 따라간다');
});

it('도구나 길이 문제는 제작안으로 채워도 숨기지 않고 도구를 열지 않는다', async () => {
  handoff();
  openPlain({ [get(0)]: () => prompt(0, 0, { text: null, problem: '사용할 수 없는 도구입니다' }) });
  await screen.findByText('사용할 수 없는 도구입니다');
  expect(screen.queryByRole('link', { name: /직접 열기/ })).toBeNull();
});

it('대본이 바뀌었으면 내레이션이 같은 장면만 연결했다고 알린다', async () => {
  handoff();
  const { user } = openPlain({}, [plain[0], { ...plain[1], narration: '새로 쓴 문장' }]);
  expect((await video()).value).toContain('파도를 따라간다');
  const notice = '제작안을 가져온 뒤 대본이 바뀌었습니다. 내레이션이 같은 장면만 연결했습니다.';
  imported().getByText(notice);
  await openSecond(user);
  imported().getByText(notice);
  imported().getByText('이 장면은 연결된 제작안이 없습니다.');
  expect((await video()).value).toBe('');
});

it('다른 콘텐츠나 다른 사용자의 제작안은 보이지 않는다', async () => {
  handoff(plain, [[0], [1]], 'fd1f5283-3011-4587-9603-0ee5715d20a8');
  handoff(plain, [[0], [1]], CONTENT_ID, 'user-2');
  openPlain();
  expect((await video()).value).toBe('');
  screen.getByText(missing);
  expect(screen.queryByRole('region', { name: '가져온 제작안' })).toBeNull();
});

const voice = () => screen.findByLabelText<HTMLInputElement>('실제 음성 길이(초)');

it('실제 음성을 장면별로 보관해 합계를 계획과 비교하고 비우면 지운다', async () => {
  const { user } = openGuide();
  fireEvent.change(await voice(), { target: { value: '4.8' } });
  expect(nav().getByText(/^실제 음성/).textContent)
    .toBe('실제 음성 1/2개 입력 · 합계 4.8초입력한 장면의 계획 4.5초보다 0.3초 깁니다.');
  await openSecond(user);
  expect((await voice()).value).toBe('');
  fireEvent.change(await voice(), { target: { value: '5.7' } });
  expect(nav().getByText(/^실제 음성/).textContent).toBe('실제 음성 2/2개 입력 · 합계 10.5초전체 계획 10.5초와 같습니다.');
  cleanup();
  openGuide();
  const requests = vi.spyOn(globalThis, 'fetch');
  expect((await voice()).value).toBe('5.7');
  fireEvent.change(await voice(), { target: { value: '56' } });
  nav().getByText(/실제 음성 합계가 0\.8초 넘습니다/);
  fireEvent.change(await voice(), { target: { value: '' } });
  nav().getByText(/실제 음성 1\/2개/);
  expect(nav().queryByText(/넘습니다/)).toBeNull();
  expect(requests.mock.calls.filter(([, init]) => (init?.method ?? 'GET') !== 'GET')).toEqual([]);
});

it('다른 대본 버전, 콘텐츠나 사용자가 잰 음성 길이는 쓰지 않는다', async () => {
  const saved = (revisionId: string) => JSON.stringify({ revisionId, lengths: { [scenes[0].sceneId]: 9000 } });
  writeDraft('user-1', voiceKey(CONTENT_ID), saved('old'));
  writeDraft('user-1', voiceKey('fd1f5283-3011-4587-9603-0ee5715d20a8'), saved(script.revisionId));
  writeDraft('user-2', voiceKey(CONTENT_ID), saved(script.revisionId));
  openGuide();
  expect((await voice()).value).toBe('');
  expect(nav().queryByText(/실제 음성/)).toBeNull();
});

it('이 장면의 도구를 바꿔도 잰 음성 길이가 남는다', async () => {
  const { user, routes } = openGuide({ [put(0)]: () => prompt(0, 1) });
  fireEvent.change(await voice(), { target: { value: '4.8' } });
  await user.selectOptions(await picker(), 'GOOGLE_FLOW');
  routes[get(0)] = () => prompt(0, 1);
  await user.click(screen.getByRole('button', { name: '이 장면에 적용' }));
  await screen.findByText(/현재 도구 · Google Flow/);
  expect((await voice()).value).toBe('4.8');
});

it('대본이 바뀌어도 제목 후보를 한 번씩 보이고 대본 제목을 표시하며 복사한다', async () => {
  const titles = `제목 후보:\n- 바다의 비밀\n- ${script.title}\n- 바다의 비밀\n`;
  handoff(plain, [[0], [1]], CONTENT_ID, 'user-1', titles + plan);
  const { user } = openPlain({}, [plain[0], { ...plain[1], narration: '새로 쓴 문장' }]);
  const list = within(await screen.findByRole('region', { name: '게시 준비 · 제목 후보' }));
  list.getByText('게시할 제목은 게시 단계에서 다시 정하세요. 복사해도 대본과 게시 정보는 바뀌지 않습니다.');
  const items = list.getAllByRole('listitem');
  expect(items).toHaveLength(2);
  expect(within(items[0]).queryByText('대본 제목')).toBeNull();
  within(items[1]).getByText('대본 제목');
  await user.click(list.getByRole('button', { name: '제목 복사 · 바다의 비밀' }));
  expect(await navigator.clipboard.readText()).toBe('바다의 비밀');
});

it('제목 후보가 없으면 게시 준비 영역을 보이지 않는다', async () => {
  handoff();
  openPlain();
  await video();
  expect(screen.queryByText('게시 준비 · 제목 후보')).toBeNull();
});

const unlink = `DELETE ${path(0)}/video`;
const OTHER_ID = '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f71';
const remakeButton = () => screen.findByRole('button', { name: '이 장면 다시 만들기' });
const returned = '장면 1의 영상 연결을 풀어 남은 장면에 넣었습니다. 프롬프트를 고쳐 다시 만들고 파일을 올리세요.';
async function remake(onUnlink: (routes: Parameters<typeof stubApi>[0]) => Response | Promise<Response>, accept = true) {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(accept);
  const app: ReturnType<typeof openGuide> = openGuide({ [links]: () => progress([ASSET_ID, null]), [unlink]: () => onUnlink(app.routes) });
  await app.user.click(await remakeButton());
  return { ...app, confirm };
}

it('다시 만들기를 확인하면 본 버전으로 한 번만 풀고 남은 장면과 파일 고르기에 반영한다', async () => {
  let answer: (response: Response) => void = () => {};
  const { callsTo, confirm, routes, user } = await remake(() => new Promise(resolve => { answer = resolve; }));
  expect(confirm.mock.calls[0][0]).toMatch(/연결이 풀리고.*채널에 남습니다.*기존 렌더와 최종 영상 승인은 무효/);
  expect((await screen.findByRole('button', { name: '연결 푸는 중…' })).hasAttribute('disabled')).toBe(true);
  expect(screen.getByRole('button', { name: '최신 상태 불러오기' }).hasAttribute('disabled')).toBe(true);
  answer(progress([null, null], 2, '"4"', [true, false]));
  expect((await screen.findByText(returned)).getAttribute('role')).toBe('status');
  const headers = new Headers(callsTo(unlink)[0].init.headers);
  expect([headers.get('If-Match'), headers.get('X-CSRF-Token')]).toEqual(['"3"', 'csrf-1']);
  expect(callsTo(unlink)).toHaveLength(1);
  expect(callsTo(links)).toHaveLength(1);
  expect(nav().getByRole('status').textContent).toBe('남은 장면 2개');
  expect(sceneButton(1).textContent).toContain('다시 만들기');
  expect(sceneButton(2).textContent).toContain('만들 차례');
  expect(within(screen.getByRole('region', { name: '영상 파일 고르기' })).getByText('남은 장면 2개')).toBeTruthy();
  expect(screen.queryByRole('button', { name: '이 장면 다시 만들기' })).toBeNull();
  expect(document.activeElement).toBe(screen.getByRole('heading', { name: /^장면 1/ }));
  await openSecond(user);
  expect(screen.queryByText(returned)).toBeNull();
  await user.click(sceneButton(1));
  routes[links] = () => progress([OTHER_ID, null], 1, '"5"', [false, false]);
  window.dispatchEvent(new Event('focus'));
  await screen.findByLabelText(preview);
  expect(nav().queryByText(/다시 만들 장면/)).toBeNull();
  expect(sceneButton(1).textContent).toContain('가져옴');
  expect(screen.queryByText(returned)).toBeNull();
});

it('다시 만들기 확인을 취소하면 아무것도 보내지 않는다', async () => {
  const { callsTo } = await remake(() => progress([null, null]), false);
  expect(callsTo(unlink)).toHaveLength(0);
  expect(screen.getByLabelText(preview)).toBeTruthy();
});

it('보내는 동안 시작한 조회가 늦게 와도 푼 상태를 덮지 않는다', async () => {
  let answer: (response: Response) => void = () => {};
  let late: (response: Response) => void = () => {};
  const { routes, callsTo } = await remake(() => new Promise(resolve => { answer = resolve; }));
  routes[links] = () => new Promise(resolve => { late = resolve; });
  window.dispatchEvent(new Event('focus'));
  await waitFor(() => expect(callsTo(links)).toHaveLength(2));
  answer(progress([null, null], 2, '"4"'));
  await screen.findByText(returned);
  late(progress([ASSET_ID, null]));
  await new Promise(resolve => setTimeout(resolve, 20));
  expect(nav().getByRole('status').textContent).toBe('남은 장면 2개');
});

it('다른 곳에서 바꾼 영상은 버전 충돌 뒤 풀지 않고, 다시 누르면 새 버전으로 보낸다', async () => {
  const { routes, callsTo, user } = await remake(routes => {
    routes[links] = () => progress([OTHER_ID, null], 1, '"4"');
    return failure(409, 'VERSION_CONFLICT');
  });
  await screen.findByText(/장면 1 · .*새로 읽은 영상을 확인하고 다시 누르세요/);
  expect(screen.getByLabelText(preview).getAttribute('src')).toContain(OTHER_ID);
  expect(sceneButton(1).textContent).toContain('가져옴');
  expect(callsTo(unlink)).toHaveLength(1);
  routes[unlink] = () => progress([null, null], 2, '"5"');
  await waitFor(async () => expect((await remakeButton()).hasAttribute('disabled')).toBe(false));
  await user.click(await remakeButton());
  await screen.findByText(returned);
  expect(new Headers(callsTo(unlink)[1].init.headers).get('If-Match')).toBe('"4"');
});

it.each([
  ['업로드 단계', 409, 'CONTENT_STATE_CONFLICT', /지금 콘텐츠 상태에서는 영상을 바꿀 수 없습니다/, 2],
  ['권한 없음', 403, 'CHANNEL_ACCESS_DENIED', /채널 편집 권한을 확인하세요/, 1],
] as const)('다시 만들기가 %s(으)로 거절되면 연결을 보존하고 다시 보내지 않는다', async (_, status, code, text, reads) => {
  const { callsTo } = await remake(() => failure(status, code));
  expect((await screen.findByRole('alert')).textContent).toMatch(text);
  expect(screen.getByLabelText(preview)).toBeTruthy();
  expect(callsTo(links)).toHaveLength(reads);
  expect(callsTo(unlink)).toHaveLength(1);
});

it.each([
  ['비어 있으면 완료로 본다', null, returned],
  ['남아 있으면 다시 확인하게 한다', ASSET_ID, /처리 결과를 확인하지 못했습니다/],
] as const)('응답을 잃은 뒤 읽은 장면이 %s', async (_, id, text) => {
  const { callsTo } = await remake(routes => {
    routes[links] = () => progress([id, null], id ? 1 : 2, '"4"');
    return networkError();
  });
  await screen.findByText(text);
  expect(callsTo(links)).toHaveLength(2);
  expect(callsTo(unlink)).toHaveLength(1);
});

it('다른 곳에서 먼저 푼 장면은 버전 충돌 뒤에도 완료로 본다', async () => {
  const { callsTo } = await remake(routes => {
    routes[links] = () => progress([null, null], 2, '"4"');
    return failure(409, 'VERSION_CONFLICT');
  });
  await screen.findByText(returned);
  expect(callsTo(unlink)).toHaveLength(1);
});

it('대본이 바뀌어 장면이 없으면 대본도 다시 읽고 최신 대본을 확인하게 한다', async () => {
  const { callsTo } = await remake(routes => {
    routes[links] = () => failure(404, 'RESOURCE_NOT_FOUND');
    return failure(404, 'RESOURCE_NOT_FOUND');
  });
  expect((await screen.findByRole('alert')).textContent).toMatch(/장면을 찾을 수 없습니다. 최신 대본을 확인하세요/);
  await waitFor(() => expect(callsTo(view)).toHaveLength(2));
});

it('응답과 재조회를 모두 잃으면 확인하게 하고, 빈 장면을 읽은 뒤에는 안내를 지운다', async () => {
  const { routes, user } = await remake(routes => {
    routes[links] = () => failure(404, 'RESOURCE_NOT_FOUND');
    return networkError();
  });
  await screen.findByText(/현재 연결 상태를 읽지 못했습니다/);
  routes[links] = () => progress([null, null], 2, '"4"');
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await waitFor(() => expect(sceneButton(1).textContent).toContain('만들 차례'));
  expect(screen.queryByText(/현재 연결 상태를 읽지 못했습니다/)).toBeNull();
});

it('세션 토큰이 바뀌어 거절되면 새 토큰을 읽고 다시 누를 때만 보낸다', async () => {
  const { routes, callsTo, user } = await remake(routes => {
    routes['GET /api/v1/auth/session'] = () => reply(200, { ...session(), csrfToken: 'csrf-2' });
    return failure(403, 'CSRF_TOKEN_INVALID');
  });
  await screen.findByText(/로그인 정보가 바뀌었습니다. 다시 누르세요/);
  expect(callsTo(unlink)).toHaveLength(1);
  routes[unlink] = () => progress([null, null], 2, '"4"');
  await user.click(await remakeButton());
  await screen.findByText(returned);
  expect(new Headers(callsTo(unlink)[1].init.headers).get('X-CSRF-Token')).toBe('csrf-2');
});

it('성공 응답에 영상이 남아 있으면 완료로 알리지 않는다', async () => {
  const { callsTo } = await remake(() => progress([ASSET_ID, null], 1, '"4"'));
  await screen.findByText(/처리 결과를 확인하지 못했습니다/);
  expect(screen.queryByText(returned)).toBeNull();
  expect(callsTo(unlink)).toHaveLength(1);
});

it('빈 장면이거나 연결 조회가 실패하면 다시 만들기를 보이지 않는다', async () => {
  const { routes, user } = openGuide({ [links]: () => progress([ASSET_ID, null]) });
  await remakeButton();
  await openSecond(user);
  expect(screen.queryByRole('button', { name: '이 장면 다시 만들기' })).toBeNull();
  await user.click(sceneButton(1));
  routes[links] = () => failure(404, 'RESOURCE_NOT_FOUND');
  window.dispatchEvent(new Event('focus'));
  await waitFor(() => expect(sceneButton(1).textContent).toContain('확인 불가'));
  expect(screen.queryByRole('button', { name: '이 장면 다시 만들기' })).toBeNull();
});

const edit = `PATCH /api/v1/contents/${CONTENT_ID}`;
const spokenPlan = [
  '공통 지침:', '1080×1920 · 30fps', '남색과 금빛을 쓴다', 'SCENE 01 | 00:00~00:08', '내레이션: 하나', '영상: 파도를 따라간다',
  'SCENE 02 | 00:08~00:10', '내레이션: 둘', '영상: 산을 2× 확대한다',
].join('\n');
const NEXT_ID = 'c14b3f76-1f46-4caf-8f9c-39e0f34bd4f2';
type EditBody = ReturnType<typeof scriptOf>;
/** 목소리를 넣을 장면에 설명이 없고 제작안이 이어진 대본. save 가 받은 장면이 새 대본이 된다. */
function openSpoken(save: (saved: () => Response) => Response | Promise<Response>, routes: Parameters<typeof stubApi>[0] = {}) {
  handoff(plain, [[0], [1]], CONTENT_ID, 'user-1', spokenPlan);
  const unspoken = { text: null, problem: missing, audio: true };
  const app: ReturnType<typeof openGuide> = openPlain({
    [get(0)]: () => prompt(0, 0, unspoken), [get(1)]: () => prompt(1, 0, unspoken),
    [links]: () => progress([null, null], 2, `"${withScript('한글').version}"`),
    [edit]: init => save(() => {
      const body = JSON.parse(String(init.body)) as EditBody;
      const next = { ...script, revisionId: NEXT_ID, revisionNo: 4, ...body,
        scenes: body.scenes.map((scene, i) => ({ ...plain[i], ...scene, imagePrompt: null, videoPrompt: scene.videoPrompt ?? null })) };
      const now = { ...withScript('한글'), version: 9 };
      now.currentRevision = { ...now.currentRevision!, revisionId: NEXT_ID, revisionNo: 4 };
      Object.assign(app.routes, {
        [view]: () => reply(200, now),
        [`${view}/revisions/4`]: () => reply(200, next),
        [links.replace(script.revisionId, NEXT_ID)]: () => failure(404, 'RESOURCE_NOT_FOUND'),
        ...Object.fromEntries([0, 1].map(i => [get(i).replace(script.revisionId, NEXT_ID), () => next.scenes[i].videoPrompt
          ? prompt(i, 0, { audio: true, text: `Voice-over ${next.scenes[i].videoPrompt}` }) : prompt(i, 0, unspoken)])),
      });
      return reply(200, now);
    }),
    ...routes,
  });
  return app;
}
const describePanel = async () => within(await screen.findByRole('region', { name: '제작안 지시를 장면 설명으로 저장' }));
const description = (seq: number) => screen.getByRole<HTMLTextAreaElement>('textbox', { name: `장면 ${seq} 설명` });
const saveDescriptions = () => screen.getByRole<HTMLButtonElement>('button', { name: /^장면 설명 \d개 저장$/ });
async function reviewDescriptions(user: ReturnType<typeof openGuide>['user']) {
  await user.click((await describePanel()).getByRole('button', { name: '장면 설명 2개 검토하기' }));
}
const storedAs = /장면 \d개의 설명을 새 대본 버전으로 저장했습니다/;

it('목소리를 넣을 장면은 제작안 지시를 검토해 설명으로 저장하고 목소리가 든 프롬프트로 이어진다', async () => {
  const { callsTo, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  const panel = await describePanel();
  expect(description(1).value).toBe('남색과 금빛을 쓴다. 파도를 따라간다.');
  panel.getByText('1080×1920 · 30fps');
  expect(document.getElementById(description(2).getAttribute('aria-describedby')!)!.textContent).toMatch(/쓸 수 없는 글자가 있습니다: ×/);
  expect(saveDescriptions().disabled).toBe(true);
  panel.getByText(/이미 승인했다면 다시 승인해야/);
  fireEvent.change(description(2), { target: { value: '산을 두 배로\n확대한다' } });
  expect(saveDescriptions().disabled).toBe(false);
  await user.click(saveDescriptions());
  const notice = await screen.findByText(storedAs);
  expect(document.activeElement).toBe(notice);
  const [{ init }] = callsTo(edit);
  expect(new Headers(init.headers).get('If-Match')).toBe(`"${withScript('한글').version}"`);
  const sent = JSON.parse(String(init.body)) as EditBody;
  expect(sent.scenes.map(scene => scene.videoPrompt)).toEqual(['남색과 금빛을 쓴다. 파도를 따라간다.', '산을 두 배로 확대한다']);
  expect(sent.scenes.map(({ narration, caption, durationMs }) => [narration, caption, durationMs]))
    .toEqual(plain.map(({ narration, caption, durationMs }) => [narration, caption, durationMs]));
  expect((await video()).value).toContain('Voice-over 남색과 금빛을 쓴다. 파도를 따라간다.');
  expect(screen.queryByRole('region', { name: '제작안 지시를 장면 설명으로 저장' })).toBeNull();
  imported().getByText('파도를 따라간다');
  expect(imported().queryByText(/대본이 바뀌었습니다/)).toBeNull();
  expect(callsTo(edit)).toHaveLength(1);
});

it('비운 장면은 빼고 저장하고 남은 장면은 다시 검토하게 한다', async () => {
  const { callsTo, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: ' ' } });
  await user.click(saveDescriptions());
  await screen.findByText(storedAs);
  const sent = JSON.parse(String(callsTo(edit)[0].init.body)) as EditBody;
  expect(sent.scenes[1].videoPrompt).toBeNull();
  (await describePanel()).getByRole('button', { name: '장면 설명 1개 검토하기' });
});

it.each([
  ['저장됐으면 완료로 본다', true, storedAs], ['저장되지 않았으면 확인하게 하고 입력을 지킨다', false, /저장 결과를 확인하지 못했습니다/],
] as const)('설명 저장의 응답을 잃은 뒤 읽은 대본에 %s', async (_, stored, text) => {
  const { callsTo, user } = openSpoken(saved => { if (stored) saved(); return networkError(); });
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  await user.click(saveDescriptions());
  await screen.findByText(text);
  if (!stored) expect(description(2).value).toBe('산을 비춘다');
  expect(callsTo(edit)).toHaveLength(1);
});

it('그 사이 대본이 바뀌었으면 보내지 않고 고친 설명을 남긴다', async () => {
  const { callsTo, routes, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  const other = { ...withScript('한글'), version: 9 };
  other.currentRevision = { ...other.currentRevision!, revisionId: NEXT_ID, revisionNo: 4 };
  routes[view] = () => reply(200, other);
  await user.click(saveDescriptions());
  expect((await screen.findByRole('alert')).textContent).toMatch(/먼저 바꿔 저장하지 않았습니다/);
  expect(description(2).value).toBe('산을 비춘다');
  expect(callsTo(edit)).toHaveLength(0);
});

it('저장하기 전 콘텐츠를 읽지 못하면 보내지 않았다고 알리고 다시 누를 수 있다', async () => {
  const { callsTo, routes, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  routes[view] = () => networkError();
  await user.click(saveDescriptions());
  expect((await screen.findByRole('alert')).textContent).toMatch(/저장하지 않았습니다. 다시 누르세요/);
  expect(callsTo(edit)).toHaveLength(0);
  routes[view] = () => reply(200, withScript('한글'));
  await user.click(saveDescriptions());
  await screen.findByText(storedAs);
});

it('연결한 영상이 있으면 풀린다고 확인받고 취소하면 저장하지 않는다', async () => {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
  const { callsTo, user } = openSpoken(saved => saved(), { [links]: () => progress([ASSET_ID, null], 1, `"${withScript('한글').version}"`) });
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  await screen.findByText(/연결한 영상 1개의 연결이 풀립니다\. 파일은/);
  await user.click(saveDescriptions());
  expect(confirm.mock.calls[0][0]).toMatch(/영상 1개의 연결이 풀립니다/);
  expect(callsTo(edit)).toHaveLength(0);
  confirm.mockReturnValue(true);
  await user.click(saveDescriptions());
  await screen.findByText(storedAs);
  confirm.mockRestore();
});

it('연결 상태를 모르면 연결이 풀릴 수 있다고 확인받는다', async () => {
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(false);
  const { callsTo, user } = openSpoken(saved => saved(), { [links]: () => failure(500, 'INTERNAL_ERROR') });
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  await waitFor(() => expect(saveDescriptions().disabled).toBe(false));
  await user.click(saveDescriptions());
  expect(confirm.mock.calls[0][0]).toMatch(/연결을 확인하지 못했습니다.*모두 풀립니다/);
  expect(callsTo(edit)).toHaveLength(0);
  confirm.mockRestore();
});

it('화면을 본 뒤 같은 대본에 연결이나 승인이 생겼으면 저장하지 않고, 다시 불러와도 고친 설명을 남긴다', async () => {
  const { callsTo, routes, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  routes[view] = () => reply(200, { ...withScript('한글'), version: 9 });
  routes[links] = () => progress([ASSET_ID, null], 1, '"9"');
  await user.click(saveDescriptions());
  expect((await screen.findByRole('alert')).textContent).toMatch(/먼저 바꿔 저장하지 않았습니다/);
  expect(callsTo(edit)).toHaveLength(0);
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await screen.findByText(/연결한 영상 1개의 연결이 풀립니다/);
  expect(description(2).value).toBe('산을 비춘다');
});

it('다른 앱에 다녀오는 사이 조회가 실패하거나 새 대본이 생겨도 고친 설명을 남긴다', async () => {
  const { routes, user } = openSpoken(saved => saved());
  await reviewDescriptions(user);
  fireEvent.change(description(1), { target: { value: '고친 바다' } });
  routes[view] = () => failure(503, 'INTERNAL_ERROR');
  window.dispatchEvent(new Event('focus'));
  const retry = await screen.findByRole('button', { name: '다시 불러오기' }, { timeout: 4000 });
  const now = { ...withScript('한글'), version: 9 };
  now.currentRevision = { ...now.currentRevision!, revisionId: NEXT_ID, revisionNo: 4 };
  const moved = [{ ...plain[1], seq: 1 }, { ...plain[0], seq: 2 }];
  Object.assign(routes, {
    [view]: () => reply(200, now),
    [`${view}/revisions/4`]: () => reply(200, { ...script, revisionId: NEXT_ID, revisionNo: 4, scenes: moved }),
    [links.replace(script.revisionId, NEXT_ID)]: () => failure(404, 'RESOURCE_NOT_FOUND'),
    ...Object.fromEntries([0, 1].map(i => [get(i).replace(script.revisionId, NEXT_ID),
      () => prompt(i, 0, { text: null, problem: missing, audio: true })])),
  });
  await user.click(retry);
  await screen.findByText(/· 대본 버전 4/);
  expect(description(2).value).toBe('고친 바다');
});

it('거절된 저장은 제작안 연결 기록을 되돌린다', async () => {
  const { callsTo, user } = openSpoken(() => failure(403, 'CHANNEL_ACCESS_DENIED'));
  await reviewDescriptions(user);
  const before = readDraft('user-1', handoffKey(CONTENT_ID)).text;
  fireEvent.change(description(2), { target: { value: '산을 비춘다' } });
  await user.click(saveDescriptions());
  expect((await screen.findByRole('alert')).textContent).toMatch(/편집 권한/);
  expect(callsTo(edit)).toHaveLength(1);
  expect(before).not.toBe('');
  expect(readDraft('user-1', handoffKey(CONTENT_ID)).text).toBe(before);
});

it('장면에서 고른 도구가 풀리는 것과 저장해도 프롬프트가 나오지 않을 장면을 미리 알린다', async () => {
  const picked = { sceneId: scenes[0].sceneId, tool: 'MUSE' as const, version: 1, settingsVersion: 3 };
  const { user } = openSpoken(saved => saved(), {
    [get(0)]: () => prompt(0, 1, { text: null, problem: missing, audio: true, selection: picked }),
    [`${view}/revisions/3`]: () => reply(200, { ...script, scenes: [{ ...plain[0], durationMs: 3000 }, plain[1]] }),
    [links]: () => failure(500, 'INTERNAL_ERROR'),
  });
  handoff([{ ...plain[0], durationMs: 3000 }, plain[1]], [[0], [0]], CONTENT_ID, 'user-1', spokenPlan);
  await reviewDescriptions(user);
  const panel = await describePanel();
  panel.getByText(/채널 기본값으로 돌아갑니다.*Muse를 다시 적용/);
  panel.getByText(/설명을 저장해도 이 장면의 프롬프트는 나오지 않습니다\. Muse 지원 길이/);
  expect(panel.getAllByText(/나눈 장면이 같은 지시를 함께 씁니다/)).toHaveLength(2);
});

it('대본을 저장할 수 없는 상태에서는 설명을 고치게 하지 않는다', async () => {
  openSpoken(saved => saved(), { [view]: () => reply(200, { ...withScript('한글'), state: 'PUBLISHED' }) });
  (await describePanel()).getByText(/현재 콘텐츠 상태에서는 대본을 저장할 수 없습니다/);
  expect(screen.queryByRole('textbox', { name: /장면 \d 설명/ })).toBeNull();
});

it('앱 음성을 쓰면 초안을 바로 채우므로 설명 저장을 권하지 않는다', async () => {
  handoff();
  openPlain();
  await screen.findByText(filled);
  expect(screen.queryByRole('region', { name: '제작안 지시를 장면 설명으로 저장' })).toBeNull();
});

const link = `PUT ${path(0)}/video`;
const review = () => screen.findByRole('group', { name: '목소리 확인' });
const voiceSelect = async () => within(await review()).getByLabelText<HTMLSelectElement>('영상의 목소리');
const saveVoice = async () => within(await review()).getByRole<HTMLButtonElement>('button', { name: '목소리 확인 저장' });
/** 장면 1에 영상이 있고 영상의 목소리를 쓰는 대본. */
function clipVoice(hasAudio: boolean, voiceChecked: boolean, id = ASSET_ID, etag = '"3"') {
  const response = reply(200, {
    revisionId: script.revisionId, remainingScenes: 1, voiceSource: 'SCENE_VIDEO',
    scenes: scenes.map(({ sceneId, seq, durationMs }, i) => ({
      sceneId, seq, durationMs, ready: !i,
      video: i ? null : {
        assetId: id, width: 1080, height: 1920, durationMs, tool: 'MUSE', visibleWatermark: false,
        hasAudio, voiceChecked, includeSourceAudio: hasAudio && voiceChecked,
      },
    })),
  });
  response.headers.set('ETag', etag);
  return response;
}

it('앱 음성을 쓰면 연결한 영상의 목소리를 묻지 않고 소리를 끈 채 보인다', async () => {
  openGuide({ [links]: () => progress([ASSET_ID, null]) });
  expect((await screen.findByLabelText<HTMLVideoElement>(preview)).muted).toBe(true);
  expect(screen.queryByRole('group', { name: '목소리 확인' })).toBeNull();
  expect(nav().queryByText(/목소리/)).toBeNull();
});

it('연결한 영상을 듣고 확인하면 연결 정보는 그대로 두고 확인만 저장한다', async () => {
  const { callsTo, user } = openGuide({
    [links]: () => clipVoice(false, false), [link]: () => clipVoice(true, true, ASSET_ID, '"4"'),
  });
  expect((await screen.findByLabelText<HTMLVideoElement>(preview)).muted).toBe(false);
  expect(nav().getByText(/목소리를 확인할 장면/).textContent).toBe('목소리를 확인할 장면 1개');
  expect(sceneButton(1).textContent).toContain('목소리 확인 전');
  expect((await review()).textContent).toMatch(/기존 렌더와 최종 영상 승인은 무효가 됩니다/);
  expect((await saveVoice()).disabled).toBe(true);
  await user.selectOptions(await voiceSelect(), 'checked');
  await user.click(await saveVoice());
  await screen.findByText(/장면 1 · 목소리를 확인했습니다/);
  const [{ init }] = callsTo(link);
  expect(new Headers(init.headers).get('If-Match')).toBe('"3"');
  expect(JSON.parse(String(init.body))).toEqual({
    assetId: ASSET_ID, tool: 'MUSE', visibleWatermark: false, width: 1080, height: 1920,
    durationMs: scenes[0].durationMs, hasAudio: true, voiceChecked: true,
  });
  expect(nav().queryByText(/목소리/)).toBeNull();
  expect((await saveVoice()).disabled).toBe(true);
  expect(document.activeElement).toBe(screen.getByRole('heading', { name: /^장면 1/ }));
});

it('확인하는 사이 영상이 바뀌면 고른 결과를 버리고 새 영상을 다시 듣게 한다', async () => {
  const { callsTo, routes, user } = openGuide({
    [links]: () => clipVoice(true, false),
    [link]: () => {
      routes[links] = () => clipVoice(true, false, OTHER_ID, '"4"');
      return failure(409, 'VERSION_CONFLICT');
    },
  });
  await user.selectOptions(await voiceSelect(), 'checked');
  await user.click(await saveVoice());
  expect((await screen.findByRole('alert')).textContent).toMatch(/새로 읽은 영상을 확인하고 다시 누르세요/);
  expect((await voiceSelect()).value).toBe('sound');
  expect((await saveVoice()).disabled).toBe(true);
  expect(callsTo(link)).toHaveLength(1);
});

it.each([
  ['저장됐으면 완료로 본다', true, /목소리를 확인했습니다/],
  ['저장되지 않았으면 다시 확인하게 한다', false, /처리 결과를 확인하지 못했습니다/],
] as const)('확인 응답을 잃은 뒤 읽은 상태에 %s', async (_, saved, text) => {
  const { callsTo, routes, user } = openGuide({
    [links]: () => clipVoice(true, false),
    [link]: () => { routes[links] = () => clipVoice(true, saved, ASSET_ID, saved ? '"4"' : '"3"'); return networkError(); },
  });
  await user.selectOptions(await voiceSelect(), 'checked');
  await user.click(await saveVoice());
  await screen.findByText(text);
  expect(callsTo(link)).toHaveLength(1);
});

it('재생하지 못한 영상은 들었다고 저장할 수 없고 다시 열면 저장할 수 있다', async () => {
  const { user } = openGuide({ [links]: () => clipVoice(true, false) });
  fireEvent.error(await screen.findByLabelText(preview));
  await user.selectOptions(await voiceSelect(), 'checked');
  expect((await saveVoice()).disabled).toBe(true);
  expect((await review()).textContent).toMatch(/영상을 재생할 수 없어/);
  await user.selectOptions(await voiceSelect(), 'none');
  expect((await saveVoice()).disabled).toBe(false);
  await user.selectOptions(await voiceSelect(), 'checked');
  await user.click(screen.getByRole('button', { name: '미리보기 다시 시도' }));
  expect((await saveVoice()).disabled).toBe(false);
});

it.each([
  ['다른 영상으로 바뀌면', () => clipVoice(false, false, OTHER_ID, '"5"')],
  ['앱 음성으로 바뀌면', () => progress([ASSET_ID, null], 1, '"4"')],
])('확인을 저장한 뒤 %s 완료 안내를 남기지 않는다', async (_, next) => {
  const { routes, user } = openGuide({
    [links]: () => clipVoice(true, false), [link]: () => clipVoice(true, true, ASSET_ID, '"4"'),
  });
  await user.selectOptions(await voiceSelect(), 'checked');
  await user.click(await saveVoice());
  await screen.findByText(/목소리를 확인했습니다/);
  routes[links] = next;
  await user.click(screen.getByRole('button', { name: '최신 상태 불러오기' }));
  await waitFor(() => expect(screen.queryByText(/목소리를 확인했습니다/)).toBeNull());
  expect(screen.getByLabelText(preview)).toBeTruthy();
});

it.each([
  ['none', false, /소리가 없는 영상입니다.*다시 만드세요/], ['sound', true, /소리가 있다고 저장했습니다/],
] as const)('확인을 거두고 %s(으)로 저장하면 확인할 장면으로 돌아온다', async (voice, hasAudio, text) => {
  const { callsTo, user } = openGuide({
    [links]: () => clipVoice(true, true), [link]: () => clipVoice(hasAudio, false, ASSET_ID, '"4"'),
  });
  await user.selectOptions(await voiceSelect(), voice);
  await user.click(await saveVoice());
  await screen.findByText(text);
  expect(JSON.parse(String(callsTo(link)[0].init.body))).toMatchObject({ hasAudio, voiceChecked: false });
  expect(sceneButton(1).textContent).toContain('목소리 확인 전');
});
