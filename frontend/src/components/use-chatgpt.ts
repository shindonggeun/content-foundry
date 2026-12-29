import { queryOptions } from '@tanstack/react-query';
import { getChatGpt } from '@/api/client';

/** 관리자만 읽을 수 있다. */
export const chatGptQuery = (userId: string) =>
  queryOptions({ queryKey: ['chatgpt', userId], queryFn: ({ signal }) => getChatGpt(signal) });
