'use client';

import { useQueryClient } from '@tanstack/react-query';
import { useRef, useState, type ComponentProps, type FormEvent, type ReactNode } from 'react';
import type { ApiError } from '@/api/client';
import { recheckSession } from '@/session/session';
import { ErrorNotice } from './error-notice';
import { recoverFocus, useForgetOnLeave } from './focus';
import { button, primaryButton } from './styles';
import { TextField } from './text-field';

type Field = 'password' | 'appCode' | 'code' | 'callbackUrl';

const FIELDS: Record<Field, ComponentProps<typeof TextField>> = {
  password: { label: '비밀번호', name: 'password', type: 'password', autoComplete: 'current-password', maxLength: 72 },
  appCode: {
    label: '인증 앱의 6자리 코드',
    name: 'code',
    inputMode: 'numeric',
    autoComplete: 'one-time-code',
    pattern: '[0-9]{6}',
    title: '숫자 6자리',
    maxLength: 6,
  },
  code: {
    label: '인증 코드',
    name: 'code',
    hint: '인증 앱의 6자리나 복구 코드',
    autoComplete: 'one-time-code',
    pattern: '[0-9]{6}|[A-Za-z2-7]{4}(-?[A-Za-z2-7]{4}){3}',
    title: '숫자 6자리나 복구 코드',
    maxLength: 19,
  },
  // 길이를 제한하면 붙여넣은 주소가 말없이 잘린다. 길이와 형식은 서버가 답한다
  callbackUrl: {
    label: '주소창에서 복사한 주소',
    name: 'callbackUrl',
    hint: '한 번만 쓰는 값이 들어 있습니다. 다른 곳에는 붙여넣지 마세요.',
    type: 'text',
    inputMode: 'url',
    autoComplete: 'off',
  },
};

type Props = {
  field: Field;
  submitLabel: string;
  send: (value: string) => Promise<void>;
  /** 응답을 잃었을 때 무엇을 해야 하는지. */
  lostHint: string;
  hint?: (error: ApiError) => ReactNode;
  onCancel?: () => void;
};

/** 비밀번호나 코드, 일회용 주소 하나를 보낸다. useMutation 은 보낸 값을 캐시에 남기므로 직접 보내고, 끝나면 입력을 지운다. */
export function SecretForm({ field, submitLabel, send, lostHint, hint, onCancel }: Props) {
  const client = useQueryClient();
  const sending = useRef(false);
  const [pending, setPending] = useState(false);
  const [error, setError] = useState<ApiError | null>(null);
  const { name } = FIELDS[field];
  const typed = useRef<HTMLInputElement>(null);
  useForgetOnLeave(() => {
    if (typed.current) typed.current.value = '';
  });

  async function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending.current) return;
    sending.current = true;
    const form = event.currentTarget;
    const input = form.querySelector('input')!;
    setPending(true);
    setError(null);
    try {
      await send(input.value);
    } catch (failure) {
      setError(failure as ApiError);
      recoverFocus(input, form);
      await recheckSession(client, failure as ApiError);
    } finally {
      input.value = '';
      sending.current = false;
      setPending(false);
    }
  }

  const reasons = (error?.details ?? []).filter(({ path }) => path === `/${name}`).map(({ reason }) => reason);

  return (
    <>
      {/* 스크립트가 붙기 전에 제출돼도 값이 주소에 남지 않게 post 로 둔다 */}
      <form method="post" onSubmit={(event) => void submit(event)} className="flex flex-col gap-4">
        {/* 보내는 동안 적은 값은 응답이 오면 지워진다 */}
        <TextField {...FIELDS[field]} ref={typed} required readOnly={pending} errors={reasons} />
        <div className="flex flex-wrap gap-2">
          <button type="submit" className={primaryButton} disabled={pending}>
            {pending ? '확인하는 중' : submitLabel}
          </button>
          {onCancel && (
            <button type="button" className={button} disabled={pending} onClick={onCancel}>
              취소
            </button>
          )}
        </div>
      </form>
      {error && (
        <ErrorNotice error={error}>
          {error.outcomeUnknown && <p>{lostHint}</p>}
          {hint?.(error)}
        </ErrorNotice>
      )}
    </>
  );
}
