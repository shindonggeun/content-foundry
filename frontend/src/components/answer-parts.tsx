import { memo, useState } from 'react';
import type { AnswerReason, AnswerState, ImportedFrom, Message } from '@/api/conversations';
import { AnswerMarkdown } from './answer-markdown';
import { localTime } from './file-parts';
import { button } from './styles';

// 계약에 값이 늘면 여기서 타입 검사가 실패한다
export const ANSWER_STATES: Record<AnswerState, string> = {
  STREAMING: '답변을 받는 중입니다',
  COMPLETED: '답변 완료',
  STOPPED: '중지했습니다. 끝까지 받은 답변이 아닙니다',
  INTERRUPTED: '도중에 끊겼습니다. 끝까지 받은 답변이 아닙니다',
  FAILED: '답변을 받지 못했습니다',
};

type Reason = { text: string; /** 공급사가 답을 만들기 전에 끝난 것이 확실하다. */ unused?: true };

const REASONS: Record<AnswerReason, Reason> = {
  NOT_CONNECTED: { text: 'ChatGPT 가 연결되지 않았습니다', unused: true },
  RELOGIN_REQUIRED: { text: 'ChatGPT 에 다시 로그인해야 합니다', unused: true },
  NOT_OWNER: { text: 'ChatGPT 를 연결한 사람만 쓸 수 있습니다', unused: true },
  OWNER_INACTIVE: { text: 'ChatGPT 를 연결한 사람의 계정이 꺼져 있습니다', unused: true },
  CONSENT_REQUIRED: { text: 'ChatGPT 를 연결한 사람의 동의가 필요합니다', unused: true },
  TOKEN_UNAVAILABLE: { text: 'ChatGPT 인증을 지금 확인하지 못했습니다. 잠시 뒤 다시 보내세요', unused: true },
  NOT_ELIGIBLE: { text: '연결한 ChatGPT 계정으로는 쓸 수 없습니다', unused: true },
  LIMIT_REACHED: { text: 'GPT 사용 한도에 닿았습니다' },
  REJECTED: { text: 'GPT 가 요청을 받지 않았습니다' },
  PROVIDER_ERROR: { text: 'GPT 에서 오류가 났습니다' },
  REFUSED: { text: 'GPT 가 답하기를 거절했습니다' },
  INCOMPLETE: { text: 'GPT 가 답변을 다 만들지 못했습니다' },
  TOOL_LIMIT: { text: 'GPT 가 검색과 원문 읽기만 되풀이해 답변을 끝내지 못했습니다' },
  TOO_LONG: { text: '답변이 저장할 수 있는 길이를 넘었습니다' },
  NOT_SENT: { text: 'GPT 에 보내기 전에 연결이 끊겼습니다', unused: true },
  CLIENT_DISCONNECTED: { text: '받던 화면의 연결이 끊겼습니다' },
  RESPONSE_LOST: { text: 'GPT 의 응답이 끊겨 어디까지 처리했는지 모릅니다' },
  SERVER_STOPPED: { text: '서버가 멈췄습니다' },
};

/** 가져온 사람이 고른 값이다. 서버도 확인하지 않는다. */
const IMPORTED_FROM: Record<ImportedFrom, string> = {
  CHATGPT: '사람이 ChatGPT 에서 가져온 답변',
  GEMINI: '사람이 Gemini 에서 가져온 답변',
  OTHER: '사람이 다른 서비스에서 가져온 답변',
};

/** 가져온 답변의 공급사와 모델은 모르는 값이라 null 이다. */
const sourceOf = (answer: NonNullable<Message['answer']>) => {
  if (answer.importedFrom) return IMPORTED_FROM[answer.importedFrom];
  return answer.provider === 'FAKE' ? '시험용 답변. GPT 가 아닙니다' : answer.model;
};

/** 이유는 마지막 요청의 것이다. 받은 글이 있으면 검색 도구를 쓰느라 앞서 보낸 요청이 사용량을 썼다. */
export const mayHaveUsedQuota = ({ text, answer }: Message) =>
  text !== '' || !(answer?.reason && REASONS[answer.reason].unused);

/** 서식이 아닌 원문을 복사한다. */
function CopyAnswer({ text }: { text: string }) {
  const [copied, setCopied] = useState<boolean | null>(null);
  // HTTPS 나 localhost 가 아니면 없다
  const clipboard = navigator.clipboard as Clipboard | undefined;
  if (!clipboard) return null;

  const copy = () =>
    clipboard.writeText(text).then(
      () => setCopied(true),
      () => setCopied(false),
    );

  return (
    <div className="flex flex-wrap items-center gap-2">
      <button type="button" className={button} onClick={() => void copy()}>
        답변 복사
      </button>
      {/* 화면의 상태 알림(role=status)은 하나만 둔다 */}
      <span aria-live="polite" className="text-sm text-muted">
        {copied !== null && (copied ? '복사했습니다' : '복사하지 못했습니다')}
      </span>
    </div>
  );
}

/** 이어 받는 중에는 마지막 답변만 다시 그린다. */
export const MessageItem = memo(function MessageItem({ message }: { message: Message }) {
  const { role, text, createdAt, answer } = message;
  return (
    <li className={`flex flex-col gap-2 ${role === 'USER' ? 'ml-10 rounded-2xl bg-surface p-4' : 'py-2'}`}>
      <p className="text-sm text-muted">
        <span className="font-semibold">{role === 'USER' ? '질문' : '답변'}</span> <time dateTime={createdAt}>{localTime(createdAt)}</time>
      </p>
      {answer && answer.omittedMessages !== null && answer.omittedMessages > 0 && (
        <p className="text-sm text-muted">앞 메시지 {answer.omittedMessages}개는 길이나 빈 답변 때문에 함께 보내지 않았습니다</p>
      )}
      {text &&
        (role === 'USER' ? (
          <div className="leading-7 break-words whitespace-pre-wrap">{text}</div>
        ) : (
          <AnswerMarkdown text={text} streaming={answer?.state === 'STREAMING'} />
        ))}
      {answer && (
        <>
          <p className={answer.state === 'COMPLETED' || answer.state === 'STREAMING' ? 'text-sm text-muted' : 'font-semibold text-danger'}>
            {ANSWER_STATES[answer.state]}
            {answer.reason && `. ${REASONS[answer.reason].text}`}
          </p>
          <p className="text-sm break-all text-muted">{sourceOf(answer)}</p>
          {text && answer.state !== 'STREAMING' && <CopyAnswer text={text} />}
        </>
      )}
    </li>
  );
});
