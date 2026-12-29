'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useState, type FormEvent } from 'react';
import { login, type ApiError } from '@/api/client';
import { replaceSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { heading, primaryButton } from './styles';
import { TextField } from './text-field';

export function LoginForm({ expired }: { expired: boolean }) {
  const client = useQueryClient();
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);

  // useMutation 은 보낸 값을 캐시에 남긴다. 비밀번호가 남지 않게 직접 보낸다
  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (pending) return;
    const form = event.currentTarget;
    const values = new FormData(form);
    setPending(true);
    setError(null);
    try {
      const session = await login({ loginId: String(values.get('loginId')), password: String(values.get('password')) });
      replaceSession(client, session);
    } catch (failure) {
      setError(failure as ApiError);
      form.querySelector<HTMLInputElement>('[name=password]')!.value = '';
    } finally {
      setPending(false);
    }
  }

  return (
    <main className="mx-auto flex min-h-dvh w-full max-w-sm flex-col justify-center gap-6 px-4 py-6">
      <h1 className={heading}>Content Foundry 로그인</h1>
      {expired && <p role="status">세션이 끝났습니다. 다시 로그인하세요</p>}
      {/* 스크립트가 붙기 전에 제출돼도 비밀번호가 주소에 남지 않게 post 로 둔다 */}
      <form method="post" onSubmit={(event) => void submit(event)} className="flex flex-col gap-4">
        <TextField label="로그인 ID" name="loginId" autoComplete="username" minLength={3} maxLength={100} required />
        <TextField label="비밀번호" name="password" type="password" autoComplete="current-password" maxLength={72} required />
        <button type="submit" className={`${primaryButton} sm:w-full`} disabled={pending}>
          {pending ? '로그인하는 중' : '로그인'}
        </button>
      </form>
      {error && <ErrorNotice error={error} />}
    </main>
  );
}
