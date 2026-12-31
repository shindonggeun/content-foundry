import type { PronunciationDictionary, PronunciationEntry } from '@/api/pronunciation';

/** key 는 지우거나 합쳐도 같은 칸을 가리킨다. */
export type Row = PronunciationEntry & { key: string };
/** 한쪽에 없는 표기의 읽기는 undefined 다. */
export type Clash = { written: string; latest: string | undefined; mine: string | undefined };

const nfc = ({ written, spoken }: PronunciationEntry) => ({
  written: written.normalize('NFC'),
  spoken: spoken.normalize('NFC'),
});
const pair = ({ written, spoken }: PronunciationEntry) => JSON.stringify([written, spoken]);
const spokenOf = (entries: PronunciationEntry[]) => new Map(entries.map(({ written, spoken }) => [written, spoken]));

export const blank = (text: string) => text.trim() === '';

/** 버전을 넣어, 최신 사전으로 바꾼 뒤에도 남긴 항목의 key 와 겹치지 않는다. */
export const toRows = ({ version, entries }: PronunciationDictionary): Row[] =>
  entries.map(({ written, spoken }, index) => ({ key: `${version}-${index}`, written, spoken }));

/** 보낼 항목. 두 칸이 모두 빈 항목은 뺀다. */
export const filled = (rows: Row[]): Row[] =>
  rows.filter(({ written, spoken }) => !blank(written) || !blank(spoken)).map((row) => ({ ...row, ...nfc(row) }));

export const same = (a: PronunciationEntry[], b: PronunciationEntry[]) =>
  a.length === b.length && a.every((entry, index) => pair(entry) === pair(b[index]));

/** 고치기 시작한 사전(base)과 견준 내 변경. kept 는 더하거나 고친 항목, untouched 는 그대로 둔 표기, removed 는 지웠거나 다르게 고친 표기다. */
function changes(base: PronunciationDictionary, rows: Row[]) {
  const before = base.entries.map(nfc);
  const now = rows.map((row) => ({ ...row, ...nfc(row) }));
  const beforePairs = new Set(before.map(pair));
  const pairs = new Set(now.map(pair));
  return {
    before,
    now,
    pairs,
    untouched: new Set(before.filter((entry) => pairs.has(pair(entry))).map(({ written }) => written)),
    kept: now.filter((row) => !beforePairs.has(pair(row))),
    removed: new Set(before.filter((entry) => !pairs.has(pair(entry))).map(({ written }) => written)),
  };
}

/** 내 변경만 최신 사전에 옮긴다. 덜 적은 항목도 남는다. */
export function merge(base: PronunciationDictionary, rows: Row[], latest: PronunciationDictionary): Row[] {
  const { kept, removed, untouched, pairs } = changes(base, rows);
  const placed = new Set<Row>();
  const merged = toRows(latest).flatMap((row) => {
    const { written, spoken } = nfc(row);
    const mine = kept.filter((mine) => mine.written === written);
    if (mine.length > 0) {
      const first = mine.filter((row) => !placed.has(row));
      for (const row of first) placed.add(row);
      // 그대로 둔 항목과 표기가 겹쳤으면 둘 다 남긴다. 하나를 고르면 고치지 않은 읽기가 말없이 사라진다
      return untouched.has(written) ? [row, ...first] : first;
    }
    return removed.has(written) && !pairs.has(pair({ written, spoken })) ? [] : [row];
  });
  return [...merged, ...kept.filter((row) => !placed.has(row))];
}

/** 나와 다른 곳이 같은 표기를 서로 다르게 바꾼 항목. 합치면 내 값이 남는다. 둘 다 남는 겹친 표기는 뺀다. */
export function clashes(base: PronunciationDictionary, rows: Row[], latest: PronunciationDictionary): Clash[] {
  const { before, now, kept, removed, untouched } = changes(base, rows);
  const [original, theirs, mine] = [before, latest.entries.map(nfc), now].map(spokenOf);
  return [...new Set([...removed, ...kept.map(({ written }) => written)])]
    .filter((written) => !blank(written) && !untouched.has(written) && theirs.get(written) !== original.get(written) && theirs.get(written) !== mine.get(written))
    .map((written) => ({ written, latest: theirs.get(written), mine: mine.get(written) }));
}
