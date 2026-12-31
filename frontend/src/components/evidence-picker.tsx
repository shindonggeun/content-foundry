import { useEffect, useId, useRef, useState, type ReactNode } from 'react';
import { findFormat, rejectionOf } from '@/files/formats';
import type { ImportItem } from '@/files/import-file';
import { useImports } from '@/files/imports';
import { textErrors, tidy } from '@/sounds/track';
import { fileSize } from './file-parts';
import { Item } from './import-list';
import { Choices } from './sound-parts';
import { button, input } from './styles';
import { TextField } from './text-field';
import { useChannel } from './use-channels';

export type Evidence = { assetId: string; label: string };

const isImageOf = (channelId: string, { channel, upload }: ImportItem) =>
  channel.channelId === channelId && upload.kind === 'IMAGE';

/** 고를 수 있는 증빙. 이 채널에서 이번에 가져온 이미지와 앞 기록의 증빙이다. */
export function useEvidence(channelId: string, previous: string | null): { options: Evidence[]; uploading: boolean } {
  const { items } = useImports();
  const imported = items.flatMap(({ file, step, asset, upload }) =>
    step === 'done' && asset?.kind === 'IMAGE' && asset.channelId === channelId
      ? [{ assetId: asset.assetId, label: `${file.name} (${fileSize(file.size)}) · ${upload.sourceNote}` }]
      : [],
  );
  const options = [
    ...(previous === null ? [] : [{ assetId: previous, label: '마지막 기록의 증빙 이미지' }]),
    ...imported.filter(({ assetId }) => assetId !== previous),
  ];
  return { options, uploading: items.some((item) => item.step !== 'done' && isImageOf(channelId, item)) };
}

type Props = {
  channelId: string;
  defaultNote: string;
  options: Evidence[];
  value: string;
  onChange: (assetId: string) => void;
  errors: string[];
  hint?: string;
  /** 선택지를 더 불러오는 버튼. */
  more?: ReactNode;
};

/** 권리 기록 폼 안에 있어 따로 폼을 두지 않는다. 올린 이미지를 자동으로 고르지 않는다. */
export function EvidencePicker({
  channelId,
  defaultNote,
  options,
  value,
  onChange,
  errors,
  hint = '이용 조건을 찍은 이미지입니다. 이번에 이 채널로 가져온 이미지와 마지막 기록의 증빙만 고를 수 있습니다',
  more,
}: Props) {
  const id = useId();
  const { items, blocked, add } = useImports();
  const { channel } = useChannel(channelId);
  const [picked, setPicked] = useState<File | null>(null);
  const [note, setNote] = useState(defaultNote);
  const [problem, setProblem] = useState<{ file?: string; note?: string[] }>({});
  const fileInput = useRef<HTMLInputElement>(null);
  const title = useRef<HTMLParagraphElement>(null);

  const unfinished = items.filter(
    (item) =>
      item.step !== 'done' &&
      // 다른 화면에서 멈춘 파일이 이 이미지를 막고 있으면 여기서도 풀 수 있게 한다
      (isImageOf(channelId, item) || (blocked && item.failed)),
  );
  const count = unfinished.length;
  const before = useRef(count);
  useEffect(() => {
    // 초점이 있던 파일이 다 올라가 목록에서 빠졌다
    if (count < before.current && document.activeElement === document.body) title.current?.focus({ preventScroll: true });
    before.current = count;
  }, [count]);

  function upload() {
    const format = picked && findFormat(picked);
    const sourceNote = tidy(note);
    const rejection = !picked
      ? '이미지를 고르세요'
      : format?.kind !== 'IMAGE'
        ? '증빙은 png, jpg, webp 이미지만 받습니다'
        : rejectionOf(picked, format);
    const noteErrors = sourceNote === '' ? ['출처 메모를 적으세요'] : textErrors(note, 500);
    setProblem({ file: rejection ?? undefined, note: noteErrors });
    if (!picked || !format || rejection) return fileInput.current?.focus();
    if (noteErrors.length > 0) return;
    add([{ file: picked, channel: channel ?? { channelId, slug: channelId }, upload: { ...format, sourceNote } }]);
    setPicked(null);
    if (fileInput.current) fileInput.current.value = '';
  }

  return (
    <Choices
      name="evidenceAssetId"
      legend="증빙 이미지"
      hint={hint}
      options={options.map(({ assetId, label }) => ({ value: assetId, label }))}
      value={value}
      onChange={onChange}
      errors={errors}
    >
      <p ref={title} tabIndex={-1} role="status">
        {options.length === 0 ? '고를 수 있는 이미지가 없습니다. 아래에서 올리세요' : `고를 수 있는 이미지 ${options.length}개`}
      </p>
      {more}
      {unfinished.length > 0 && (
        <ul className="flex flex-col gap-3">
          {unfinished.map((item) => (
            <Item key={item.id} item={item} onRemoved={() => title.current?.focus()} />
          ))}
        </ul>
      )}
      <div className="flex flex-col gap-3 rounded-lg border border-line p-4">
        <div className="flex flex-col gap-1">
          <label htmlFor={`${id}-file`} className="font-medium">
            올릴 이미지
          </label>
          <input
            ref={fileInput}
            id={`${id}-file`}
            type="file"
            className={`${input} py-2 file:mr-3 file:underline decoration-line underline-offset-4 hover:decoration-ink`}
            aria-invalid={Boolean(problem.file)}
            aria-describedby={`${id}-file-hint ${id}-file-error`}
            onChange={({ target }) => {
              setPicked(target.files?.[0] ?? null);
              setProblem({});
            }}
          />
          <p id={`${id}-file-hint`} className="text-sm text-muted">
            png·jpg·webp, 20MiB 까지
          </p>
          <p id={`${id}-file-error`} className="text-sm break-words text-danger empty:hidden">
            {problem.file}
          </p>
        </div>
        <TextField
          label="이미지의 출처 메모"
          hint="어디를 찍은 이미지인지. 500자까지"
          value={note}
          onChange={({ target }) => setNote(target.value)}
          onKeyDown={(event) => {
            // 바깥 폼이 제출되지 않게 한다. 한글을 조합하는 중의 Enter 는 글자를 정하는 것이다
            if (event.key === 'Enter' && !event.nativeEvent.isComposing) event.preventDefault();
          }}
          errors={problem.note}
        />
        <button type="button" className={button} onClick={upload}>
          이미지 올리기
        </button>
      </div>
    </Choices>
  );
}
