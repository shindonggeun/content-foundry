'use client';

import { useQueryClient } from '@tanstack/react-query';
import { verifyMfa } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { rotateSession } from '@/session/session';
import { StepHeading } from './focus';
import { Header } from './header';
import { SecretForm } from './secret-form';
import { heading, page } from './styles';
import { TotpEnrollment } from './totp-enrollment';

/** 비밀번호는 맞았지만 2단계 인증이 남은 세션. 서버는 확인과 등록, 로그아웃만 받는다. */
export function MfaGate() {
  const client = useQueryClient();
  const { mfa, csrfToken } = useSession();

  return (
    <>
      <Header />
      <main className={page}>
        <StepHeading as="h1" className={heading}>
          {mfa.enrolled ? '2단계 인증' : '2단계 인증 등록'}
        </StepHeading>
        {mfa.enrolled ? (
          <>
            <p>인증 앱의 6자리 코드나 복구 코드를 입력하세요. 한 번 쓴 코드는 다시 쓸 수 없습니다.</p>
            <SecretForm
              field="code"
              submitLabel="확인"
              send={async (code) => void (await rotateSession(client, () => verifyMfa(code, csrfToken), (next) => next))}
              lostHint="확인됐는지 알 수 없습니다. 이 화면이 그대로면 인증 앱의 새 코드로 다시 확인하세요."
            />
          </>
        ) : (
          <>
            <p>이 서버는 2단계 인증이 필수입니다. 등록해야 계속할 수 있습니다.</p>
            <TotpEnrollment />
          </>
        )}
      </main>
    </>
  );
}
