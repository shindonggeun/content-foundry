import { postJson, request } from './client';
import type { components } from './schema.gen';

type Schemas = components['schemas'];
export type Notification = Schemas['Notification'];
export type NotificationKind = Schemas['NotificationKind'];
export type NotificationSettings = Schemas['NotificationSettings'];
export type QuietHours = Schemas['QuietHours'];
export type PushSubscriptionList = Schemas['PushSubscriptionList'];
export type RegisteredDevice = Schemas['PushSubscription'];

const SETTINGS = '/api/v1/notification-settings';
const SUBSCRIPTIONS = '/api/v1/push-subscriptions';

const change = (method: 'PUT' | 'DELETE', csrfToken: string): RequestInit => ({ method, headers: { 'X-CSRF-Token': csrfToken } });
const putJson = (body: unknown, csrfToken: string): RequestInit => ({
  ...postJson(body, { 'X-CSRF-Token': csrfToken }),
  method: 'PUT',
});

/** 알림 하나를 읽는 경로는 이것뿐이다. 몇 번을 보내도 처음 읽은 시각이 온다. */
export const readNotification = (notificationId: string, csrfToken: string, signal: AbortSignal) =>
  request<Notification>(`/api/v1/notifications/${notificationId}/read`, { ...change('PUT', csrfToken), signal });

export const getNotificationSettings = (signal: AbortSignal) => request<NotificationSettings>(SETTINGS, { signal });

export const setMuted = (kind: NotificationKind, muted: boolean, csrfToken: string) =>
  request<void>(`${SETTINGS}/muted-kinds/${kind}`, change(muted ? 'PUT' : 'DELETE', csrfToken));

export const setQuietHours = (body: QuietHours, csrfToken: string) =>
  request<QuietHours>(`${SETTINGS}/quiet-hours`, putJson(body, csrfToken));

export const clearQuietHours = (csrfToken: string) => request<void>(`${SETTINGS}/quiet-hours`, change('DELETE', csrfToken));

export const listPushSubscriptions = (signal?: AbortSignal) => request<PushSubscriptionList>(SUBSCRIPTIONS, { signal });

export const registerPushSubscription = (body: Schemas['PushSubscriptionRegister'], csrfToken: string) =>
  request<RegisteredDevice>(SUBSCRIPTIONS, putJson(body, csrfToken));

export const removePushSubscription = (subscriptionId: string, csrfToken: string, signal?: AbortSignal) =>
  request<void>(`${SUBSCRIPTIONS}/${subscriptionId}`, { ...change('DELETE', csrfToken), signal });
