import type { ReactNode } from 'react';

/** 딸린 정보를 띄어쓰기로 나눠 한 줄에 늘어놓는다. 빈 값은 건너뛴다. */
export function Meta({ id, items }: { id?: string; items: ReactNode[] }) {
  return (
    <p id={id} className="flex flex-wrap gap-x-4 gap-y-0.5 text-sm text-muted">
      {items.filter(Boolean).map((item, index) => (
        <span key={index} className="min-w-0 break-words">
          {item}{' '}
        </span>
      ))}
    </p>
  );
}
