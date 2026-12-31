'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useId, useRef, useState, type ChangeEvent, type FormEvent } from 'react';
import {
  newKey, postJson, request, updateProductionSettings,
  type ProductionSettings,
  type ProductionSettingsValues,
} from '@/api/client';
import type { components } from '@/api/schema.gen';
import { currentCsrfToken, reloadSession } from '@/session/session';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { ProductionStatus, useSettings, VOICES, type VoiceSource } from './setup-readiness';
import { Choices } from './sound-parts';
import { button, heading, input, primaryButton, sectionHeading } from './styles';
import { TextField } from './text-field';
import { useChannelName } from './use-channels';

type Field = keyof ProductionSettingsValues;
/** 입력칸에 적힌 글자. null 은 빈칸이고 제작 방식은 쉼표로 잇는다. 고르지 않은 음성 방식도 빈칸이다. */
type Draft = Record<Field, string>;
/** base 는 고치기 시작할 때 읽은 설정이다. 그 뒤 다시 읽은 버전으로 저장하면 남의 변경을 덮는다. */
type Editing = { base: ProductionSettings; edits: Partial<Draft> };
type Outcome = 'saved' | 'same' | 'unchanged' | 'not-saved' | 'unknown';
/** version 은 그 결과를 알았을 때의 버전이다. */
type Notice = { outcome: Outcome; version: number };

const LABELS: Draft = {
  voiceSource: '음성 방식',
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

const VOICE_ABOUT: Record<VoiceSource, string> = {
  SCENE_VIDEO:
    '다른 도구에서 목소리까지 넣어 만든 장면 영상을 가져와 그 소리를 씁니다. 음색이 필요 없습니다. 앱이 주는 영상 프롬프트는 아직 소리 없는 영상용이라, 목소리는 그 도구에서 직접 넣어야 합니다',
  APP_SPEECH: '승인한 대본을 앱이 읽어 음성을 만듭니다. 음색이 있어야 대본을 승인할 수 있습니다',
};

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

const toDraft = ({ settings, voiceSourceChosen }: ProductionSettings): Draft => ({
  voiceSource: (voiceSourceChosen && settings.voiceSource) || '',
  voiceId: settings.voiceId ?? '',
  captionPresetId: settings.captionPresetId,
  targetDurationSeconds: String(settings.targetDurationSeconds),
  targetSceneCount: String(settings.targetSceneCount),
  productionModePriority: settings.productionModePriority.join(),
  discoveryTime: settings.discoveryTime ?? '',
  dailyTopicCount: String(settings.dailyTopicCount),
  defaultPublishTime: settings.defaultPublishTime ?? '',
});

/** 음성 방식은 바꿨을 때만 담는다. 고르지 않은 채널에 읽은 값을 되보내면 고른 것으로 굳는다. */
const toValues = (draft: Draft, base: ProductionSettings): ProductionSettingsValues => ({
  ...(draft.voiceSource !== toDraft(base).voiceSource && { voiceSource: draft.voiceSource as VoiceSource }),
  voiceId: draft.voiceId || null,
  captionPresetId: draft.captionPresetId,
  targetDurationSeconds: Number(draft.targetDurationSeconds),
  targetSceneCount: Number(draft.targetSceneCount),
  productionModePriority: draft.productionModePriority.split(',') as ProductionSettingsValues['productionModePriority'],
  discoveryTime: draft.discoveryTime || null,
  dailyTopicCount: Number(draft.dailyTopicCount),
  defaultPublishTime: draft.defaultPublishTime || null,
});

/** 저장하면 적용될 음성 방식. 고르지 않았을 때 음색을 따라가는 규칙은 계약(ProductionSettings.voiceSourceChosen)에 있다. */
const appliedVoice = ({ voiceSource, voiceId }: Draft) =>
  (voiceSource || (voiceId ? 'APP_SPEECH' : 'SCENE_VIDEO')) as VoiceSource;

/** 고르지 않은 값을 고른 것으로 읽지 않게, 지금 적용되는 방식과 저장한 뒤의 방식을 따로 적는다. */
function voiceState(saved: Draft, draft: Draft) {
  if (saved.voiceSource) return '';
  if (draft.voiceSource) {
    return '저장하면 이 방식으로 정해집니다. 그 뒤로는 음색을 바꿔도 방식이 따라 바뀌지 않고, 고르지 않은 상태로 되돌릴 수 없습니다.';
  }
  const [now, next] = [appliedVoice(saved), appliedVoice(draft)].map((source) => `‘${VOICES[source]}’`);
  return now === next
    ? `아직 고르지 않았습니다. 음색이 ${draft.voiceId ? '있어' : '없어'} 지금 적용되는 방식은 ${now}입니다. 음색을 적거나 비우면 함께 바뀝니다.`
    : `아직 고르지 않았습니다. 이대로 저장하면 음색을 따라 ${now} 대신 ${next} 방식이 적용됩니다. 바뀌지 않게 하려면 방식을 직접 고르세요.`;
}

function voiceIdHint({ voiceSource, voiceId }: Draft, conflict: boolean) {
  const list = '등록된 음색의 ID 를 적습니다. 고를 수 있는 목록은 아직 없습니다.';
  if (conflict) return list;
  if (voiceSource === 'SCENE_VIDEO') return '장면 영상에 든 목소리를 쓰는 동안에는 음색을 쓰지 않습니다. 비워 두어도 됩니다';
  if (voiceSource) return `${list} 비우면 다른 음색으로 대신하지 않고 대본을 승인하지 않습니다`;
  return `${list} 음성 방식을 고르지 않아, ${voiceId ? '비우면 장면 영상에 든 목소리가' : '적으면 앱이 만드는 음성이'} 적용됩니다`;
}

const differing = (a: Draft, b: Draft) => FIELDS.filter((field) => a[field] !== b[field]);

/** base 와 같아진 값은 고친 것으로 치지 않는다. 남은 것이 없으면 null 이다. */
function editingOf(base: ProductionSettings, edits: Partial<Draft>): Editing | null {
  const original = toDraft(base);
  const changed = differing({ ...original, ...edits }, original);
  return changed.length === 0 ? null : { base, edits: Object.fromEntries(changed.map((field) => [field, edits[field]])) };
}

function shown(field: Field, value: string) {
  if (field === 'voiceSource') return VOICES[value as VoiceSource] ?? '고르지 않음 (음색에 따라 정해짐)';
  if (field === 'productionModePriority') return MODES[value] ?? value;
  return value || '비어 있음';
}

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

function Settings({ channelId }: { channelId: string }) {
  const { data, error, refetch } = useSettings(channelId, true);
  const { user } = useSession();
  const nameOfChannel = useChannelName(channelId);

  return (
    <>
      <h1 className={heading}>
        제작 설정 <span className="font-normal wrap-anywhere text-muted">{nameOfChannel}</span>
      </h1>
      {data && !error && <ProductionStatus saved={data} />}
      {user.admin && <Link href="/connections" className={button}>계정 연결과 예약 동의 확인</Link>}
      {user.admin && data && !error && <ProductionPauses channelId={channelId} name={nameOfChannel} />}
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
  const voices = useRef<HTMLDivElement>(null);

  const base = editing?.base ?? latest;
  const current = toDraft(latest);
  const saved = toDraft(base);
  const draft: Draft = { ...saved, ...editing?.edits };
  const differences = differing(current, draft);
  // 다른 곳에서 같은 값으로 저장했으면 고를 것이 없다
  if (editing && differences.length === 0) setEditing(null);
  const conflict = editing !== null && differences.length > 0 && base.version !== latest.version;

  const save = useMutation({
    mutationFn: ({ base, sent }: { base: ProductionSettings; sent: Draft }) =>
      updateProductionSettings(channelId, base.version, toValues(sent, base), csrfToken),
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
  const locked = save.isPending || outcome === 'unknown' || !!readError || (conflict && save.error?.code === 'VERSION_CONFLICT');

  /** 저장된 값을 다시 읽어 보낸 값과 견준다. 둘 다 아니면 충돌이고 conflict 가 보인다. */
  async function compare(base: ProductionSettings, sent: Draft) {
    const { data, error } = await refetch();
    if (error || !data) return setNotice({ outcome: 'unknown', version: base.version });
    // 음성 방식은 고르지 않은 것과 견줘야 해서 보낸 글자 그대로 본다. 적용되는 값만 보면 저장되지 않은 것을 놓친다
    const expected = { ...toDraft({ ...base, settings: toValues(sent, base) }), voiceSource: sent.voiceSource };
    if (differing(toDraft(data), expected).length === 0) {
      setEditing(null);
      return setNotice({ outcome: 'same', version: data.version });
    }
    setNotice(data.version === base.version ? { outcome: 'not-saved', version: data.version } : null);
  }

  const edit = (name: string, value: string) => setEditing(editingOf(base, { ...editing?.edits, [name]: value }));
  const change = ({ target }: ChangeEvent<HTMLInputElement | HTMLSelectElement>) => edit(target.name, target.value);

  function undoVoice() {
    edit('voiceSource', saved.voiceSource);
    // 누른 버튼은 사라진다. 다른 방식에 초점을 두면 Space 로 취소한 값이 다시 선택된다
    const radios = [...(voices.current?.querySelectorAll('input') ?? [])];
    (radios.find(({ value }) => value === saved.voiceSource) ?? radios[0])?.focus();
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
  const voice = field('voiceSource');
  // 충돌 중에는 고치기 시작할 때의 방식이 아래의 최신 값과 어긋나므로 적지 않는다
  const voiceNote = conflict ? '' : voiceState(saved, draft);
  const voiceMissing = !conflict && appliedVoice(draft) === 'APP_SPEECH' && !draft.voiceId;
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
        저장은 이 채널의 OWNER 만 할 수 있습니다. 영상을 자동으로 만드는 기능은 아직 없습니다. 음성 방식과 음색은 지금도 대본을 승인할 때
        확인합니다.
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
          <div ref={voices}>
            <Choices
              legend={voice.label}
              name={voice.name}
              value={voice.value}
              errors={voice.errors}
              onChange={(value) => edit('voiceSource', value)}
              options={Object.entries(VOICES).map(([value, name]) => ({
                value,
                label: (
                  <>
                    {name} <span className="block text-sm text-muted">{VOICE_ABOUT[value as VoiceSource]}</span>
                  </>
                ),
              }))}
              hint="음성을 만들거나 완성본에 소리를 넣는 기능은 아직 없습니다. 바꾼 값은 새로 승인하는 대본부터 적용됩니다. 이미 승인한 대본은 승인할 때의 음성 방식과 음색을 그대로 씁니다. 비공개 업로드를 시작하기 전이면 콘텐츠 화면에서 대본을 고치지 않고 바꾼 음성으로 다시 승인할 수 있습니다"
            >
              {/* 글과 함께 나타나면 낭독되지 않을 수 있어 알림 영역은 비어 있어도 둔다 */}
              <div role="status">
                {(voiceNote || voiceMissing) && (
                  <p className="rounded-lg bg-surface p-3 text-sm break-keep wrap-anywhere">
                    {voiceNote}
                    {voiceMissing && (
                      <strong className="block font-semibold">
                        음색이 비어 있습니다. 저장할 수는 있지만 음색을 정하거나 방식을 바꿀 때까지 대본을 승인할 수 없습니다.
                      </strong>
                    )}
                  </p>
                )}
              </div>
              {draft.voiceSource !== saved.voiceSource && (
                <button type="button" className={button} onClick={undoVoice}>
                  음성 방식 선택 취소
                </button>
              )}
            </Choices>
          </div>
          <TextField {...field('voiceId')} {...id64} hint={voiceIdHint(draft, conflict)} />
          {/* 저장하지 않은 설정을 잃지 않게 새 창으로 연다 */}
          <Link href={`/channels/pronunciation?id=${channelId}`} target="_blank" rel="noopener" className={button}>
            발음 사전 열기 (새 창)
          </Link>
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
        <section aria-label="저장 충돌" className="flex flex-col gap-3 rounded-lg bg-danger-soft p-4">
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

const PAUSES = '/api/v1/admin/production-pauses';
type Pause = components['schemas']['ProductionPauseScope'];
type PauseChange = components['schemas']['ProductionPauseChange'];
type PauseSnapshot = components['schemas']['ProductionPauseSnapshot'];

const scopes: Record<Pause['scope'], string> = {
  CHANNEL: '이 채널', GLOBAL: '전체 채널', PROVIDER: '공급사', PUBLICATION: '전체 공개 작업',
};
const reasons: Record<PauseChange['reason'], string> = {
  MAINTENANCE: '점검', INCIDENT: '장애 대응', COST_REVIEW: '비용 검토', RIGHTS_REVIEW: '권리 검토', RESOLVED: '문제 해결',
};
// 지금 서버가 하는 대로 적는다. 정지로 되돌린 명령은 Kafka 파티션을 잡고 있어 다른 채널도 늦춘다
const startStops = [
  '새 작업은 접수하지 않고, 이미 접수한 작업은 시작하지 않습니다.',
  '실행 중인 작업은 중단하지 않고 공급사에 보내는 새 요청만 막습니다. 마지막 시도였다면 실패합니다.',
  '예약한 소재 수집은 예정 시각에서 6시간 안에 재개하지 않으면 그날은 건너뜁니다.',
  '7일 넘게 정지하면 기다리던 작업이 재개해도 시작되지 않을 수 있습니다.',
];
const startResumes = [
  '기다리던 작업, 정지한 동안 누른 재시도와 아직 6시간이 지나지 않은 예약 수집이 확인 없이 시작되고, 한도를 쓸 수 있습니다.',
];
const stops: Record<Pause['scope'], string[]> = {
  CHANNEL: [...startStops, '기다리는 작업이 있으면 다른 채널의 작업도 재개할 때까지 늦어질 수 있습니다.'],
  GLOBAL: startStops,
  PROVIDER: [
    '모든 채널의 작업이 이 공급사에 보내는 새 요청을 막습니다.',
    '작업은 정지한 동안에도 시작되고, 1분쯤 안에 재시도를 다 쓰고 실패할 수 있습니다. 작업을 기다리게 하려면 채널이나 전체를 정지하세요.',
  ],
  PUBLICATION: ['공개 기능이 아직 없어 지금은 정지 상태만 기록합니다. 제작 작업은 멈추지 않습니다.'],
};
const resumes: Record<Pause['scope'], string[]> = {
  CHANNEL: startResumes,
  GLOBAL: startResumes,
  PROVIDER: ['모든 채널의 작업이 이 공급사에 다시 요청을 보내고, 한도를 쓸 수 있습니다.'],
  PUBLICATION: ['공개 기능이 아직 없어 지금은 상태만 바뀝니다.'],
};

function ProductionPauses({ channelId, name }: { channelId: string; name: string }) {
  const { user } = useSession();
  const client = useQueryClient();
  const queryKey = ['production-pauses', user.userId];
  const snapshot = useQuery({
    queryKey,
    queryFn: ({ signal }) => request<PauseSnapshot>(PAUSES, { signal, cache: 'no-store' }),
    gcTime: 0,
  });
  const [scope, setScope] = useState<Pause['scope']>('CHANNEL');
  const [provider, setProvider] = useState('');
  const sending = useRef(false);
  const change = useMutation({
    mutationFn: (body: PauseChange) => request<components['schemas']['ProductionPauseChanged']>(
      PAUSES, postJson(body, { 'X-CSRF-Token': currentCsrfToken(client), 'Idempotency-Key': newKey() }),
    ),
    onSettled: async (_, error) => {
      // changed는 최초 전환 여부다. 응답을 잃었을 때도 재전송 없이 현재 상태를 읽는다.
      if (error?.status === 403) {
        // 권한이 회수됐을 수 있으므로 이전 관리자 조회 결과를 숨기고 다시 확인한다.
        await Promise.all([client.resetQueries({ queryKey }), reloadSession(client)]);
      } else if (!error || error.outcomeUnknown) {
        await client.invalidateQueries({ queryKey });
      }
      sending.current = false;
    },
  });

  const active = snapshot.data?.active.filter(item => item.scope !== 'CHANNEL' || item.channelId === channelId);
  const valid = scope !== 'PROVIDER' || /^[A-Z][A-Z0-9_]{0,39}$/.test(provider);
  const target: Pause = scope === 'CHANNEL' ? { scope, channelId } : scope === 'PROVIDER' ? { scope, provider } : { scope };
  const paused = active?.some(item => item.scope === scope && item.provider === target.provider) ?? false;
  const label = scope === 'PROVIDER' ? `공급사 ${provider}` : scopes[scope];
  const busy = change.isPending || snapshot.isFetching;

  return <section aria-label="자동 제작 일시 정지" className="flex min-w-0 flex-col gap-3 rounded-xl border border-line p-4 wrap-anywhere">
    <h2 className={sectionHeading}>자동 제작 일시 정지</h2>
    <p>관리자 전용입니다. 멈추는 것은 범위마다 다르며 확인 단계에서 보여 줍니다. 어느 범위를 정지해도 GPT 대화와 대본 편집, 승인은 계속할 수 있습니다.</p>
    {snapshot.error ? <ErrorNotice error={snapshot.error}>
      <p>현재 정지 상태를 확인할 수 없습니다.</p>
      <button className={button} type="button" disabled={busy} onClick={() => void snapshot.refetch()}>정지 상태 다시 확인</button>
    </ErrorNotice> : active ? <>
      <p role="status">이 채널에 관련된 정지 범위 · {active.map(item =>
        item.scope === 'PROVIDER' ? `공급사 ${item.provider}` : scopes[item.scope]).join(', ') || '없음'}</p>
      <label className="flex flex-col gap-1">변경 범위
        <select className={input} value={scope} disabled={change.isPending} onChange={event => {
          change.reset();
          setScope(event.target.value as Pause['scope']);
        }}>
          {Object.entries(scopes).map(([value, title]) => <option key={value} value={value}>{title}</option>)}
        </select>
      </label>
      {scope === 'PROVIDER' && <label className="flex flex-col gap-1">공급사 코드
        <input className={input} value={provider} disabled={change.isPending} aria-invalid={!!provider && !valid} onChange={event => {
          change.reset();
          setProvider(event.target.value);
        }} />
        <span className="text-sm">영문 대문자로 시작하고 대문자, 숫자, 밑줄만 사용하세요. 최대 40자입니다. 예: OPENAI, GOOGLE. 없는 코드도 저장되지만 아무것도 멈추지 않습니다.</span>
      </label>}
      {valid && <>
        <p>{label} · {paused ? '정지 중' : '정지 없음'}</p>
        {change.isPending ? <p role="status">변경 결과를 확인하고 있습니다.</p> :
          <PauseAction key={`${label}:${paused}`} label={label} scope={scope} channelName={name} paused={paused}
            disabled={busy} reset={change.reset} confirm={reason => {
              if (sending.current || busy) return;
              sending.current = true;
              change.mutate({ ...target, paused: !paused, reason });
            }} />}
      </>}
      {change.error && <ErrorNotice error={change.error}>
        <p>{change.error.outcomeUnknown ? '응답을 확인하지 못해 정지 상태를 다시 조회했습니다.' : '서버가 변경을 거절했습니다.'}</p>
      </ErrorNotice>}
      <button className={button} type="button" disabled={busy} onClick={() => void snapshot.refetch()}>정지 상태 다시 확인</button>
    </> : <p role="status">정지 상태를 확인하고 있습니다.</p>}
  </section>;
}

function PauseAction({ label, scope, channelName, paused, disabled, reset, confirm }: {
  label: string; scope: Pause['scope']; channelName: string; paused: boolean; disabled: boolean;
  reset: () => void; confirm: (reason: PauseChange['reason']) => void;
}) {
  const [open, setOpen] = useState(false);
  const [reason, setReason] = useState<PauseChange['reason'] | ''>('');
  if (!open) return <button type="button" className={button} disabled={disabled} onClick={() => {
    reset();
    setOpen(true);
  }}>{label} {paused ? '재개' : '일시 정지'}</button>;

  return <fieldset className="flex min-w-0 flex-col gap-3 rounded-lg bg-surface p-4">
    <legend className="font-semibold">{label} {paused ? '재개' : '일시 정지'} 확인</legend>
    {scope === 'CHANNEL' && <p>대상 채널 · {channelName}</p>}
    <ul className="flex list-disc flex-col gap-1 pl-5">
      {(paused ? resumes : stops)[scope].map(line => <li key={line}>{line}</li>)}
    </ul>
    <p>{paused ? '선택한 범위의 정지만 해제합니다. 다른 정지는 유지되며, 끝난 작업과 실패한 작업은 저절로 다시 실행되지 않습니다.' :
      '이미 보낸 요청은 취소되지 않습니다. YouTube에 이미 등록된 예약은 별도로 확인하고 취소하세요.'}</p>
    <label className="flex flex-col gap-1">변경 사유
      <select className={input} value={reason} onChange={event => setReason(event.target.value as typeof reason)}>
        <option value="">사유 선택</option>
        {Object.entries(reasons).map(([value, title]) => <option key={value} value={value}>{title}</option>)}
      </select>
    </label>
    <div className="flex flex-wrap gap-2">
      <button type="button" className={button} onClick={() => { setReason(''); setOpen(false); }}>취소</button>
      <button type="button" className={primaryButton} disabled={disabled || !reason}
        onClick={() => {
          if (!reason) return;
          setOpen(false);
          setReason('');
          confirm(reason);
        }}>{paused ? '재개 확인' : '정지 확인'}</button>
    </div>
  </fieldset>;
}
