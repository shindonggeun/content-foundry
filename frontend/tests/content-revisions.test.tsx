import { fireEvent, screen, waitFor } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import { RevisionEditor } from '@/contents/revision-editor';
import { normalized, scriptOf, validation } from '@/contents/revisions';
import { CONTENT_ID, revision, withScript } from './content-helpers';
import { failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({
  usePathname: () => '/contents/edit',
  useSearchParams: () => new URLSearchParams({ id: CONTENT_ID }),
}));
afterEach(() => vi.restoreAllMocks());

const path = `/api/v1/contents/${CONTENT_ID}`;
const get = `GET ${path}`;
const patch = `PATCH ${path}`;
const saved = withScript('주제', { version: 11, state: 'APPROVED' });
const save = () => screen.getByRole('button', { name: '새 버전으로 저장' });
const change = (element: HTMLElement, value: string) => fireEvent.change(element, { target: { value } });

async function open(routes: Parameters<typeof stubApi>[0] = {}) {
  const api = stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [get]: () => reply(200, saved),
    [`${get}/revisions/3`]: () => reply(200, revision()),
    ...routes,
  });
  renderApp(<RevisionEditor />);
  const title = await screen.findByLabelText<HTMLInputElement>('대본 제목');
  return { api, title };
}

it('승인 영향을 알리고 전체 장면을 콘텐츠 버전으로 한 번만 보낸다', async () => {
  const { api, title } = await open({ [patch]: () => reply(200, { ...saved, version: 12 }) });
  screen.getByText(/대본과 장면을 다시 승인/);
  screen.getByText(/최종 승인을 다시|최종 승인을 받아야/);
  expect(save().hasAttribute('disabled')).toBe(true);
  change(title, '한글'.normalize('NFD'));
  fireEvent.click(screen.getAllByRole('button', { name: '아래로' })[0]);
  const form = save().closest('form')!;
  fireEvent.submit(form);
  fireEvent.submit(form);
  await screen.findByText(/저장했습니다/);
  const calls = api.callsTo(patch);
  expect(calls).toHaveLength(1);
  const { headers, body } = calls[0].init;
  expect(headers).toEqual({ 'Content-Type': 'application/json', 'If-Match': '"11"', 'X-CSRF-Token': 'csrf-1' });
  expect(JSON.parse(String(body))).toEqual({ title: '한글', scenes: scriptOf(revision()).scenes.reverse() });
});

it('저장한 답을 잃었으면 다시 읽고 같은 내용도 자동으로 재제출하지 않는다', async () => {
  const { api, title } = await open({ [patch]: networkError });
  change(title, '수정');
  api.routes[get] = () => reply(200, { ...saved, version: 12, currentRevision: { ...saved.currentRevision, revisionNo: 4 } });
  api.routes[`${get}/revisions/4`] = () => reply(200, { ...revision(), revisionNo: 4, title: '수정' });
  fireEvent.click(save());
  await screen.findByText('제목과 장면이 같습니다.');
  expect(title.value).toBe('수정');
  expect(save().hasAttribute('disabled')).toBe(true);
  expect(api.callsTo(patch)).toHaveLength(1);
});

it('다른 기기에서 승인만 해도 기준을 바꾸지 않고 저장과 이탈을 막는다', async () => {
  const { api, title } = await open({ [patch]: () => failure(409, 'VERSION_CONFLICT') });
  api.routes[get] = () => reply(200, { ...saved, state: 'PUBLISHED', version: 12 });
  change(title, '내 글');
  fireEvent.click(save());
  await screen.findByText(/서버 12/);
  expect(title.value).toBe('내 글');
  expect(save().hasAttribute('disabled')).toBe(true);
  const unload = new Event('beforeunload', { cancelable: true });
  window.dispatchEvent(unload);
  expect(unload.defaultPrevented).toBe(true);
});

it('이력 다음 쪽의 버전을 읽되 확인을 취소하면 초안은 그대로다', async () => {
  const { title, api } = await open({
    [`${get}/history`]: () => reply(200, { items: [], nextCursor: 'a+b' }),
    [`${get}/history?cursor=a%2Bb`]: () => reply(200, {
      items: [{ type: 'CONTENT_REVISION_CREATED', eventId: 'a', revisionNo: 1, occurredAt: saved.createdAt }], nextCursor: null,
    }),
    [`${get}/revisions/1`]: () => reply(200, { ...revision(), title: '옛 제목', revisionNo: 1 }),
  });
  change(title, '보존할 내용');
  fireEvent.click(screen.getByText('버전 이력'));
  fireEvent.click(await screen.findByText('이력 더 보기'));
  fireEvent.click(await screen.findByText('버전 1 비교'));
  const copy = await screen.findByText('버전 1에서 새 버전 만들기');
  vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true);
  fireEvent.click(copy);
  expect(title.value).toBe('보존할 내용');
  fireEvent.click(copy);
  expect(title.value).toBe('옛 제목');
  expect(api.callsTo(patch)).toHaveLength(0);
});

it('권한을 잃으면 서버의 글을 가린다', async () => {
  const { title } = await open({ [patch]: () => failure(404, 'RESOURCE_NOT_FOUND') });
  change(title, '수정');
  fireEvent.click(save());
  await waitFor(() => expect(screen.queryByLabelText('대본 제목')).toBeNull());
});

it('공개된 콘텐츠는 이력만 읽는다', async () => {
  stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    [get]: () => reply(200, { ...saved, state: 'PUBLISHED' }),
    [`${get}/revisions/3`]: () => reply(200, revision()),
    [`${get}/history`]: () => reply(200, {
      items: [['SCRIPT_REAPPROVED', 3], ['FINAL_VIDEO_APPROVED', null], ['FINAL_VIDEO_REJECTED', null]]
        .map(([type, revisionNo]) => ({ type, eventId: type, revisionNo, occurredAt: saved.createdAt })),
      nextCursor: null,
    }),
  });
  renderApp(<RevisionEditor />);
  await screen.findByText(/현재 상태에서는/);
  await screen.findByText('버전 3 · 대본 재승인');
  screen.getByText('완성본 승인');
  screen.getByText('완성본 반려');
  expect(screen.queryByText('새 버전으로 저장')).toBeNull();
});

it('공백, 제어 문자, 길이 범위와 선택 입력을 검사한다', () => {
  const draft = scriptOf(revision());
  draft.scenes[0] = { durationMs: 0, narration: ' ', caption: '가'.repeat(501), imagePrompt: '', videoPrompt: 'a\u202eb' };
  const body = normalized(draft);
  expect(body.scenes[0].imagePrompt).toBeNull();
  expect(validation(body)).toHaveLength(4);
});

it('이전 버전 접근이 거부되면 현재 대본과 편집기도 닫는다', async () => {
  await open({
    [`${get}/history`]: () => reply(200, {
      items: [{ type: 'CONTENT_REVISION_CREATED', eventId: 'a', revisionNo: 1, occurredAt: saved.createdAt }], nextCursor: null,
    }),
    [`${get}/revisions/1`]: () => failure(404, 'RESOURCE_NOT_FOUND'),
  });
  fireEvent.click(screen.getByText('버전 이력'));
  fireEvent.click(await screen.findByText('버전 1 비교'));
  await screen.findByText('콘텐츠를 볼 수 없습니다.');
  expect(screen.queryByLabelText('대본 제목')).toBeNull();
  expect(screen.queryByText('새 버전으로 저장')).toBeNull();
});
