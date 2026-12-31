import { act, cleanup, fireEvent, screen, waitFor, within } from '@testing-library/react';
import { afterEach, expect, it, vi } from 'vitest';
import ScriptsPage from '@/app/scripts/page';
import { forgetDrafts, readDraft, writeDraft } from '@/conversations/drafts';
import { handoffKey, outlineForRevision, readHandoffs } from '@/prompts/outline-handoff';
import { keepSourceNewlines, mergeScenes, preparePaste, seedPaste, splitScene } from '@/prompts/paste-script-draft';
import { CONTENT_ID, content, revision, withScript } from './content-helpers';
import { CHANNEL_ID, channel, failure, networkError, renderApp, reply, session, stubApi } from './helpers';

vi.mock('next/navigation', () => ({ usePathname: () => '/scripts' }));
afterEach(() => {
  forgetDrafts();
  vi.restoreAllMocks();
});

const otherId = 'fd1f5283-3011-4587-9603-0ee5715d20a8';
const base = content('내 소재', { version: 11 });
const other = content('다른 소재', { contentId: otherId });
const path = '/api/v1/contents/' + CONTENT_ID;
const patch = 'PATCH ' + path;
const get = 'GET ' + path;
const save = () => screen.getByRole<HTMLButtonElement>('button', { name: '새 버전으로 저장' });
const source = () => screen.getByRole<HTMLTextAreaElement>('textbox', { name: '대본 원문' });
const change = (element: HTMLElement, value: string) => fireEvent.change(element, { target: { value } });

function fakeApi(routes: Parameters<typeof stubApi>[0] = {}) {
  return stubApi({
    'GET /api/v1/auth/session': () => reply(200, session()),
    'GET /api/v1/channels': () => reply(200, { items: [{ ...channel('테스트'), channelId: CHANNEL_ID }], nextCursor: null }),
    ['GET /api/v1/channels/' + CHANNEL_ID + '/contents']: () => reply(200, { items: [base, other], nextCursor: null }),
    [get]: () => reply(200, base),
    ['GET /api/v1/contents/' + otherId]: () => reply(200, other),
    ...routes,
  });
}

async function openContent(id = CONTENT_ID) {
  const channelSelect = await screen.findByRole('combobox', { name: /^채널$/ });
  await screen.findByRole('option', { name: '테스트' });
  if (!(channelSelect as HTMLSelectElement).value) change(channelSelect, CHANNEL_ID);
  await screen.findByRole('option', { name: '다른 소재' });
  change(screen.getByRole('combobox', { name: /^소재$/ }), id);
  fireEvent.click(await screen.findByRole('button', { name: /^대본 붙여넣기$/ }));
}

const group = (n: number) => within(screen.getByRole('group', { name: '장면 ' + n }));
const field = (n: number, name: string) => group(n).getByLabelText<HTMLInputElement>(name);
const lengthLabel = '장면 길이(초)';
const fold = (n: number, name: RegExp) => group(n).getByText(name).closest('details')!;
const details = /^자막·길이 조정/;
const prompts = /^이미지·영상 프롬프트/;
/** 접힌 칸은 사용자처럼 제목을 눌러 연다. */
function unfold(n: number, name = details) {
  const target = fold(n, name);
  expect(target.open).toBe(false);
  fireEvent.click(target.querySelector('summary')!);
  expect(target.open).toBe(true);
}

function seed(text = '첫 문장\n두 번째 문장') {
  change(source(), text);
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
}

it('일반 대본의 원문과 편집을 새로고침 및 다른 소재 사이에서 유지한다', async () => {
  const api = fakeApi();
  const original = '  첫 줄\r\n둘째 줄\r\n  ';
  renderApp(<ScriptsPage />);
  expect(screen.queryByRole('button', { name: '대본 붙여넣기' })).toBeNull();
  await openContent();
  fireEvent.paste(source(), { clipboardData: { getData: () => original } });
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  change(screen.getByLabelText('대본 제목'), '내가 다듬은 제목');

  const stored = localStorage.getItem('content-foundry.draft.user-1.script-paste-source-' + CONTENT_ID);
  expect(JSON.parse(stored!).text).toBe(original);
  await openContent(otherId);
  expect(source().value).toBe('');
  seed('다른 글');
  await openContent();
  expect(source().value).toBe('  첫 줄\n둘째 줄\n  ');
  expect(screen.getByLabelText<HTMLInputElement>('대본 제목').value).toBe('내가 다듬은 제목');

  cleanup();
  renderApp(<ScriptsPage />);
  expect((await screen.findByLabelText<HTMLTextAreaElement>('대본 원문')).value).toBe('  첫 줄\n둘째 줄\n  ');
  expect(screen.getByLabelText<HTMLInputElement>('대본 제목').value).toBe('내가 다듬은 제목');
  expect(api.callsTo('POST /api/v1/channels/' + CHANNEL_ID + '/conversations')).toHaveLength(0);
  expect(api.callsTo('GET /api/v1/provider-connections/chatgpt')).toHaveLength(0);
  expect(api.callsTo(patch)).toHaveLength(0);
});

it('JSON 없이 장면을 나누고 수정한 대본만 If-Match로 저장한다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed('첫 장면둘째 장면');
  const first = screen.getByRole('group', { name: '장면 1' });
  within(first).getByLabelText<HTMLTextAreaElement>('내레이션').setSelectionRange(4, 4);
  fireEvent.click(within(first).getByRole('button', { name: '장면 나누기' }));
  const second = screen.getByRole('group', { name: '장면 2' });
  unfold(2);
  change(within(second).getByLabelText('자막'), '둘째 자막');
  change(screen.getByLabelText('대본 제목'), '한글'.normalize('NFD'));
  fireEvent.submit(save().closest('form')!);
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  const receipt = localStorage.getItem('content-foundry.draft.user-1.script-paste-receipt-' + CONTENT_ID);
  expect(JSON.parse(JSON.parse(receipt!).text)).toMatchObject({ kind: 'saved', fingerprint: expect.stringMatching(/^[a-f0-9]{64}$/) });
  expect(receipt).not.toContain('둘째 자막');

  const calls = api.callsTo(patch);
  expect(calls).toHaveLength(1);
  expect(calls[0].init.headers).toEqual({ 'Content-Type': 'application/json', 'X-CSRF-Token': 'csrf-1', 'If-Match': '"11"' });
  expect(JSON.parse(String(calls[0].init.body))).toEqual({
    title: '한글',
    scenes: [
      { durationMs: 1000, narration: '첫 장면', caption: '첫 장면', imagePrompt: null, videoPrompt: null },
      { durationMs: 1000, narration: '둘째 장면', caption: '둘째 자막', imagePrompt: null, videoPrompt: null },
    ],
  });
  expect(source().value).toBe('첫 장면둘째 장면');
});

it('필수 값이 비어 있으면 원문과 편집값을 두고 입력을 안내한다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed();
  change(screen.getByLabelText('대본 제목'), '');
  change(screen.getByLabelText('내레이션'), '편집 중인 내레이션');
  fireEvent.click(save());
  expect(await screen.findByText('대본 제목을(를) 입력하세요.')).toBeTruthy();
  expect(source().value).toBe('첫 문장\n두 번째 문장');
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe('편집 중인 내레이션');
  expect(api.callsTo(patch)).toHaveLength(0);
});

it('충돌 후에도 원문과 입력을 유지하고 최신 대본을 명시적으로 채택한 뒤에만 저장한다', async () => {
  const api = fakeApi({ [patch]: () => failure(409, 'VERSION_CONFLICT') });
  renderApp(<ScriptsPage />);
  await openContent();
  seed();
  change(screen.getByLabelText('대본 제목'), '내 편집');
  api.routes[get] = () => reply(200, withScript('내 소재', { version: 12 }));
  api.routes[get + '/revisions/3'] = () => reply(200, revision());
  fireEvent.click(save());
  fireEvent.click(await screen.findByRole('button', { name: '최신 대본 확인' }));
  const adopt = await screen.findByRole('button', { name: '최신 버전을 기준으로 편집 계속' });

  expect(screen.getByLabelText<HTMLInputElement>('대본 제목').value).toBe('내 편집');
  expect(source().value).toBe('첫 문장\n두 번째 문장');
  expect(save().disabled).toBe(true);
  expect(api.callsTo(patch)).toHaveLength(1);

  fireEvent.click(adopt);
  await waitFor(() => expect(save().disabled).toBe(false));
  api.routes[patch] = () => reply(200, withScript('내 소재', { version: 13 }));
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(new Headers(api.callsTo(patch)[1].init.headers).get('If-Match')).toBe('"12"');
});

it('저장하지 않았다는 상태 충돌은 최신 버전 검토 없이 같은 기준으로 명시적으로 재시도한다', async () => {
  const api = fakeApi({ [patch]: () => failure(409, 'CONTENT_STATE_CONFLICT') });
  renderApp(<ScriptsPage />);
  await openContent();
  seed();
  fireEvent.click(save());
  const alert = (await screen.findByText('CONTENT_STATE_CONFLICT 설명')).closest('[role=alert]')!;
  const next = screen.getByText(/원문과 편집한 내용은 그대로 있습니다. 콘텐츠 화면에서 현재 상태를 확인하세요/);
  expect(next.compareDocumentPosition(alert) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
  expect(screen.queryByRole('button', { name: '최신 대본 확인' })).toBeNull();
  expect(save().disabled).toBe(false);
  api.routes[patch] = () => reply(200, withScript('내 소재', { version: 12 }));
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(new Headers(api.callsTo(patch)[1].init.headers).get('If-Match')).toBe('"11"');
});

it('응답을 받지 못했다는 상태를 다시 열어도 PATCH를 재전송하지 않는다', async () => {
  const api = fakeApi({ [patch]: networkError });
  renderApp(<ScriptsPage />);
  await openContent();
  seed('보낸 대본');
  fireEvent.click(save());
  await screen.findByText(/저장 결과를 확인하지 못했습니다/);
  expect(screen.queryByText(/다시 저장하세요/)).toBeNull();
  cleanup();
  renderApp(<ScriptsPage />);
  await screen.findByText(/저장 결과를 확인하지 못했습니다/);
  expect(save().disabled).toBe(true);
  expect(source().value).toBe('보낸 대본');
  expect(api.callsTo(patch)).toHaveLength(1);
});

it.each(['## 장면 2', '장면 2', '  ### 장면 02  ', '장면2'])('번호 표제 %s는 장면을 나누고 두 필드에서 빠진다', heading => {
  const original = '# 밤하늘 관측\n\n## 장면 1\n달을 바라봅니다.\n\n' + heading + '\n별빛이 비칩니다.';
  const draft = seedPaste(original, '소재');
  expect(draft.title).toBe('밤하늘 관측');
  expect(draft.scenes).toMatchObject([
    { narration: '달을 바라봅니다.', caption: '달을 바라봅니다.' },
    { narration: '별빛이 비칩니다.', caption: '별빛이 비칩니다.' },
  ]);
});

it('원문의 줄바꿈과 도입부, 설명 표제, 본문 안의 빈 줄과 들여쓰기를 보존한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  const original = '# 제목\r\n도입부\r\n장면 1\r\n  첫 줄\r\n\r\n둘째 줄\r\n## 장면 2 · 소개\r\n마지막';
  fireEvent.paste(source(), { clipboardData: { getData: () => original } });
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  const stored = localStorage.getItem('content-foundry.draft.user-1.script-paste-source-' + CONTENT_ID);
  expect(JSON.parse(stored!).text).toBe(original);
  expect(source().value).toBe(original.replaceAll('\r\n', '\n'));
  for (const label of ['내레이션', '자막']) {
    expect(screen.getAllByLabelText<HTMLTextAreaElement>(label).map(field => field.value)).toEqual([
      '도입부\n  첫 줄\n\n둘째 줄', '## 장면 2 · 소개\n마지막',
    ]);
  }
});

it('구조화 대본의 명시적인 내레이션과 자막 속 번호 줄은 지우지 않는다', () => {
  const scene = { durationMs: 5000, narration: '장면 1\n첫 내용', caption: '## 장면 2\n다른 자막' };
  const json = JSON.stringify({ title: '구조화 제목', scenes: [scene] });
  for (const source of [json, ['~~~json', json, '~~~'].join('\n')]) {
    expect(seedPaste(source, '소재')).toMatchObject({ title: '구조화 제목', scenes: [scene] });
  }
});

it('명시적인 Markdown 제목과 장면 경계만 활용하고 다른 글을 남긴다', () => {
  const markdown = '# 편집 제목\r\n도입 문장\r\n## 장면 1 · 소개\r\n첫 내용\r\n장면 2: 마무리\r\n둘째 내용';
  const draft = seedPaste(markdown, '소재 제목');
  expect(draft.title).toBe('편집 제목');
  expect(draft.scenes.map(scene => scene.narration)).toEqual([
    '도입 문장\n## 장면 1 · 소개\n첫 내용', '장면 2: 마무리\n둘째 내용',
  ]);
  const ambiguous = '장면 1\n장면 2\n본문';
  expect(seedPaste(ambiguous, '제목').scenes.map(scene => scene.narration)).toEqual([ambiguous]);
  expect(keepSourceNewlines('첫 줄\r\n둘째 줄', '첫 줄\n바꾼 줄')).toBe('첫 줄\r\n바꾼 줄');
});

it('독립된 JSON만 구조화하고 JSON을 인용한 산문은 편집에 모두 남긴다', () => {
  const json = '{"title":"제목","scenes":[{"durationMs":5000,"narration":"내레이션","caption":"자막"}]}';
  const embedded = '앞 설명\n' + json + '\n뒤 설명';
  expect(seedPaste(embedded, '소재 제목').scenes.map(scene => scene.narration)).toEqual([embedded]);
  const fenced = ['```json', json, '```'].join('\n');
  expect(seedPaste(fenced, '소재 제목').title).toBe('제목');
  const quoted = ['앞 설명', fenced, '뒤 설명'].join('\n');
  expect(preparePaste(quoted, '소재 제목').problem).toMatch(/JSON만 남기면/);
  expect(preparePaste('일반 글', '소재 제목').problem).toBeUndefined();
  expect(seedPaste(quoted, '소재 제목').scenes.map(scene => scene.narration)).toEqual([quoted]);
});

it('장면 나누기와 합치기에서 글, 두 프롬프트와 전체 시간을 보존한다', () => {
  const edit = seedPaste('{"title":"제목","scenes":[{"durationMs":5001,"narration":"첫 글둘째 글","caption":"자막","imagePrompt":"그림","videoPrompt":"영상"}]}', '소재');
  const split = splitScene(edit.scenes[0], 3)!;
  expect(split[0]).toMatchObject({ narration: '첫 글', caption: '자막', imagePrompt: '그림', videoPrompt: '영상' });
  expect(split[1].narration).toBe('둘째 글');
  expect(mergeScenes(split[0], { ...split[1], imagePrompt: '새 그림', videoPrompt: '새 영상' })).toEqual({
    durationMs: 5001, narration: '첫 글\n둘째 글', caption: '자막', imagePrompt: '그림\n새 그림', videoPrompt: '영상\n새 영상',
  });
});

it('GPS 장면을 나누고 합친 뒤 새로고침해도 구분, 작성한 필드, 실행 취소와 다시 실행이 남는다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  const original = '# GPS\n**[도입]**\n시작.\n**[설명]**\n위성 신호를 분석한다.\n**[마무리]**\n끝.';
  seed(original);
  const click = (name: string) => fireEvent.click(screen.getByRole('button', { name }));
  expect(group(2).getByText('설명')).toBeTruthy();
  unfold(2);
  unfold(2, prompts);
  change(field(2, '자막'), '직접 쓴 자막');
  change(field(2, '이미지 프롬프트'), '위성 사진');
  change(field(2, '영상 프롬프트'), '시계 확대');
  change(field(2, lengthLabel), '5.101');
  field(2, '내레이션').setSelectionRange(3, 3);
  fireEvent.click(group(2).getByRole('button', { name: '장면 나누기' }));
  expect(field(2, '내레이션').value + field(3, '내레이션').value).toBe('위성 신호를 분석한다.');
  unfold(3);
  unfold(3, prompts);
  change(field(3, '자막'), '추가 자막');
  change(field(3, '이미지 프롬프트'), '지도');
  fireEvent.click(group(2).getByRole('button', { name: '다음 장면과 합치기' }));
  cleanup();
  renderApp(<ScriptsPage />);
  await screen.findByLabelText('대본 원문');
  expect(source().value).toBe(original);
  expect(field(2, '내레이션').value).toBe('위성 신호를 분석한다.');
  expect(field(2, '자막').value).toBe('직접 쓴 자막\n추가 자막');
  expect(field(2, '이미지 프롬프트').value).toBe('위성 사진\n지도');
  expect(field(2, '영상 프롬프트').value).toBe('시계 확대');
  expect(field(2, lengthLabel).value).toBe('5.101');
  click('장면 편집 실행 취소');
  expect(field(3, '자막').value).toBe('추가 자막');
  expect(group(4).getByText('마무리')).toBeTruthy();
  click('다시 실행');
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  const sent = JSON.parse(String(api.callsTo(patch)[0].init.body));
  expect(sent.scenes[1]).toEqual({
    durationMs: 5101, narration: '위성 신호를 분석한다.', caption: '직접 쓴 자막\n추가 자막',
    imagePrompt: '위성 사진\n지도', videoPrompt: '시계 확대',
  });
});

it('긴 설명은 제안 버튼을 눌러야 나뉘고 실행 취소하면 원래 한 장면으로 돌아간다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  const text = '위성과 수신기의 거리를 구합니다. '.repeat(8);
  seed(text);
  expect(screen.getAllByLabelText('내레이션')).toHaveLength(1);
  fireEvent.click(screen.getByRole('button', { name: '문단·문장 경계에서 나누기' }));
  const fields = screen.getAllByLabelText<HTMLTextAreaElement>('내레이션');
  expect(fields).toHaveLength(2);
  expect(fields.map(f => f.value).join('')).toBe(text);
  fireEvent.click(screen.getByRole('button', { name: '장면 편집 실행 취소' }));
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe(text);
});

it('나눈 뒤 내레이션을 고치면 자막 초안도 따라가고 연속 병합에서 표제를 중복 없이 유지한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('[도입]\n가나다라\n[설명]\n마바사');
  field(1, '내레이션').setSelectionRange(2, 2);
  fireEvent.click(screen.getAllByRole('button', { name: '장면 나누기' })[0]);
  change(field(1, '내레이션'), '수정');
  for (const i of [1, 0]) fireEvent.click(screen.getAllByRole('button', { name: '다음 장면과 합치기' })[i]);
  expect(screen.getByText('도입 · 설명')).toBeTruthy();
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe('수정다라\n마바사');
  expect(screen.getByLabelText<HTMLTextAreaElement>('자막').value).toBe('수정다라\n마바사');
  // 합친 뒤에도 자막은 아직 초안이다.
  change(field(1, '내레이션'), '다시 수정');
  expect(field(1, '자막').value).toBe('다시 수정');
});

it('구조화 답변은 나누고 내레이션을 고친 뒤 합쳐도 답변에 적힌 자막을 바꾸지 않는다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed(JSON.stringify({ title: '제목', scenes: [{ durationMs: 5000, narration: '가나다라', caption: '가나다라' }] }));
  field(1, '내레이션').setSelectionRange(2, 2);
  fireEvent.click(group(1).getByRole('button', { name: '장면 나누기' }));
  expect([field(1, lengthLabel).value, field(2, lengthLabel).value]).toEqual(['2.5', '2.5']);
  change(field(1, '내레이션'), '수정');
  expect(field(1, '자막').value).toBe('가나');
  fireEvent.click(group(1).getByRole('button', { name: '다음 장면과 합치기' }));
  expect(field(1, '내레이션').value).toBe('수정다라');
  expect(field(1, '자막').value).toBe('가나다라');
  change(field(1, '내레이션'), '다시 수정');
  expect(field(1, '자막').value).toBe('가나다라');
  expect(field(1, lengthLabel).value).toBe('5');
});

it('구조화 답변을 검토하며 편집한 필드만 바꾸고 붙여넣은 원문은 보존한다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  const first = {
    durationMs: 4250, narration: '첫 줄\n  둘째 줄', caption: '별자리',
    imagePrompt: '밤하늘 구도', videoPrompt: '왼쪽으로 이동',
  };
  const second = { durationMs: 3100, narration: '달빛이 보입니다.', caption: '달빛' };
  const script = { title: '하늘 관측', scenes: [{ ...first, extra: '보내지 않는 필드' }, second] };
  const original = ['```json', JSON.stringify(script, null, 2), '```'].join('\r\n');
  fireEvent.paste(source(), { clipboardData: { getData: () => original } });
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  const review = within(screen.getByRole('region', { name: '답변 검토' }));
  expect(review.getAllByRole('article')).toHaveLength(2);
  const scene = within(review.getByRole('group', { name: '장면 1' }));
  expect(scene.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe(first.narration);
  expect(fold(1, prompts).textContent).toContain('작성됨');
  expect(fold(2, prompts).textContent).not.toContain('작성됨');
  unfold(1);
  unfold(1, prompts);
  expect(scene.getByLabelText<HTMLTextAreaElement>('이미지 프롬프트').value).toBe(first.imagePrompt);
  expect(scene.getByLabelText<HTMLTextAreaElement>('영상 프롬프트').value).toBe(first.videoPrompt);
  expect(scene.getByLabelText<HTMLInputElement>(lengthLabel).value).toBe('4.25');
  change(scene.getByLabelText('자막'), '수정한 자막');
  expect(review.getAllByRole('article')[0].textContent).toContain('수정한 자막');
  expect(api.callsTo(patch)).toHaveLength(0);
  fireEvent.click(review.getByRole('button', { name: '답변을 초안으로 저장' }));
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(api.callsTo(patch)).toHaveLength(1);
  expect(JSON.parse(String(api.callsTo(patch)[0].init.body))).toEqual({
    title: script.title,
    scenes: [{ ...first, caption: '수정한 자막' }, { ...second, imagePrompt: null, videoPrompt: null }],
  });
  const stored = localStorage.getItem('content-foundry.draft.user-1.script-paste-source-' + CONTENT_ID);
  expect(JSON.parse(stored!).text).toBe(original);
});

it.each(['  {"title":"덜 쓴 답변",\r\n  ', '{"title":"제목","scenes":[{"durationMs":0}]}'])(
  '형식을 읽지 못하면 원문을 유지한 채 직접 편집한다 · %s', async original => {
    const api = fakeApi();
    renderApp(<ScriptsPage />);
    await openContent();
    fireEvent.paste(source(), { clipboardData: { getData: () => original } });
    fireEvent.click(screen.getByRole('button', { name: '붙여넣은 글을 편집해서 저장' }));
    expect(screen.queryByRole('region', { name: '답변 검토' })).toBeNull();
    const narration = screen.getByLabelText<HTMLTextAreaElement>('내레이션');
    expect(narration.value).toBe(original.replaceAll('\r\n', '\n'));
    expect(field(1, lengthLabel).value).toBe('5');
    change(narration, '고친 대본');
    expect(source().value).toBe(original.replaceAll('\r\n', '\n'));
    const stored = localStorage.getItem('content-foundry.draft.user-1.script-paste-source-' + CONTENT_ID);
    expect(JSON.parse(stored!).text).toBe(original);
    expect(api.callsTo(patch)).toHaveLength(0);
  },
);

it('제작안 미리보기는 장면마다 제목, 계획 시간과 읽을 문장을 순서대로 보이고 연출은 접어 둔다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), [
    '### SCENE 01 | 00:00~00:08 | 첫 질문', '나레이션: 하나.\n  이어 읽기.', '영상: 바다', '강조 자막: 내 위치는?',
    '### SCENE 02 | 00:08~00:13 | 신호 비교', '내레이션: 둘째 문장', '효과음 및 전환: 알림음',
    '### SCENE 03 | 00:13~00:16', '영상: 달',
  ].join('\n'));
  const preview = within(screen.getByRole('region', { name: '제작안 미리보기' }));
  const next = preview.getByRole('button', { name: '다음 · 장면 검토하기' });
  const items = preview.getAllByRole('heading', { name: /^장면 0/ }).map(heading => heading.closest('li')!);
  expect(items.map(item => [...item.children].filter(child => child.tagName !== 'DETAILS').map(child => child.textContent))).toEqual([
    ['장면 01 · 첫 질문', '00:00~00:08 · 계획 8초 · 추정 낭독 2.2초', '하나.\n  이어 읽기.'],
    ['장면 02 · 신호 비교', '00:08~00:13 · 계획 5초 · 추정 낭독 0.8초', '둘째 문장'],
    ['장면 03', '00:13~00:16 · 계획 3초 · 추정 낭독 확인 필요', '내레이션이 없습니다.'],
  ]);
  for (const item of items) {
    expect(next.compareDocumentPosition(item) & Node.DOCUMENT_POSITION_FOLLOWING).toBeTruthy();
    expect(item.querySelector('details')?.open).toBe(false);
  }
  expect(preview.getByText('전체 계획 시간').nextElementSibling?.textContent).toBe('16초');
  expect(preview.getByText('입력된 문장 낭독 추정').nextElementSibling?.textContent).toBe('3초');
  preview.getByText('장면 03 · 내레이션');
  expect(api.callsTo(patch)).toHaveLength(0);
});

it('제작안의 빠진 두 필드만 채워 원문 복원 후 저장해도 정상 장면과 제작 정보는 섞이지 않는다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  const original = [
    '## 제목 후보', '- 잃지 않을 제목', '## 공통 지침', '9:16 · 30fps',
    '### SCENE 04 | 00:00~00:08', '나레이션: 첫 문장.', '영상: 지구',
    '### **SCENE 07 | 관측**', '내레이션:', '영상: 달', '강조 자막: 대체 금지', '효과음: 바람',
    '### SCENE 12 | 00:13~00:19', '나레이션: 마지막 문장.', '  덧붙임.  ', '',
  ].join('\r\n');
  fireEvent.paste(source(), { clipboardData: { getData: () => original } });
  const preview = within(screen.getByRole('region', { name: '제작안 미리보기' }));
  preview.getByText('장면 07 · 시간 구간, 내레이션');
  preview.getByText('14초');
  fireEvent.click(preview.getByRole('button', { name: '다음 · 장면 검토하기' }));
  const field = (name: string) => within(screen.getByRole('group', { name: '장면 2' }))
    .getByLabelText<HTMLInputElement>(name);
  await waitFor(() => expect(document.activeElement).toBe(field('내레이션')));
  expect(fold(2, details).open).toBe(true);
  expect(fold(1, details).open).toBe(false);
  expect(field(lengthLabel).value).toBe('');
  expect(field('내레이션').value).toBe('');
  expect(field('자막').value).toBe('');
  fireEvent.click(save());
  expect(api.callsTo(patch)).toHaveLength(0);
  change(field('내레이션'), '보완한');
  change(field('내레이션'), '보완한 문장.');
  expect(field('자막').value).toBe('보완한 문장.');
  change(source(), '나중에 쓴 원문');
  cleanup();
  renderApp(<ScriptsPage />);
  const restore = await screen.findByRole('button', { name: '가져온 제작안 원문 복원' });
  const confirm = vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true);
  fireEvent.click(restore);
  expect(source().value).toBe('나중에 쓴 원문');
  fireEvent.click(restore);
  expect(source().value).toBe(original.replaceAll('\r\n', '\n'));
  const stored = localStorage.getItem('content-foundry.draft.user-1.script-paste-source-' + CONTENT_ID);
  expect(JSON.parse(stored!).text).toBe(original);
  fireEvent.click(screen.getByRole('button', { name: '편집 중인 장면으로 이동' }));
  expect(confirm).toHaveBeenCalledTimes(2);
  expect(document.activeElement).toBe(field(lengthLabel));
  expect(field('내레이션').value).toBe('보완한 문장.');
  change(field(lengthLabel), '5');
  expect(screen.queryByText(/보완 필요/)).toBeNull();
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(api.callsTo(patch)).toHaveLength(1);
  const { init } = api.callsTo(patch)[0];
  expect(new Headers(init.headers).get('If-Match')).toBe('"11"');
  expect(JSON.parse(String(init.body))).toEqual({
    title: '내 소재',
    scenes: ['첫 문장.', '보완한 문장.', '마지막 문장.\n  덧붙임.  '].map((narration, i) => ({
      durationMs: [8000, 5000, 6000][i], narration, caption: narration, imagePrompt: null, videoPrompt: null,
    })),
  });
});

it('다른 장면의 시간과 내레이션을 따로 보완해도 직접 고친 자막을 유지한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), 'SCENE 01\n나레이션: 시간만 누락\nSCENE 02 | 00:04~00:10\n영상: 문장만 누락');
  screen.getByText('장면 01 · 시간 구간');
  screen.getByText('장면 02 · 내레이션');
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  const first = within(screen.getByRole('group', { name: '장면 1' }));
  const second = within(screen.getByRole('group', { name: '장면 2' }));
  change(first.getByLabelText(lengthLabel), '4');
  change(second.getByLabelText('내레이션'), '둘째 문장');
  change(second.getByLabelText('자막'), '별도 자막');
  change(second.getByLabelText('내레이션'), '다시 고친 둘째 문장');
  expect(first.getByLabelText<HTMLTextAreaElement>('자막').value).toBe('시간만 누락');
  expect(second.getByLabelText<HTMLTextAreaElement>('자막').value).toBe('별도 자막');
  expect(second.getByLabelText<HTMLInputElement>(lengthLabel).value).toBe('6');
  await openContent(otherId);
  expect(screen.queryByText('가져온 제작안 원문 복원')).toBeNull();
  expect(source().value).toBe('');
});

it('앞 장면을 삭제해도 다음 장면의 누락된 내레이션을 채우면 자막을 함께 만든다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), 'SCENE 01 | 00:00~00:04\n내레이션: 첫 장면\nSCENE 02 | 00:04~00:09\n영상: 바다');
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  fireEvent.click(screen.getAllByRole('button', { name: '장면 삭제' })[0]);
  change(screen.getByLabelText('내레이션'), '파도 소리');
  expect(screen.getByLabelText<HTMLTextAreaElement>('자막').value).toBe('파도 소리');
  expect(screen.getByLabelText<HTMLInputElement>(lengthLabel).value).toBe('5');
});

const titleInput = () => screen.getByRole<HTMLInputElement>('textbox', { name: '대본 제목' });
const titleKey = 'content-foundry.draft.user-1.script-paste-title-' + CONTENT_ID;
const next = () => fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
async function reload() {
  cleanup();
  renderApp(<ScriptsPage />);
  await screen.findByLabelText('대본 원문');
}

it.each([
  ['제목: 별 이야기\n본문', '별 이야기'],
  ['# 달 이야기\n본문', '달 이야기'],
  ['{"title":"JSON 제목","scenes":[{"durationMs":5000,"narration":"글","caption":"글"}]}', 'JSON 제목'],
  ['## 소제목\n본문', '내 소재'],
  ['첫 문장입니다.\n둘째 문장', '내 소재'],
  ['본문 첫 줄\n# 뒤에 나온 제목', '내 소재'],
])('첫 화면 제목은 원문의 명시적인 제목만 가져온다 · %s', async (text, expected) => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  expect(titleInput().value).toBe('내 소재');
  change(source(), text);
  expect(titleInput().value).toBe(expected);
  expect(localStorage.getItem(titleKey)).toBeNull();
  next();
  expect(titleInput().value).toBe(expected);
});

it('첫 화면에서 고친 제목은 원문 변경, 소재 전환, 새로고침 뒤에도 남아 편집 초안의 제목이 된다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), '# 찾은 제목\n본문');
  change(titleInput(), '고친 제목');
  change(source(), '# 바꾼 원문 제목\n다른 본문');
  expect(titleInput().value).toBe('고친 제목');
  await openContent(otherId);
  expect(titleInput().value).toBe('다른 소재');
  await openContent();
  expect(titleInput().value).toBe('고친 제목');
  await reload();
  expect(titleInput().value).toBe('고친 제목');
  next();
  expect(titleInput().value).toBe('고친 제목');
  await waitFor(() => expect(document.activeElement).toBe(titleInput()));
  expect(localStorage.getItem(titleKey)).toBeNull();

  // 편집을 시작한 뒤 원문으로 다시 만들면 그 원문의 제목을 쓴다.
  vi.spyOn(window, 'confirm').mockReturnValueOnce(false).mockReturnValueOnce(true);
  next();
  expect(titleInput().value).toBe('고친 제목');
  next();
  expect(titleInput().value).toBe('바꾼 원문 제목');
});

it('첫 화면에서 비운 제목은 새로고침 뒤에도 찾은 제목으로 되돌아가지 않는다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), '# 찾은 제목\n본문');
  change(titleInput(), '');
  expect(titleInput().value).toBe('');
  await reload();
  expect(titleInput().value).toBe('');
  next();
  expect(titleInput().value).toBe('');
  fireEvent.click(save());
  await screen.findByText('대본 제목을(를) 입력하세요.');
  expect(api.callsTo(patch)).toHaveLength(0);
});

it('형식이 깨진 제목 초안은 무시하고 찾은 제목을 보인다', async () => {
  localStorage.setItem(titleKey, JSON.stringify({ text: '{깨진 값', sent: null }));
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), '# 찾은 제목\n본문');
  expect(titleInput().value).toBe('찾은 제목');
});

it('제작안의 제목 후보는 고를 때만 편집 전후의 제목에 적용하고 저장하면 잠근다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), [
    '## 제목 후보', '- 첫 후보', '- 둘째 후보', '- 첫 후보',
    '### SCENE 01 | 00:00~00:05', '내레이션: 첫 문장.',
  ].join('\n'));
  const candidates = (name: string) => screen.getAllByRole<HTMLButtonElement>('button', { name: '제목으로 사용 · ' + name });
  const pressed = (name: string) => candidates(name).map(item => item.getAttribute('aria-pressed'));
  expect(titleInput().value).toBe('내 소재');
  expect(pressed('첫 후보')).toEqual(['false', 'false']);
  fireEvent.click(candidates('첫 후보')[1]);
  expect(titleInput().value).toBe('첫 후보');
  expect(pressed('첫 후보')).toEqual(['true', 'true']);
  expect(pressed('둘째 후보')).toEqual(['false']);
  await reload();
  expect(titleInput().value).toBe('첫 후보');
  next();
  expect(titleInput().value).toBe('첫 후보');

  change(titleInput(), '');
  fireEvent.click(save());
  await screen.findByText('대본 제목을(를) 입력하세요.');
  fireEvent.click(candidates('둘째 후보')[0]);
  expect(screen.queryByText('대본 제목을(를) 입력하세요.')).toBeNull();
  expect(titleInput().value).toBe('둘째 후보');
  expect(screen.getByLabelText<HTMLTextAreaElement>('내레이션').value).toBe('첫 문장.');
  // 원문을 고쳐 장면을 다시 만들어도 고른 후보는 남고, 직접 쓴 제목은 확인을 거쳐 초기화한다.
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  change(source(), source().value + '\n');
  next();
  expect(titleInput().value).toBe('둘째 후보');
  change(titleInput(), '직접 쓴 제목');
  change(source(), source().value + '\n');
  next();
  expect(titleInput().value).toBe('내 소재');
  fireEvent.click(candidates('둘째 후보')[0]);
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(JSON.parse(String(api.callsTo(patch)[0].init.body)).title).toBe('둘째 후보');
  expect(candidates('첫 후보').every(item => item.disabled)).toBe(true);
});

it('저장 결과를 확인해야 하는 동안에는 제목 후보를 적용하지 않는다', async () => {
  fakeApi({ [patch]: networkError });
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), '제목 후보: 새 제목\nSCENE 01 | 00:00~00:05\n내레이션: 문장');
  next();
  fireEvent.click(save());
  await screen.findByText(/저장 결과를 확인하지 못했습니다/);
  expect(screen.getByRole<HTMLButtonElement>('button', { name: '제목으로 사용 · 새 제목' }).disabled).toBe(true);
  expect(titleInput().value).toBe('내 소재');
});

it('일반 글은 예상 낭독 시간을 장면 길이로 제안하고 상세와 프롬프트를 접어 둔 채 저장한다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed('달을 바라봅니다.');
  group(1).getByText('예상 낭독 1.9초 · 장면 길이 1.9초');
  expect([fold(1, details).open, fold(1, prompts).open]).toEqual([false, false]);
  expect(group(1).queryByRole('button', { name: /에 맞추기$/ })).toBeNull();
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(JSON.parse(String(api.callsTo(patch)[0].init.body)).scenes).toEqual([
    { durationMs: 1900, narration: '달을 바라봅니다.', caption: '달을 바라봅니다.', imagePrompt: null, videoPrompt: null },
  ]);
});

it('장면 길이를 초로 쓰는 동안 글자를 지우지 않고 바깥에서 바뀐 길이를 따라간다', async () => {
  const api = fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('달을 바라봅니다.');
  unfold(1);
  const invalid = () => field(1, lengthLabel).getAttribute('aria-invalid');
  for (const [text, shown] of [['4', '4초'], ['4.', '4초'], ['4.2', '4.2초'], ['4.257', '4.257초'], ['0', '확인 필요'], ['0.0', '확인 필요'], ['0.05', '0.05초']]) {
    change(field(1, lengthLabel), text);
    expect(field(1, lengthLabel).value).toBe(text);
    group(1).getByText('예상 낭독 1.9초 · 장면 길이 ' + shown);
    expect(invalid()).toBe(String(shown === '확인 필요'));
  }
  for (const text of ['', '.', '1.2345', '4초', '-3', '1e3', '9'.repeat(400)]) {
    change(field(1, lengthLabel), text);
    expect(field(1, lengthLabel).value).toBe(text);
    group(1).getByText(/장면 길이 확인 필요$/);
    expect(invalid()).toBe('true');
  }
  fireEvent.click(save());
  await screen.findByText('장면 1의 길이는 0.001~60초(1~60,000밀리초) 사이로 입력하세요.');
  change(field(1, lengthLabel), '60.001');
  expect(invalid()).toBe('true');
  fireEvent.click(save());
  await screen.findByText('장면 1의 길이는 0.001~60초(1~60,000밀리초) 사이로 입력하세요.');
  expect(api.callsTo(patch)).toHaveLength(0);

  fireEvent.click(group(1).getByRole('button', { name: '제안 길이 1.9초에 맞추기' }));
  expect(document.activeElement).toBe(field(1, lengthLabel));
  expect(field(1, lengthLabel).value).toBe('1.9');
  expect(group(1).queryByRole('button', { name: /에 맞추기$/ })).toBeNull();
  const undo = () => fireEvent.click(screen.getByRole('button', { name: '장면 편집 실행 취소' }));
  undo();
  expect(field(1, lengthLabel).value).toBe('60.001');
  undo();
  expect(field(1, lengthLabel).value).toBe('1.9');

  // 사용자가 고친 길이는 내레이션을 바꿔도 그대로이고, 나누면 합을 지킨다.
  change(field(1, lengthLabel), '8.001');
  change(field(1, '내레이션'), '달과 별을 바라봅니다.');
  expect(field(1, lengthLabel).value).toBe('8.001');
  field(1, '내레이션').setSelectionRange(5, 5);
  fireEvent.click(group(1).getByRole('button', { name: '장면 나누기' }));
  expect([field(1, lengthLabel).value, field(2, lengthLabel).value]).toEqual(['4', '4.001']);
});

it('접힌 칸에 문제가 생기면 열고 고치는 동안에도 닫지 않는다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('가'.repeat(500));
  expect(fold(1, details).open).toBe(false);
  // 내레이션은 1,000자까지지만 따라간 자막은 500자까지다.
  change(field(1, '내레이션'), '가'.repeat(501));
  expect(fold(1, details).open).toBe(true);
  expect(fold(1, prompts).open).toBe(false);
  fireEvent.click(group(1).getByText(details));
  expect(fold(1, details).open).toBe(true);
  change(field(1, '자막'), '짧은 자막');
  expect(fold(1, details).open).toBe(true);
  fireEvent.click(group(1).getByText(details));
  expect(fold(1, details).open).toBe(false);

  unfold(1, prompts);
  change(field(1, '이미지 프롬프트'), '가'.repeat(2001));
  fireEvent.click(group(1).getByText(prompts));
  expect(fold(1, prompts).open).toBe(true);
});

it('보완할 길이만 남은 제작안은 접힌 칸을 열어 그 입력으로 초점을 옮긴다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), 'SCENE 01 | 00:00~00:04\n내레이션: 첫 장면\nSCENE 02\n내레이션: 둘째 장면');
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  await waitFor(() => expect(document.activeElement).toBe(field(2, lengthLabel)));
  expect(fold(2, details).open).toBe(true);
  expect(fold(1, details).open).toBe(false);
  group(2).getByText('보완 필요 · 장면 길이(초)');
});

it('자막 초안은 내레이션을 따라가고 직접 고친 자막은 나누기, 합치기, 실행 취소, 새로고침 뒤에도 보존한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('[도입]\n첫 문장\n[설명]\n둘째 문장');
  const captions = () => screen.getAllByLabelText<HTMLTextAreaElement>('자막').map(item => item.value);
  change(field(1, '내레이션'), '고친 첫 문장');
  await reload();
  change(field(1, '내레이션'), '또 고친 문장');
  expect(captions()).toEqual(['또 고친 문장', '둘째 문장']);

  change(field(1, '자막'), '별도 자막');
  change(field(1, '내레이션'), '별도 자막');
  change(field(1, '내레이션'), '앞쪽뒤쪽');
  expect(captions()).toEqual(['별도 자막', '둘째 문장']);
  field(1, '내레이션').setSelectionRange(2, 2);
  fireEvent.click(group(1).getByRole('button', { name: '장면 나누기' }));
  // 뒤 장면의 자막은 내레이션으로 채운 초안이라 따라간다.
  change(field(1, '내레이션'), '앞');
  change(field(2, '내레이션'), '뒤');
  expect(captions()).toEqual(['별도 자막', '뒤', '둘째 문장']);
  fireEvent.click(group(2).getByRole('button', { name: '다음 장면과 합치기' }));
  change(field(2, '내레이션'), '합친 뒤 고침');
  expect(captions()).toEqual(['별도 자막', '합친 뒤 고침']);
  fireEvent.click(group(1).getByRole('button', { name: '다음 장면과 합치기' }));
  const merged = captions();
  expect(merged).toEqual(['별도 자막\n합친 뒤 고침']);
  await reload();
  change(field(1, '내레이션'), '마지막');
  expect(captions()).toEqual(merged);
  for (let i = 0; i < 2; i++) fireEvent.click(screen.getByRole('button', { name: '장면 편집 실행 취소' }));
  change(field(1, '내레이션'), '취소 뒤');
  change(field(2, '내레이션'), '취소 뒤 둘째');
  expect(captions()).toEqual(['별도 자막', '취소 뒤 둘째']);

  fireEvent.click(screen.getByRole('button', { name: '장면 추가' }));
  change(field(3, '내레이션'), '추가 문장');
  expect(captions()[2]).toBe('추가 문장');
});

it.each([[1, 1], [2, 1]])('따로 쓴 자막의 장면을 두 번 나눈 뒤 장면 %i, %i 순서로 합쳐도 초안을 덧붙이지 않는다', async (...order) => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('가나다라마바');
  change(field(1, '자막'), '별도 자막');
  for (const n of [1, 2]) {
    field(n, '내레이션').setSelectionRange(2, 2);
    fireEvent.click(group(n).getByRole('button', { name: '장면 나누기' }));
  }
  expect(field(3, '자막').value).toBe('마바');
  for (const n of order) fireEvent.click(group(n).getByRole('button', { name: '다음 장면과 합치기' }));
  expect(field(1, '내레이션').value).toBe('가나다라마바');
  expect(field(1, '자막').value).toBe('별도 자막');
});

it('앞 조각의 자막만 고친 뒤 합치면 뒤 조각의 자막도 남는다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('가나다라');
  field(1, '내레이션').setSelectionRange(2, 2);
  fireEvent.click(group(1).getByRole('button', { name: '장면 나누기' }));
  change(field(1, '자막'), '가나!');
  fireEvent.click(group(1).getByRole('button', { name: '다음 장면과 합치기' }));
  expect(field(1, '자막').value).toBe('가나!\n다라');
});

it('잘못 적은 길이는 그 장면을 삭제한 뒤 다음 장면에 남지 않는다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  seed('[도입]\n첫 문장\n[설명]\n둘째 문장');
  change(field(1, lengthLabel), '1.2345');
  change(field(2, lengthLabel), '');
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  fireEvent.click(group(1).getByRole('button', { name: '장면 삭제' }));
  expect(field(1, '내레이션').value).toBe('둘째 문장');
  expect(field(1, lengthLabel).value).toBe('');
});

it('빠진 항목이 없는 제작안도 자막이 따라가고 원문을 복원하며 빈 칸이 생길 때만 보완을 표시한다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  change(source(), 'SCENE 01 | 00:00~00:04\n내레이션: 첫 장면');
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  expect(field(1, lengthLabel).value).toBe('4');
  change(field(1, '내레이션'), '고친 장면');
  expect(field(1, '자막').value).toBe('고친 장면');
  expect(screen.queryByText(/보완 필요/)).toBeNull();
  change(field(1, '내레이션'), '');
  group(1).getByText('보완 필요 · 내레이션');
  change(field(1, '내레이션'), '고친 장면');
  const confirm = vi.spyOn(window, 'confirm').mockReturnValue(true);
  fireEvent.click(screen.getByRole('button', { name: '편집 중인 장면으로 이동' }));
  expect(confirm).not.toHaveBeenCalled();
  expect(document.activeElement).toBe(titleInput());
  change(source(), '다른 글');
  fireEvent.click(screen.getByRole('button', { name: '가져온 제작안 원문 복원' }));
  expect(source().value).toBe('SCENE 01 | 00:00~00:04\n내레이션: 첫 장면');
  expect(field(1, '내레이션').value).toBe('고친 장면');
});

it('자막 표시가 없던 예전 초안도 읽고 그 자막을 덮어쓰지 않는다', async () => {
  const scene = { durationMs: 5000, narration: '예전 문장', caption: '예전 문장', imagePrompt: null, videoPrompt: null };
  localStorage.setItem('content-foundry.draft.user-1.script-paste-work-' + CONTENT_ID, JSON.stringify({
    text: JSON.stringify({ version: 11, edit: { title: '예전', scenes: [scene] }, markers: [{ label: '도입' }] }), sent: null,
  }));
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  group(1).getByText('도입');
  expect(field(1, lengthLabel).value).toBe('5');
  change(field(1, '내레이션'), '고친 문장');
  expect(field(1, '자막').value).toBe('예전 문장');
});

it('제안대로 모두 나눈 장면은 실행 취소 한 번으로 되돌린다', async () => {
  fakeApi();
  renderApp(<ScriptsPage />);
  await openContent();
  const text = '위성과 수신기의 거리를 구합니다. '.repeat(20);
  seed(text);
  const narrations = () => screen.getAllByLabelText<HTMLTextAreaElement>('내레이션').map(item => item.value);
  fireEvent.click(screen.getByRole('button', { name: '제안대로 모두 나누기' }));
  expect(narrations().length).toBeGreaterThan(2);
  expect(narrations().join('')).toBe(text);
  expect(screen.queryByRole('button', { name: '제안대로 모두 나누기' })).toBeNull();
  expect(screen.queryByRole('button', { name: '문단·문장 경계에서 나누기' })).toBeNull();
  fireEvent.click(screen.getByRole('button', { name: '장면 편집 실행 취소' }));
  expect(narrations()).toEqual([text]);
  change(field(1, lengthLabel), '');
  fireEvent.click(screen.getByRole('button', { name: '제안대로 모두 나누기' }));
  expect(narrations()).toEqual([text]);
  screen.getByText(/장면 길이를 0.002초 이상으로 입력하세요/);
});

const handoffs = () => readHandoffs(readDraft('user-1', handoffKey(CONTENT_ID)).text);
const plan = [
  '공통 지침: 남색', 'SCENE 01 | 00:00~00:04', '내레이션: 가나 다라', '영상: 바다',
  'SCENE 01 | 00:04~00:08', '내레이션: 둘째', '영상: 산', 'SCENE 03 | 00:08~00:12', '내레이션: 셋째', '영상: 달',
].join('\n');

it('나누고 합치고 지우고 더하고 자막을 고친 장면이 제작안의 어느 장면인지 저장할 때 남긴다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed(plan);
  const click = (n: number, name: string) => fireEvent.click(group(n).getByRole('button', { name }));
  (field(1, '내레이션') as unknown as HTMLTextAreaElement).setSelectionRange(3, 3);
  click(1, '장면 나누기');
  click(2, '다음 장면과 합치기');
  fireEvent.click(screen.getByRole('button', { name: '장면 추가' }));
  change(field(4, '내레이션'), '새 장면');
  change(field(2, '자막'), '따로 쓴 자막');
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  click(3, '장면 삭제');
  fireEvent.click(screen.getByRole('button', { name: '장면 편집 실행 취소' }));
  await reload();
  click(3, '장면 삭제');
  expect(handoffs()).toEqual([]);
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(handoffs()).toMatchObject([{ source: plan, scenes: [
    { narration: '가나 ', outline: [0] }, { narration: '다라\n둘째', outline: [0, 1] }, { narration: '새 장면', outline: [] },
  ] }]);
  const body = String(api.callsTo(patch)[0].init.body);
  expect(body).not.toMatch(/outline|남색|바다/);
});

it('응답을 잃은 저장도 서버의 대본과 맞추고 실패한 저장은 앞 기록을 밀어내지 않는다', async () => {
  const { routes } = fakeApi({ [patch]: networkError });
  renderApp(<ScriptsPage />);
  await openContent();
  seed(plan);
  fireEvent.click(save());
  await screen.findByText(/저장 결과를 확인하지 못했습니다/);
  const [lost] = handoffs();
  const server = { ...revision(), title: '내 소재', scenes: lost.scenes.map(({ narration }, i) => ({
    sceneId: 's' + i, seq: i + 1, durationMs: 4000, narration, caption: narration, imagePrompt: null, videoPrompt: null,
  })) };
  expect(outlineForRevision(handoffs(), server)).toMatchObject({ exact: true, guidance: '남색' });

  routes[get] = () => reply(200, withScript('내 소재', { version: 12 }));
  routes[get + '/revisions/3'] = () => reply(200, server);
  fireEvent.click(screen.getByRole('button', { name: '최신 대본 확인' }));
  fireEvent.click(await screen.findByRole('button', { name: '최신 버전을 기준으로 편집 계속' }));
  routes[patch] = () => failure(409, 'CONTENT_STATE_CONFLICT');
  await waitFor(() => expect(save().disabled).toBe(false));
  change(field(1, '내레이션'), '저장되지 않은 문장');
  fireEvent.click(save());
  await screen.findByText('CONTENT_STATE_CONFLICT 설명');
  expect(handoffs()).toEqual([lost]);
  expect(outlineForRevision(handoffs(), server)?.exact).toBe(true);
});

it('장면 연결이 없는 예전 제작안 초안은 같은 원문으로 다시 만들어 이을 수 있다', async () => {
  fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed(plan);
  const key = 'script-paste-work-' + CONTENT_ID;
  const old = JSON.parse(readDraft('user-1', key).text);
  old.markers = old.markers.map(({ label }: { label: string }) => ({ label }));
  act(() => writeDraft('user-1', key, JSON.stringify(old)));
  vi.spyOn(window, 'confirm').mockReturnValue(true);
  fireEvent.click(screen.getByRole('button', { name: '다음 · 장면 검토하기' }));
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(handoffs()[0].scenes.map(scene => scene.outline)).toEqual([[0], [1], [2]]);
});

it('제작안이 아닌 글을 저장하면 연결 기록을 남기지 않는다', async () => {
  fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed();
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(handoffs()).toEqual([]);
});

it('장면 길이 합계가 렌더 상한을 넘으면 미리보기와 편집에 알리고 저장은 막지 않는다', async () => {
  const api = fakeApi({ [patch]: () => reply(200, withScript('내 소재', { version: 12 })) });
  renderApp(<ScriptsPage />);
  await openContent();
  seed('SCENE 01 | 00:00~00:30\n내레이션: 하나\nSCENE 02 | 00:30~01:00\n내레이션: 둘');
  screen.getByText(/장면 길이 합계 60초$/);
  expect(screen.queryByText(/60초까지 만들 수 있습니다/)).toBeNull();
  change(field(2, lengthLabel), '30.5');
  screen.getByText(/장면 길이 합계 60.5초$/);
  screen.getByText(/편집 중인 장면 길이가 0.5초 넘습니다/);
  change(source(), source().value.replace('01:00', '01:01'));
  screen.getByText(/원문의 전체 계획이 1초 넘습니다/);
  change(field(1, lengthLabel), '');
  screen.getByText(/ · 확인된 장면 길이 합계 30.5초 · 장면 1개 확인 필요$/);
  expect(screen.queryByText(/편집 중인 장면 길이가/)).toBeNull();
  change(field(2, lengthLabel), '');
  screen.getByText(/ · 장면 길이 합계 확인 필요$/);
  change(field(1, lengthLabel), '30');
  change(field(2, lengthLabel), '30.5');
  fireEvent.click(save());
  await screen.findByRole('link', { name: '저장한 대본 검수하기' });
  expect(api.callsTo(patch)).toHaveLength(1);
});
