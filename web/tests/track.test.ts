import { afterEach, describe, expect, it, vi } from 'vitest';
import {
  dayOf,
  expiryOf,
  textErrors,
  needsCheck,
  rightsBody,
  rightsDraft,
  rightsState,
  sameRights,
  type RightsDraft,
} from '@/sounds/track';
import { EVIDENCE_ID, rights } from './helpers';

afterEach(() => vi.unstubAllEnvs());

describe('권리 상태', () => {
  const NOW = Date.parse('2026-12-01T00:00:00Z');
  const after = (ms: number) => rights({ expiresAt: new Date(NOW + ms).toISOString() });
  const HOUR = 3_600_000;
  const DAY = 24 * HOUR;

  it.each([
    ['기록이 없음', null, '권리 기록 없음', true],
    ['사용 불가', rights({ decision: 'NOT_PUBLISHABLE' }), '사용 불가로 기록됨', false],
    ['기한 없음', rights(), '사용 가능으로 기록됨', false],
    ['1ms 전에 지남', after(-1), '기한 지남', true],
    ['만료 시각과 같은 순간', after(0), '기한 지남', true],
    ['1ms 남음', after(1), '곧 만료(1시간도 남지 않음)', true],
    ['하루에서 1ms 모자람', after(DAY - 1), '곧 만료(23시간 남음)', true],
    ['하루', after(DAY), '곧 만료(1일 남음)', true],
    ['정확히 30일', after(30 * DAY), '곧 만료(30일 남음)', true],
    ['30일에서 1ms 넘음', after(30 * DAY + 1), '사용 가능으로 기록됨', false],
    ['기기 시계로는 남았지만 서버가 만료로 봄', { ...after(DAY), expired: true }, '기한 지남', true],
  ])('%s', (_, record, label, check) => {
    const state = rightsState(record, NOW);
    expect(state.label).toBe(label);
    expect(needsCheck(state)).toBe(check);
  });
});

describe('만료', () => {
  it.each([
    ['Asia/Seoul', '2027-01-31', '2027-01-31T15:00:00.000Z'],
    ['UTC', '2026-12-31', '2027-01-01T00:00:00.000Z'],
    // 서머타임이 시작하는 날은 23시간, 끝나는 날은 25시간이다
    ['America/New_York', '2026-03-07', '2026-03-08T05:00:00.000Z'],
    ['America/New_York', '2026-03-08', '2026-03-09T04:00:00.000Z'],
    ['America/New_York', '2026-11-01', '2026-11-02T05:00:00.000Z'],
  ])('%s 에서 마지막 날 %s 의 다음 날 0시는 %s 다', (zone, day, instant) => {
    vi.stubEnv('TZ', zone);
    expect(expiryOf(day)).toBe(instant);
    expect(dayOf(Date.parse(instant) - 1)).toBe(day);
  });
});

const draft = (values: Partial<RightsDraft> = {}): RightsDraft => ({
  decision: 'CLEARED',
  licenseName: ' CC BY 4.0 ',
  source: 'https://music.example/piano',
  attributionText: '',
  evidenceAssetId: EVIDENCE_ID,
  lastDay: '',
  note: '',
  ...values,
});

describe('보낼 값', () => {
  it('앞뒤 공백을 빼고 NFC 로 바꾸며, 비운 선택 항목은 보내지 않는다', () => {
    const body = rightsBody(draft({ attributionText: ' 음악 '.normalize('NFD'), note: ' \n ' }));
    expect(body).toEqual({
      decision: 'CLEARED',
      licenseName: 'CC BY 4.0',
      source: 'https://music.example/piano',
      attributionText: '음악'.normalize('NFC'),
      evidenceAssetId: EVIDENCE_ID,
    });
  });

  it('사용 불가는 적어 둔 값이 있어도 메모만 보낸다', () => {
    const typed = { decision: 'NOT_PUBLISHABLE', attributionText: '음악', lastDay: '2027-01-31' };
    expect(rightsBody(draft({ ...typed, note: '한 줄\n두 줄' }))).toEqual({ decision: 'NOT_PUBLISHABLE', note: '한 줄\n두 줄' });
    expect(rightsBody(draft(typed))).toEqual({ decision: 'NOT_PUBLISHABLE' });
  });

  it('다음 기록에는 판정, 기한, 증빙, 메모를 이어받지 않는다', () => {
    const before = rights({ attributionText: '음악: A', expiresAt: '2027-01-01T00:00:00Z', note: '메모' });
    expect(rightsDraft(before)).toEqual({
      decision: '',
      licenseName: 'CC BY 4.0',
      source: 'https://music.example/piano',
      attributionText: '음악: A',
      evidenceAssetId: '',
      lastDay: '',
      note: '',
    });
  });

  it('길이는 NFC 로 바꾼 글자 수로 센다', () => {
    expect(textErrors('가'.repeat(100).normalize('NFD'), 100)).toEqual([]);
    expect(textErrors('🎵'.repeat(100), 100)).toEqual([]);
    expect(textErrors('가'.repeat(101), 100)[0]).toContain('지금 101자');
    expect(textErrors('CC BY\t4.0', 100)[0]).toContain('제어 문자');
    expect(textErrors('한 줄\n두 줄', 100)).toEqual([]);
  });
});

describe('보낸 값과 기록 견주기', () => {
  const body = { ...rightsBody(draft()), expiresAt: '2027-01-31T15:00:00.000Z' };

  it.each(['2027-01-31T15:00:00Z', '2027-01-31T15:00:00.000000Z'])('만료 %s 는 같은 시각이다', (expiresAt) => {
    expect(sameRights(rights({ expiresAt }), body)).toBe(true);
  });

  it.each([
    ['기록 없음', null],
    ['다른 만료', rights({ expiresAt: '2027-01-31T15:00:01Z' })],
    ['만료 없음', rights()],
    ['다른 판정', rights({ decision: 'NOT_PUBLISHABLE', expiresAt: body.expiresAt })],
    ['다른 메모', rights({ note: '메모', expiresAt: body.expiresAt })],
    ['다른 증빙', rights({ evidenceAssetId: 'other', expiresAt: body.expiresAt })],
  ])('%s 은 다르다', (_, record) => {
    expect(sameRights(record, body)).toBe(false);
  });
});
