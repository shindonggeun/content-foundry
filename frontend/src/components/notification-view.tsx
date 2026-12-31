'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { usePathname } from 'next/navigation';
import { readNotification, type Notification, type NotificationKind } from '@/api/notifications';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, recheckSession } from '@/session/session';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, heading, section } from './styles';

// 계약에 종류가 늘면 여기서 타입 검사가 실패한다
export const NOTIFICATION_KINDS: Record<NotificationKind, string> = {
  FIRST_REVIEW_READY: '1차 확인 대기',
  SECOND_REVIEW_READY: '2차 확인 대기',
  PRODUCTION_STOPPED: '제작 중단',
  RELOGIN_REQUIRED: '외부 서비스 다시 로그인',
  QUOTA_OR_CREDIT: '한도나 크레딧 확인',
  PUBLISHED: '공개 완료',
};

/** 콘텐츠의 확인을 기다리는 알림이 여는 화면. */
const REVIEWS: Partial<Record<NotificationKind, { path: string; name: string }>> = {
  FIRST_REVIEW_READY: { path: 'first-review', name: '1차 확인 열기' },
  SECOND_REVIEW_READY: { path: 'final-review', name: '2차 확인 열기' },
};

const SUBJECTS: Record<Exclude<Notification['subjectType'], 'NONE'>, string> = { CONTENT: '콘텐츠', JOB: '작업' };

export function NotificationView() {
  // 서버가 그린 HTML 의 경로는 /notifications/view 지만, 이 화면은 로그인을 확인한 뒤 브라우저에서만 그린다
  const notificationId = usePathname()?.split('/').pop() ?? '';
  return (
    <>
      <h1 className={heading}>알림</h1>
      {UUID.test(notificationId) ? (
        <Details key={notificationId} notificationId={notificationId} />
      ) : (
        <p>알림을 찾을 수 없습니다. 주소를 확인하세요</p>
      )}
      <Link href="/notifications/settings" className={button}>
        알림 설정
      </Link>
    </>
  );
}

function Details({ notificationId }: { notificationId: string }) {
  const client = useQueryClient();
  const { user } = useSession();
  const { data, error, refetch } = useQuery({
    queryKey: ['notification', user.userId, notificationId],
    queryFn: ({ signal }) => readNotification(notificationId, currentCsrfToken(client), signal),
    // 내용과 처음 읽은 시각은 바뀌지 않는다. 탭으로 돌아올 때마다 읽음을 다시 보내지 않는다
    staleTime: Infinity,
  });

  if (error?.status === 404) return <p role="alert">없거나 지금 볼 수 없는 알림입니다. 생긴 지 90일이 지난 알림은 지워집니다.</p>;
  if (error) {
    const retry = async () => {
      // 다른 탭에서 다시 로그인했으면 새 토큰을 받은 뒤 보낸다
      await recheckSession(client, error);
      await refetch();
    };
    return (
      <ErrorNotice error={error}>
        <button type="button" className={button} onClick={() => void retry()}>
          다시 시도
        </button>
      </ErrorNotice>
    );
  }
  if (!data) return <p role="status">알림을 불러오는 중입니다</p>;

  const { kind, text, occurredAt, readAt, subjectType, subjectId } = data;
  const review = subjectType === 'CONTENT' ? REVIEWS[kind] : undefined;
  return (
    <section aria-label={NOTIFICATION_KINDS[kind]} className={`${section} items-start`}>
      <p className="text-sm text-muted">{NOTIFICATION_KINDS[kind]}</p>
      <p className="font-semibold break-words">{text}</p>
      <p className="text-sm text-muted">
        생긴 시각 <time dateTime={occurredAt}>{localTime(occurredAt)}</time>
      </p>
      {readAt !== null && (
        <p className="text-sm text-muted">
          읽음, 처음 읽은 시각 <time dateTime={readAt}>{localTime(readAt)}</time>
        </p>
      )}
      {review ? (
        <Link href={`/contents/${review.path}?id=${subjectId}`} className={button}>
          {review.name}
        </Link>
      ) : subjectType !== 'NONE' && (
        <p>
          여기서 여는 확인 화면은 아직 없습니다. {SUBJECTS[subjectType]} ID{' '}
          <code className="break-all select-all">{subjectId}</code>
        </p>
      )}
      {kind === 'RELOGIN_REQUIRED' && user.admin && (
        <Link href="/connections" className={button}>
          계정 연결 확인
        </Link>
      )}
    </section>
  );
}
