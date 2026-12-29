import type { AnswerAccepted, Conversation, ConversationDetail, Message } from '@/api/conversations';
import { CHANNEL_ID, reply } from './helpers';

export const CONVERSATION_ID = '5a4b3c2d-1111-4222-8333-999988887777';
export const CONTENT_ID = '6b5c4d3e-2222-4333-8444-111122223333';
const AT = '2026-10-01T03:04:05.123456Z';

export const conversation = (values: Partial<Conversation> = {}): Conversation => ({
  conversationId: CONVERSATION_ID,
  channelId: CHANNEL_ID,
  contentId: null,
  title: '첫 대화',
  createdBy: 'user-1',
  messageCount: 0,
  createdAt: AT,
  lastMessageAt: null,
  ...values,
});

export const question = (seq: number, text = `질문 ${seq}`): Message => ({
  messageId: `message-${seq}`,
  seq,
  role: 'USER',
  text,
  createdAt: AT,
  template: null,
  answer: null,
});

export const answer = (seq: number, text: string, values: Partial<NonNullable<Message['answer']>> = {}): Message => ({
  messageId: `message-${seq}`,
  seq,
  role: 'ASSISTANT',
  text,
  createdAt: AT,
  template: null,
  answer: {
    state: 'COMPLETED',
    reason: null,
    provider: 'CHATGPT',
    model: 'gpt-test',
    omittedMessages: 0,
    stopRequested: false,
    finishedAt: AT,
    importedFrom: null,
    ...values,
  },
});

export const streaming = (seq: number, text = '') => answer(seq, text, { state: 'STREAMING', finishedAt: null });

export const detail = (messages: Message[], values: Partial<Conversation> = {}, nextCursor: string | null = null): ConversationDetail => ({
  conversation: conversation({ messageCount: messages.length, ...values }),
  messages,
  nextCursor,
});

export const detailReply = (...args: Parameters<typeof detail>) => reply(200, detail(...args));

export const frame = (event: string, data: unknown) => `event: ${event}\ndata: ${JSON.stringify(data)}\n\n`;

/** 테스트가 조각을 하나씩 흘려보내는 답변. 요청을 끊으면 브라우저처럼 읽기가 실패한다. */
export function answerStream() {
  let controller!: ReadableStreamDefaultController<Uint8Array>;
  const body = new ReadableStream<Uint8Array>({ start: (created) => void (controller = created) });
  const write = (chunk: string | Uint8Array) => controller.enqueue(typeof chunk === 'string' ? new TextEncoder().encode(chunk) : chunk);
  return {
    respond: ({ signal }: RequestInit) => {
      signal?.addEventListener('abort', () => {
        try {
          controller.error(new DOMException('끊음', 'AbortError'));
        } catch {
          // 이미 닫힌 스트림
        }
      });
      return new Response(body, { status: 200, headers: { 'Content-Type': 'text/event-stream' } });
    },
    write,
    accepted: (userMessage: Message, reply: Message) => write(frame('accepted', { userMessage, answer: reply } satisfies AnswerAccepted)),
    delta: (text: string) => write(frame('delta', { text })),
    finished: (message: Message) => write(frame('finished', { message })),
    close: () => controller.close(),
    cut: () => controller.error(new TypeError('network error')),
  };
}
