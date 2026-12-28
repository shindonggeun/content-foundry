import { act, renderHook } from '@testing-library/react';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { draftKey, dropDraft, forgetDrafts, useDraft, writeDraft } from '@/conversations/drafts';
import './helpers';

const NAME = 'content-foundry.draft.user-1.c1';
const stored = (name = NAME) => JSON.parse(localStorage.getItem(name) ?? 'null') as unknown;
const draft = (userId = 'user-1', id = 'c1') => renderHook(() => useDraft(userId, id)).result;

// helpers 의 afterEach 가 먼저 등록돼 나중에 돈다. 그전에 지운다
afterEach(() => forgetDrafts());

/** 새로고침처럼 메모리를 비우고 저장소만 남긴다. */
async function reloaded() {
  vi.resetModules();
  const fresh = await import('@/conversations/drafts');
  return fresh;
}

describe('쓰던 글', () => {
  it('보내기 전에 키를 저장하고, 새로고침한 뒤 같은 글은 같은 키로 보낸다', async () => {
    writeDraft('user-1', 'c1', '질문');
    const key = draftKey('user-1', 'c1');
    expect(stored()).toEqual({ text: '질문', key });
    expect(draftKey('user-1', 'c1')).toBe(key);
    const fresh = await reloaded();
    expect(fresh.draftKey('user-1', 'c1')).toBe(key);
  });

  it('글이 바뀌면 새 키를 쓰고, 비우면 저장소에서 지운다', () => {
    writeDraft('user-1', 'c1', '질문');
    const key = draftKey('user-1', 'c1');
    writeDraft('user-1', 'c1', '질문!');
    expect(draftKey('user-1', 'c1')).not.toBe(key);
    writeDraft('user-1', 'c1', '');
    expect(localStorage.length).toBe(0);
  });

  it('접수된 글만 지운다', () => {
    writeDraft('user-1', 'c1', '질문');
    const key = draftKey('user-1', 'c1');
    dropDraft('user-1', 'c1', 'resend-message-2');
    expect(draft().current.text).toBe('질문');
    dropDraft('user-1', 'c1', key);
    expect(draft().current).toEqual({ text: '', key: null });
    expect(localStorage.length).toBe(0);
  });

  it('다른 사용자의 것만 지우고, 로그아웃하면 모두 지운다', () => {
    localStorage.setItem('다른 앱', '남긴다');
    writeDraft('user-1', 'c1', '내 글');
    writeDraft('user-2', 'c1', '남의 글');
    forgetDrafts('user-1');
    expect([draft().current.text, draft('user-2').current.text]).toEqual(['내 글', '']);
    expect(localStorage.length).toBe(2);
    forgetDrafts();
    expect(draft().current.text).toBe('');
    expect(Object.keys(localStorage)).toEqual(['다른 앱']);
    localStorage.clear();
  });

  it('다른 탭이 지운 글은 이 탭에서도 사라지고, 다른 탭이 쓰는 글은 이 탭의 글을 덮지 않는다', () => {
    const { result } = renderHook(() => useDraft('user-1', 'c1'));
    act(() => writeDraft('user-1', 'c1', '이 탭'));
    act(() => void window.dispatchEvent(new StorageEvent('storage', { key: NAME, newValue: '{"text":"다른 탭","key":null}' })));
    expect(result.current.text).toBe('이 탭');
    localStorage.removeItem(NAME);
    act(() => void window.dispatchEvent(new StorageEvent('storage', { key: NAME, newValue: null })));
    expect(result.current.text).toBe('');
  });

  it('저장소가 막혀 있거나 값이 깨졌어도 동작한다', () => {
    localStorage.setItem(NAME, '{"text":');
    expect(draft().current.text).toBe('');
    const blocked = () => {
      throw new DOMException('막힘', 'SecurityError');
    };
    vi.stubGlobal('localStorage', { getItem: blocked, setItem: blocked, removeItem: blocked });
    writeDraft('user-1', 'c1', '질문');
    const key = draftKey('user-1', 'c1');
    expect(draft().current).toEqual({ text: '질문', key });
    dropDraft('user-1', 'c1', key);
    expect(draft().current.text).toBe('');
    vi.unstubAllGlobals();
  });
});
