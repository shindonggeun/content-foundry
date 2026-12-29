import { useEffect, useState } from 'react';

/** 화면을 켜 둔 사이 기한이 지나면 표시도 바뀌게 다시 본다. 따로 정하지 않으면 1분마다 본다. */
export function useNow(intervalMs = 60_000): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), intervalMs);
    return () => clearInterval(timer);
  }, [intervalMs]);
  return now;
}
