'use client';

import { useEffect, useEffectEvent, useState } from 'react';
import { flushSync } from 'react-dom';
import { button, heading, page, primaryButton } from './styles';

/** 서버는 해시만 두어 다시 보여 줄 수 없다. */
export function RecoveryCodes({ codes, onDone }: { codes: string[]; onDone: () => void }) {
  const [copied, setCopied] = useState<boolean | null>(null);
  // HTTPS 나 localhost 가 아니면 없다
  const clipboard = navigator.clipboard as Clipboard | undefined;

  // 뒤로 가기 캐시는 화면을 그대로 얼린다. 얼기 전에 지운다
  const forget = useEffectEvent(() => flushSync(onDone));
  useEffect(() => {
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    const leave = () => forget();
    window.addEventListener('beforeunload', confirmLeave);
    window.addEventListener('pagehide', leave);
    return () => {
      window.removeEventListener('beforeunload', confirmLeave);
      window.removeEventListener('pagehide', leave);
    };
  }, []);

  const copy = () =>
    clipboard!.writeText(codes.join('\n')).then(
      () => setCopied(true),
      () => setCopied(false),
    );

  return (
    <main className={page}>
      <h1 className={heading}>복구 코드</h1>
      <p>
        인증 앱을 쓸 수 없을 때 코드 대신 입력합니다. <strong>지금 한 번만 보입니다.</strong> 비밀번호와 다른 곳에
        보관하세요. 코드마다 한 번씩만 쓸 수 있고, 전에 받은 복구 코드는 쓸 수 없습니다.
      </p>
      <ul aria-label="복구 코드" className="flex flex-col gap-1 rounded-lg border border-line bg-panel p-4 font-mono">
        {codes.map((code) => (
          <li key={code}>{code}</li>
        ))}
      </ul>
      {clipboard && (
        <button type="button" className={button} onClick={() => void copy()}>
          복구 코드 복사
        </button>
      )}
      <p role="status" className="empty:hidden">
        {copied !== null && (copied ? '복사했습니다' : '복사하지 못했습니다. 직접 옮겨 적으세요')}
      </p>
      <button type="button" className={primaryButton} onClick={onDone}>
        보관했습니다
      </button>
    </main>
  );
}

export function RecoveryCodesLost({ onDone }: { onDone: () => void }) {
  return (
    <main className={page}>
      <h1 className={heading}>복구 코드를 받지 못했습니다</h1>
      <p role="alert">
        2단계 인증은 켜졌지만 응답을 잃어 복구 코드를 보여 줄 수 없습니다. 보안 화면의 &quot;복구 코드 다시
        발급&quot;에서 새로 받으세요.
      </p>
      <button type="button" className={primaryButton} onClick={onDone}>
        계속
      </button>
    </main>
  );
}
