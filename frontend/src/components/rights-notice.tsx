import type { ApiError } from '@/api/client';
import type { RightsRecord } from '@/sounds/track';
import { ErrorNotice } from './error-notice';
import { RightsFacts, type RightsNames } from './sound-parts';
import { alertBox, button } from './styles';

/** record 는 알린 때의 마지막 기록이다. 읽지 못했으면 undefined 다. */
export type Notice =
  | { is: 'unread' | 'unknown'; error: ApiError }
  /** 화면을 떠났다 돌아와 확인했으면 오류가 남아 있지 않다. */
  | { is: 'refused' | 'absent'; error: ApiError | null }
  | { is: 'left' }
  | { is: 'other'; error: ApiError | null; record: RightsRecord | null | undefined }
  | { is: 'conflict' | 'stale'; error: ApiError; record: RightsRecord | null | undefined }
  | { is: 'changed' | 'replayed'; record: RightsRecord | null | undefined };

const MESSAGES: Record<Notice['is'], string> = {
  refused: '보낸 내용은 기록되지 않았습니다. 입력은 그대로 있습니다.',
  unread: '보내기 전에 마지막 기록을 다시 읽지 못해 보내지 않았습니다. 입력은 그대로 있습니다.',
  absent: '다시 읽어 보니 아직 기록되지 않았습니다. 그대로 다시 누르면 중복 없이 기록합니다.',
  left: '앞서 보낸 권리 기록의 결과를 확인하지 못했습니다. 다시 보내지 말고 확인하세요.',
  unknown: '기록됐는지 알 수 없습니다. 다시 읽지도 못했습니다. 다시 보내지 말고 확인하세요.',
  other: '다시 읽어 보니 새 기록이 있습니다. 앞서 보낸 내용이 기록됐는지는 알 수 없습니다.',
  conflict: '앞서 보낸 내용이 이미 기록됐습니다. 고친 내용은 기록되지 않았습니다.',
  changed: '이 폼을 연 뒤 새 권리 기록이 남아 보내지 않았습니다.',
  stale: '보내는 사이 새 권리 기록이 남아 기록되지 않았습니다. 입력은 그대로 있습니다.',
  replayed: '앞서 보낸 내용이 이미 기록됐고 그 뒤에 다른 기록이 남았습니다. 이번에는 새로 기록되지 않았습니다.',
};

/** 거두기처럼 같은 요청을 다시 보내도 되는 것에는 확인만 하라고 하지 않는다. */
const RESENDABLE = '기록됐는지 알 수 없습니다. 같은 내용으로 다시 보내도 한 번만 기록됩니다.';

type Props = {
  notice: Notice | null;
  names: RightsNames;
  busy: boolean;
  onCheck: () => void;
  onResend?: () => void;
};

export function RightsNotice({ notice, names, busy, onCheck, onResend }: Props) {
  if (!notice) return null;
  const unknown = notice.is === 'unknown' || notice.is === 'left';
  const error = 'error' in notice ? notice.error : null;
  const content = (
    <>
      {error?.code === 'CHANNEL_ACCESS_DENIED' && (
        <p>권리 기록은 이 채널의 REVIEWER 이상만 할 수 있습니다.</p>
      )}
      <p>{unknown && onResend ? RESENDABLE : MESSAGES[notice.is]}</p>
      {'record' in notice &&
        (notice.record ? (
          <div className="flex w-full flex-col gap-2">
            <p className="font-medium">지금 마지막 기록</p>
            <RightsFacts rights={notice.record} names={names} />
            <p>이 기록을 확인하고, 그래도 기록하려면 내용을 다시 확인하세요.</p>
          </div>
        ) : (
          notice.record === undefined && <p>지금 마지막 기록을 읽지 못했습니다.</p>
        ))}
      {unknown && (
        <button
          type="button"
          className={`${button} aria-disabled:opacity-60`}
          aria-disabled={busy}
          onClick={onCheck}
        >
          {busy ? '확인하는 중' : '다시 확인'}
        </button>
      )}
      {unknown && onResend && !busy && (
        <button type="button" className={button} onClick={onResend}>
          같은 내용으로 다시 보내기
        </button>
      )}
    </>
  );
  if (error) return <ErrorNotice error={error}>{content}</ErrorNotice>;
  return (
    <div role="alert" className={alertBox}>
      {content}
    </div>
  );
}
