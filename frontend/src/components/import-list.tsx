'use client';

import Link from 'next/link';
import { useId, useRef } from 'react';
import { channelName } from '@/api/channel-names';
import type { ImportItem, Step } from '@/files/import-file';
import { useImports } from '@/files/imports';
import { ErrorNotice } from './error-notice';
import { fileSize, Rights, StorageHint } from './file-parts';
import { button, rows, row, sectionHeading } from './styles';
import { useChannelName } from './use-channels';

const STEPS: Record<Step, string> = {
  waiting: '차례를 기다리는 중',
  hashing: '파일을 읽어 확인하는 중',
  checking: '서버의 상태를 확인하는 중',
  creating: '서버에 접수하는 중',
  uploading: '올리는 중',
  completing: '서버가 확정하는 중',
  done: '가져왔습니다',
};

// Tailwind 가 테두리를 정해 브라우저의 기본 모양과 accent-color 가 꺼진다
const progressBar =
  'h-2 w-full bg-line [&::-moz-progress-bar]:bg-accent [&::-webkit-progress-bar]:bg-line [&::-webkit-progress-value]:bg-accent';

export function ImportList() {
  const { items } = useImports();
  const heading = useRef<HTMLHeadingElement>(null);
  return (
    <section className="flex flex-col gap-3">
      <h2 ref={heading} tabIndex={-1} className={sectionHeading}>이번에 가져온 파일</h2>
      <p className="text-sm text-muted">
        보관함 전체가 아닙니다. 새로고침하면 이 목록은 사라지지만, 가져온 파일은 채널의 파일 보관함에서 다시 열 수
        있습니다.
      </p>
      {items.length === 0 ? (
        <p>아직 없습니다</p>
      ) : (
        <ul className={rows}>
          {items.map((item) => (
            <Item key={item.id} item={item} onRemoved={() => heading.current?.focus()} />
          ))}
        </ul>
      )}
    </section>
  );
}

export function Item({ item, onRemoved }: { item: ImportItem; onRemoved: () => void }) {
  const nameId = useId();
  const name = useRef<HTMLParagraphElement>(null);
  const { blocked, retry, remove } = useImports();
  const { id, file, channel, step, failed, error, doneBytes, asset } = item;
  const channelLabel = useChannelName(channel.channelId, channelName(channel));
  const measured = !failed && (step === 'hashing' || (step === 'uploading' && doneBytes < file.size));
  const percent = Math.floor((doneBytes / file.size) * 100);
  // 형식이나 내용이 접수한 값과 달라 거절됐다. 같은 파일을 다시 보내도 결과가 같다
  const rejected = error?.code === 'UNPROCESSABLE_REQUEST';

  let status = STEPS[step];
  if (step === 'waiting' && blocked) status = '멈춘 파일을 다시 시도하거나 빼면 이어집니다';
  // 다 보내도 서버가 확인하고 저장하는 일이 남는다
  if (step === 'uploading' && doneBytes >= file.size) status = '다 보냈습니다. 서버가 저장하는 중';

  return (
    <li className={row}>
      <p ref={name} id={nameId} tabIndex={-1} className="font-semibold break-all">
        {file.name}
      </p>
      <p className="text-sm break-all text-muted">
        {channelLabel && `${channelLabel}, `}{fileSize(file.size)}
      </p>
      <div className="flex items-center justify-between gap-2">
        <p role="status">{failed ? `가져오지 못했습니다 (${STEPS[step]} 멈춤)` : status}</p>
        {measured && <p>{percent}%</p>}
      </div>
      {measured && (
        <progress className={progressBar} aria-label={`${file.name} 진행률`} max={100} value={percent} />
      )}
      {failed &&
        (error ? (
          <ErrorNotice error={error}>
            <StorageHint error={error} />
            {error.outcomeUnknown && <p>서버에는 처리됐을 수 있습니다. 다시 시도하면 상태부터 확인하고 이어서 합니다.</p>}
            {step === 'uploading' && error.code === null && (
              <p>고른 뒤에 파일을 고치거나 옮겼으면 목록에서 빼고 다시 고르세요.</p>
            )}
            {rejected && <p>다시 올려도 결과가 같습니다. 목록에서 빼고, 파일을 확인한 뒤 다시 고르세요.</p>}
          </ErrorNotice>
        ) : (
          <p role="alert" className="text-danger">
            파일을 읽지 못했습니다. 옮기거나 고쳤으면 목록에서 빼고 다시 고르세요.
          </p>
        ))}
      {step === 'done' && asset && (
        <p>
          <Rights status={asset.rightsStatus} />
          {/* 소리나 영상의 권리를 기록해도 이 목록은 다시 읽지 않는다 */}
          {(asset.kind === 'AUDIO' || asset.kind === 'VIDEO') && <span className="text-sm text-muted"> 가져올 때 기준</span>}
        </p>
      )}
      <div className="flex flex-wrap gap-2">
        {step === 'done' && asset && (
          <Link href={`/files/view?id=${asset.assetId}`} className={button} aria-describedby={nameId}>
            열기
          </Link>
        )}
        {step === 'done' && asset?.kind === 'AUDIO' && (
          <Link href={`/sounds/new?asset=${asset.assetId}`} className={button} aria-describedby={nameId}>
            음악·효과음으로 등록
          </Link>
        )}
        {failed && !rejected && (
          <button
            type="button"
            className={button}
            aria-describedby={nameId}
            onClick={() => {
              retry(id);
              // 누른 버튼이 사라지므로 초점을 남길 곳으로 옮긴다
              name.current?.focus();
            }}
          >
            다시 시도
          </button>
        )}
        {/* 확정하는 중에는 빼도 서버가 확정할 수 있어 결과를 볼 때까지 둔다 */}
        {(failed || step !== 'completing') && (
          <button
            type="button"
            className={button}
            aria-describedby={nameId}
            onClick={() => {
              remove(id);
              onRemoved();
            }}
          >
            {removeLabel(item)}
          </button>
        )}
      </div>
    </li>
  );
}

function removeLabel({ step, failed }: ImportItem): string {
  if (step === 'done') return '화면에서만 지우기';
  return failed || step === 'waiting' ? '목록에서 빼기' : '취소';
}
