'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useRef, useState } from 'react';
import { disableTotp, replaceRecoveryCodes } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { rotateSession } from '@/session/session';
import { useShowRecovery } from '@/session/signed-in';
import { DeviceList } from './device-list';
import { StepHeading } from './focus';
import { SecretForm } from './secret-form';
import { button, heading } from './styles';
import { TotpEnrollment } from './totp-enrollment';

export function SecurityScreen() {
  const { mfa } = useSession();
  const title = useRef<HTMLHeadingElement>(null);
  // 닫은 단계의 버튼이 사라지므로 초점을 남길 곳으로 옮긴다
  const focusTitle = () => title.current?.focus();
  return (
    <>
      <h1 className={heading}>보안</h1>
      <section aria-labelledby="mfa" className="flex flex-col items-start gap-4 rounded-lg border border-line bg-panel p-4">
        <h2 ref={title} id="mfa" tabIndex={-1} className="font-semibold">
          2단계 인증
        </h2>
        <p role="status">{mfa.enrolled ? '켜져 있습니다' : '꺼져 있습니다'}</p>
        {mfa.enrolled ? <Enrolled onClosed={focusTitle} /> : <NotEnrolled onClosed={focusTitle} />}
      </section>
      <section aria-labelledby="devices" className="flex flex-col gap-4">
        <h2 id="devices" className="font-semibold">
          로그인된 기기
        </h2>
        <DeviceList />
      </section>
    </>
  );
}

type StepProps = { onClosed: () => void };

function NotEnrolled({ onClosed }: StepProps) {
  const [open, setOpen] = useState(false);
  return (
    <>
      <ul className="list-disc pl-5">
        <li>켜면 다음 로그인부터 비밀번호에 더해 인증 앱의 코드가 필요합니다.</li>
        <li>켜는 즉시 다른 기기는 모두 로그아웃됩니다.</li>
        <li>ChatGPT 연결 해제와 예약 작업 동의 켜기는 2단계 인증을 켜야 할 수 있습니다.</li>
      </ul>
      {open ? (
        <TotpEnrollment
          onCancel={() => {
            setOpen(false);
            onClosed();
          }}
        />
      ) : (
        <button type="button" className={button} onClick={() => setOpen(true)}>
          2단계 인증 켜기
        </button>
      )}
    </>
  );
}

function Enrolled({ onClosed }: StepProps) {
  const client = useQueryClient();
  const { csrfToken } = useSession();
  const showRecovery = useShowRecovery();
  const [open, setOpen] = useState<'reissue' | 'disable' | null>(null);
  const close = () => {
    setOpen(null);
    onClosed();
  };

  if (open === 'reissue') {
    return (
      <>
        <StepHeading>복구 코드 다시 발급</StepHeading>
        <p>이전 복구 코드는 모두 쓸 수 없게 되고 새 코드 10개가 한 번만 보입니다.</p>
        <SecretForm
          field="code"
          submitLabel="다시 발급"
          send={async (code) => showRecovery((await replaceRecoveryCodes(code, csrfToken)).recoveryCodes)}
          lostHint="새 코드가 발급됐다면 이전 복구 코드는 이미 쓸 수 없습니다. 인증 앱의 새 코드로 다시 발급하세요."
          onCancel={close}
        />
      </>
    );
  }
  if (open === 'disable') {
    return (
      <>
        <StepHeading>2단계 인증 해제</StepHeading>
        <ul className="list-disc pl-5">
          <li>다음 로그인부터 비밀번호만으로 로그인합니다.</li>
          <li>복구 코드가 모두 지워집니다.</li>
          <li>다른 기기는 모두 로그아웃됩니다.</li>
          <li>ChatGPT 연결 해제와 예약 작업 동의 켜기를 할 수 없습니다.</li>
          <li>서버가 2단계 인증을 필수로 정했으면 곧바로 다시 등록해야 하고, 올리던 파일은 멈춥니다.</li>
        </ul>
        <SecretForm
          field="code"
          submitLabel="2단계 인증 해제"
          send={async (code) => {
            await rotateSession(client, () => disableTotp(code, csrfToken), (next) => next);
            onClosed();
          }}
          lostHint="해제됐는지 알 수 없습니다. 아직 켜져 있으면 인증 앱의 새 코드로 다시 해제하세요."
          onCancel={close}
        />
      </>
    );
  }
  return (
    <div className="flex flex-wrap gap-2">
      <button type="button" className={button} onClick={() => setOpen('reissue')}>
        복구 코드 다시 발급
      </button>
      <button type="button" className={button} onClick={() => setOpen('disable')}>
        2단계 인증 해제
      </button>
    </div>
  );
}
