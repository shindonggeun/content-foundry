'use client';

import { useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useRef, type FormEvent } from 'react';
import { createChannel, type ChannelCreate } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { button, heading, primaryButton } from './styles';
import { TextField } from './text-field';

/** crypto.randomUUID 는 HTTPS 나 localhost 가 아니면 없다. */
const newKey = () =>
  Array.from(crypto.getRandomValues(new Uint8Array(16)), (byte) => byte.toString(16).padStart(2, '0')).join('');

export function ChannelForm() {
  const client = useQueryClient();
  const router = useRouter();
  const { user, csrfToken } = useSession();
  const sending = useRef(false);
  const idempotencyKey = useRef<string | null>(null);

  const reloadList = () => void client.invalidateQueries({ queryKey: ['channels'] });
  const create = useMutation({
    mutationFn: ({ key, body }: { key: string; body: ChannelCreate }) => createChannel(body, csrfToken, key),
    onSuccess: () => {
      reloadList();
      router.push('/channels');
    },
    onError: (error) => {
      sending.current = false;
      if (error.code !== 'IDEMPOTENCY_CONFLICT') return;
      idempotencyKey.current = null;
      reloadList();
    },
  });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // isPending 은 다음 렌더에야 바뀌어 연달아 누른 두 번째 제출을 막지 못한다
    if (sending.current) return;
    sending.current = true;
    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    idempotencyKey.current ??= newKey();
    const values = new FormData(event.currentTarget);
    const [slug, locale, zoneId] = ['slug', 'locale', 'zoneId'].map((name) => String(values.get(name)));
    create.mutate({ key: idempotencyKey.current, body: { slug, locale, zoneId } });
  }

  // 화면 안내일 뿐이다. 권한은 서버가 403 으로 판단한다
  if (!user.admin) {
    return (
      <>
        <h1 className={heading}>채널 등록</h1>
        <p>관리자만 채널을 등록할 수 있습니다</p>
        <Link href="/channels" className={button}>
          채널 목록
        </Link>
      </>
    );
  }

  const { error } = create;
  const errorsOf = (field: keyof ChannelCreate) =>
    (error?.details ?? []).filter(({ path }) => path === `/${field}`).map(({ reason }) => reason);

  return (
    <>
      <h1 className={heading}>채널 등록</h1>
      <form method="post" onSubmit={submit} className="flex flex-col gap-4">
        <TextField
          label="slug"
          name="slug"
          hint="영문 소문자와 숫자, 사이의 하이픈. 80자까지"
          title="영문 소문자와 숫자, 사이의 하이픈"
          pattern="[a-z0-9]+(-[a-z0-9]+)*"
          maxLength={80}
          required
          errors={errorsOf('slug')}
        />
        <TextField label="언어" name="locale" defaultValue="ko-KR" minLength={2} maxLength={35} required errors={errorsOf('locale')} />
        <TextField label="시간대" name="zoneId" defaultValue="Asia/Seoul" maxLength={80} required errors={errorsOf('zoneId')} />
        <button type="submit" className={primaryButton} disabled={create.isPending || create.isSuccess}>
          {create.isPending ? '등록하는 중' : '등록'}
        </button>
      </form>
      {error && (
        <ErrorNotice error={error}>
          {error.outcomeUnknown && (
            <p>등록됐을 수 있습니다. 그대로 다시 누르면 중복 없이 결과를 확인합니다.</p>
          )}
          {error.code === 'IDEMPOTENCY_CONFLICT' && (
            <p>
              고친 내용은 등록되지 않았습니다.{' '}
              <Link href="/channels" className="underline">
                목록을 확인하세요
              </Link>
            </p>
          )}
        </ErrorNotice>
      )}
    </>
  );
}
