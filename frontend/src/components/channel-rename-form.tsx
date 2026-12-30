'use client';

import { useMutation, useQueryClient, type InfiniteData } from '@tanstack/react-query';
import { useEffect, useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import { channelName, channelNameError, channelNotice, renameChannel } from '@/api/channel-names';
import { listChannels, type Channel } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { ErrorNotice } from './error-notice';
import { button, primaryButton } from './styles';
import { TextField } from './text-field';

type ChannelPages = InfiniteData<Awaited<ReturnType<typeof listChannels>>>;

export function RenameChannelForm({ channel, onClose }: { channel: Channel; onClose: (saved: boolean) => void }) {
  const { user, csrfToken } = useSession();
  const client = useQueryClient();
  const nameInput = useRef<HTMLInputElement>(null);
  const sending = useRef(false);
  const [name, setName] = useState(channelName(channel));
  const [localError, setLocalError] = useState('');

  useEffect(() => {
    nameInput.current?.focus();
  }, []);

  const rename = useMutation({
    mutationFn: (name: string) => renameChannel(channel.channelId, name, csrfToken),
    onSuccess: async (updated) => {
      const key = ['channels', user.userId];
      await client.cancelQueries({ queryKey: key, exact: true });
      client.setQueryData<ChannelPages>(key, (cached) =>
        cached && {
          ...cached,
          pages: cached.pages.map((page) => ({
            ...page,
            items: page.items.map((item) => item.channelId === updated.channelId ? updated : item),
          })),
        },
      );
      onClose(true);
    },
    onError: () => {
      sending.current = false;
    },
  });

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (sending.current) return;
    const normalizedName = name.normalize('NFC');
    const problem = channelNameError(normalizedName);
    if (problem) {
      flushSync(() => setLocalError(problem));
      nameInput.current?.focus();
      return;
    }
    sending.current = true;
    rename.mutate(normalizedName);
  }

  const errors = localError ? [localError] : (rename.error?.details ?? [])
    .filter(({ path }) => path === '/name' || path === 'name')
    .map(({ reason }) => reason);

  return (
    <form method="post" onSubmit={submit} className="mt-3 flex min-w-0 flex-col gap-3">
      <TextField
        ref={nameInput}
        label="채널 이름"
        name="name"
        value={name}
        hint="화면에 보이는 이름입니다. 100자까지 입력할 수 있습니다."
        required
        readOnly={rename.isPending}
        onInvalid={() => setLocalError('채널 이름을 입력해 주세요.')}
        onChange={({ target }) => {
          setName(target.value);
          setLocalError('');
          rename.reset();
        }}
        errors={errors}
      />
      <div className="flex flex-wrap gap-2">
        <button type="submit" className={primaryButton} disabled={rename.isPending}>
          {rename.isPending ? '저장하는 중' : '이름 저장'}
        </button>
        <button type="button" className={button} disabled={rename.isPending} onClick={() => onClose(false)}>
          취소
        </button>
      </div>
      {rename.error && (
        <ErrorNotice error={channelNotice(rename.error)}>
          {rename.error.code === 'CHANNEL_ACCESS_DENIED' && <p>채널 소유자만 이름을 바꿀 수 있습니다.</p>}
        </ErrorNotice>
      )}
    </form>
  );
}
