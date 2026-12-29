'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useId, useRef } from 'react';
import { listDevices, revokeDevice, type Device } from '@/api/client';
import { forgetDrafts } from '@/conversations/drafts';
import { forgetPush } from '@/push/device';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, replaceSession } from '@/session/session';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button } from './styles';

/** 서버가 최근에 로그인한 것부터 이만큼만 준다. */
const DEVICE_LIMIT = 50;

export function DeviceList() {
  const { user } = useSession();
  const list = useRef<HTMLUListElement>(null);
  const devices = useQuery({ queryKey: ['devices', user.userId], queryFn: ({ signal }) => listDevices(signal) });
  const items = devices.data?.items;

  return (
    <>
      {devices.isPending && <p role="status">로그인된 기기를 불러오는 중입니다</p>}
      {items && (
        <ul ref={list} tabIndex={-1} aria-labelledby="devices" className="flex flex-col gap-3">
          {items.map((device) => (
            <DeviceItem key={device.sessionId} device={device} onEnded={() => list.current?.focus()} />
          ))}
        </ul>
      )}
      {items && items.length >= DEVICE_LIMIT && (
        <p>최근에 로그인한 {DEVICE_LIMIT}개까지만 보입니다. 더 있을 수 있습니다.</p>
      )}
      {devices.error && (
        <ErrorNotice error={devices.error}>
          <button type="button" className={button} onClick={() => void devices.refetch()}>
            다시 시도
          </button>
        </ErrorNotice>
      )}
    </>
  );
}

function DeviceItem({ device, onEnded }: { device: Device; onEnded: () => void }) {
  const client = useQueryClient();
  const { mfa } = useSession();
  const agentId = useId();
  const { sessionId, current, createdAt, expiresAt, mfaVerified, userAgent, clientAddress } = device;
  const reload = () => void client.invalidateQueries({ queryKey: ['devices'] });
  const ended = () => {
    // 이 항목이 목록에서 사라지므로 초점을 남길 곳으로 옮긴다
    onEnded();
    reload();
  };

  return (
    <li className="flex flex-col gap-2 rounded-lg border border-line bg-panel p-4">
      {current && <p className="font-semibold">지금 이 기기</p>}
      {/* 로그인할 때 보낸 쪽이 정한 글자다. 글자로만 보인다 */}
      <p id={agentId} className="break-all">{userAgent ?? '브라우저 알 수 없음'}</p>
      <p className="text-sm break-all text-muted">접속 주소 {clientAddress ?? '알 수 없음'}</p>
      <p className="text-sm text-muted">
        로그인 <time dateTime={createdAt}>{localTime(createdAt)}</time> · 만료{' '}
        <time dateTime={expiresAt}>{localTime(expiresAt)}</time>
      </p>
      <p className="text-sm text-muted">
        {mfaVerified ? '2단계 인증 확인함' : mfa.enrolled ? '비밀번호만 맞음. 2단계 인증을 통과하지 못함' : '2단계 인증 없이 로그인함'}
      </p>
      <ConfirmedAction
        label={current ? '지금 이 기기 로그아웃' : `${localTime(createdAt)}에 로그인한 기기 로그아웃`}
        describedBy={agentId}
        send={async (csrfToken) => {
          if (!current) return revokeDevice(sessionId, csrfToken);
          forgetDrafts();
          await forgetPush(client, true);
          return revokeDevice(sessionId, currentCsrfToken(client));
        }}
        onSuccess={() => (current ? replaceSession(client, null) : ended())}
        // 404 는 이미 끝난 기기다
        onError={({ status }) => (status === 404 ? ended() : reload())}
      >
        <p>
          {current
            ? '이 화면은 로그인 화면으로 바뀝니다. 올리던 파일은 멈추고 이 기기의 푸시도 꺼집니다.'
            : '그 기기에서 올리던 파일은 멈춥니다. 비밀번호를 아는 사람은 다시 로그인할 수 있습니다. 모르는 기기면 비밀번호가 샌 것일 수 있습니다.'}
          {!current && (mfa.enrolled ? ' 2단계 인증이 켜져 있어 코드 없이는 쓰지 못합니다.' : ' 2단계 인증을 켜세요.')}
        </p>
        {!current && (
          <p>
            그 기기의 푸시는 꺼지지 않습니다.{' '}
            <Link href="/notifications/settings" className="underline">
              알림 설정
            </Link>
            의 기기 목록에서도 지우세요.
          </p>
        )}
      </ConfirmedAction>
    </li>
  );
}
