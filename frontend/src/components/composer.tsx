import { useId, type KeyboardEvent } from 'react';
import type { Activity } from '@/conversations/answers';
import { draftKey, useDraft, writeDraft } from '@/conversations/drafts';
import { input, primaryButton } from './styles';

const MAX_CHARS = 10_000;
const WARN_CHARS = 9_000;

type Props = {
  userId: string;
  conversationId: string;
  step: Activity['step'] | null;
  /** 앞 답변이 끝나지 않았다. 다음 글은 쓸 수 있지만 서버가 받지 않는다. */
  answering: boolean;
  onSend: (text: string, key: string) => void;
};

export function Composer({ userId, conversationId, step, answering, onSend }: Props) {
  const id = useId();
  const { text } = useDraft(userId, conversationId);
  // 서버처럼 이모지도 한 글자로 센다
  const left = MAX_CHARS - [...text].length;
  const sending = step === 'sending';
  const sendable = !sending && !answering && text.trim() !== '' && left >= 0;

  const submit = () => {
    if (sendable) onSend(text, draftKey(userId, conversationId, text));
  };
  const onKeyDown = (event: KeyboardEvent) => {
    // 조합 중인 Enter 는 글자를 확정하는 것이다
    if (event.key !== 'Enter' || !(event.ctrlKey || event.metaKey) || event.nativeEvent.isComposing) return;
    event.preventDefault();
    submit();
  };

  return (
    <form
      className="flex min-w-0 flex-1 flex-col gap-2"
      onSubmit={(event) => {
        event.preventDefault();
        submit();
      }}
    >
      <label htmlFor={id} className="sr-only">
        메시지
      </label>
      <textarea
        id={id}
        rows={2}
        className={`${input} field-sizing-content max-h-[30dvh] min-h-18 resize-none py-2`}
        placeholder="메시지를 쓰세요"
        value={text}
        readOnly={sending}
        aria-invalid={left < 0}
        aria-describedby={`${id}-hint`}
        onChange={(event) => writeDraft(userId, conversationId, event.target.value)}
        onKeyDown={onKeyDown}
      />
      <div className="flex items-center gap-3">
        <p id={`${id}-hint`} className={`min-w-0 flex-1 text-sm ${left < 0 ? 'text-danger' : 'text-muted'}`}>
          {left < 0 && `${-left}자를 줄여야 보낼 수 있습니다`}
          {left >= 0 && left <= MAX_CHARS - WARN_CHARS && `${left}자 더 쓸 수 있습니다`}
          {left > MAX_CHARS - WARN_CHARS && <span className="hidden sm:inline">Ctrl+Enter 로 보냅니다</span>}
        </p>
        <button type="submit" className={primaryButton} disabled={!sendable}>
          {sending ? '보내는 중' : '보내기'}
        </button>
      </div>
    </form>
  );
}
