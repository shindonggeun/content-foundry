'use client';

import { useQueryClient } from '@tanstack/react-query';
import { createContext, useContext, useEffect, useEffectEvent, useState, type ReactNode } from 'react';
import { ApiError, newKey } from '@/api/client';
import { currentCsrfToken, recheckSession, reloadSession } from '@/session/session';
import { importFile, type ImportItem } from './import-file';

type Update = Parameters<typeof importFile>[2];
type NewImport = Pick<ImportItem, 'file' | 'channel' | 'upload'>;
type Imports = {
  items: ImportItem[];
  /** 멈춘 파일을 다시 시도하거나 뺄 때까지 다음 파일을 시작하지 않는다. */
  blocked: boolean;
  add: (files: NewImport[]) => void;
  retry: (id: string) => void;
  remove: (id: string) => void;
};

const ImportsContext = createContext<Imports | null>(null);

export function useImports(): Imports {
  const imports = useContext(ImportsContext);
  if (!imports) throw new Error('useImports 는 ImportsProvider 안에서만 쓴다');
  return imports;
}

const isWaiting = ({ step, failed }: ImportItem) => step === 'waiting' && !failed;
const isRunning = ({ step, failed }: ImportItem) => step !== 'waiting' && step !== 'done' && !failed;
/** 세션, 권한, 저장소 문제는 다음 파일도 같은 결과가 된다. */
const stopsQueue = ({ failed, error }: ImportItem) => failed && [401, 403, 503].includes(error?.status ?? 0);

const withChange = (id: string, change: Partial<ImportItem>) => (items: ImportItem[]) =>
  items.map((item) => (item.id === id ? { ...item, ...change } : item));

/** 한 번에 한 파일씩 올린다. 화면을 옮겨도 이어지고, 로그아웃하거나 세션이 끝나 사라지면 올리기를 끊는다. */
export function ImportsProvider({ children }: { children: ReactNode }) {
  const client = useQueryClient();
  const [items, setItems] = useState<ImportItem[]>([]);

  const blocked = items.some(stopsQueue);
  const current = items.find(isRunning) ?? (blocked ? undefined : items.find(isWaiting));
  const currentId = current?.id;
  // 멈춰 있어도 새로고침하면 기다리던 목록이 사라진다
  const unfinished = items.some((item) => isRunning(item) || isWaiting(item));

  // 시작할 때의 항목을 쓴다. 의존성에 넣으면 진행률이 바뀔 때마다 처음부터 다시 한다
  const start = useEffectEvent((update: Update, signal: AbortSignal) =>
    current ? importFile(current, () => currentCsrfToken(client), update, signal) : undefined,
  );

  // 목록에서 빼거나 화면이 사라지면 정리 함수가 올리던 요청을 끊는다
  useEffect(() => {
    if (!currentId) return;
    const controller = new AbortController();
    const { signal } = controller;
    const update: Update = (change) => {
      if (signal.aborted) return;
      setItems(withChange(currentId, change));
      if (change.step !== 'done') return;
      // 보관함을 보는 동안 뒤에서 끝난 파일이 보이게 한다
      void client.invalidateQueries({ queryKey: ['assets'] });
      void client.invalidateQueries({ queryKey: ['storage-usage'] });
    };
    start(update, signal)?.catch((failure: unknown) => {
      if (signal.aborted) return;
      const error = failure instanceof ApiError ? failure : null;
      update({ failed: true, error });
      // 올리는 중에 API 가 거절하고 끊으면 이유를 잃기도 한다. 토큰이 바뀐 것이었으면 새 토큰을 받아 둔다
      if (error) void (error.outcomeUnknown ? reloadSession(client) : recheckSession(client, error));
    });
    return () => controller.abort();
  }, [client, currentId]);

  useEffect(() => {
    if (!unfinished) return;
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [unfinished]);

  const imports: Imports = {
    items,
    blocked,
    add: (files) =>
      setItems((before) => [
        ...before,
        ...files.map((file) => ({
          ...file,
          id: newKey(),
          step: 'waiting' as const,
          failed: false,
          error: null,
          doneBytes: 0,
          sha256: null,
          asset: null,
          idempotencyKey: newKey(),
        })),
      ]),
    retry: (id) => setItems(withChange(id, { step: 'waiting', failed: false })),
    remove: (id) => setItems((before) => before.filter((item) => item.id !== id)),
  };
  return <ImportsContext value={imports}>{children}</ImportsContext>;
}
