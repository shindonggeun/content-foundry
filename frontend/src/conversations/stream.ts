import { ApiError, errorFrom, postJson } from '@/api/client';
import type { AnswerAccepted, Message, MessageTemplate } from '@/api/conversations';

const SILENCE_CHECK_MS = 5_000;
/** 서버는 10초마다 보내고 화면 서버는 30초 침묵에서 끊는다. */
const MAX_SILENT_CHECKS = 9;

type SendOptions = {
  csrfToken: string;
  idempotencyKey: string;
  signal: AbortSignal;
  onAccepted: (event: AnswerAccepted) => void;
  onDelta: (text: string) => void;
};

/**
 * 메시지를 한 번 보내고 끝난 답변을 돌려준다. 거절되거나 `finished` 없이 끝나면 ApiError 를 던진다. 어떤 경우에도
 * 다시 보내지 않는다. EventSource 는 POST 를 보내지 못하고 끊기면 스스로 다시 보낸다.
 */
export async function sendMessage(
  conversationId: string,
  text: string | MessageTemplate,
  { csrfToken, idempotencyKey, signal, onAccepted, onDelta }: SendOptions,
): Promise<Message> {
  const controller = new AbortController();
  const abort = () => controller.abort();
  signal.addEventListener('abort', abort);
  // 벽시계로 재면 폰이 잠든 시간까지 침묵으로 세어, 깨자마자 살아 있는 연결을 끊는다
  let silentChecks = 0;
  const watch = setInterval(() => ++silentChecks >= MAX_SILENT_CHECKS && abort(), SILENCE_CHECK_MS);

  let status: number | null = null;
  try {
    const response = await fetch(`/api/v1/conversations/${conversationId}/messages`, {
      ...postJson(typeof text === 'string' ? { text } : { template: text }, { 'X-CSRF-Token': csrfToken, 'Idempotency-Key': idempotencyKey }),
      signal: controller.signal,
    });
    status = response.status;
    if (!response.ok) {
      const seconds = Number(response.headers.get('Retry-After'));
      throw errorFrom(status, await response.json().catch(() => null), seconds > 0 ? seconds : null);
    }
    for await (const { event, data } of readEvents(response.body!, () => (silentChecks = 0))) {
      if (event === 'accepted') onAccepted(JSON.parse(data) as AnswerAccepted);
      else if (event === 'delta') onDelta((JSON.parse(data) as { text: string }).text);
      else if (event === 'finished') return (JSON.parse(data) as { message: Message }).message;
    }
    throw new ApiError(status, null);
  } catch (error) {
    throw error instanceof ApiError ? error : new ApiError(status, null);
  } finally {
    clearInterval(watch);
    signal.removeEventListener('abort', abort);
    // 읽지 못한 사건에서 멈췄어도 연결을 남기지 않는다
    abort();
  }
}

/** 조각은 글자나 줄 중간에서도 잘려 온다. `:` 로 시작하는 줄은 살아 있다는 표시라 읽고 버린다. */
async function* readEvents(body: ReadableStream<Uint8Array>, onBytes: () => void) {
  const reader = body.getReader();
  const decoder = new TextDecoder();
  let rest = '';
  let event = '';
  let data: string[] = [];
  while (true) {
    const { done, value } = await reader.read();
    if (done) return;
    onBytes();
    const lines = (rest + decoder.decode(value, { stream: true })).split('\n');
    rest = lines.pop()!;
    for (const raw of lines) {
      const line = raw.endsWith('\r') ? raw.slice(0, -1) : raw;
      if (line === '') {
        if (data.length > 0) yield { event, data: data.join('\n') };
        event = '';
        data = [];
      } else {
        const colon = line.indexOf(':');
        const field = colon < 0 ? line : line.slice(0, colon);
        const content = colon < 0 ? '' : line.slice(colon + (line[colon + 1] === ' ' ? 2 : 1));
        if (field === 'event') event = content;
        else if (field === 'data') data.push(content);
      }
    }
  }
}
