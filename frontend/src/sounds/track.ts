import type {
  AssetRightsCreate,
  AssetRightsRecord,
  AudioTrack,
  AudioTrackKind,
  AudioTrackRights,
  AudioTrackRightsCreate,
} from '@/api/client';

/** 소리와 가져온 영상이 함께 쓰는 권리 기록. 영상의 기록에는 만든 도구와 기록의 ID 가 더 있다. */
export type RightsRecord = AudioTrackRights & Partial<Pick<AssetRightsRecord, 'rightsId' | 'toolName'>>;
export type RightsBody = AudioTrackRightsCreate & Pick<AssetRightsCreate, 'toolName' | 'lastRightsId'>;

export const TRACK_KINDS: Record<AudioTrackKind, string> = { MUSIC: '음악', EFFECT: '효과음' };
export const PURPOSES: Record<NonNullable<AudioTrack['effectPurpose']>, string> = {
  TRANSITION: '전환',
  EMPHASIS: '강조',
};
export const DECISIONS: Record<AudioTrackRights['decision'], string> = {
  CLEARED: '사용 가능',
  NOT_PUBLISHABLE: '사용 불가',
};

/** 이보다 긴 효과음은 서버가 받지 않는다. */
export const EFFECT_MAX_MS = 5000;

const HOUR_MS = 3_600_000;
const DAY_MS = 24 * HOUR_MS;
const SOON_MS = 30 * DAY_MS;

export type RightsState = {
  is: 'none' | 'blocked' | 'expired' | 'soon' | 'cleared';
  label: string;
};

/** 마지막 기록의 상태. 만료 시각과 같아지는 순간부터 만료다. */
export function rightsState(rights: RightsRecord | null, now: number): RightsState {
  if (!rights) return { is: 'none', label: '권리 기록 없음' };
  if (rights.decision === 'NOT_PUBLISHABLE') return { is: 'blocked', label: '사용 불가로 기록됨' };
  const left = rights.expiresAt === null ? Infinity : Date.parse(rights.expiresAt) - now;
  // 이 기기의 시계가 늦어도 서버가 만료라고 했으면 만료다
  if (rights.expired || left <= 0) return { is: 'expired', label: '기한 지남' };
  if (left <= SOON_MS) return { is: 'soon', label: `곧 만료(${remaining(left)})` };
  return { is: 'cleared', label: '사용 가능으로 기록됨' };
}

function remaining(ms: number): string {
  if (ms >= DAY_MS) return `${Math.floor(ms / DAY_MS)}일 남음`;
  return ms >= HOUR_MS ? `${Math.floor(ms / HOUR_MS)}시간 남음` : '1시간도 남지 않음';
}

/** 사람이 확인할 일이 남은 소리. 사용 불가는 이미 판정했다. */
export const needsCheck = ({ is }: RightsState) => is === 'none' || is === 'expired' || is === 'soon';

/** 보낼 글자. 눈에 같은 글자가 다른 값으로 남지 않게 한다. */
export const tidy = (value: string) => value.trim().normalize('NFC');

/** maxLength 를 쓰면 붙여 넣은 글자가 말없이 잘린다. 서버처럼 글자 수를 코드 포인트로 센다. */
export function textErrors(value: string, max: number): string[] {
  const text = tidy(value);
  const length = [...text].length;
  return [
    ...(length > max ? [`${max}자까지 적을 수 있습니다. 지금 ${length}자입니다`] : []),
    // 표에서 복사하면 눈에 띄지 않는 탭이 딸려 온다
    ...(/[^\P{Cc}\n]/u.test(text) ? ['탭 같은 제어 문자는 쓸 수 없습니다. 지우고 띄어쓰기로 바꾸세요'] : []),
  ];
}

/** 이 기기 시간대의 날짜. date 입력칸의 형식이다. */
export function dayOf(time: number): string {
  const date = new Date(time);
  const two = (value: number) => String(value).padStart(2, '0');
  return `${date.getFullYear()}-${two(date.getMonth() + 1)}-${two(date.getDate())}`;
}

/** 쓸 수 있는 마지막 날의 다음 날 0시. 하루가 24시간이 아닌 날이 있어 시간을 더하지 않는다. */
export function expiryOf(lastDay: string): string {
  const [year, month, day] = lastDay.split('-').map(Number);
  return new Date(year, month - 1, day + 1).toISOString();
}

export type RightsDraft = {
  decision: string;
  /** 영상에만 적는다. */
  toolName?: string;
  licenseName: string;
  source: string;
  attributionText: string;
  evidenceAssetId: string;
  lastDay: string;
  note: string;
};

/** 기한을 늘릴 때 다시 적지 않게 채운다. 판정, 기한, 증빙은 다시 고르게 비운다. */
export const rightsDraft = (rights: RightsRecord | null): RightsDraft => ({
  decision: '',
  licenseName: rights?.licenseName ?? '',
  source: rights?.source ?? '',
  attributionText: rights?.attributionText ?? '',
  evidenceAssetId: '',
  lastDay: '',
  note: '',
});

/** 사용 불가에는 메모 말고는 보내지 않는다. */
export function rightsBody(draft: RightsDraft): AudioTrackRightsCreate {
  const note = tidy(draft.note);
  const attributionText = tidy(draft.attributionText);
  if (draft.decision !== 'CLEARED') return { decision: 'NOT_PUBLISHABLE', ...(note && { note }) };
  return {
    decision: 'CLEARED',
    licenseName: tidy(draft.licenseName),
    source: tidy(draft.source),
    ...(attributionText && { attributionText }),
    evidenceAssetId: draft.evidenceAssetId,
    ...(draft.lastDay && { expiresAt: expiryOf(draft.lastDay) }),
    ...(note && { note }),
  };
}

/** 서버는 시각의 소수 자리를 바꿔 돌려주므로 만료는 글자가 아니라 시각으로 견준다. */
export function sameRights(rights: RightsRecord | null, body: RightsBody): boolean {
  if (!rights) return false;
  const time = (value: string | null | undefined) => (value ? Date.parse(value) : null);
  const texts = ['decision', 'toolName', 'licenseName', 'source', 'attributionText', 'evidenceAssetId', 'note'] as const;
  return texts.every((name) => (rights[name] ?? null) === (body[name] ?? null)) && time(rights.expiresAt) === time(body.expiresAt);
}

/** 마지막 기록을 가리키는 값. 소리의 기록에는 ID 가 없지만, 고칠 수 없어 확인한 시각이 같으면 같은 기록이다. */
export const recordOf = ({ rights }: { rights: RightsRecord | null }) => rights?.rightsId ?? rights?.confirmedAt ?? null;

/** 기록이 없는 것이 가장 이르다. */
export const recordTime = (rights: RightsRecord | null) => (rights === null ? -Infinity : Date.parse(rights.confirmedAt));
