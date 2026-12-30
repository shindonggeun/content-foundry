import { onlineManager } from '@tanstack/react-query';
import { fireEvent, screen, waitFor } from '@testing-library/react';
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { ChannelForm } from '@/components/channel-form';
import { ChannelList } from '@/components/channel-list';
import { channel, failure, loginScreen, networkError, page, renderApp, reply, session, stubApi } from './helpers';

const push = vi.fn();
vi.mock('next/navigation', () => ({ usePathname: () => '/', useRouter: () => ({ push }) }));
beforeEach(() => push.mockClear());

const SESSION = 'GET /api/v1/auth/session';
const LIST = 'GET /api/v1/channels';
const CREATE = 'POST /api/v1/channels';

describe('목록', () => {
  it('더 보기는 nextCursor 를 그대로 보내고, 실패해도 받은 목록을 남긴다', async () => {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => page(['history'], 'a+b/=') });
    const { user } = renderApp(<ChannelList />);
    await screen.findByText('history');

    api.routes[`${LIST}?cursor=a%2Bb%2F%3D`] = () => failure(400, 'VALIDATION_FAILED');
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByRole('alert');
    expect(screen.queryByText('history')).not.toBeNull();

    api.routes[`${LIST}?cursor=a%2Bb%2F%3D`] = () => page(['science']);
    await user.click(screen.getByRole('button', { name: '더 보기' }));
    await screen.findByText('science');
    expect(screen.queryByRole('alert')).toBeNull();
    expect(screen.queryByRole('button', { name: '더 보기' })).toBeNull();
  });

  it('비었으면 알리고, 관리자가 아니면 등록 링크와 폼을 보이지 않는다', async () => {
    stubApi({ [SESSION]: () => reply(200, session({ admin: false })), [LIST]: () => page([]) });
    renderApp(
      <>
        <ChannelList />
        <ChannelForm />
      </>,
    );
    await screen.findByText('볼 수 있는 채널이 없습니다');
    expect(screen.queryByRole('link', { name: '채널 등록' })).toBeNull();
    expect(screen.queryByLabelText('채널 이름')).toBeNull();
    expect(screen.queryByLabelText('영문 주소 이름')).toBeNull();
    screen.getByText('관리자만 채널을 등록할 수 있습니다');
  });

  it('등록 시각이 잘못돼도 받은 값을 그대로 보인다', async () => {
    const broken = { ...channel('history'), createdAt: 'broken' };
    stubApi({ [SESSION]: () => reply(200, session()), [LIST]: () => reply(200, { items: [broken], nextCursor: null }) });
    renderApp(<ChannelList />);
    await screen.findByText('broken');
  });
});

describe('등록', () => {
  async function openForm(create: () => Response | Promise<Response>) {
    const api = stubApi({ [SESSION]: () => reply(200, session()), [CREATE]: create });
    const { user } = renderApp(<ChannelForm />);
    await user.type(await screen.findByLabelText('채널 이름'), '역사 이야기');
    const slug = screen.getByLabelText<HTMLInputElement>('영문 주소 이름');
    await user.type(slug, 'history');
    const submit = () => user.click(screen.getByRole('button', { name: '등록' }));
    const sentKeys = () =>
      api.callsTo(CREATE).map(({ init }) => (init.headers as Record<string, string>)['Idempotency-Key']);
    return { api, user, slug, submit, sentKeys };
  }

  it('연달아 제출해도 한 번만 보내고 목록으로 간다', async () => {
    const { api, slug } = await openForm(() => reply(201, channel('history')));
    fireEvent.submit(slug.form!);
    fireEvent.submit(slug.form!);
    await waitFor(() => expect(push).toHaveBeenCalledWith('/channels'));
    fireEvent.submit(slug.form!);
    const calls = api.callsTo(CREATE);
    expect(calls).toHaveLength(1);
    expect(calls[0].init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1' });
    expect(JSON.parse(String(calls[0].init.body))).toEqual({ name: '역사 이야기', slug: 'history', locale: 'ko-KR', zoneId: 'Asia/Seoul' });
  });

  it('실패한 뒤에는 내용을 고쳐도 같은 키를 쓰고, 409 를 받은 다음에만 새 키를 쓴다', async () => {
    const { api, user, slug, submit, sentKeys } = await openForm(networkError);
    // 오프라인이어도 멈춰 뒀다가 나중에 보내지 않고 바로 실패를 알린다
    onlineManager.setOnline(false);
    await submit();
    await screen.findByText(/등록됐을 수 있습니다/);
    onlineManager.setOnline(true);

    api.routes[CREATE] = () => failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/slug', reason: '이미 쓰는 slug' }]);
    await submit();
    await screen.findByText('HTTP 422 · UNPROCESSABLE_REQUEST');

    api.routes[CREATE] = () => failure(409, 'IDEMPOTENCY_CONFLICT');
    await user.type(slug, '-2');
    await submit();
    await screen.findByRole('link', { name: '목록을 확인하세요' });

    api.routes[CREATE] = () => reply(201, channel('history-2'));
    await submit();
    await waitFor(() => expect(push).toHaveBeenCalled());

    const [first, ...rest] = sentKeys();
    expect(first).toMatch(/^[0-9a-f]{32}$/);
    expect(rest.slice(0, 2)).toEqual([first, first]);
    expect(rest[2]).not.toBe(first);
  });

  it('등록이 401 이면 로그인 화면을 보인다', async () => {
    const { api, submit } = await openForm(() => failure(401, 'AUTHENTICATION_REQUIRED'));
    api.routes[SESSION] = () => failure(401, 'AUTHENTICATION_REQUIRED');
    await submit();
    await loginScreen();
    screen.getByText('세션이 끝났습니다. 다시 로그인하세요');
  });

  it('다시 로그인한 뒤 앞 요청의 401 이 늦게 와도 새 세션을 끝내지 않는다', async () => {
    const { submit } = await openForm(() => failure(401, 'AUTHENTICATION_REQUIRED'));
    await submit();
    await screen.findByRole('alert');
    expect(screen.queryByLabelText('영문 주소 이름')).not.toBeNull();
  });

  it('등록한 뒤 이미 읽은 목록을 다시 읽는다', async () => {
    const api = stubApi({
      [SESSION]: () => reply(200, session()),
      [LIST]: () => page([]),
      [CREATE]: () => reply(201, channel('history')),
    });
    const { user } = renderApp(
      <>
        <ChannelList />
        <ChannelForm />
      </>,
    );
    await screen.findByText('볼 수 있는 채널이 없습니다');
    api.routes[LIST] = () => page(['history']);
    await user.type(screen.getByLabelText('채널 이름'), '역사 이야기');
    await user.type(screen.getByLabelText('영문 주소 이름'), 'history');
    await user.click(screen.getByRole('button', { name: '등록' }));
    await screen.findByText('history');
  });

  it('서버가 짚은 항목의 이유를 그 입력에 연결한다', async () => {
    const { slug, submit } = await openForm(() =>
      failure(422, 'UNPROCESSABLE_REQUEST', [{ path: '/slug', reason: '이미 쓰는 slug' }]),
    );
    await submit();
    await screen.findByRole('alert');
    const described = slug.getAttribute('aria-describedby')!.split(' ').map((id) => document.getElementById(id)?.textContent);
    expect(described).toContain('이미 사용 중인 영문 주소 이름입니다.');
    expect(screen.queryByText(/slug/i)).toBeNull();
    expect(slug.getAttribute('aria-invalid')).toBe('true');
    expect(screen.getByLabelText('시간대').getAttribute('aria-invalid')).toBe('false');
    expect(screen.queryByText(/등록됐을 수 있습니다/)).toBeNull();
  });
});
