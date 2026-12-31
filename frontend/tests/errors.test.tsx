import { render, screen } from '@testing-library/react';
import { describe, expect, it } from 'vitest';
import { ApiError, getSession, type ErrorCode } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { failure, networkError, reply, stubApi, TRACE_ID } from './helpers';

async function errorFrom(respond: Parameters<typeof stubApi>[0][string]): Promise<ApiError> {
  stubApi({ 'GET /api/v1/auth/session': respond });
  return getSession(new AbortController().signal).then(
    () => expect.unreachable(),
    (error) => error,
  );
}

describe('오류 읽기', () => {
  it('계약 본문은 그대로 옮긴다', async () => {
    const details = [{ path: '/slug', reason: '이미 씀' }];
    const error = await errorFrom(() => failure(422, 'UNPROCESSABLE_REQUEST', details));
    expect(error).toMatchObject({ status: 422, code: 'UNPROCESSABLE_REQUEST', traceId: TRACE_ID, details });
    expect(error.outcomeUnknown).toBe(false);
  });

  it.each([
    ['텍스트 500', () => new Response('Internal Server Error', { status: 500 }), 500],
    ['빈 본문', () => new Response(null, { status: 502 }), 502],
    ['계약과 다른 JSON', () => reply(404, { status: 404, error: 'Not Found' }), 404],
    ['깨진 성공 본문', () => new Response('{"user":', { status: 200 }), 200],
    ['연결 실패', networkError, null],
  ])('%s 은 code 와 traceId 가 없고 결과를 모른다', async (_, respond, status) => {
    const error = await errorFrom(respond);
    expect(error).toBeInstanceOf(ApiError);
    expect(error).toMatchObject({ status, code: null, traceId: null, details: [], outcomeUnknown: true });
  });

  it('계약에 맞는 500 도 결과를 모른다', async () => {
    expect((await errorFrom(() => failure(500, 'INTERNAL_ERROR'))).outcomeUnknown).toBe(true);
  });
});

describe('ErrorNotice', () => {
  it.each<[number, ErrorCode, string]>([
    [401, 'AUTHENTICATION_REQUIRED', '로그인하지 못했습니다'],
    [401, 'MFA_REQUIRED', '2단계 인증이 필요합니다'],
    [403, 'CSRF_TOKEN_INVALID', '세션이 바뀌었습니다. 다시 눌러 주세요'],
    [403, 'CHANNEL_ACCESS_DENIED', '권한이 없습니다'],
    [403, 'RECENT_MFA_REQUIRED', '2단계 인증을 다시 해야 합니다'],
    [404, 'RESOURCE_NOT_FOUND', '찾을 수 없습니다'],
    [409, 'IDEMPOTENCY_CONFLICT', '앞서 보낸 요청이 이미 처리됐습니다'],
    [409, 'ASSET_STATE_CONFLICT', '파일 상태가 맞지 않습니다'],
    [409, 'TOPIC_CANDIDATE_STATE_CONFLICT', '소재 상태가 맞지 않습니다'],
    [409, 'ANSWER_IN_PROGRESS', '지금은 새 답변을 만들 수 없습니다'],
    [409, 'MFA_STATE_CONFLICT', '2단계 인증 상태가 맞지 않습니다'],
    [416, 'RANGE_NOT_SATISFIABLE', '파일에 없는 구간입니다'],
    [422, 'UNPROCESSABLE_REQUEST', '쓸 수 없는 값이 있습니다'],
    [429, 'TOO_MANY_ATTEMPTS', '시도가 많아 잠시 막혔습니다. 조금 뒤 다시 해 주세요'],
    [429, 'PROVIDER_LIMIT_REACHED', 'GPT 사용 한도에 닿았습니다'],
    [503, 'STORAGE_UNAVAILABLE', '파일 저장소를 쓸 수 없습니다'],
  ])('%i %s', (status, code, title) => {
    const details = [{ path: '/slug', reason: '이유' }];
    render(<ErrorNotice error={new ApiError(status, { code, message: '서버 설명', traceId: TRACE_ID, details })} />);
    const text = screen.getByRole('alert').textContent;
    expect(screen.getByText('오류 정보').closest('details')?.open).toBe(false);
    expect(screen.getByText('서버 설명').closest('details')).toBeNull();
    for (const part of [title, '서버 설명', '/slug 이유', `HTTP ${status} · ${code}`, TRACE_ID]) expect(text).toContain(part);
  });

  it('응답이 없으면 없다고 적는다', () => {
    render(<ErrorNotice error={new ApiError(null, null)} />);
    const text = screen.getByRole('alert').textContent;
    for (const part of ['API 에 연결하지 못했습니다', '응답 없음', 'traceId 없음']) expect(text).toContain(part);
  });
});
