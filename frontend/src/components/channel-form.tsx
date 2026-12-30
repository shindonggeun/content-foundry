'use client';

import { useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter } from 'next/navigation';
import { useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import { ADDRESS_FORMAT, ADDRESS_TAKEN, channelNameError, channelNotice, hasAddressError } from '@/api/channel-names';
import { createChannel, newKey, type ChannelCreate } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { button, heading, primaryButton } from './styles';
import { TextField } from './text-field';

export function ChannelForm() {
  const client = useQueryClient();
  const router = useRouter();
  const { user, csrfToken } = useSession();
  const sending = useRef(false);
  const idempotencyKey = useRef<string | null>(null);
  const addressField = useRef<HTMLInputElement>(null);
  const [nameError, setNameError] = useState('');
  const [addressError, setAddressError] = useState('');

  const reloadList = () => void client.invalidateQueries({ queryKey: ['channels'] });
  const create = useMutation({
    mutationFn: ({ key, body }: { key: string; body: ChannelCreate }) => createChannel(body, csrfToken, key),
    onSuccess: () => {
      reloadList();
      router.push('/channels');
    },
    onError: (error) => {
      sending.current = false;
      if (hasAddressError(error)) {
        flushSync(() => setAddressError(error.status === 422 ? ADDRESS_TAKEN : ADDRESS_FORMAT));
        addressField.current?.focus();
      }
      if (error.code !== 'IDEMPOTENCY_CONFLICT') return;
      idempotencyKey.current = null;
      reloadList();
    },
  });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // isPending 은 다음 렌더에야 바뀌어 연달아 누른 두 번째 제출을 막지 못한다
    if (sending.current) return;
    const form = event.currentTarget;
    const values = new FormData(form);
    const name = String(values.get('name')).normalize('NFC');
    const [slug, locale, zoneId] = ['slug', 'locale', 'zoneId'].map((field) => String(values.get(field)));
    const badName = channelNameError(name);
    const badAddress = !/^[a-z0-9]+(-[a-z0-9]+)*$/.test(slug)
      ? ADDRESS_FORMAT
      : slug.length > 80 ? '영문 주소 이름은 80자까지 입력할 수 있습니다.' : '';
    flushSync(() => {
      setNameError(badName);
      setAddressError(badAddress);
    });
    if (badName || badAddress) {
      (form.elements.namedItem(badName ? 'name' : 'slug') as HTMLInputElement).focus();
      return;
    }
    sending.current = true;
    // 실패한 뒤 내용을 고쳐도 같은 키를 쓴다. 앞 요청이 처리됐는데 응답만 잃었다면 409 로 알 수 있다
    idempotencyKey.current ??= newKey();
    create.mutate({ key: idempotencyKey.current, body: { name, slug, locale, zoneId } });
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
    (error?.details ?? []).filter(({ path }) => path === `/${field}` || path === field).map(({ reason }) => reason);

  return (
    <>
      <h1 className={heading}>채널 등록</h1>
      <p>채널은 유튜브 채널 하나를 위한 작업 공간입니다. 등록해도 아직 유튜브와 연결되지 않습니다.</p>
      <form method="post" onSubmit={submit} className="flex flex-col gap-4">
        <TextField
          label="채널 이름"
          name="name"
          hint="화면에 보이는 이름입니다. 100자까지 입력할 수 있습니다."
          required
          readOnly={create.isPending}
          onInvalid={() => setNameError('채널 이름을 입력해 주세요.')}
          onChange={() => {
            setNameError('');
            if (errorsOf('name').length > 0) create.reset();
          }}
          errors={nameError ? [nameError] : errorsOf('name')}
        />
        <TextField
          ref={addressField}
          label="영문 주소 이름"
          name="slug"
          hint="예시 it-shorts. 영문 소문자와 숫자, 단어 사이의 하이픈을 쓸 수 있습니다. 80자까지 입력할 수 있습니다."
          placeholder="it-shorts"
          required
          readOnly={create.isPending}
          onInvalid={() => setAddressError('영문 주소 이름을 입력해 주세요.')}
          onChange={() => {
            setAddressError('');
            if (error && hasAddressError(error)) create.reset();
          }}
          errors={addressError ? [addressError] : []}
        />
        <TextField label="언어" name="locale" defaultValue="ko-KR" minLength={2} maxLength={35} required errors={errorsOf('locale')} />
        <TextField label="시간대" name="zoneId" defaultValue="Asia/Seoul" maxLength={80} required errors={errorsOf('zoneId')} />
        <button type="submit" className={primaryButton} disabled={create.isPending || create.isSuccess}>
          {create.isPending ? '등록하는 중' : '등록'}
        </button>
      </form>
      {error && (
        <ErrorNotice error={channelNotice(error)}>
          {error.outcomeUnknown && (
            <p>등록됐을 수 있습니다. 그대로 다시 누르면 중복 없이 결과를 확인합니다.</p>
          )}
          {error.code === 'IDEMPOTENCY_CONFLICT' && (
            <p>
              고친 내용은 등록되지 않았습니다.{' '}
              <Link href="/channels" className="underline decoration-line underline-offset-4 hover:decoration-ink">
                목록을 확인하세요
              </Link>
            </p>
          )}
        </ErrorNotice>
      )}
    </>
  );
}
