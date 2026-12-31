import { fireEvent, render, screen } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { readFileSync } from 'node:fs';
import { useState } from 'react';
import { expect, it, vi } from 'vitest';
import type { SceneVideoPrompt, VideoToolInfo } from '@/api/video-tools';
import { clipPlan, clipRange, promptDrafts, readingMs, safePrompt, sceneSplit } from '@/video-tools/clip-planning';
import { ClipPlanPanel } from '@/video-tools/clip-plan-panel';
import { MAX_RENDER_MS, RenderLimitNotice } from '@/video-tools/render-limit';
import { ScenePrompt } from '@/video-tools/scene-panel';
import { changeVoiceLength, readVoiceLengths } from '@/video-tools/voice-length';
import { revision } from './content-helpers';

const flow: VideoToolInfo = {
  tool: 'GOOGLE_FLOW', name: 'Google Flow', manual: true, enabled: true, aspectRatios: ['9:16'],
  openUrl: 'https://labs.google/fx/tools/flow', minDurationMs: 4000, maxDurationMs: 8000,
};
const scene = { ...revision().scenes[0], durationMs: 8000, narration: '가 나 다 라 마 '.repeat(13),
  imagePrompt: '지구 위의 GPS 위성', videoPrompt: '위성 궤도를 따라간다' };
const silent = { contentId: 'content-1', voiceMs: 0, onVoice: () => {} };
const text = 'Google Flow · Vertical 9:16, 8000 ms, no audio. One continuous shot.\n위성 궤도를 따라간다\nNo text.';
const prompt: SceneVideoPrompt = { text, aspectRatio: '9:16', audio: false, durationMs: scene.durationMs,
  selection: { sceneId: scene.sceneId, tool: flow.tool, version: 1, settingsVersion: 2 }, problem: null };

it('장면, 낭독, 선택한 모드 길이를 별도로 계산하고 저장값을 바꾸지 않는다', () => {
  expect(readingMs(scene.narration)).toBe(13000);
  render(<ClipPlanPanel {...silent} scene={scene} tools={[flow]} selected={flow} />);
  screen.getByText(/한 클립으로는 5초 부족/);
  fireEvent.change(screen.getByLabelText('모델에서 확인한 클립 길이(초)'), { target: { value: '6' } });
  screen.getByText(/클립 3개/);
  screen.getByText(/한 클립으로는 2초 부족/);
  expect(scene.durationMs).toBe(8000);
});

it('짧은 장면, 경계와 보조 클립에 맞춰 다듬을 부분을 계산한다', () => {
  expect(clipPlan(5000, 8000)).toEqual({ count: 1, last: 5000, trim: 3000 });
  expect(clipPlan(16000, 8000)).toEqual({ count: 2, last: 8000, trim: 0 });
  expect(clipPlan(9000, 8000)).toEqual({ count: 2, last: 1000, trim: 7000 });
  expect(clipPlan(13000, 0)).toBeNull();
  expect(clipRange({ ...flow, maxDurationMs: null })).toBeNull();
  expect(clipRange({ ...flow, enabled: false })).toBeNull();
});

it('분할한 두 장면 모두 도구 최소 길이와 선택한 클립 길이를 지킨다', () => {
  expect(sceneSplit(9000, 8000, 4000)).toEqual([4000, 5000]);
  expect(sceneSplit(9000, 4500, 4000)).toEqual([4500, 4500]);
  expect(sceneSplit(9000, 4000, 4000)).toBeNull();
  expect(sceneSplit(9000, 8000, 5000)).toBeNull();
  expect(sceneSplit(8000, 8000, 4000)).toBeNull();
});

it('9초 장면의 보조 클립 안내는 모드와 장면에 맞춰 갱신하고 원본 길이를 유지한다', () => {
  const long = { ...scene, durationMs: 9000, narration: '지구 관측' };
  const view = render(<ClipPlanPanel {...silent} scene={long} tools={[flow]} selected={flow} />);
  screen.getByText(/1초 부족.*보조 클립은 1초만 남기고 7초.*4초와 5초/);
  fireEvent.change(screen.getByLabelText('모델에서 확인한 클립 길이(초)'), { target: { value: '6' } });
  screen.getByText(/3초 부족.*보조 클립은 3초만 남기고 3초/);
  view.rerender(<ClipPlanPanel {...silent} scene={{ ...long, sceneId: 'next', durationMs: 8000 }} tools={[flow]} selected={flow} />);
  screen.getByText('클립 1개로 맞출 수 있습니다.');
  expect(screen.queryByText(/보조 클립/)).toBeNull();
  expect(long.durationMs).toBe(9000);
});

it('서버가 허용한 영상 문구와 별개로 이미지 원문과 편집 입력을 검사한다', () => {
  expect(safePrompt(text)).toBe(true);
  expect(safePrompt('Muse · Vertical 9:16, 5000 ms, no audio. 720×1280, 24 fps.')).toBe(true);
  for (const value of ['https://private.test', 'api key', 'bearer sample', 'example.org', '']) {
    expect(safePrompt(value)).toBe(false);
    expect(promptDrafts({ ...scene, imagePrompt: value || null, videoPrompt: null }, text).image).toBe('');
  }
});

it('경로별 편집과 저장한 문구가 섞이지 않고 차단된 입력은 열리지 않는다', async () => {
  const user = userEvent.setup();
  render(<ScenePrompt contentId="content-1" scene={scene} prompt={prompt} tools={[flow]} busy={false} hasUnappliedChoice={false} />);
  const field = screen.getByLabelText<HTMLTextAreaElement>('영상 프롬프트');
  expect(field.value).toBe(text);
  fireEvent.change(field, { target: { value: '편집한 화면' } });
  await user.click(screen.getByText('이미지 먼저 만들기'));
  expect(field.value).toContain('시작 프레임');
  await user.click(screen.getByText('텍스트로 영상 만들기'));
  expect(field.value).toBe('편집한 화면');
  await user.click(screen.getByText('저장한 원문 확인 및 복사'));
  await user.click(screen.getByText('영상 설명 원문 복사'));
  expect(await navigator.clipboard.readText()).toBe(scene.videoPrompt);
  fireEvent.change(field, { target: { value: '비밀번호' } });
  expect(screen.getByText('프롬프트 복사하고 Flow 열기').hasAttribute('disabled')).toBe(true);
  expect(screen.queryByRole('link')).toBeNull();
});

it('빈 설명은 직접 입력하도록 안내하고 복사 거절 후 다시 시도할 수 있다', async () => {
  const user = userEvent.setup();
  render(<ScenePrompt contentId="content-1" scene={{ ...scene, imagePrompt: null, videoPrompt: null }}
    prompt={{ ...prompt, text: null, problem: '장면에 영상 또는 이미지 설명을 적어 주세요' }}
    tools={[flow]} busy={false} hasUnappliedChoice={false} />);
  const field = screen.getByLabelText<HTMLTextAreaElement>('영상 프롬프트');
  expect(field.value).toBe('');
  await user.type(field, '지구 위의 인공위성');
  vi.spyOn(navigator.clipboard, 'writeText').mockRejectedValueOnce(new Error('denied'));
  await user.click(screen.getByText('영상 프롬프트 복사'));
  screen.getByText(/직접 선택/);
  await user.click(screen.getByText('영상 프롬프트 복사'));
  expect(await navigator.clipboard.readText()).toBe(field.value);
  expect(screen.queryByRole('link')).toBeNull();
});

const muse: VideoToolInfo = { ...flow, tool: 'MUSE', name: 'Muse', openUrl: 'https://www.meta.ai/', maxDurationMs: 30000 };
const spoken = 'Muse · Vertical 9:16, 8000 ms, with Korean voice-over.\n위성 궤도를 따라간다\n---\n"정확도: 3.5%", 왜 그럴까요?\n---\nNo logos.';
const voiced: SceneVideoPrompt = { ...prompt, audio: true, text: spoken, selection: { ...prompt.selection, tool: 'MUSE' } };

it('서버가 준 문구는 내레이션의 기호가 있어도 그대로 복사하고, 고친 글만 검사해 되돌릴 수 있게 한다', async () => {
  const user = userEvent.setup();
  const open = vi.fn();
  vi.stubGlobal('open', open);
  expect(safePrompt(spoken)).toBe(false);
  render(<ScenePrompt contentId="content-1" scene={scene} prompt={voiced} tools={[muse]} busy={false} hasUnappliedChoice={false} />);
  const field = screen.getByLabelText<HTMLTextAreaElement>('영상 프롬프트');
  const copy = screen.getByRole('button', { name: '영상 프롬프트 복사' });
  await user.click(copy);
  expect(await navigator.clipboard.readText()).toBe(spoken);
  await user.click(screen.getByText('프롬프트 복사하고 Muse 열기'));
  expect(open).toHaveBeenCalledTimes(1);

  await user.click(screen.getByText('이미지 먼저 만들기'));
  expect(field.value).toMatch(/시작 프레임/);
  expect(field.value.endsWith(spoken)).toBe(true);
  await user.click(screen.getByRole('button', { name: '영상 프롬프트 복사' }));
  expect(await navigator.clipboard.readText()).toBe(field.value);

  await user.click(screen.getByText('텍스트로 영상 만들기'));
  fireEvent.change(field, { target: { value: spoken + ' https://private.test' } });
  expect(screen.getByRole('button', { name: '영상 프롬프트 복사' }).hasAttribute('disabled')).toBe(true);
  expect(screen.queryByRole('link')).toBeNull();
  screen.getByText(/%나 따옴표 같은 기호가 있으면 고친 문구는 복사할 수 없습니다/);
  await user.click(screen.getByRole('button', { name: '받은 문구로 되돌리기' }));
  expect(field.value).toBe(spoken);
  expect(screen.getByRole('button', { name: '영상 프롬프트 복사' }).hasAttribute('disabled')).toBe(false);
  expect(screen.queryByRole('button', { name: '받은 문구로 되돌리기' })).toBeNull();
});

it('목소리를 넣을 장면과 무음 장면의 만드는 방법을 구분한다', () => {
  const props = { contentId: 'content-1', scene, tools: [flow, muse], busy: false, hasUnappliedChoice: false };
  const view = render(<ScenePrompt {...props} prompt={voiced} />);
  screen.getByText(/세로 9:16, 내레이션을 읽는 목소리를 넣어 만드세요/);
  expect(screen.queryByText(/무음/)).toBeNull();
  view.rerender(<ScenePrompt {...props} prompt={prompt} />);
  screen.getByText(/세로 9:16, 무음으로 만드세요/);
  expect(screen.queryByText(/목소리/)).toBeNull();
});

it('목소리를 넣을 장면에 설명이 없으면 내레이션이 빠진 초안 대신 설명을 저장하게 한다', () => {
  const problem = '장면에 영상 또는 이미지 설명을 적어 주세요';
  render(<ScenePrompt contentId="content-1" scene={{ ...scene, imagePrompt: null, videoPrompt: null }}
    prompt={{ ...voiced, text: null, problem }} imported={{ image: '그림', fromImage: '이어 간다', direct: '바로 만든다' }}
    tools={[muse]} busy={false} hasUnappliedChoice={false} />);
  screen.getByText(problem);
  screen.getByText(/이 장면의 영상 설명을 먼저 저장하세요/);
  expect(screen.getByRole('link', { name: '대본에서 영상 설명 저장하기' }).getAttribute('href')).toBe('/contents/edit?id=content-1');
  expect(screen.queryByRole('textbox')).toBeNull();
  expect(screen.queryByRole('link', { name: /직접 열기/ })).toBeNull();
  expect(screen.getByText('프롬프트 복사하고 Muse 열기').hasAttribute('disabled')).toBe(true);
});

it.each([undefined, { image: '그림', fromImage: '이어 간다', direct: '바로 만든다' }])(
  '목소리를 넣지 못하는 도구의 장면은 설명이 없어도 무음 초안을 열지 않는다 (제작안 %#)', imported => {
    const problem = 'Google Flow 프롬프트는 목소리를 넣지 않습니다. 이 장면의 도구를 Muse로 바꿔 주세요';
    render(<ScenePrompt contentId="content-1" scene={{ ...scene, imagePrompt: null, videoPrompt: null }}
      prompt={{ ...prompt, text: null, problem }} imported={imported} tools={[flow]} busy={false} hasUnappliedChoice={false} />);
    screen.getByText(problem);
    expect(screen.queryByRole('textbox')).toBeNull();
    expect(screen.queryByRole('button', { name: '영상 프롬프트 복사' })).toBeNull();
    expect(screen.queryByRole('link')).toBeNull();
  });

it('복사 중에 도구를 다시 고르면 이전 도구 탭을 열지 않는다', async () => {
  const user = userEvent.setup();
  const open = vi.fn();
  vi.stubGlobal('open', open);
  let finish!: () => void;
  const pending = new Promise<void>(resolve => { finish = resolve; });
  vi.spyOn(navigator.clipboard, 'writeText').mockReturnValueOnce(pending);
  const props = { contentId: 'content-1', scene, prompt, tools: [flow], busy: false };
  const view = render(<ScenePrompt {...props} hasUnappliedChoice={false} />);
  await user.click(screen.getByText('프롬프트 복사하고 Flow 열기'));
  view.rerender(<ScenePrompt {...props} hasUnappliedChoice />);
  finish();
  await pending;
  expect(open).not.toHaveBeenCalled();
});

it('짧은 장면과 한 클립에 들어가는 예상 낭독의 편집 길이를 구분한다', () => {
  const short = { ...scene, durationMs: 5000, narration: '가'.repeat(30) };
  render(<ClipPlanPanel {...silent} scene={short} tools={[flow]} selected={flow} />);
  screen.getByText(/5초만 남기고 3초/);
  screen.getByText(/6초만 남기고 2초/);
  const length = screen.getByLabelText('모델에서 확인한 클립 길이(초)');
  fireEvent.change(length, { target: { value: '5.125' } });
  screen.getByText(/5초만 남기고 0.125초/);
  screen.getByText(/0.875초만 남기고 4.25초/);
  fireEvent.change(length, { target: { value: '5' } });
  screen.getByText('클립 1개로 맞출 수 있습니다.');
  screen.getByText(/1초만 남기고 4초/);
});

it('범위 밖이거나 밀리초보다 세밀한 모드 입력은 이전 제안을 숨기고 비우면 상한으로 돌아간다', () => {
  render(<ClipPlanPanel {...silent} scene={scene} tools={[flow]} selected={flow} />);
  const length = screen.getByLabelText('모델에서 확인한 클립 길이(초)');
  for (const value of ['3.999', '8.001', '6.0001', 'NaN', '0']) {
    fireEvent.change(length, { target: { value } });
    expect(length.getAttribute('aria-invalid')).toBe('true');
    expect(screen.queryByText(/클립으로 장면/)).toBeNull();
    expect(screen.queryByRole('group', { name: '예상 낭독 기준' })).toBeNull();
  }
  fireEvent.change(length, { target: { value: '4' } });
  screen.getByText(/클립 4개/);
  fireEvent.change(length, { target: { value: '' } });
  screen.getByText(/상한 예시 · 8초 클립/);
  expect(length.getAttribute('aria-invalid')).toBe('false');
});

it('앱 최소 길이 미만은 외부 편집 예시로 구분하고 비활성 도구는 비교하지 않는다', () => {
  const off: VideoToolInfo = { ...flow, name: 'Muse', tool: 'MUSE', enabled: false };
  render(<ClipPlanPanel {...silent} scene={{ ...scene, durationMs: 2000, narration: '가'.repeat(15) }} tools={[flow, off]} selected={flow} />);
  screen.getByText(/앱의 최소 길이보다 짧습니다/);
  screen.getByText(/외부 편집 예시 · 8초 클립/);
  screen.getByText(/낭독에 맞춰도 앱 최소 길이보다 짧습니다/);
  screen.getByText(/2초만 남기고 6초/);
  screen.getByText(/3초만 남기고 5초/);
  expect(screen.queryByRole('button', { name: 'Muse 길이 비교' })).toBeNull();
});

it.each([
  [9600, '음성이 장면보다 0.6초 깁니다. 대본에서 장면 길이를 늘리거나 문장을 줄이세요.'],
  [8700, '음성 뒤 0.3초 남습니다. 화면을 더 보여 주거나 장면 길이를 줄이세요.'],
  [9000, '음성과 장면 길이가 같습니다.'],
])('실제 음성 %dms를 장면과 비교하고 낭독 추정은 숨긴다', (voiceMs, message) => {
  const { container } = render(<ClipPlanPanel {...silent} scene={{ ...scene, durationMs: 9000 }} tools={[flow]} selected={flow} voiceMs={voiceMs} />);
  screen.getByText(message);
  expect(container.textContent).toContain(`실제 음성 ${voiceMs / 1000}초 · 저장한 장면 9초`);
  expect(screen.queryByText(/낭독/)).toBeNull();
  expect(screen.queryByRole('group', { name: '예상 낭독 기준' })).toBeNull();
  expect(screen.getByRole('group', { name: '저장한 장면 기준' }).textContent).toContain('1초 부족');
  expect(screen.queryByRole('link', { name: '대본에서 장면 길이 고치기' })?.getAttribute('href'))
    .toBe(voiceMs === 9000 ? undefined : '/contents/edit?id=content-1');
  const plan = screen.queryByRole('group', { name: '실제 음성 기준' })?.textContent;
  if (voiceMs > 9000) expect(plan).toMatch(/1\.6초 부족.*8초 클립 2개.*1\.6초만 남기고 6\.4초.*4초와 5\.6초/);
  else expect(plan).toBeUndefined();
});

it('실제 음성은 쓰던 글자를 유지하고 형식이 틀리면 값을 지운다', () => {
  const onVoice = vi.fn();
  function Host() {
    const [voiceMs, setVoiceMs] = useState(0);
    return <ClipPlanPanel {...silent} scene={scene} tools={[flow]} selected={flow} voiceMs={voiceMs}
      onVoice={ms => { onVoice(ms); setVoiceMs(ms); }} />;
  }
  render(<Host />);
  const field = screen.getByLabelText<HTMLInputElement>('실제 음성 길이(초)');
  expect(field.value).toBe('');
  expect(field.getAttribute('aria-invalid')).toBe('false');
  for (const [value, ms] of [['9.', 9000], ['9.60', 9600], ['0.001', 1], ['600', 600000]] as const) {
    fireEvent.change(field, { target: { value } });
    expect(onVoice).toHaveBeenLastCalledWith(ms);
    expect(field.value).toBe(value);
    expect(field.getAttribute('aria-invalid')).toBe('false');
  }
  for (const value of ['0', '600.001', '9.6001', '-1', '아홉']) {
    fireEvent.change(field, { target: { value: '5' } });
    fireEvent.change(field, { target: { value } });
    expect(onVoice).toHaveBeenLastCalledWith(0);
    expect(field.value).toBe(value);
    expect(field.getAttribute('aria-invalid')).toBe('true');
    screen.getByText(/600초 이하/);
    screen.getByRole('group', { name: '예상 낭독 기준' });
  }
});

it('음성 길이는 같은 대본 버전의 올바른 값만 읽고 장면별로 바꾸거나 지운다', () => {
  let text = changeVoiceLength('', 'r1', 'a', 9600);
  text = changeVoiceLength(text, 'r1', 'b', 5000);
  expect(readVoiceLengths(text, 'r1')).toEqual({ a: 9600, b: 5000 });
  expect(readVoiceLengths(text, 'r2')).toEqual({});
  expect(readVoiceLengths(changeVoiceLength(text, 'r2', 'c', 1), 'r2')).toEqual({ c: 1 });
  text = changeVoiceLength(text, 'r1', 'a', 0);
  expect(readVoiceLengths(text, 'r1')).toEqual({ b: 5000 });
  expect(changeVoiceLength(text, 'r1', 'b', 0)).toBe('');
  for (const bad of ['', '{', 'null', '1', '{"revisionId":"r1"}', '{"revisionId":"r1","lengths":null}']) {
    expect(readVoiceLengths(bad, 'r1')).toEqual({});
  }
  const lengths = { a: '9', b: 0, c: 1.5, d: 600001, e: 600000 };
  expect(readVoiceLengths(JSON.stringify({ revisionId: 'r1', lengths }), 'r1')).toEqual({ e: 600000 });
});

it('렌더 상한은 계약과 같고 60초를 넘을 때만 알린다', () => {
  const timeline = JSON.parse(readFileSync('../contracts/timeline.schema.json', 'utf8'));
  expect(MAX_RENDER_MS).toBe(timeline.properties.target.properties.durationMs.maximum);
  const view = render(<RenderLimitNotice plannedMs={60000} voiceMs={60000} />);
  expect(view.container.textContent).toBe('');
  view.rerender(<RenderLimitNotice plannedMs={60001} />);
  expect(view.container.textContent).toBe('지금은 완성 영상 한 편을 60초까지 만들 수 있습니다. 전체 계획이 0.001초 넘습니다. 대본에서 장면을 줄이거나 나눠 다른 영상으로 만드세요.');
  view.rerender(<RenderLimitNotice plannedMs={60000} voiceMs={60001} />);
  expect(view.container.textContent).toContain('있습니다. 실제 음성 합계가 0.001초 넘습니다. 대본에서');
});
