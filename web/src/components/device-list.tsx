'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { listDevices, revokeDevice, type Device } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { replaceSession } from '@/session/session';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button } from './styles';

/** 서버가 최근에 로그인한 것부터 이만큼만 준다. */
const DEVICE_LIMIT = 50;

export function DeviceList() {
  const { user } = useSession();
  const devices = useQuery({ queryKey: ['devices', user.userId], queryFn: ({ signal }) => listDevices(signal) });
  const items = devices.data?.items;

  return (
    <>
      {devices.isPending && <p role="status">로그인된 기기를 불러오는 중입니다</p>}
      {items && (
        <ul className="flex flex-col gap-3">
          {items.map((device) => (
            <DeviceItem key={device.sessionId} device={device} />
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

function DeviceItem({ device }: { device: Device }) {
  const client = useQueryClient();
  const { sessionId, current, createdAt, expiresAt, mfaVerified, userAgent, clientAddress } = device;
  // 404 는 이미 끝난 기기다. 다시 읽으면 목록에서 사라진다
  const reload = () => void client.invalidateQueries({ queryKey: ['devices'] });

  return (
    <li className="flex flex-col gap-2 rounded-lg border border-line bg-panel p-4">
      {current && <p className="font-semibold">지금 이 기기</p>}
      {/* 로그인할 때 보낸 쪽이 정한 글자다. 글자로만 보인다 */}
      <p className="break-all">{userAgent ?? '브라우저 알 수 없음'}</p>
      <p className="text-sm break-all text-muted">접속 주소 {clientAddress ?? '알 수 없음'}</p>
      <p className="text-sm text-muted">
        로그인 <time dateTime={createdAt}>{localTime(createdAt)}</time> · 만료{' '}
        <time dateTime={expiresAt}>{localTime(expiresAt)}</time>
      </p>
      <p className="text-sm text-muted">{mfaVerified ? '2단계 인증 확인함' : '2단계 인증 확인 안 함'}</p>
      <ConfirmedAction
        label={current ? '지금 이 기기 로그아웃' : `${localTime(createdAt)}에 로그인한 기기 로그아웃`}
        send={(csrfToken) => revokeDevice(sessionId, csrfToken)}
        onSuccess={() => (current ? replaceSession(client, null) : reload())}
        onError={reload}
      >
        <p>
          {current
            ? '이 화면은 로그인 화면으로 바뀝니다. 올리던 파일은 멈춥니다.'
            : '그 기기에서 다시 쓰려면 비밀번호로 로그인해야 합니다. 올리던 파일은 멈춥니다.'}
        </p>
      </ConfirmedAction>
    </li>
  );
}
