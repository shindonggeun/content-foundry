import { QueryClient } from '@tanstack/react-query';
import { expect, it } from 'vitest';
import { threadQuery } from '@/conversations/answers';
import { addMessages, type Thread } from '@/conversations/thread';
import { CONVERSATION_ID, detailReply, question, streaming } from './conversation-helpers';
import { stubApi } from './helpers';

it('조회가 끝나는 어느 순간에 조각이 와도 받은 글을 옛 글로 덮지 않는다', async () => {
  stubApi({ [`GET /api/v1/conversations/${CONVERSATION_ID}`]: () => detailReply([question(1), streaming(2)]) });
  const query = threadQuery('user-1', CONVERSATION_ID);
  const kept: string[] = [];
  for (let ticks = 0; ticks < 60; ticks++) {
    const client = new QueryClient();
    await client.fetchQuery(query);
    const reading = client.fetchQuery(query);
    for (let tick = 0; tick < ticks; tick++) await Promise.resolve();
    client.setQueryData<Thread>(query.queryKey, (thread) => thread && addMessages(thread, [streaming(2, '안녕하세요')]));
    await reading;
    kept.push(client.getQueryData<Thread>(query.queryKey)!.messages[1].text);
  }
  expect(new Set(kept)).toEqual(new Set(['안녕하세요']));
});
