import { useEffect, useState } from 'react';

/** 화면을 켜 둔 사이 기한이 지나면 표시도 바뀌게 1분마다 다시 본다. */
export function useNow(): number {
  const [now, setNow] = useState(() => Date.now());
  useEffect(() => {
    const timer = setInterval(() => setNow(Date.now()), 60_000);
    return () => clearInterval(timer);
  }, []);
  return now;
}
