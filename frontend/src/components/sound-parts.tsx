import { useId, type ReactNode } from 'react';
import Link from 'next/link';
import type { AudioTrack } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { DECISIONS, PURPOSES, rightsState, TRACK_KINDS, type RightsRecord } from '@/sounds/track';
import { localTime } from './file-parts';
import { badge, dangerBadge } from './styles';

export type Fact = [name: string, value: ReactNode];

export const seconds = (durationMs: number) => `${durationMs / 1000}초`;
export const openFile = 'inline-flex min-h-11 items-center underline decoration-line underline-offset-4 hover:decoration-ink';

export function Facts({ facts }: { facts: Fact[] }) {
  return (
    <dl className="flex flex-col gap-3 border-y border-line py-4">
      {facts.map(([name, value]) => (
        <div key={name} className="flex items-baseline gap-3">
          <dt className="w-24 shrink-0 break-keep text-muted">{name}</dt>
          <dd className="min-w-0 flex-1 break-words whitespace-pre-wrap">{value}</dd>
        </div>
      ))}
    </dl>
  );
}

type Traits = Pick<AudioTrack, 'kind'> & Partial<Pick<AudioTrack, 'mood' | 'bpm' | 'loudnessLufs' | 'effectPurpose'>>;

/** 종류마다 적는 값이 다르다. */
export const traitFacts = ({ kind, mood, bpm, loudnessLufs, effectPurpose }: Traits): Fact[] => [
  ['종류', TRACK_KINDS[kind]],
  ...(kind === 'MUSIC'
    ? ([
        ['분위기', mood],
        ['통합 음량', `${loudnessLufs} LUFS`],
        ['빠르기', bpm ? `${bpm} BPM` : '적지 않음'],
      ] as Fact[])
    : ([['쓰는 자리', effectPurpose && PURPOSES[effectPurpose]]] as Fact[])),
];

export function RightsBadge({ rights, now }: { rights: RightsRecord | null; now: number }) {
  const { is, label } = rightsState(rights, now);
  const style = is === 'cleared' ? badge : dangerBadge;
  return <span className={style}>{label}</span>;
}

/** 기록하는 대상마다 다르게 부르는 칸. toolName 은 영상에만 있다. */
export type RightsNames = { toolName?: string; licenseName: string; source: string };
export const SOUND_NAMES: RightsNames = { licenseName: '라이선스 이름', source: '출처' };

/** 출처는 받은 글자다. 주소처럼 보여도 링크로 만들지 않는다. */
export function RightsFacts({ rights, names = SOUND_NAMES }: { rights: RightsRecord; names?: RightsNames }) {
  const { user } = useSession();
  const cleared: Fact[] = [
    ...(names.toolName ? [[names.toolName, rights.toolName] as Fact] : []),
    [names.licenseName, rights.licenseName],
    [names.source, rights.source],
    ['설명란 표시 문구', rights.attributionText ?? '적지 않음'],
    [
      '증빙',
      rights.evidenceAssetId && (
        <Link href={`/files/view?id=${rights.evidenceAssetId}`} className={openFile}>
          증빙 이미지 열기
        </Link>
      ),
    ],
    ['만료', rights.expiresAt === null ? '기한 없음' : `${localTime(rights.expiresAt)}부터`],
  ];
  return (
    <Facts
      facts={[
        ['판정', DECISIONS[rights.decision]],
        ...(rights.decision === 'CLEARED' ? cleared : []),
        ['메모', rights.note ?? '없음'],
        ['확인한 시각', localTime(rights.confirmedAt)],
        ['확인한 사용자', rights.confirmedBy === user.userId ? '나' : `다른 사용자 ${rights.confirmedBy}`],
      ]}
    />
  );
}

export function RightsDisclaimer() {
  return (
    <p className="text-sm text-muted">
      권리 기록은 확인한 사람이 적은 내용입니다. 이 화면은 증빙의 진위나 라이선스의 해석을 확인하지 않습니다.
    </p>
  );
}

type ChoicesProps = {
  legend: string;
  name: string;
  value: string;
  options: { value: string; label: ReactNode; disabled?: boolean }[];
  onChange: (value: string) => void;
  hint?: string;
  errors?: string[];
  required?: boolean;
  children?: ReactNode;
};

export function Choices({ legend, name, value, options, onChange, hint, errors = [], required, children }: ChoicesProps) {
  const id = useId();
  return (
    <fieldset
      role="radiogroup"
      className="flex min-w-0 flex-col gap-1"
      aria-invalid={errors.length > 0}
      aria-describedby={`${id}-hint ${id}-errors`}
    >
      <legend className="font-medium">{legend}</legend>
      {options.map((option) => (
        <label key={option.value} className="flex min-h-11 items-center gap-3">
          <input
            type="radio"
            name={name}
            value={option.value}
            checked={option.value === value}
            onChange={() => onChange(option.value)}
            disabled={option.disabled}
            required={required}
            className="size-5 shrink-0 accent-accent"
          />
          <span className="min-w-0 break-words">{option.label}</span>
        </label>
      ))}
      <p id={`${id}-hint`} className="text-sm text-muted empty:hidden">
        {hint}
      </p>
      <p id={`${id}-errors`} className="text-sm break-words text-danger empty:hidden">
        {errors.join(' ')}
      </p>
      {children}
    </fieldset>
  );
}
