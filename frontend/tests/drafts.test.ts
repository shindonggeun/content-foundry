import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { draftKey, dropSent, forgetDrafts, sentKey, useDraft, writeDraft } from '@/conversations/drafts';
import './helpers';

const NAME = 'content-foundry.draft.user-1.c1';
const stored = () => JSON.parse(localStorage.getItem(NAME) ?? 'null') as unknown;
const draft = (userId = 'user-1') => renderHook(() => useDraft(userId, 'c1')).result;
const write = (text: string) => writeDraft('user-1', 'c1', text);
const send = (text: string) => draftKey('user-1', 'c1', text);

afterEach(() => {
  vi.unstubAllGlobals();
  forgetDrafts();
});

/** 저장소는 같고 메모리는 따로인 다른 탭. 새로고침한 뒤이기도 하다. */
async function otherTab() {
  vi.resetModules();
  const { writeDraft: writeIn, draftKey: keyIn, dropSent: dropIn, forgetDrafts: forget } = await import('@/conversations/drafts');
  return {
    write: (text: string) => writeIn('user-1', 'c1', text),
    send: (text: string) => keyIn('user-1', 'c1', text),
    accepted: (key: string) => dropIn('user-1', 'c1', key),
    logOut: () => forget(),
  };
}

/** 저장소를 바꾼 탭에는 오지 않고 다른 탭에만 온다. */
const heard = () => act(() => void window.dispatchEvent(new StorageEvent('storage', { key: NAME })));

describe('쓰던 글과 키', () => {
  it('보내기 전에 키를 저장하고, 새로고침하거나 고쳤다가 되돌린 같은 글은 같은 키로 보낸다', async () => {
    write('질문');
    expect(sentKey(draft().current)).toBeNull();
    const key = send('질문');
    expect(stored()).toEqual({ text: '질문', sent: { text: '질문', key } });
    expect((await otherTab()).send('질문')).toBe(key);
    write('질문!');
    expect(sentKey(draft().current)).toBeNull();
    write('질문');
    expect(sentKey(draft().current)).toBe(key);
    expect(send('질문')).toBe(key);
  });

  it('글이 바뀌면 새 키를 쓰고, 모두 지우면 키도 잊는다', () => {
    write('질문');
    const key = send('질문');
    write('질문!');
    const second = send('질문!');
    expect(second).not.toBe(key);
    write('');
    expect(localStorage.length).toBe(0);
    write('질문!');
    expect(send('질문!')).not.toBe(second);
  });

  it('접수된 글만 지우고, 그사이 쓴 다른 글은 둔다', () => {
    write('질문');
    const key = send('질문');
    dropSent('user-1', 'c1', 'resend-message-2');
    expect(draft().current.text).toBe('질문');
    write('다음 글');
    dropSent('user-1', 'c1', key);
    expect(stored()).toEqual({ text: '다음 글', sent: null });
    dropSent('user-1', 'c1', send('다음 글'));
    expect(localStorage.length).toBe(0);
  });

  it('사용자를 주면 다른 사용자의 것만, 안 주면 모두 지운다', () => {
    localStorage.setItem('다른 앱', '남긴다');
    write('내 글');
    writeDraft('user-2', 'c1', '남의 글');
    forgetDrafts('user-1');
    expect([draft().current.text, draft('user-2').current.text]).toEqual(['내 글', '']);
    forgetDrafts();
    expect(Object.keys(localStorage)).toEqual(['다른 앱']);
    localStorage.clear();
  });

  it.each(['{"text":', 'null', '{"text":1}'])('깨진 값 %s 은 없는 것으로 본다', (value) => {
    localStorage.setItem(NAME, value);
    expect(draft().current).toEqual({ text: '', sent: null });
  });

  it('저장소가 막혀 있어도 동작하고, 다시 쓸 수 있게 되면 저장소가 원본이다', async () => {
    const blocked = () => {
      throw new DOMException('막힘', 'SecurityError');
    };
    vi.stubGlobal('localStorage', { getItem: blocked, setItem: blocked, removeItem: blocked });
    write('질문');
    const key = send('질문');
    expect(draft().current).toEqual({ text: '질문', sent: { text: '질문', key } });
    dropSent('user-1', 'c1', key);
    expect(draft().current.text).toBe('');
    write('막힌 동안 쓴 글');
    vi.unstubAllGlobals();
    expect(draft().current.text).toBe('막힌 동안 쓴 글');
    write('풀린 뒤');
    (await otherTab()).write('다른 탭의 글');
    expect(draft().current.text).toBe('다른 탭의 글');
  });
});

describe('두 탭', () => {
  it('같은 대화의 글과 키를 함께 쓴다', async () => {
    const other = await otherTab();
    const here = draft();
    other.write('폰 글');
    heard();
    expect(here.current.text).toBe('폰 글');
    expect(send('폰 글')).toBe(other.send('폰 글'));
  });

  it('다른 탭이 보낸 글이 접수돼도 그사이 이 탭에서 쓴 글은 남는다', async () => {
    const other = await otherTab();
    const here = draft();
    other.write('질문');
    const key = other.send('질문');
    act(() => write('이 탭의 다음 글'));
    other.accepted(key);
    heard();
    expect(here.current).toEqual({ text: '이 탭의 다음 글', sent: null });
  });

  it('다른 탭이 로그아웃하면 이 탭에서도 사라지고 되살아나지 않는다', async () => {
    const other = await otherTab();
    const here = draft();
    act(() => write('쓰던 글'));
    other.logOut();
    // 뒤로 가기 캐시에 있으면 storage 사건을 듣지 못한다
    act(() => void window.dispatchEvent(new Event('pageshow')));
    expect(here.current.text).toBe('');
    act(() => write('새 글'));
    expect(stored()).toEqual({ text: '새 글', sent: null });
  });
});
