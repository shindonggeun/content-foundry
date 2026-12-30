'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { changePassword, verifyMfa, type ApiError } from '@/api/client';
import { ErrorNotice } from '@/components/error-notice';
import { recoverFocus, StepHeading, useForgetOnLeave } from '@/components/focus';
import { SecretForm } from '@/components/secret-form';
import { button, primaryButton, section, sectionHeading } from '@/components/styles';
import { TextField } from '@/components/text-field';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken, recheckSession, rotateSession } from '@/session/session';

const MIN_NEW_PASSWORD_LENGTH = 12;
const MAX_PASSWORD_BYTES = 72;
const lengthHint = `${MIN_NEW_PASSWORD_LENGTH}자 이상, UTF-8로 ${MAX_PASSWORD_BYTES}바이트 이하입니다. 한글은 보통 한 글자에 3바이트입니다.`;
const byteLimitError = `UTF-8로 ${MAX_PASSWORD_BYTES}바이트 이하여야 합니다.`;

type Field = 'currentPassword' | 'newPassword' | 'confirmation';
type FieldErrors = Partial<Record<Field, string[]>>;

function validate(currentPassword: string, newPassword: string, confirmation: string): FieldErrors {
  const encoder = new TextEncoder();
  const errors: FieldErrors = {};
  if (!currentPassword) errors.currentPassword = ['지금 비밀번호를 입력하세요.'];
  else if (encoder.encode(currentPassword).length > MAX_PASSWORD_BYTES) errors.currentPassword = [byteLimitError];
  if (newPassword.length < MIN_NEW_PASSWORD_LENGTH) {
    errors.newPassword = [`새 비밀번호는 ${MIN_NEW_PASSWORD_LENGTH}자 이상이어야 합니다.`];
  } else if (encoder.encode(newPassword).length > MAX_PASSWORD_BYTES) errors.newPassword = [byteLimitError];
  if (!confirmation) errors.confirmation = ['새 비밀번호를 한 번 더 입력하세요.'];
  else if (newPassword !== confirmation) errors.confirmation = ['새 비밀번호와 비밀번호 확인이 일치하지 않습니다.'];
  return errors;
}

function passwordErrors(error: ApiError): FieldErrors {
  if (error.status === 429) {
    const wait = error.retryAfterSeconds === null ? '잠시 후' : `${error.retryAfterSeconds}초 뒤`;
    return { currentPassword: [`시도가 너무 많습니다. ${wait} 다시 시도하세요.`] };
  }
  const errors: FieldErrors = {};
  if (error.status === 400 || error.status === 422) {
    for (const field of ['currentPassword', 'newPassword'] as const) {
      const reasons = error.details.filter(({ path }) => path === `/${field}`).map(({ reason }) => reason);
      if (reasons.length) errors[field] = reasons;
    }
  }
  return errors;
}

export function PasswordChange() {
  const client = useQueryClient();
  const { user } = useSession();
  const [step, setStep] = useState<'closed' | 'password' | 'code'>('closed');
  const [notice, setNotice] = useState<'saved' | 'verified' | null>(null);
  const [pending, setPending] = useState(false);
  const [errors, setErrors] = useState<FieldErrors>({});
  const [error, setError] = useState<ApiError | null>(null);
  const sending = useRef(false);
  const hasOpened = useRef(false);
  const invalidField = useRef<HTMLInputElement | null>(null);
  const sectionRef = useRef<HTMLElement>(null);
  const opener = useRef<HTMLButtonElement>(null);
  const current = useRef<HTMLInputElement>(null);
  const replacement = useRef<HTMLInputElement>(null);
  const confirmation = useRef<HTMLInputElement>(null);

  useEffect(() => {
    if (step === 'closed' && hasOpened.current) recoverFocus(opener.current, sectionRef.current);
    if (step === 'password') {
      hasOpened.current = true;
      recoverFocus(current.current, sectionRef.current);
    }
  }, [step]);

  useEffect(() => {
    const field = invalidField.current;
    if (field) recoverFocus(field, field.form);
    invalidField.current = null;
  }, [errors]);

  function clearPasswords() {
    for (const { current: field } of [current, replacement, confirmation]) {
      if (field) field.value = '';
    }
  }
  useForgetOnLeave(clearPasswords);

  function close() {
    clearPasswords();
    setErrors({});
    setError(null);
    setStep('closed');
  }

  function showErrors(next: FieldErrors) {
    const invalid = next.currentPassword ? current : next.newPassword ? replacement : confirmation;
    invalidField.current = invalid.current;
    setErrors(next);
  }

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending.current) return;
    const currentPassword = current.current!.value;
    const newPassword = replacement.current!.value;
    setError(null);
    setNotice(null);
    const problems = validate(currentPassword, newPassword, confirmation.current!.value);
    if (Object.keys(problems).length) {
      showErrors(problems);
      return;
    }

    sending.current = true;
    setPending(true);
    setErrors({});
    clearPasswords();
    try {
      await rotateSession(client, () => changePassword({ currentPassword, newPassword }, currentCsrfToken(client)), (next) => next);
      close();
      setNotice('saved');
    } catch (failure) {
      const reason = failure as ApiError;
      if (reason.code === 'RECENT_MFA_REQUIRED') {
        setStep('code');
        return;
      }
      const fieldErrors = passwordErrors(reason);
      if (Object.keys(fieldErrors).length) showErrors(fieldErrors);
      else setError(reason);
      await recheckSession(client, reason);
    } finally {
      sending.current = false;
      setPending(false);
    }
  }

  async function verify(code: string) {
    await rotateSession(client, () => verifyMfa(code, currentCsrfToken(client)), (next) => next);
    setStep('password');
    setNotice('verified');
  }

  function clearError(field: Field) {
    setErrors((previous) => {
      if (field === 'newPassword' && previous.confirmation) {
        return { ...previous, newPassword: undefined, confirmation: undefined };
      }
      return previous[field] ? { ...previous, [field]: undefined } : previous;
    });
  }

  return (
    <section ref={sectionRef} className={`${section} items-start`}>
      <h2 id="password-change" className={sectionHeading}>비밀번호 변경</h2>
      {notice !== 'saved' && <p id="password-change-warning">비밀번호를 바꾸면 다른 기기는 모두 로그아웃됩니다.</p>}
      {notice === 'saved' && <p role="status">비밀번호를 변경했습니다. 다른 기기는 모두 로그아웃됐습니다.</p>}
      {step === 'closed' && (
        <button
          ref={opener}
          type="button"
          className={button}
          onClick={() => {
            setNotice(null);
            setStep('password');
          }}
        >
          비밀번호 변경
        </button>
      )}
      {step === 'password' && (
        <>
          {notice === 'verified' && <p role="status">2단계 인증을 확인했습니다. 비밀번호를 다시 입력해 주세요.</p>}
          {/* 비밀번호 입력에 name을 붙이지 않아 브라우저의 기본 제출에 포함되지 않는다. */}
          <form
            method="post"
            noValidate
            aria-labelledby="password-change"
            aria-describedby="password-change-warning"
            onSubmit={(event) => void submit(event)}
            className="flex w-full max-w-md flex-col gap-4"
          >
            <span role="alert" className="sr-only">{Object.values(errors).flat().join(' ')}</span>
            <input type="text" autoComplete="username" value={user.loginId} readOnly hidden />
            <TextField
              ref={current}
              label="지금 비밀번호"
              type="password"
              autoComplete="current-password"
              required
              readOnly={pending}
              errors={errors.currentPassword}
              onInput={() => clearError('currentPassword')}
            />
            <TextField
              ref={replacement}
              label="새 비밀번호"
              type="password"
              autoComplete="new-password"
              required
              readOnly={pending}
              hint={lengthHint}
              errors={errors.newPassword}
              onInput={() => clearError('newPassword')}
            />
            <TextField
              ref={confirmation}
              label="새 비밀번호 확인"
              type="password"
              autoComplete="new-password"
              required
              readOnly={pending}
              errors={errors.confirmation}
              onInput={() => clearError('confirmation')}
            />
            <div className="flex flex-wrap gap-2">
              <button type="submit" className={primaryButton} disabled={pending}>
                {pending ? '저장하는 중' : '비밀번호 변경 저장'}
              </button>
              <button type="button" className={button} disabled={pending} onClick={close}>
                취소
              </button>
            </div>
          </form>
          {error && (
            <ErrorNotice error={error}>
              {error.outcomeUnknown && <p>변경됐는지 확인할 수 없습니다. 다시 시도하기 전에 사용 중인 비밀번호를 확인하세요.</p>}
            </ErrorNotice>
          )}
        </>
      )}
      {step === 'code' && (
        <>
          <StepHeading>최근 2단계 인증 확인</StepHeading>
          <p>마지막 2단계 인증 후 10분이 지나 다시 인증해야 합니다. 코드를 확인한 뒤 비밀번호를 다시 입력하세요.</p>
          <SecretForm
            field="code"
            submitLabel="2단계 인증 확인"
            send={verify}
            lostHint="인증이 확인됐는지 알 수 없습니다. 인증 앱의 새 코드로 다시 확인하세요."
            onCancel={close}
          />
        </>
      )}
    </section>
  );
}
