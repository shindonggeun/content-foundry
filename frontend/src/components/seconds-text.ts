import { useState } from 'react';

const secondsText = (ms: number) => ms ? String(ms / 1000) : '';

/** 초를 밀리초 정수로 읽는다. 형식이 틀리면 0 이다. */
export function secondsToMs(text: string) {
  const value = text.trim();
  if (!/^(?:\d+\.?\d{0,3}|\.\d{1,3})$/.test(value)) return 0;
  const ms = Math.round(Number(value) * 1000);
  return Number.isSafeInteger(ms) ? ms : 0;
}

/** 입력 중인 글자는 그대로 두고, 바깥에서 길이가 바뀐 때만 다시 쓴다. */
export function useSecondsText(value: number, read = secondsToMs) {
  const [typed, setTyped] = useState({ text: secondsText(value), value });
  if (typed.value !== value) {
    setTyped({ text: read(typed.text) === value ? typed.text : secondsText(value), value });
  }
  return [typed.text, (text: string) => setTyped({ text, value })] as const;
}
