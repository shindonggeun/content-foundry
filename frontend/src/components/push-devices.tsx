'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { ApiError } from '@/api/client';
import type { RegisteredDevice } from '@/api/notifications';
import { disablePush, enablePush, PUSH_KEY, readPush, removeDevice, type DeviceState } from '@/push/device';
import { useSession } from '@/session/auth-gate';
import { recheckSession } from '@/session/session';
import { ConfirmedAction } from './confirmed-action';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { recoverFocus } from './focus';
import { button, primaryButton } from './styles';

type Device = { status: string; help?: ReactNode; enable?: string; disable?: boolean };

const DEVICES: Record<DeviceState, Device> = {
  insecure: { status: '보안 연결이 아니라 푸시를 켤 수 없습니다', help: 'https 로 시작하는 주소로 여세요.' },
  'ios-not-installed': {
    status: 'iPhone 과 iPad 는 홈 화면에 설치해야 푸시를 받습니다',
    help: (
      <ol className="list-decimal pl-5">
        <li>공유 버튼을 누르고 &lsquo;홈 화면에 추가&rsquo;를 고릅니다.</li>
        <li>홈 화면에 생긴 아이콘으로 열어 다시 로그인합니다.</li>
        <li>이 화면에서 푸시를 켭니다. iOS 16.4 이상이어야 합니다.</li>
      </ol>
    ),
  },
  'ios-outdated': { status: '이 iOS 버전은 푸시를 받지 못합니다', help: 'iOS 16.4 이상으로 올린 뒤 다시 여세요.' },
  unsupported: { status: '이 브라우저는 푸시를 지원하지 않습니다', help: '다른 브라우저나 기기에서 켜세요.' },
  denied: {
    status: '이 사이트의 알림이 차단돼 있습니다',
    help: '이 화면은 권한을 다시 물을 수 없습니다. 브라우저나 기기의 설정에서 이 사이트의 알림을 허용한 뒤 돌아오세요.',
  },
  off: { status: '꺼져 있습니다', help: '켜기를 누르면 브라우저가 알림을 허용할지 묻습니다.', enable: '이 기기에서 푸시 켜기' },
  on: { status: '켜져 있습니다', disable: true },
  stale: {
    status: '다시 등록해야 받을 수 있습니다',
    help: '서버의 푸시 키가 바뀌었거나 브라우저의 구독이 사라졌습니다.',
    enable: '이 기기 다시 등록',
    disable: true,
  },
  unknown: {
    status: '이 기기의 등록을 확인할 수 없습니다',
    help: '브라우저에는 구독이 있지만 내 기기 목록에서 찾지 못했습니다. 다른 사용자가 켰거나, 브라우저의 저장 내용이 지워졌거나, 다른 곳에서 이 기기를 지웠을 수 있습니다. 켜면 내 알림을 받고, 끄면 이 브라우저는 누구의 푸시도 받지 않습니다.',
    enable: '이 기기에서 푸시 켜기',
    disable: true,
  },
};

const SERVER_OFF: Device = { status: '서버의 푸시가 꺼져 있습니다', help: '서버에 푸시 키를 설정해야 켤 수 있습니다.' };

export function PushDevices() {
  const { user } = useSession();
  const listTitle = useRef<HTMLHeadingElement>(null);
  const { data, error, refetch } = useQuery({ queryKey: [...PUSH_KEY, user.userId], queryFn: ({ signal }) => readPush(signal) });

  return (
    <>
      {!data && !error && <p role="status">푸시 상태를 불러오는 중입니다</p>}
      {error && (
        <ErrorNotice error={error}>
          <p>푸시 상태와 기기 목록을 읽지 못했습니다.</p>
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 시도
          </button>
        </ErrorNotice>
      )}
      {data && <ThisDevice device={data.applicationServerKey === null ? SERVER_OFF : DEVICES[data.state]} />}
      {data && (
        <section aria-labelledby="push-devices" className="flex flex-col gap-4">
          <h2 ref={listTitle} id="push-devices" tabIndex={-1} className="font-semibold">
            푸시를 등록한 기기
          </h2>
          {data.items.length === 0 ? (
            <p>등록한 기기가 없습니다</p>
          ) : (
            <ul aria-labelledby="push-devices" className="flex flex-col gap-3">
              {data.items.map((device) => (
                <DeviceItem
                  key={device.subscriptionId}
                  device={device}
                  current={device.subscriptionId === data.thisId}
                  onRemoved={() => listTitle.current?.focus()}
                />
              ))}
            </ul>
          )}
        </section>
      )}
    </>
  );
}

function ThisDevice({ device: { status, help, enable, disable } }: { device: Device }) {
  const client = useQueryClient();
  const [pending, setPending] = useState(false);
  const [failure, setFailure] = useState<unknown>(null);
  const [notice, setNotice] = useState<string | null>(null);
  const running = useRef(false);
  const title = useRef<HTMLHeadingElement>(null);
  const pressed = useRef(false);

  // 누른 버튼이 상태와 함께 사라졌으면 초점을 제목으로 옮긴다
  useEffect(() => {
    if (pressed.current) recoverFocus(title.current, null);
    pressed.current = false;
  }, [status]);

  /** work 는 누른 그 자리에서 바로 실행한다. enablePush 가 권한을 묻기 전에 기다리면 안 된다. */
  async function run(work: () => Promise<string | null>) {
    if (running.current) return;
    running.current = pressed.current = true;
    setPending(true);
    setFailure(null);
    setNotice(null);
    try {
      setNotice(await work());
    } catch (reason) {
      setFailure(reason);
      if (reason instanceof ApiError) await recheckSession(client, reason);
    } finally {
      await client.invalidateQueries({ queryKey: PUSH_KEY });
      running.current = false;
      setPending(false);
    }
  }

  const turnOn = async () => {
    const result = await enablePush(client);
    return result === 'not-granted' ? '알림을 허용하지 않아 켜지 않았습니다' : null;
  };
  const turnOff = async () =>
    (await disablePush(client)) ? null : '브라우저의 구독을 해지하지 못했습니다. 푸시가 계속 올 수 있습니다. 다시 끄세요.';

  return (
    <section aria-labelledby="this-device" className="flex flex-col items-start gap-3 rounded-lg border border-line bg-panel p-4">
      <h2 ref={title} id="this-device" tabIndex={-1} className="font-semibold">
        이 기기의 푸시
      </h2>
      <p role="status">{status}</p>
      {help && <div className="text-sm">{help}</div>}
      {(enable || disable) && (
        <>
          <p className="text-sm text-muted">로그아웃하면 이 기기의 푸시도 꺼집니다.</p>
          <div className="flex flex-wrap gap-2">
            {enable && (
              <button type="button" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={pending} onClick={() => void run(turnOn)}>
                {enable}
              </button>
            )}
            {disable && (
              <button type="button" className={`${button} aria-disabled:opacity-60`} aria-disabled={pending} onClick={() => void run(turnOff)}>
                이 기기에서 푸시 끄기
              </button>
            )}
          </div>
        </>
      )}
      {pending && <p role="status">처리하는 중입니다</p>}
      {notice && <p role="alert">{notice}</p>}
      {failure instanceof ApiError && (
        <ErrorNotice error={failure}>
          {failure.outcomeUnknown && <p>서버가 처리했는지 알 수 없습니다. 이미 등록됐거나 지워졌을 수 있습니다. 다시 눌러도 됩니다.</p>}
        </ErrorNotice>
      )}
      {failure !== null && !(failure instanceof ApiError) && (
        <p role="alert" className="rounded-lg border border-danger p-4">
          브라우저가 푸시를 등록하지 못했습니다 ({(failure as Error).name}). 네트워크를 확인하고 다시 누르세요.
        </p>
      )}
    </section>
  );
}

type ItemProps = { device: RegisteredDevice; current: boolean; onRemoved: () => void };

function DeviceItem({ device: { subscriptionId, userAgent, createdAt, stale }, current, onRemoved }: ItemProps) {
  const client = useQueryClient();
  const agentId = useId();
  const reload = () => void client.invalidateQueries({ queryKey: PUSH_KEY });

  return (
    <li className="flex flex-col gap-2 rounded-lg border border-line bg-panel p-4">
      {current && <p className="font-semibold">이 기기</p>}
      {/* 등록할 때 보낸 쪽이 정한 글자다. 글자로만 보인다 */}
      <p id={agentId} className="break-all">{userAgent ?? '브라우저 알 수 없음'}</p>
      <p className="text-sm text-muted">
        등록 <time dateTime={createdAt}>{localTime(createdAt)}</time>
      </p>
      {stale && <p className="text-sm text-danger">서버 키가 바뀌어 푸시를 받지 못합니다. 그 기기에서 다시 등록해야 합니다.</p>}
      <ConfirmedAction
        label={current ? '이 기기 지우기' : `${localTime(createdAt)}에 등록한 기기 지우기`}
        describedBy={agentId}
        send={() => removeDevice(client, subscriptionId)}
        onSuccess={() => {
          // 이 항목이 목록에서 사라지므로 초점을 남길 곳으로 옮긴다
          onRemoved();
          reload();
        }}
        onError={reload}
      >
        <p>이 기기로 푸시를 보내지 않습니다. 다시 받으려면 그 기기에서 켜야 합니다. 로그인은 그대로입니다.</p>
      </ConfirmedAction>
    </li>
  );
}
