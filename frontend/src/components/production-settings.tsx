'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useId, useRef, useState, type ChangeEvent, type FormEvent } from 'react';
import {
  getProductionSettings,
  updateProductionSettings,
  type ProductionSettings,
  type ProductionSettingsValues,
} from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { button, heading, input, primaryButton } from './styles';
import { TextField } from './text-field';
import { useChannels } from './use-channels';

type Field = keyof ProductionSettingsValues;
/** 입력칸에 적힌 글자. null 은 빈칸이고 제작 방식은 쉼표로 잇는다. */
type Draft = Record<Field, string>;
/** base 는 고치기 시작할 때 읽은 설정이다. 그 뒤 다시 읽은 버전으로 저장하면 남의 변경을 덮는다. */
type Editing = { base: ProductionSettings; edits: Partial<Draft> };
type Outcome = 'saved' | 'same' | 'unchanged' | 'not-saved' | 'unknown';
/** version 은 그 결과를 알았을 때의 버전이다. */
type Notice = { outcome: Outcome; version: number };

const LABELS: Draft = {
  voiceId: '음색 ID',
  captionPresetId: '자막 프리셋 ID',
  targetDurationSeconds: '목표 길이(초)',
  targetSceneCount: '목표 장면 수',
  productionModePriority: '제작 방식',
  discoveryTime: '소재 찾는 시각',
  dailyTopicCount: '하루 소재 수',
  defaultPublishTime: '기본 공개 시각',
};
const FIELDS = Object.keys(LABELS) as Field[];

const MODES: Record<string, string> = {
  IMAGE_CENTRIC: '이미지 중심',
  AI_VIDEO_INCLUDED: 'AI 영상 포함',
  'IMAGE_CENTRIC,AI_VIDEO_INCLUDED': '이미지 중심 먼저, 다음 AI 영상 포함',
  'AI_VIDEO_INCLUDED,IMAGE_CENTRIC': 'AI 영상 포함 먼저, 다음 이미지 중심',
};

const STATUSES: Partial<Record<Outcome, string>> = {
  saved: '저장했습니다',
  same: '지금 저장된 값이 보낸 값과 같습니다. 다시 저장하지 않아도 됩니다',
  unchanged: '바꾼 값이 없어 저장하지 않았습니다',
};

const toDraft = ({ settings }: ProductionSettings): Draft => ({
  voiceId: settings.voiceId ?? '',
  captionPresetId: settings.captionPresetId,
  targetDurationSeconds: String(settings.targetDurationSeconds),
  targetSceneCount: String(settings.targetSceneCount),
  productionModePriority: settings.productionModePriority.join(),
  discoveryTime: settings.discoveryTime ?? '',
  dailyTopicCount: String(settings.dailyTopicCount),
  defaultPublishTime: settings.defaultPublishTime ?? '',
});

const toValues = (draft: Draft): ProductionSettingsValues => ({
  voiceId: draft.voiceId || null,
  captionPresetId: draft.captionPresetId,
  targetDurationSeconds: Number(draft.targetDurationSeconds),
  targetSceneCount: Number(draft.targetSceneCount),
  productionModePriority: draft.productionModePriority.split(',') as ProductionSettingsValues['productionModePriority'],
  discoveryTime: draft.discoveryTime || null,
  dailyTopicCount: Number(draft.dailyTopicCount),
  defaultPublishTime: draft.defaultPublishTime || null,
});

const differing = (a: Draft, b: Draft) => FIELDS.filter((field) => a[field] !== b[field]);

/** base 와 같아진 값은 고친 것으로 치지 않는다. 남은 것이 없으면 null 이다. */
function editingOf(base: ProductionSettings, edits: Partial<Draft>): Editing | null {
  const original = toDraft(base);
  const changed = differing({ ...original, ...edits }, original);
  return changed.length === 0 ? null : { base, edits: Object.fromEntries(changed.map((field) => [field, edits[field]])) };
}

const shown = (field: Field, value: string) =>
  value === '' ? '비어 있음' : field === 'productionModePriority' ? (MODES[value] ?? value) : value;

export function ProductionSettingsView() {
  const channelId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      {UUID.test(channelId) ? (
        <Settings key={channelId} channelId={channelId} />
      ) : (
        <>
          <h1 className={heading}>제작 설정</h1>
          <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
        </>
      )}
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function useSettings(channelId: string, refetchOnMount: boolean) {
  const { user } = useSession();
  const queryKey = ['production-settings', user.userId, channelId];
  const query = useQuery({
    queryKey,
    queryFn: ({ signal }) => getProductionSettings(channelId, signal),
    refetchOnMount,
  });
  return { queryKey, ...query };
}

function Settings({ channelId }: { channelId: string }) {
  const { data, error, refetch } = useSettings(channelId, true);
  const channels = useChannels();
  const slug = channels.data?.pages.flatMap(({ items }) => items).find((channel) => channel.channelId === channelId)?.slug;

  return (
    <>
      <h1 className={heading}>
        제작 설정 <span className="font-normal break-all text-muted">{slug ?? (channels.isPending ? '' : channelId)}</span>
      </h1>
      {data && <SettingsForm channelId={channelId} loaded={data} />}
      {!data && !error && <p role="status">제작 설정을 불러오는 중입니다</p>}
      {!data && error && (
        <ErrorNotice error={error}>
          {error.status !== 404 && (
            <button type="button" className={button} onClick={() => void refetch()}>
              다시 시도
            </button>
          )}
        </ErrorNotice>
      )}
    </>
  );
}

function SettingsForm({ channelId, loaded }: { channelId: string; loaded: ProductionSettings }) {
  const id = useId();
  const client = useQueryClient();
  const { csrfToken } = useSession();
  // 부모가 준 값만 보면 저장한 직후 한 번은 앞의 값을 그린다. 부모가 방금 읽었으므로 또 읽지는 않는다
  const { queryKey, data: latest = loaded, error: readError, isFetching, refetch } = useSettings(channelId, false);
  // 고친 것이 없으면 null 이고, 그동안 화면은 언제나 최신 값을 보인다
  const [editing, setEditing] = useState<Editing | null>(null);
  const [notice, setNotice] = useState<Notice | null>(null);
  const outcome = notice?.outcome;
  const sending = useRef(false);
  const saveButton = useRef<HTMLButtonElement>(null);

  const base = editing?.base ?? latest;
  const current = toDraft(latest);
  const draft: Draft = { ...toDraft(base), ...editing?.edits };
  const differences = differing(current, draft);
  // 다른 곳에서 같은 값으로 저장했으면 고를 것이 없다
  if (editing && differences.length === 0) setEditing(null);
  const conflict = editing !== null && differences.length > 0 && base.version !== latest.version;

  const save = useMutation({
    mutationFn: ({ base, sent }: { base: ProductionSettings; sent: Draft }) =>
      updateProductionSettings(channelId, base.version, toValues(sent), csrfToken),
    onSuccess: async (saved) => {
      // 저장하기 전 값을 읽던 요청이 늦게 끝나 새 값을 덮지 않게 한다
      await client.cancelQueries({ queryKey });
      // 응답이 늦게 오는 사이 더 새로운 설정을 읽었을 수 있다
      client.setQueryData<ProductionSettings>(queryKey, (now) => (now && now.version > saved.version ? now : saved));
      setEditing(null);
      setNotice({ outcome: 'saved', version: saved.version });
    },
    // 다시 읽는 동안에도 저장 중으로 남아, 결과를 알기 전에 고치거나 또 보내지 못한다
    onError: async (error, { base, sent }) => {
      if (error.outcomeUnknown || error.code === 'VERSION_CONFLICT') await compare(base, sent);
    },
    onSettled: () => {
      sending.current = false;
    },
  });

  // 앞 저장의 결과를 모르는데 고치거나 또 보내면 무엇이 저장됐는지 견줄 수 없다
  const locked = save.isPending || outcome === 'unknown';

  /** 저장된 값을 다시 읽어 보낸 값과 견준다. 둘 다 아니면 충돌이고 conflict 가 보인다. */
  async function compare(base: ProductionSettings, sent: Draft) {
    const { data, error } = await refetch();
    if (error || !data) return setNotice({ outcome: 'unknown', version: base.version });
    if (differing(toDraft(data), toDraft({ ...base, settings: toValues(sent) })).length === 0) {
      setEditing(null);
      return setNotice({ outcome: 'same', version: data.version });
    }
    setNotice(data.version === base.version ? { outcome: 'not-saved', version: data.version } : null);
  }

  function change({ target }: ChangeEvent<HTMLInputElement | HTMLSelectElement>) {
    setEditing(editingOf(base, { ...editing?.edits, [target.name]: target.value }));
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // isPending 은 다음 렌더에야 바뀌어 연달아 누른 두 번째 제출을 막지 못한다
    if (sending.current || locked) return;
    if (!editing) {
      save.reset();
      return setNotice({ outcome: 'unchanged', version: latest.version });
    }
    sending.current = true;
    setNotice(null);
    save.mutate({ base, sent: draft });
  }

  /** 저장하지 않는다. 값을 보고 다시 눌러야 보낸다. */
  function resolve(edits: Partial<Draft>) {
    setEditing(editingOf(latest, edits));
    setNotice(null);
    save.reset();
    // 누른 버튼은 충돌 안내와 함께 사라진다
    saveButton.current?.focus();
  }

  const saveError = outcome === 'same' ? null : save.error;
  const field = (name: Field) => ({
    name,
    label: LABELS[name],
    value: draft[name],
    onChange: change,
    // 거절된 뒤 고친 칸에는 앞 이유를 남기지 않는다
    errors: (saveError?.details ?? [])
      .filter(({ path }) => path === `/${name}` && save.variables?.sent[name] === draft[name])
      .map(({ reason }) => reason),
  });

  const average = Number(draft.targetDurationSeconds) / Number(draft.targetSceneCount);
  const measurable = Number.isFinite(average) && average > 0;
  const sceneCount = field('targetSceneCount');
  if (measurable && (average < 3 || average > 15)) sceneCount.errors = ['장면 하나의 평균이 3~15초여야 저장할 수 있습니다'];
  // 서버의 이유는 목표 길이와 견준 것이라, 길이를 고쳤으면 더는 맞지 않는다
  else if (save.variables?.sent.targetDurationSeconds !== draft.targetDurationSeconds) sceneCount.errors = [];
  const mode = field('productionModePriority');
  const zone = `채널 시간대(${latest.zoneId}) 기준.`;
  const id64 = { pattern: '[a-z0-9]+(-[a-z0-9]+)*', maxLength: 64, title: '영문 소문자와 숫자, 사이의 하이픈' };

  const readAgain = (
    <button
      type="button"
      className={button}
      disabled={isFetching}
      onClick={() =>
        void (outcome === 'unknown' && save.variables ? compare(save.variables.base, save.variables.sent) : refetch())
      }
    >
      최신 설정 다시 읽기
    </button>
  );

  return (
    <>
      <p className="text-sm text-muted">
        저장은 이 채널의 OWNER 만 할 수 있습니다. 예약 실행과 제작은 아직 없어, 지금은 값을 저장해 두기만 합니다.
      </p>
      {latest.usingDefaults ? (
        <p>저장한 적이 없어 기본값입니다</p>
      ) : (
        <p className="text-sm text-muted">
          마지막 저장 <time dateTime={latest.updatedAt}>{localTime(latest.updatedAt)}</time>
        </p>
      )}

      <form method="post" onSubmit={submit} className="flex flex-col gap-4">
        <fieldset disabled={locked} className="flex min-w-0 flex-col gap-4">
          <TextField
            {...field('voiceId')}
            {...id64}
            hint="등록된 음색의 ID 를 적습니다. 고를 수 있는 목록은 아직 없습니다. 비우면 다른 음색으로 대신하지 않고 음성을 만들 때 멈춥니다"
          />
          <TextField
            {...field('captionPresetId')}
            {...id64}
            hint="등록된 자막 프리셋의 ID 를 적습니다. 고를 수 있는 목록은 아직 없습니다"
            required
          />
          <TextField
            {...field('targetDurationSeconds')}
            hint="30~60초. 실제 길이는 음성이 정합니다"
            type="number"
            min={30}
            max={60}
            required
          />
          <TextField
            {...sceneCount}
            hint={`2~20개.${measurable ? ` 장면 하나의 평균 ${average.toLocaleString('ko-KR', { maximumFractionDigits: 2 })}초` : ''}`}
            type="number"
            min={2}
            max={20}
            required
          />
          <div className="flex flex-col gap-1">
            <label htmlFor={`${id}-mode`} className="font-medium">
              {mode.label}
            </label>
            <select
              id={`${id}-mode`}
              name={mode.name}
              value={mode.value}
              onChange={change}
              className={input}
              aria-invalid={mode.errors.length > 0}
              aria-describedby={`${id}-mode-hint ${id}-mode-errors`}
            >
              {Object.entries(MODES).map(([value, name]) => (
                <option key={value} value={value}>
                  {name}
                </option>
              ))}
            </select>
            <p id={`${id}-mode-hint`} className="text-sm text-muted">
              앞의 방식부터 시도합니다. 여기 없는 방식은 쓰지 않습니다
            </p>
            <p id={`${id}-mode-errors`} className="text-sm break-words text-danger empty:hidden">
              {mode.errors.join(' ')}
            </p>
          </div>
          <TextField {...field('discoveryTime')} hint={`${zone} 비우면 예약 수집을 하지 않습니다`} type="time" />
          <TextField {...field('dailyTopicCount')} hint="1~3개" type="number" min={1} max={3} required />
          <TextField {...field('defaultPublishTime')} hint={`${zone} 비우면 공개할 때 직접 고릅니다`} type="time" />
        </fieldset>
        {/* disabled 로 두면 누른 뒤 포커스를 잃는다 */}
        <button ref={saveButton} type="submit" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={locked}>
          {save.isPending ? '저장하는 중' : '저장'}
        </button>
      </form>

      {!editing && notice && STATUSES[notice.outcome] && (
        <p role="status">
          {STATUSES[notice.outcome]}
          {notice.version !== latest.version && '. 그 뒤 다른 곳에서 바꾼 값을 보이고 있습니다'}
        </p>
      )}
      {saveError && !save.isPending && (
        <ErrorNotice error={saveError}>
          {saveError.status === 403 && saveError.code === 'CHANNEL_ACCESS_DENIED' && (
            <p>이 채널의 OWNER 만 저장할 수 있습니다. 고친 값은 저장되지 않았습니다.</p>
          )}
          {outcome === 'not-saved' && <p>다시 읽어 보니 저장되지 않았습니다. 고친 값은 그대로 있으니 다시 저장하세요.</p>}
          {outcome === 'unknown' && saveError.outcomeUnknown && <p>저장됐는지 알 수 없습니다. 다시 읽어 확인하세요.</p>}
          {outcome === 'unknown' && readAgain}
        </ErrorNotice>
      )}
      {readError && !save.isPending && (
        <ErrorNotice error={readError}>
          <p>최신 설정을 읽지 못했습니다.</p>
          {outcome !== 'unknown' && readAgain}
        </ErrorNotice>
      )}
      {conflict && !save.isPending && (
        <section aria-label="저장 충돌" className="flex flex-col gap-3 rounded-lg border border-danger bg-panel p-4">
          <p role="alert" className="font-semibold text-danger">
            고치는 동안 다른 곳에서 설정을 저장했습니다. 어느 값을 쓸지 고르세요
          </p>
          <ul className="flex flex-col gap-2">
            {differences.map((name) => (
              <li key={name} className="break-words">
                <p className="font-medium">{LABELS[name]}</p>
                <p>최신 값: {shown(name, current[name])}</p>
                <p>
                  내 값: {shown(name, draft[name])}
                  {!(name in editing.edits) && ' (내가 고치지 않음)'}
                </p>
              </li>
            ))}
          </ul>
          <button type="button" className={button} onClick={() => resolve({})}>
            최신 값으로 바꾸기
          </button>
          <button type="button" className={button} onClick={() => resolve(editing.edits)}>
            내가 고친 값만 남기기
          </button>
          <p className="text-sm text-muted">고르기만 해서는 저장되지 않습니다. 값을 확인한 뒤 저장을 누르세요.</p>
        </section>
      )}
    </>
  );
}
