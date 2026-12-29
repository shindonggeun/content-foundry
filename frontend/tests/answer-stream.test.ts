import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import type { ApiError } from '@/api/client';
import { sendMessage } from '@/conversations/stream';
import { answer, answerStream, CONVERSATION_ID, frame, question, streaming } from './conversation-helpers';
import { failure, networkError, reply } from './helpers';

const DONE = answer(2, '안녕하세요');
const accepted = frame('accepted', { userMessage: question(1), answer: streaming(2) });
const finished = frame('finished', { message: DONE });

function start(respond: (init: RequestInit) => Response | Promise<Response>) {
  const fetched = vi.fn((path: string, init: RequestInit) => Promise.resolve(respond(init)).then((response) => (void path, response)));
  vi.stubGlobal('fetch', fetched);
  const events: string[] = [];
  const stop = new AbortController();
  const result = sendMessage(CONVERSATION_ID, '질문', {
    csrfToken: 'csrf-1',
    idempotencyKey: 'key-00000001',
    signal: stop.signal,
    onAccepted: ({ answer: { messageId } }) => events.push(`accepted ${messageId}`),
    onDelta: (text) => events.push(text),
  });
  const outcome = result.then(
    (message) => message,
    (error: ApiError) => error,
  );
  return { fetched, events, stop, outcome };
}

const unknown = { name: 'Error', code: null, outcomeUnknown: true };

describe('답변 스트림', () => {
  it('글자와 줄 중간에서 한 바이트씩 잘려 와도 그대로 읽는다', async () => {
    const stream = answerStream();
    const { fetched, events, outcome } = start(stream.respond);
    const bytes = new TextEncoder().encode(accepted + frame('delta', { text: '안녕\n👋' }) + ':\n\n' + frame('delta', { text: '하세요' }) + finished);
    for (const byte of bytes) stream.write(Uint8Array.of(byte));
    expect(await outcome).toEqual(DONE);
    expect(events).toEqual(['accepted message-2', '안녕\n👋', '하세요']);
    const [path, init] = fetched.mock.calls[0];
    expect(path).toBe(`/api/v1/conversations/${CONVERSATION_ID}/messages`);
    expect(init.headers).toMatchObject({ 'X-CSRF-Token': 'csrf-1', 'Idempotency-Key': 'key-00000001' });
    expect(JSON.parse(String(init.body))).toEqual({ text: '질문' });
  });

  it('JSON 이 그대로 두는 줄 구분자(U+2028, U+2029)가 있어도 끊지 않는다', async () => {
    const stream = answerStream();
    const { events, outcome } = start(stream.respond);
    const text = '앞\u2028가운데\u2029뒤';
    stream.write(frame('accepted', { userMessage: question(1, text), answer: streaming(2) }) + frame('delta', { text }));
    stream.write(frame('finished', { message: answer(2, text) }));
    expect(await outcome).toEqual(answer(2, text));
    expect(events).toEqual(['accepted message-2', text]);
  });

  it('모르는 사건과 CRLF 를 견딘다', async () => {
    const stream = answerStream();
    const { events, outcome } = start(stream.respond);
    stream.write((accepted + frame('search', { query: '날씨' }) + 'id: 3\nretry: 1\n\n' + finished).replaceAll('\n', '\r\n'));
    expect(await outcome).toEqual(DONE);
    expect(events).toEqual(['accepted message-2']);
  });

  it.each([
    ['finished 없이 닫힘', (stream: ReturnType<typeof answerStream>) => stream.close()],
    ['중간에 끊김', (stream: ReturnType<typeof answerStream>) => stream.cut()],
    ['깨진 JSON', (stream: ReturnType<typeof answerStream>) => stream.write('event: delta\ndata: {"text":\n\n')],
    ['끝나지 않은 finished', (stream: ReturnType<typeof answerStream>) => (stream.write(finished.trimEnd()), stream.close())],
  ])('%s: 결과를 모르는 것으로 끝나고 다시 보내지 않는다', async (_, end) => {
    const stream = answerStream();
    const { fetched, outcome } = start(stream.respond);
    stream.write(accepted);
    await new Promise((done) => setTimeout(done));
    end(stream);
    expect(await outcome).toMatchObject(unknown);
    expect(fetched).toHaveBeenCalledTimes(1);
  });

  it('시작 전의 거절은 이유와 Retry-After 를 담는다', async () => {
    const limited = failure(429, 'PROVIDER_LIMIT_REACHED');
    limited.headers.set('Retry-After', '90');
    expect(await start(() => limited).outcome).toMatchObject({ status: 429, retryAfterSeconds: 90, outcomeUnknown: false });
    expect(await start(() => failure(409, 'ANSWER_IN_PROGRESS')).outcome).toMatchObject({ status: 409, retryAfterSeconds: null });
    expect(await start(() => reply(502, 'bad gateway')).outcome).toMatchObject({ ...unknown, status: 502 });
    expect(await start(networkError).outcome).toMatchObject({ ...unknown, status: null });
  });
});

describe('침묵', () => {
  beforeEach(() => void vi.useFakeTimers());
  afterEach(() => void vi.useRealTimers());

  it('45초 동안 한 바이트도 없으면 끊긴 것으로 보고, heartbeat 가 오면 계속 받는다', async () => {
    const stream = answerStream();
    const { fetched, outcome } = start(stream.respond);
    let ended = false;
    void outcome.then(() => (ended = true));
    stream.write(accepted);
    await vi.advanceTimersByTimeAsync(40_000);
    stream.write(':\n\n');
    await vi.advanceTimersByTimeAsync(40_000);
    expect(ended).toBe(false);
    await vi.advanceTimersByTimeAsync(5_000);
    expect(await outcome).toMatchObject(unknown);
    expect(fetched).toHaveBeenCalledTimes(1);
    expect(vi.getTimerCount()).toBe(0);
  });

  it('폰이 잠들어 시계만 건너뛴 시간은 침묵으로 세지 않는다', async () => {
    const stream = answerStream();
    const { outcome } = start(stream.respond);
    stream.write(accepted);
    await vi.advanceTimersByTimeAsync(5_000);
    vi.setSystemTime(Date.now() + 10 * 60_000);
    await vi.advanceTimersByTimeAsync(5_000);
    stream.write(finished);
    expect(await outcome).toEqual(DONE);
  });
});
