'use client';

import { useId, useRef, useState, type ChangeEvent, type FormEvent } from 'react';
import { channelLabels } from '@/api/channel-names';
import { findFormat, isTimed, readDurationMs, rejectionOf, type Format } from '@/files/formats';
import { useImports } from '@/files/imports';
import { ErrorNotice } from './error-notice';
import { fileSize } from './file-parts';
import { button, input, primaryButton } from './styles';
import { TextField } from './text-field';
import { useChannels } from './use-channels';

type Picked = {
  file: File;
  format: Format | null;
  rejection: string | null;
  /** 읽지 못했으면 null, 길이가 없는 종류면 undefined */
  durationMs?: number | null;
};

async function inspect(file: File): Promise<Picked> {
  const format = findFormat(file);
  const rejection = rejectionOf(file, format);
  if (!format || rejection || !isTimed(format)) return { file, format, rejection };
  return { file, format, rejection, durationMs: await readDurationMs(file, format) };
}

export function ImportForm() {
  const id = useId();
  const { add } = useImports();
  const channels = useChannels();
  const [picked, setPicked] = useState<Picked[] | 'reading'>([]);
  const latestPick = useRef(0);
  const options = channels.data?.pages.flatMap((page) => page.items) ?? [];

  async function pick(event: ChangeEvent<HTMLInputElement>) {
    const files = [...(event.target.files ?? [])];
    const turn = ++latestPick.current;
    setPicked('reading');
    const next = await Promise.all(files.map(inspect));
    // 읽는 동안 다시 골랐으면 앞의 결과를 버린다
    if (turn === latestPick.current) setPicked(next);
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    if (picked === 'reading') return;
    const form = event.currentTarget;
    const values = new FormData(form);
    const channel = options.find(({ channelId }) => channelId === values.get('channelId'));
    if (!channel) return;
    const sourceNote = String(values.get('sourceNote'));
    add(
      picked.flatMap(({ file, format, rejection, durationMs }, index) => {
        if (!format || rejection) return [];
        const typedMs = Math.ceil(Number(values.get(`seconds-${index}`)) * 1000);
        const upload = { ...format, sourceNote, ...(isTimed(format) && { durationMs: durationMs ?? typedMs }) };
        return [{ file, channel, upload }];
      }),
    );
    // 채널은 이어서 고르기 쉽게 두고, 출처는 파일마다 다를 수 있어 비운다
    for (const name of ['files', 'sourceNote']) (form.elements.namedItem(name) as HTMLInputElement).value = '';
    setPicked([]);
  }

  const accepted = picked === 'reading' ? 0 : picked.filter(({ rejection }) => !rejection).length;

  return (
    <form method="post" onSubmit={submit} className="flex flex-col gap-4">
      <div className="flex flex-col gap-1">
        <label htmlFor={`${id}-channel`} className="font-medium">
          채널
        </label>
        <select id={`${id}-channel`} name="channelId" className={input} defaultValue="" required>
          <option value="" disabled>
            {channels.isPending ? '불러오는 중' : '채널을 고르세요'}
          </option>
          {channelLabels(options).map(({ channel, label }) => (
            <option key={channel.channelId} value={channel.channelId}>
              {label}
            </option>
          ))}
        </select>
        {channels.data && options.length === 0 && <p className="text-sm text-muted">볼 수 있는 채널이 없습니다</p>}
      </div>
      {channels.error && (
        <ErrorNotice error={channels.error}>
          {!channels.isFetchNextPageError && (
            <button type="button" className={button} onClick={() => void channels.refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
      {channels.hasNextPage && (
        <button
          type="button"
          className={button}
          disabled={channels.isFetchingNextPage}
          onClick={() => void channels.fetchNextPage()}
        >
          {channels.isFetchingNextPage ? '불러오는 중' : '채널 더 보기'}
        </button>
      )}

      <div className="flex flex-col gap-1">
        <label htmlFor={`${id}-files`} className="font-medium">
          파일
        </label>
        {/* accept 를 두면 폰의 파일 선택기가 srt 같은 형식을 고르지 못하게 하기도 한다 */}
        <input
          id={`${id}-files`}
          type="file"
          name="files"
          className={`${input} py-2 file:mr-3 file:underline decoration-line underline-offset-4 hover:decoration-ink`}
          aria-describedby={`${id}-files-hint`}
          onChange={(event) => void pick(event)}
          multiple
        />
        <p id={`${id}-files-hint`} className="text-sm text-muted">
          영상 mp4(512MiB), 음성 wav·mp3·m4a(64MiB), 이미지 png·jpg·webp(20MiB), 자막 json·srt·vtt(1MiB)
        </p>
      </div>
      {picked === 'reading' && <p role="status">고른 파일을 확인하는 중입니다</p>}
      {picked !== 'reading' && picked.length > 0 && (
        <ul className="flex flex-col gap-3">
          {picked.map(({ file, rejection, durationMs }, index) => (
            <li key={index} className="flex flex-col gap-1">
              <p className="break-all">
                {file.name} <span className="text-sm text-muted">{fileSize(file.size)}</span>
              </p>
              {rejection && (
                <p role="alert" className="text-sm text-danger">
                  가져오지 않습니다. {rejection}
                </p>
              )}
              {durationMs === null && (
                <TextField
                  label={`${file.name} 길이(초)`}
                  hint="이 브라우저가 길이를 읽지 못했습니다. 직접 적어 주세요"
                  name={`seconds-${index}`}
                  type="number"
                  inputMode="decimal"
                  min={0.001}
                  max={2_147_483}
                  step="any"
                  required
                />
              )}
            </li>
          ))}
        </ul>
      )}

      <TextField
        label="출처 메모"
        name="sourceNote"
        hint="어디서 어떻게 만들었는지. 고른 파일에 모두 붙습니다. 500자까지"
        title="공백이 아닌 글자"
        pattern=".*\S.*"
        maxLength={500}
        required
      />
      <button type="submit" className={primaryButton} disabled={accepted === 0}>
        {accepted > 1 ? `파일 ${accepted}개 가져오기` : '가져오기'}
      </button>
    </form>
  );
}
