import { cleanup, render, screen, within } from '@testing-library/react';
import userEvent from '@testing-library/user-event';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { AnswerMarkdown } from '@/components/answer-markdown';
import { MessageItem } from '@/components/answer-parts';
import { settle } from '@/conversations/streaming-markdown';
import { answer, question, streaming } from './conversation-helpers';

afterEach(() => {
  cleanup();
  vi.restoreAllMocks();
});

const show = (text: string, live = false) => render(<AnswerMarkdown text={text} streaming={live} />).container;

describe('서식', () => {
  it('제목, 목록, 표, 인용, 코드를 요소로 보인다', () => {
    const container = show(
      '# 큰 제목\n\n3. 셋\n4. 넷\n\n- [x] 끝\n\n| 이름 | 값 |\n|---|---|\n| 가 | 1 |\n\n> 인용\n\n---\n\n`짧은` 코드\n둘째 줄\n\n```\n긴 코드\n```\n\n각주[^1]\n\n[^1]: 설명',
    );
    expect(screen.getByRole('heading', { level: 3, name: '큰 제목' })).not.toBeNull();
    expect(screen.getByRole('heading', { name: '각주' }).className).toContain('sr-only');
    expect(screen.queryByRole('heading', { level: 1 })).toBeNull();
    expect(container.querySelector('ol')!.getAttribute('start')).toBe('3');
    expect(screen.getByRole('checkbox', { name: '완료' })).not.toBeNull();
    const table = within(screen.getByRole('group', { name: '표' })).getByRole('table');
    expect(within(table).getAllByRole('columnheader').map((th) => [th.textContent, th.getAttribute('scope')])).toEqual([['이름', 'col'], ['값', 'col']]);
    expect(container.querySelector('blockquote')!.textContent?.trim()).toBe('인용');
    expect(container.querySelector('hr')).not.toBeNull();
    expect(container.querySelector('p code')!.textContent).toBe('짧은');
    expect(container.querySelector('p br')).not.toBeNull();
    expect(screen.getByRole('group', { name: '코드' }).textContent).toBe('긴 코드\n');
  });

  it.each([
    ['[공식 문서](https://example.com/a?b=1)', 'https://example.com/a?b=1', '공식 문서 (example.com)'],
    ['https://example.com/a', 'https://example.com/a', 'https://example.com/a'],
    ['[https://good.example](https://evil.example/)', 'https://evil.example/', 'https://good.example (evil.example)'],
    ['https://good.example@evil.example/', 'https://good.example@evil.example/', 'https://good.example@evil.example/ (evil.example)'],
  ])('%s 는 새 창 링크다', (source, href, text) => {
    const container = show(source);
    const link = screen.getByRole('link');
    expect([link.getAttribute('href'), link.getAttribute('title'), link.getAttribute('target'), link.getAttribute('rel')]).toEqual([href, href, '_blank', 'noopener noreferrer']);
    expect(container.textContent).toBe(text);
  });

  it.each([
    '[누르기](javascript:alert(1))',
    '[메일](mailto:a@example.com)',
    '[상대](/channels)',
    '[같은 서버](//evil.example)',
    '[위로](#top)',
    '![그림](https://evil.example/a.png)',
    '[![그림](https://evil.example/a.png)](javascript:alert(1))',
  ])('%s 는 원문 글자다', (source) => {
    const container = show(source);
    expect(container.querySelector('a, img')).toBeNull();
    expect(container.textContent).toBe(source);
  });

  it('링크 안의 이미지는 글자로 두고, HTML 은 해석하지 않는다', () => {
    const container = show('[![그림](https://evil.example/a.png)](https://example.com/)\n\n<script>alert(1)</script>');
    expect(container.querySelectorAll('a')).toHaveLength(1);
    expect(container.querySelector('img, script')).toBeNull();
    expect(screen.getByRole('link').textContent).toBe('![그림](https://evil.example/a.png)');
    expect(container.textContent).toContain('<script>alert(1)</script>');
  });

  it.each([
    ['[주의]: 삭제하세요', '[주의]: 삭제하세요'],
    ['결론\n\n[출처]: https://example.com/a', '[출처]: https://example.com/a'],
    ['본문\n\n[^1]: 쓰이지 않은 각주', '[^1]: 쓰이지 않은 각주'],
    ['[문서][1]\n\n[1]: javascript:alert(1)', '[1]: javascript:alert(1)'],
    ['\uFEFF![a](https://e.example/a.png)', '![a](https://e.example/a.png)'],
    ['[](https://evil.example/)', 'https://evil.example/'],
  ])('%j 에서 글이 사라지지 않는다', (source, text) => {
    expect(show(source).textContent).toContain(text);
  });

  it('참조 링크는 링크로 보이고 정의는 숨긴다', () => {
    const container = show('[문서][1]\n\n[1]: https://example.com/a');
    expect(screen.getByRole('link').getAttribute('href')).toBe('https://example.com/a');
    expect(container.textContent!.trim()).toBe('문서 (example.com)');
  });

  it('파서가 다루지 못하는 답변은 원문으로 보인다', () => {
    vi.spyOn(console, 'error').mockImplementation(() => {});
    const text = `${'>'.repeat(3000)} a`;
    expect(show(text).textContent).toBe(text);
  });
});

describe('메시지', () => {
  const item = (message: ReturnType<typeof answer>) => render(<MessageItem message={message} />).container;

  it('질문은 원문 그대로이고 복사 버튼이 없다', () => {
    const container = item(question(1, '**굵게**\n- 항목'));
    expect(container.textContent).toContain('**굵게**\n- 항목');
    expect(container.querySelector('strong, ul, button')).toBeNull();
  });

  it('답변의 원문을 복사하고, 실패하면 알린다', async () => {
    const user = userEvent.setup();
    const write = vi.spyOn(navigator.clipboard, 'writeText');
    item(answer(2, '**굵게**'));
    await user.click(screen.getByRole('button', { name: '답변 복사' }));
    expect(write).toHaveBeenCalledWith('**굵게**');
    expect(await screen.findByText('복사했습니다')).not.toBeNull();
    write.mockRejectedValueOnce(new Error('거부'));
    await user.click(screen.getByRole('button', { name: '답변 복사' }));
    expect(await screen.findByText('복사하지 못했습니다')).not.toBeNull();
    expect(screen.queryByRole('status')).toBeNull();
  });

  it('받는 중에만 다듬고, 도중에 끊긴 답변은 받은 원문대로 보인다', () => {
    const { rerender, container } = render(<MessageItem message={streaming(2, '앞 **굵')} />);
    expect(container.querySelector('strong')!.textContent).toBe('굵');
    rerender(<MessageItem message={answer(2, '앞 **굵', { state: 'INTERRUPTED' })} />);
    expect(container.querySelector('strong')).toBeNull();
    expect(screen.getByText('앞 **굵')).not.toBeNull();
  });

  it('받는 중에는 복사 버튼이 없다', () => {
    userEvent.setup();
    item(streaming(2, '받는 중'));
    expect(screen.queryByRole('button')).toBeNull();
  });
});

describe('받는 중 다듬기', () => {
  it.each([
    ['문단\n-', '문단'],
    ['문단\n=', '문단'],
    ['문단\n\n## ', '문단\n'],
    ['문단\n1.', '문단'],
    ['``', ''],
    ['설명\n```js', '설명'],
    ['```\n**a', '```\n**a'],
    ['~~~\n|', '~~~\n|'],
    ['```\na\n```', '```\na\n```'],
    ['| 이름 | 값 |', ''],
    ['표\n| 이름 | 값 |\n|--', '표'],
    ['| 이름 |\n|---|', ''],
    ['| 이름 |\n|---|\n', '| 이름 |\n|---|'],
    ['| 이름 |\n|---|\n| 가', '| 이름 |\n|---|'],
    ['앞 **굵', '앞 **굵**'],
    ['앞 **굵*', '앞 **굵**'],
    ['앞 **', '앞'],
    ['앞 *', '앞'],
    ['**굵게**', '**굵게**'],
    ['*기울임*', '*기울임*'],
    ['- **하나\n- 둘', '- **하나\n- 둘'],
    ['* 항목 **굵', '* 항목 **굵**'],
    ['코드 `a', '코드 `a`'],
    ['코드 `', '코드'],
    ['`a ** b`', '`a ** b`'],
    ['`a **', '`a **`'],
    ['**a `b', '**a `b`**'],
    ['보기 [제목](https://exa', '보기 제목'],
    ['보기 ![그림](https://exa', '보기'],
    ['보기 ![그', '보기'],
    ['배열 a[0](인덱스', '배열 a[0](인덱스'],
    ['x = a**2 + 1', 'x = a**2 + 1'],
    ['glob src/**/*.ts 를', 'glob src/**/*.ts 를'],
    ['`a`**굵', '`a`**굵**'],
  ])('%j -> %j', (text, expected) => {
    expect(settle(text)).toBe(expected);
  });

  it.each([
    [' ', 'x'],
    [' -', 'x\nz'],
    ['`', '`x`'],
  ])('%j 를 되풀이한 긴 글에서 멈추지 않는다', (piece, end) => {
    const text = `|a|\n|${piece.repeat(100_000 / piece.length)}${end}`;
    const start = performance.now();
    settle(text);
    settle(text.slice(5));
    expect(performance.now() - start).toBeLessThan(500);
  });

  it('한 글자씩 늘어도 서식 표시가 날 것으로 보이지 않는다', () => {
    const text = '## 요약\n\n**핵심**은 `a ** 2` 다.\n- **하나**: [문서](https://example.com)\n-\n\n| 이름 | 값 |\n|---|---|\n| **가** | 1 |\n\n```\nx\n```\n끝';
    const view = render(<AnswerMarkdown text="" streaming />);
    for (let length = 1; length <= text.length; length++) {
      view.rerender(<AnswerMarkdown text={text.slice(0, length)} streaming />);
      const prose = view.container.cloneNode(true) as HTMLElement;
      prose.querySelectorAll('code').forEach((code) => code.remove());
      expect(prose.textContent, text.slice(0, length)).not.toMatch(/\*\*|\|-|-\||#|`|\]\(/);
    }
  });
});
