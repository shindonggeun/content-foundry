import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import type { ProviderConnection } from '@/api/client';
import type { Message } from '@/api/conversations';
import { useAnswers } from '@/conversations/answers';
import { useSession } from '@/session/auth-gate';
import { localTime } from './file-parts';
import { chatGptQuery } from './use-chatgpt';
import { useNow } from './use-now';

const CONNECTIONS: Record<ProviderConnection['status'], string> = {
  CONNECTED: 'ChatGPT 연결됨',
  RELOGIN_REQUIRED: 'ChatGPT 에 다시 로그인해야 합니다',
  DISCONNECTED: 'ChatGPT 가 연결되지 않았습니다',
};

const RECENT_MS = 24 * 3_600_000;

/** 한도를 묻는 API 는 없다. 서버가 거절하며 알린 시각까지만 지금 상태로 알리고, 마지막 답변의 이유는 지난 일로 적는다. */
export function GptStatus({ lastAnswer }: { lastAnswer: Message | undefined }) {
  const { user } = useSession();
  const { limitUntil } = useAnswers();
  const now = useNow();
  const answer = lastAnswer?.answer;
  const limited = limitUntil !== null && limitUntil > now;
  const limitedAt = answer?.reason === 'LIMIT_REACHED' ? answer.finishedAt : null;

  return (
    <div className="flex flex-col gap-1 text-sm">
      {limited && (
        <p className="font-semibold text-danger">
          GPT 사용 한도에 닿았습니다. {localTime(new Date(limitUntil).toISOString())}부터 다시 보낼 수 있습니다
        </p>
      )}
      {!limited && limitedAt && now - Date.parse(limitedAt) < RECENT_MS && (
        <p>마지막 답변이 GPT 사용 한도에 닿아 끝났습니다({localTime(limitedAt)})</p>
      )}
      {answer?.provider === 'FAKE' ? (
        <p>시험용 공급사를 쓰고 있습니다. GPT 를 부르지 않습니다</p>
      ) : (
        // 화면 안내일 뿐이다. 권한은 서버가 403 으로 판단한다
        user.admin && <Connection userId={user.userId} />
      )}
    </div>
  );
}

function Connection({ userId }: { userId: string }) {
  const { data, error } = useQuery(chatGptQuery(userId));
  return (
    <p className="flex flex-wrap items-center gap-x-3">
      {data && <span className={data.status === 'CONNECTED' ? undefined : 'font-semibold text-danger'}>{CONNECTIONS[data.status]}</span>}
      {!data && <span>{error ? '연결 상태를 확인하지 못했습니다' : '연결 상태를 불러오는 중입니다'}</span>}
      <Link href="/connections" className="inline-flex min-h-11 items-center underline decoration-line underline-offset-4 hover:decoration-ink">
        연결 관리
      </Link>
    </p>
  );
}
