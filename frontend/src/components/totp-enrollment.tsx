'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { confirmTotp, startTotp, type ApiError, type TotpEnrollment as Enrollment } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { rotateSession } from '@/session/session';
import { useShowRecovery } from '@/session/signed-in';
import { ErrorNotice } from './error-notice';
import { StepHeading, useForgetOnLeave } from './focus';
import { SecretForm } from './secret-form';
import { button } from './styles';

/** 비밀번호 확인, 비밀값 옮기기, 코드 확인. 복구 코드는 SignedIn 에 넘긴다. 비밀값은 이 컴포넌트의 메모리에만 있다. */
export function TotpEnrollment({ onCancel }: { onCancel?: () => void }) {
  const client = useQueryClient();
  const { csrfToken } = useSession();
  const showRecovery = useShowRecovery();
  const [enrollment, setEnrollment] = useState<Enrollment | null>(null);
  const [ended, setEnded] = useState<ApiError | null>(null);

  useForgetOnLeave(() => setEnrollment(null));

  async function start(password: string) {
    setEnded(null);
    setEnrollment(await startTotp(password, csrfToken));
  }

  async function confirm(code: string) {
    try {
      const { recoveryCodes } = await rotateSession(client, () => confirmTotp(code, csrfToken), ({ session }) => session);
      showRecovery(recoveryCodes);
    } catch (failure) {
      const error = failure as ApiError;
      // 켜졌는지는 다시 읽은 세션이 알려 준다. 켜졌을 때만 코드를 받지 못했다고 보인다
      if (error.outcomeUnknown) showRecovery('lost');
      if (error.code === 'MFA_STATE_CONFLICT') {
        setEnrollment(null);
        setEnded(error);
      }
      throw error;
    }
  }

  if (!enrollment) {
    return (
      <>
        <StepHeading key="password-title">비밀번호 확인</StepHeading>
        {ended && (
          <ErrorNotice error={ended}>
            <p>등록을 시작한 지 10분이 지났거나 이미 켜져 있습니다. 비밀번호부터 다시 시작하세요.</p>
          </ErrorNotice>
        )}
        <SecretForm
          key="password"
          field="password"
          submitLabel="등록 시작"
          send={start}
          lostHint="아직 켜지지 않았습니다. 다시 시작하면 새 비밀값을 받습니다."
          hint={({ code }) =>
            code === 'MFA_STATE_CONFLICT' && <p>이미 켜져 있거나, 서버에 2단계 인증 암호화 키가 설정되지 않았습니다.</p>
          }
          onCancel={onCancel}
        />
      </>
    );
  }

  return (
    <>
      <StepHeading key="secret-title">인증 앱에 등록</StepHeading>
      <p>인증 앱에 아래 비밀값을 직접 입력하세요. 시간 기준, 6자리입니다. 이 화면을 벗어나면 다시 볼 수 없습니다.</p>
      <p className="rounded-lg border border-line bg-panel p-4 font-mono break-words">
        {enrollment.secret.match(/.{1,4}/g)?.join(' ')}
      </p>
      <a href={enrollment.otpauthUri} className={button}>
        인증 앱에서 열기
      </a>
      <p>
        10분 안에 앱에 나온 코드를 확인하면 켜지고 복구 코드 10개가 나옵니다. 연결이 끊겨 복구 코드를 보지 못했으면 다시
        로그인한 뒤 보안 화면에서 다시 발급하세요.
      </p>
      <SecretForm
        key="code"
        field="appCode"
        submitLabel="확인하고 켜기"
        send={confirm}
        lostHint="켜졌는지 알 수 없습니다. 이 화면이 그대로면 인증 앱의 새 코드로 다시 확인하세요."
        onCancel={() => {
          setEnrollment(null);
          // 나중에 다른 탭에서 켜도 이 등록의 응답을 잃었다고 알리지 않는다
          showRecovery(null);
          onCancel?.();
        }}
      />
    </>
  );
}
