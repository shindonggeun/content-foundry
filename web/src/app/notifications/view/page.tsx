import { NotificationView } from '@/components/notification-view';

/** `/notifications/<알림 ID>` 가 여기로 온다(next.config.ts 의 rewrites). */
export default function NotificationPage() {
  return <NotificationView />;
}
