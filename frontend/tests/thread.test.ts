import { describe, expect, it } from 'vitest';
import { addMessages, merge, toThread, type Thread } from '@/conversations/thread';
import { answer, conversation, detail as page, question, streaming } from './conversation-helpers';

const thread = (messages: Thread['messages'], olderCursor: string | null = null): Thread => ({
  conversation: conversation(),
  messages,
  olderCursor,
});
const detail = (...args: Parameters<typeof page>) => toThread(page(...args));
const seqs = ({ messages }: Thread) => messages.map(({ seq }) => seq);

describe('대화 합치기', () => {
  it('끝난 답변을 늦게 온 받는 중 상태로 되돌리지 않는다', () => {
    const before = thread([question(1), answer(2, '전체 글')]);
    expect(merge(before, detail([question(1), streaming(2, '전체 글보다 긴 중간 글')])).messages).toEqual(before.messages);
    expect(addMessages(before, [streaming(2, '전체')]).messages).toEqual(before.messages);
  });

  it('둘 다 받는 중이면 긴 글을 남기고 중지 요청은 잃지 않는다', () => {
    const stopping = streaming(2, '받은');
    stopping.answer!.stopRequested = true;
    const [, merged] = addMessages(thread([question(1), streaming(2, '받은 글이 더 길다')]), [stopping]).messages;
    expect(merged).toMatchObject({ text: '받은 글이 더 길다', answer: { stopRequested: true } });
    expect(addMessages(thread([question(1), stopping]), [streaming(2, '받은 글')]).messages[1]).toMatchObject({
      text: '받은 글',
      answer: { stopRequested: true },
    });
  });

  it('끝난 답변은 짧아도 받는 중인 글을 대신한다', () => {
    const done = answer(2, '짧다', { state: 'STOPPED' });
    expect(addMessages(thread([question(1), streaming(2, '받은 글이 더 길다')]), [done]).messages[1]).toEqual(done);
  });

  it('이전 메시지를 앞에 붙이고, 최근 쪽을 다시 읽어도 읽은 만큼 남는다', () => {
    const recent = merge(undefined, detail([question(3), answer(4, '답')], {}, '3'));
    expect(recent.olderCursor).toBe('3');
    const all = merge(recent, detail([question(1), answer(2, '답')]));
    expect([seqs(all), all.olderCursor]).toEqual([[1, 2, 3, 4], null]);
    const again = merge(all, detail([question(3), answer(4, '답'), question(5), streaming(6)], {}, '3'));
    expect([seqs(again), again.olderCursor]).toEqual([[1, 2, 3, 4, 5, 6], null]);
  });

  it('사이가 비면 앞쪽을 버리고 새 쪽의 cursor 를 쓴다', () => {
    const next = merge(thread([question(1), answer(2, '답')]), detail([question(7), answer(8, '답')], {}, '7'));
    expect([seqs(next), next.olderCursor]).toEqual([[7, 8], '7']);
    const before = thread([question(1), answer(2, '답')]);
    expect(addMessages(before, [question(5), streaming(6)])).toBe(before);
  });

  it('이전 쪽을 읽는 사이 앞쪽을 버렸으면, 늦게 온 이전 쪽을 붙이지 않는다', () => {
    const before = thread([question(51), answer(52, '답')], '51');
    const late = merge(before, detail([question(1), answer(2, '답')]));
    expect([seqs(late), late.olderCursor]).toEqual([[51, 52], '51']);
    expect(late.messages).toBe(before.messages);
  });

  it('빈 대화를 늦게 읽어도 그사이 접수된 메시지가 남는다', () => {
    const before = thread([question(1), streaming(2)]);
    expect(seqs(merge(before, detail([])))).toEqual([1, 2]);
    expect(seqs(addMessages(thread([]), [question(1), streaming(2)]))).toEqual([1, 2]);
  });
});
