// 받는 중인 답변의 화면 표시만 다듬는다. 저장된 글은 바꾸지 않고, 끝난 답변에는 쓰지 않는다
const FENCE = /^[ \t>]*(`{3,}(?!`)(?=[^`]*$)|~{3,})/;
/** 표식뿐인 줄. 문단 뒤의 `-` 는 그 문단을 제목으로 바꿔 화면이 튄다. */
const MARKERS = /^(?:[\s>\-=*_+#|:~`]*|[\s>]*\d{1,9}[.)]\s*)$/;
/** 목록 항목, 제목, 표의 줄은 앞줄과 서식이 이어지지 않는다. */
const NEW_UNIT = /^\s*(?:(?:[-*+]|\d{1,9}[.)]|#{1,6})\s|\|)/;

export function settle(text: string): string {
  const lines = text.split('\n');
  const last = lines.length - 1;
  let fence = '';
  let openedAt = -1;
  let closedAt = -1;
  lines.forEach((line, index) => {
    const mark = FENCE.exec(line)?.[1];
    if (!mark) return;
    if (!fence) [fence, openedAt] = [mark, index];
    else if (mark[0] === fence[0] && mark.length >= fence.length && line.endsWith(mark)) [fence, closedAt] = ['', index];
  });
  // 열린 울타리는 파서가 코드로 보인다
  if (fence) return openedAt === last ? lines.slice(0, last).join('\n') : text;
  if (closedAt === last) return text;

  const shown = MARKERS.test(lines[last]) ? lines.slice(0, last) : lines;
  let start = shown.length;
  while (start > closedAt + 1 && shown[start - 1].trim()) start--;

  const table = shown.findIndex((line, index) => index >= start && line.trimStart().startsWith('|'));
  if (table >= 0) {
    // 구분선 줄이 끝나기 전에는 표인지 알 수 없어 날 글자로 보인다
    if (last <= table + 1) return lines.slice(0, table).join('\n');
    if (/^[\s|:-]*$/.test(lines[table + 1]) && lines[table + 1].includes('-')) return lines.slice(0, last).join('\n');
  }

  let unit = shown.length - 1;
  while (unit > start && !NEW_UNIT.test(shown[unit])) unit--;
  if (unit < start) return shown.join('\n');
  return [...shown.slice(0, unit), closeInline(shown.slice(unit).join('\n'))].join('\n');
}

/** 인라인 코드, 이스케이프, 목록 표시를 같은 길이의 글자로 가린다. */
const mask = (source: string) =>
  source.replace(/^\s*[*+-] |\\.|(?<!`)(`+)(?!`)[\s\S]*?(?<!`)\1(?!`)/g, (match) => '.'.repeat(match.length));

function closeInline(source: string): string {
  let text = source.trimEnd();
  let plain = mask(text);

  // 끝나지 않은 링크는 제목만 보이고, 이미지는 숨긴다. `a[0](값` 은 링크가 아니다
  const link = /(!?)\[([^[\]]*)\]\((?:h[^)\s]*)?$|!\[[^\]]*\]?$/.exec(plain.split('`')[0]);
  if (link) {
    const title = link[1] === '' ? text.slice(link.index + 1, link.index + 1 + link[2].length) : '';
    text = text.slice(0, link.index) + title;
    plain = mask(text);
  }

  let code = '';
  const tick = plain.indexOf('`');
  if (tick >= 0) {
    const run = /^`+/.exec(text.slice(tick))![0];
    if (tick + run.length === text.length) text = text.slice(0, tick);
    else code = run;
    plain = plain.slice(0, tick);
  }

  const count = (mark: string, value: string) => value.split(mark).length - 1;
  // 닫는 `**` 의 앞 글자만 온 것
  if (!code && plain.endsWith('*') && count('*', plain.replaceAll('**', '')) % 2) {
    text = text.slice(0, -1);
    plain = plain.slice(0, -1);
  }
  if (count('**', plain) % 2 === 0) return text.trimEnd() + code;
  if (!code && plain.endsWith('**')) return text.slice(0, -2).trimEnd();
  // `a**2` 와 `src/**` 는 굵은 글씨가 아니다
  const at = plain.lastIndexOf('**');
  const opens = /^\S/.test(plain.slice(at + 2) || code) && !/[\w/]$/.test(plain.slice(0, at));
  return text.trimEnd() + code + (opens ? '**' : '');
}
