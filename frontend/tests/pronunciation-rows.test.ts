import { expect, it } from 'vitest';
import type { PronunciationDictionary } from '@/api/pronunciation';
import { clashes, filled, merge, toRows, type Row } from '@/components/pronunciation-rows';

type Pair = [written: string, spoken: string];
const dictionary = (version: number, ...pairs: Pair[]): PronunciationDictionary => ({
  channelId: 'channel', version, updatedAt: null, entries: pairs.map(([written, spoken]) => ({ written, spoken })),
});
const base = dictionary(1, ['API', '에이피아이'], ['GB', '기가바이트']);
const [api, gb] = toRows(base);
const added = (written: string, spoken: string, key = 'new-1'): Row => ({ key, written, spoken });
const pairs = (rows: Row[]) => rows.map(({ written, spoken }) => [written, spoken]);

it.each<[string, Row[], Pair[], Pair[], string[]]>([
  ['내가 더한 것과 다른 곳에서 더한 것을 모두 남긴다', [api, gb, added('DB', '디비')],
    [['API', '에이피아이'], ['GB', '기가바이트'], ['OS', '오에스']],
    [['API', '에이피아이'], ['GB', '기가바이트'], ['OS', '오에스'], ['DB', '디비']], []],
  ['서로 다른 항목을 고쳤으면 엇갈리지 않는다', [{ ...api, spoken: '에피' }, gb],
    [['API', '에이피아이'], ['GB', '기가']], [['API', '에피'], ['GB', '기가']], []],
  ['같은 항목을 다르게 고쳤으면 내 값을 남긴다', [{ ...api, spoken: '에피' }, gb],
    [['API', '에이피'], ['GB', '기가바이트']], [['API', '에피'], ['GB', '기가바이트']], ['API 에이피/에피']],
  ['같게 고쳤으면 엇갈리지 않는다', [{ ...api, spoken: '에피' }, gb],
    [['API', '에피'], ['GB', '기가바이트']], [['API', '에피'], ['GB', '기가바이트']], []],
  ['다른 곳에서 지운 항목을 내가 고쳤으면 내 것을 남긴다', [{ ...api, spoken: '에피' }, gb],
    [['GB', '기가바이트']], [['GB', '기가바이트'], ['API', '에피']], ['API 없음/에피']],
  ['내가 고치지 않은 항목은 다른 곳에서 지운 대로 지운다', [api, { ...gb, spoken: '기가' }],
    [['GB', '기가바이트']], [['GB', '기가']], []],
  ['내가 지운 항목은 지운다', [gb], [['API', '에이피아이'], ['GB', '기가바이트'], ['OS', '오에스']],
    [['GB', '기가바이트'], ['OS', '오에스']], []],
  ['내가 지운 항목을 다른 곳에서 고쳤으면 알리고 지운다', [gb], [['API', '에이피'], ['GB', '기가바이트']],
    [['GB', '기가바이트']], ['API 에이피/없음']],
  ['양쪽이 지웠으면 엇갈리지 않는다', [gb], [['GB', '기가바이트']], [['GB', '기가바이트']], []],
  ['표기를 바꾸면 앞 표기는 남지 않는다', [{ ...api, written: 'APIs' }, gb],
    [['API', '에이피아이'], ['GB', '기가바이트']], [['GB', '기가바이트'], ['APIs', '에이피아이']], []],
  ['바꾼 표기를 다른 곳에서 먼저 더했으면 하나만 남긴다', [{ ...api, written: 'OS' }, gb],
    [['API', '에이피아이'], ['GB', '기가바이트'], ['OS', '오에스']],
    [['GB', '기가바이트'], ['OS', '에이피아이']], ['OS 오에스/에이피아이']],
  ['같은 표기를 양쪽에서 더했으면 하나만 남긴다', [api, gb, added('OS', '운영체제')],
    [['API', '에이피아이'], ['OS', '오에스'], ['GB', '기가바이트']],
    [['API', '에이피아이'], ['OS', '운영체제'], ['GB', '기가바이트']], ['OS 오에스/운영체제']],
  ['지우고 같은 표기를 다시 더했으면 고친 것으로 본다', [gb, added('API', '에피')],
    [['API', '에이피'], ['GB', '기가바이트']], [['API', '에피'], ['GB', '기가바이트']], ['API 에이피/에피']],
  ['두 표기를 맞바꿔도 둘 다 남는다', [{ ...api, written: 'GB' }, { ...gb, written: 'API' }],
    [['API', '에이피아이'], ['GB', '기가바이트'], ['OS', '오에스']],
    [['API', '기가바이트'], ['GB', '에이피아이'], ['OS', '오에스']], []],
  ['그대로 둔 항목의 표기로 바꿨으면 둘 다 남겨 겹친 것을 알게 한다', [{ ...api, written: 'GB' }, gb],
    [['API', '에이피아이'], ['GB', '기가'], ['OS', '오에스']],
    [['GB', '기가'], ['GB', '에이피아이'], ['OS', '오에스']], []],
  ['덜 적은 항목과 빈 항목도 남긴다', [api, gb, added('', '디비'), added('', '', 'new-2')], [['API', '에이피아이']],
    [['API', '에이피아이'], ['', '디비'], ['', '']], []],
])('%s', (_, mine, theirs, expected, crossed) => {
  const latest = dictionary(2, ...theirs);
  const merged = merge(base, mine, latest);
  expect(pairs(merged)).toEqual(expected);
  expect(new Set(merged.map(({ key }) => key)).size).toBe(merged.length);
  expect(clashes(base, mine, latest).map((clash) => `${clash.written} ${clash.latest ?? '없음'}/${clash.mine ?? '없음'}`)).toEqual(crossed);
});

it('같은 표기가 두 번 저장된 사전에서 하나를 지운 것도 옮긴다', () => {
  const broken = dictionary(1, ['API', '가'], ['API', '나']);
  const latest = dictionary(2, ['API', '가'], ['API', '나'], ['OS', '오에스']);
  expect(pairs(merge(broken, [toRows(broken)[0]], latest))).toEqual([['API', '가'], ['OS', '오에스']]);
});

it('보낼 때 빈 항목을 빼고 NFC 로 고치되 앞뒤 공백은 두고, 자모만 다른 입력은 같은 표기로 본다', () => {
  const decomposed = '가격'.normalize('NFD');
  expect(pairs(filled([added(' ', ''), added(decomposed, ' 값 ')]))).toEqual([['가격', ' 값 ']]);
  const latest = dictionary(2, ['가격', '금액']);
  expect(pairs(merge(dictionary(1), [added(decomposed, '값')], latest))).toEqual([['가격', '값']]);
});
