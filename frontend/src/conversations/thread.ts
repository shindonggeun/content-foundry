import type { Conversation, ConversationDetail, Message } from '@/api/conversations';

export type Thread = {
  conversation: Conversation;
  /** 오래된 순이고 빈 seq 가 없다. */
  messages: Message[];
  /** 더 앞쪽 메시지가 없으면 null. */
  olderCursor: string | null;
};

export const isStreaming = (message: Message | undefined) => message?.answer?.state === 'STREAMING';

/** 읽기, 스트림, 중지의 응답은 순서 없이 온다. 끝난 답변을 받는 중으로 되돌리거나 받은 글을 줄이지 않는다. */
function newer(before: Message | undefined, next: Message): Message {
  if (!before?.answer || !next.answer || !isStreaming(next)) return next;
  if (!isStreaming(before)) return before;
  const longer = next.text.length >= before.text.length ? next : before;
  const stopRequested = before.answer.stopRequested || next.answer.stopRequested;
  return { ...longer, answer: { ...longer.answer!, stopRequested } };
}

function combine(before: Message[], next: Message[]): Message[] {
  const bySeq = new Map(before.map((message) => [message.seq, message]));
  for (const message of next) bySeq.set(message.seq, newer(bySeq.get(message.seq), message));
  return [...bySeq.values()].sort((a, b) => a.seq - b.seq);
}

/** 앞에 모르는 메시지가 있으면 넣지 않는다. 다시 읽어야 채워진다. */
export function addMessages(thread: Thread, messages: Message[]): Thread {
  const last = thread.messages.at(-1)?.seq ?? 0;
  return messages[0].seq > last + 1 ? thread : { ...thread, messages: combine(thread.messages, messages) };
}

export const toThread = ({ conversation, messages, nextCursor }: ConversationDetail): Thread => ({ conversation, messages, olderCursor: nextCursor });

export function merge(before: Thread | undefined, next: Thread): Thread {
  if (!before || before.messages.length === 0) return next;
  const { conversation, messages } = next;
  if (messages.length === 0) return { ...before, conversation };
  // 오래 떠나 있어 사이가 비었다. 앞쪽을 남기면 빠진 메시지가 없는 것처럼 보인다
  if (messages[0].seq > before.messages.at(-1)!.seq + 1) return next;
  // 이전 쪽을 읽는 사이 앞쪽을 버렸다
  if (messages.at(-1)!.seq < before.messages[0].seq - 1) return before;
  return {
    conversation,
    messages: combine(before.messages, messages),
    olderCursor: messages[0].seq <= before.messages[0].seq ? next.olderCursor : before.olderCursor,
  };
}
