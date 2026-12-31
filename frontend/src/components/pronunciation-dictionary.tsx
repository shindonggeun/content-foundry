'use client';

import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { memo, useCallback, useEffect, useMemo, useRef, useState, type FormEvent } from 'react';
import { flushSync } from 'react-dom';
import { ApiError } from '@/api/client';
import {
  getPronunciationDictionary, updatePronunciationDictionary,
  type PronunciationDictionary,
  type PronunciationEntry,
} from '@/api/pronunciation';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime } from './file-parts';
import { blank, clashes, filled, merge, same, toRows, type Row } from './pronunciation-rows';
import { alertBox, button, heading, primaryButton } from './styles';
import { TextField } from './text-field';
import { useChannelName } from './use-channels';

const MAX_ENTRIES = 500;
const MAX_BYTES = 64 * 1024;

type Field = keyof PronunciationEntry;
/** base 는 고치기 시작할 때 읽은 사전이다. 그 뒤 다시 읽은 버전으로 저장하면 남의 변경을 덮는다. */
type Editing = { base: PronunciationDictionary; rows: Row[] };
/** twin 은 표기가 같은 앞 항목이다. 둘 중 하나만 고쳐도 이유가 맞지 않게 된다. */
type Problem = { key: string; field: Field; reason: string; twin?: string };
type Outcome = 'saved' | 'same' | 'unchanged' | 'not-saved' | 'unknown';
type Notice = { outcome: Outcome; version: number };
type Sent = Editing & { sent: Row[] };

const STATUSES: Partial<Record<Outcome, string>> = {
  saved: '저장했습니다',
  same: '보낸 변경이 이미 저장돼 있습니다. 다시 저장하지 않아도 됩니다',
  unchanged: '바꾼 값이 없어 저장하지 않았습니다',
};

const toEntries = (rows: Row[]) => rows.map(({ written, spoken }) => ({ written, spoken }));
const bytes = (rows: Row[]) => new TextEncoder().encode(JSON.stringify({ entries: toEntries(rows) })).length;
const shown = (spoken: string | undefined, missing: string) => (spoken === undefined ? missing : spoken || '비어 있음');

/** 빈 항목을 빼고 보냈으므로 화면의 순서가 아니라 보낸 순서로 되짚는다. */
function toProblem({ path, reason }: ApiError['details'][number], sent: Row[]): Problem | null {
  const [, index, field] = /^\/entries\/(\d+)\/(written|spoken)$/.exec(path) ?? [];
  const row = sent[Number(index)];
  if (!row) return null;
  const twin = field === 'written' ? sent.find(({ written }) => written === row.written) : row;
  return { key: row.key, field: field as Field, reason, ...(twin && twin !== row && { twin: twin.key }) };
}

function useDictionary(channelId: string, refetchOnMount: boolean) {
  const { user } = useSession();
  const queryKey = ['pronunciation-dictionary', user.userId, channelId];
  const query = useQuery({
    queryKey,
    queryFn: ({ signal }) => getPronunciationDictionary(channelId, signal),
    refetchOnMount,
  });
  return { queryKey, ...query };
}

export function PronunciationDictionaryView() {
  const channelId = useSearchParams()?.get('id') ?? '';
  return UUID.test(channelId) ? (
    <>
      <Dictionary key={channelId} channelId={channelId} />
      {/* 별도 문서로 열어 저장하지 않은 항목이 있으면 beforeunload 확인을 받는다 */}
      <a href={`/channels/settings?id=${channelId}`} className={button}>
        제작 설정
      </a>
    </>
  ) : (
    <>
      <h1 className={heading}>발음 사전</h1>
      <p>채널을 찾을 수 없습니다. 주소를 확인하세요</p>
      <Link href="/channels" className={button}>
        채널 목록
      </Link>
    </>
  );
}

function Dictionary({ channelId }: { channelId: string }) {
  const { data, error, refetch } = useDictionary(channelId, true);
  return (
    <>
      <h1 className={heading}>
        발음 사전 <span className="font-normal wrap-anywhere text-muted">{useChannelName(channelId)}</span>
      </h1>
      {data && <DictionaryForm channelId={channelId} loaded={data} />}
      {!data && !error && <p role="status">발음 사전을 불러오는 중입니다</p>}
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

function DictionaryForm({ channelId, loaded }: { channelId: string; loaded: PronunciationDictionary }) {
  const client = useQueryClient();
  const { csrfToken } = useSession();
  // 부모가 준 값만 보면 저장한 직후 한 번은 앞의 값을 그린다. 부모가 방금 읽었으므로 또 읽지는 않는다
  const { queryKey, data: latest = loaded, error: readError, isFetching, refetch } = useDictionary(channelId, false);
  // 고친 것이 없으면 null 이고, 그동안 화면은 언제나 최신 값을 보인다
  const [editing, setEditing] = useState<Editing | null>(null);
  const [found, setProblems] = useState<Problem[]>([]);
  const [notice, setNotice] = useState<Notice | null>(null);
  const [sizeRefused, setSizeRefused] = useState(false);
  const outcome = notice?.outcome;
  const sending = useRef(false);
  const added = useRef(0);
  const form = useRef<HTMLFormElement>(null);
  const list = useRef<HTMLUListElement>(null);
  const addButton = useRef<HTMLButtonElement>(null);
  const saveButton = useRef<HTMLButtonElement>(null);

  const latestRows = useMemo(() => toRows(latest), [latest]);
  const base = editing?.base ?? latest;
  const rows = editing?.rows ?? latestRows;
  const entries = filled(rows);
  // 고친 것이 없을 때 최신 사전으로 바뀌면 이유를 적은 항목이 사라진다
  const problems = found.filter(({ key }) => rows.some((row) => row.key === key));
  const dirty = editing !== null && !same(entries, filled(toRows(base)));

  const merged = editing && base.version !== latest.version ? merge(base, rows, latest) : null;
  const conflict = merged !== null && !same(filled(merged), filled(latestRows));

  const save = useMutation({
    mutationFn: ({ base, sent }: Sent) =>
      updatePronunciationDictionary(channelId, base.version, toEntries(sent), csrfToken),
    onSuccess: async (saved) => {
      // 저장하기 전 값을 읽던 요청이 늦게 끝나 새 값을 덮지 않게 한다
      await client.cancelQueries({ queryKey });
      // 응답이 늦게 오는 사이 더 새로운 사전을 읽었을 수 있다
      client.setQueryData<PronunciationDictionary>(queryKey, (now) => (now && now.version > saved.version ? now : saved));
      setEditing(null);
      setNotice({ outcome: 'saved', version: saved.version });
    },
    // 다시 읽는 동안에도 저장 중으로 남아, 결과를 알기 전에 고치거나 또 보내지 못한다
    onError: async (error, variables) => {
      setProblems(error.details.map((detail) => toProblem(detail, variables.sent)).filter((problem) => problem !== null));
      if (error.outcomeUnknown || error.code === 'VERSION_CONFLICT') await compare(variables);
    },
    onSettled: () => {
      sending.current = false;
    },
  });

  // 내 변경이 최신 사전에 다 들어 있으면 고를 것이 없다. 빈 항목은 남긴다
  if (merged && !conflict) {
    setEditing(merged.length === latestRows.length ? null : { base: latest, rows: merged });
    setProblems([]);
    // 늦게 저장된 것을 창으로 돌아와 읽었을 수 있다. 앞의 실패 안내를 두면 저장되지 않은 줄 안다
    if (save.error) setNotice({ outcome: 'same', version: latest.version });
  }

  const saveError = outcome === 'same' ? null : save.error;
  // 앞 저장의 결과를 모르는데 고치거나 또 보내면 무엇이 저장됐는지 견줄 수 없다
  const locked = save.isPending || outcome === 'unknown' || !!readError || (conflict && saveError?.code === 'VERSION_CONFLICT');

  // 새로고침하면 고치던 항목이 사라진다
  useEffect(() => {
    if (!dirty) return;
    const confirmLeave = (event: BeforeUnloadEvent) => event.preventDefault();
    window.addEventListener('beforeunload', confirmLeave);
    return () => window.removeEventListener('beforeunload', confirmLeave);
  }, [dirty]);

  const focusProblem = () => form.current?.querySelector<HTMLElement>('[aria-invalid=true]')?.focus();
  // 거절된 칸이 화면 밖일 수 있다. 저장이 끝나 칸이 풀린 뒤에야 포커스를 받는다
  useEffect(() => {
    if (save.error) focusProblem();
  }, [save.error]);

  /** 저장된 사전을 다시 읽어 보낸 것과 견준다. 둘 다 아니면 충돌이고 conflict 가 보인다. */
  async function compare({ base, rows }: Editing) {
    const { data, error } = await refetch();
    if (error || !data) return setNotice({ outcome: 'unknown', version: base.version });
    if (data.version === base.version) return setNotice({ outcome: 'not-saved', version: data.version });
    if (same(filled(merge(base, rows, data)), filled(toRows(data)))) {
      setEditing(null);
      return setNotice({ outcome: 'same', version: data.version });
    }
    setNotice(null);
  }

  // 항목이 500개일 수 있어, 고치지 않은 항목은 다시 그리지 않게 한다
  const change = useCallback(
    (next: (rows: Row[]) => Row[]) =>
      setEditing((now) => ({ base: now?.base ?? latest, rows: next(now?.rows ?? toRows(latest)) })),
    [latest],
  );
  const edit = useCallback(
    (key: string, field: Field, value: string) => {
      change((rows) => rows.map((row) => (row.key === key ? { ...row, [field]: value } : row)));
      setProblems((now) => now.filter((problem) => problem.field !== field || (problem.key !== key && problem.twin !== key)));
    },
    [change],
  );
  const remove = useCallback(
    (key: string, index: number) => {
      flushSync(() => {
        change((rows) => rows.filter((row) => row.key !== key));
        setProblems((now) => now.filter((problem) => problem.key !== key && problem.twin !== key));
      });
      // 옆 항목의 지우기 버튼에 두면 Enter 를 거듭 눌러 함께 지울 수 있다
      const items = list.current?.children;
      const next = items?.[Math.min(index, items.length - 1)] as HTMLElement | undefined;
      (next ?? addButton.current)?.focus();
    },
    [change],
  );

  function add() {
    const key = `new-${(added.current += 1)}`;
    flushSync(() => change((rows) => [...rows, { key, written: '', spoken: '' }]));
    list.current?.lastElementChild?.querySelector('input')?.focus();
  }

  function submit(event: FormEvent<HTMLFormElement>) {
    event.preventDefault();
    // isPending 은 다음 렌더에야 바뀌어 연달아 누른 두 번째 제출을 막지 못한다
    if (sending.current || locked) return;
    save.reset();
    setNotice(null);
    const missing = entries.flatMap(({ key, written, spoken }): Problem[] => [
      ...(blank(written) ? [{ key, field: 'written' as const, reason: '표기를 적으세요' }] : []),
      ...(blank(spoken) ? [{ key, field: 'spoken' as const, reason: '읽기를 적으세요' }] : []),
    ]);
    flushSync(() => setProblems(missing));
    if (missing.length > 0) return focusProblem();
    if (same(entries, base.entries)) return setNotice({ outcome: 'unchanged', version: latest.version });
    const tooLarge = bytes(entries) > MAX_BYTES;
    setSizeRefused(tooLarge);
    if (tooLarge) return;
    sending.current = true;
    // 저장하는 동안 칸이 잠기고 끝나면 새로 그려져, 칸에서 Enter 로 저장하면 포커스를 잃는다
    saveButton.current?.focus();
    save.mutate({ base, rows, sent: entries });
  }

  /** 저장하지 않는다. 항목을 보고 다시 눌러야 보낸다. */
  function resolve(next: Editing | null) {
    setEditing(next);
    setProblems([]);
    setNotice(null);
    save.reset();
    // 누른 버튼은 충돌 안내와 함께 사라진다
    saveButton.current?.focus();
  }

  const reasonOf = (key: string, field: Field) =>
    problems.filter((problem) => problem.key === key && problem.field === field).map(({ reason }) => reason).join(' ');
  const crossed = conflict ? clashes(base, rows, latest) : [];
  const tooLarge = sizeRefused && bytes(entries) > MAX_BYTES;

  const problemGuide = problems.length > 0 && (
    <>
      <p>고칠 칸 {problems.length}개의 옆에 이유를 적었습니다. 입력한 값은 그대로 있습니다.</p>
      <button type="button" className={button} onClick={focusProblem}>
        고칠 칸으로 이동
      </button>
    </>
  );
  const readAgain = (
    <button
      type="button"
      className={button}
      disabled={isFetching}
      onClick={() => void (outcome === 'unknown' && save.variables ? compare(save.variables) : refetch())}
    >
      최신 사전 다시 읽기
    </button>
  );

  return (
    <>
      <ul className="flex list-disc flex-col gap-1 pl-5 text-sm break-keep wrap-anywhere text-muted">
        <li>앱이 만드는 음성에만 씁니다. 장면 영상에 든 목소리와 자막은 바뀌지 않습니다.</li>
        <li>저장해도 이미 만든 음성과 접수한 작업은 그대로입니다. 다음에 만드는 음성부터 씁니다.</li>
        <li>대소문자를 구분합니다. 영문자, 숫자, 밑줄로 시작하거나 끝나는 표기는 그쪽에 영문자, 숫자, 밑줄이 이어지면 바꾸지 않습니다. API 를 적어도 OpenAPI 는 그대로 읽습니다.</li>
        <li>저장은 이 채널의 OWNER 만 할 수 있습니다.</li>
      </ul>
      {latest.updatedAt === null ? (
        <p>저장한 적이 없습니다</p>
      ) : (
        <p className="text-sm text-muted">
          마지막 저장 <time dateTime={latest.updatedAt}>{localTime(latest.updatedAt)}</time>
        </p>
      )}

      <form ref={form} method="post" onSubmit={submit} className="flex flex-col gap-4">
        <fieldset disabled={locked} className="flex min-w-0 flex-col gap-4">
          {rows.length === 0 ? (
            <p>항목이 없습니다. 항목을 더하세요</p>
          ) : (
            <ul ref={list} aria-label="발음 항목" className="flex flex-col divide-y divide-line border-y border-line">
              {rows.map((row, index) => (
                <EntryRow
                  key={row.key}
                  row={row}
                  index={index}
                  writtenError={problems.length > 0 ? reasonOf(row.key, 'written') : ''}
                  spokenError={problems.length > 0 ? reasonOf(row.key, 'spoken') : ''}
                  onEdit={edit}
                  onRemove={remove}
                />
              ))}
            </ul>
          )}
          <button ref={addButton} type="button" className={button} disabled={rows.length >= MAX_ENTRIES} onClick={add}>
            항목 더하기
          </button>
          <p className="text-sm text-muted">
            {rows.length >= MAX_ENTRIES
              ? `항목은 ${MAX_ENTRIES}개까지라 더할 수 없습니다. 쓰지 않는 항목을 지우세요`
              : `항목 ${rows.length}개. ${MAX_ENTRIES}개까지 적을 수 있습니다`}
          </p>
        </fieldset>
        {/* disabled 로 두면 누른 뒤 포커스를 잃는다 */}
        <button ref={saveButton} type="submit" className={`${primaryButton} aria-disabled:opacity-60`} aria-disabled={locked}>
          {save.isPending ? '저장하는 중' : '저장'}
        </button>
      </form>

      {!dirty && notice && STATUSES[notice.outcome] && (
        <p role="status">
          {STATUSES[notice.outcome]}
          {notice.version !== latest.version && '. 그 뒤 다른 곳에서 바꾼 값을 보이고 있습니다'}
        </p>
      )}
      {!saveError && problemGuide && (
        <div role="alert" className={alertBox}>
          <p className="font-semibold text-danger">비어 있는 칸이 있어 저장하지 않았습니다</p>
          {problemGuide}
        </div>
      )}
      {tooLarge && (
        <p role="alert" className={alertBox}>
          사전이 너무 커서 저장하지 않았습니다. 한 번에 64KiB 까지 저장할 수 있습니다. 항목을 지우거나 줄이세요.
        </p>
      )}
      {saveError && !save.isPending && (
        <ErrorNotice error={withoutCells(saveError, save.variables?.sent ?? [])}>
          {saveError.code === 'CHANNEL_ACCESS_DENIED' && (
            <p>이 채널의 OWNER 만 저장할 수 있습니다. 고친 값은 저장되지 않았고 화면에 그대로 있습니다.</p>
          )}
          {problemGuide}
          {outcome === 'not-saved' && <p>다시 읽어 보니 저장되지 않았습니다. 고친 값은 그대로 있으니 다시 저장하세요.</p>}
          {outcome === 'unknown' && saveError.outcomeUnknown && <p>저장됐는지 알 수 없습니다. 다시 읽어 확인하세요.</p>}
          {outcome === 'unknown' && readAgain}
        </ErrorNotice>
      )}
      {readError && !save.isPending && (
        <ErrorNotice error={readError}>
          <p>최신 사전을 읽지 못했습니다.</p>
          {outcome !== 'unknown' && readAgain}
        </ErrorNotice>
      )}
      {conflict && !save.isPending && (
        <section aria-label="저장 충돌" className="flex flex-col gap-3 rounded-lg bg-danger-soft p-4">
          <p role="alert" className="font-semibold text-danger">
            고치는 동안 다른 곳에서 발음 사전을 저장했습니다. 어느 값을 쓸지 고르세요
          </p>
          {crossed.length === 0 ? (
            <p>서로 다르게 고친 항목은 없습니다. 합치면 양쪽의 변경이 모두 남습니다.</p>
          ) : (
            <>
              <p>서로 다르게 고친 항목입니다. 합치면 내 값이 남습니다.</p>
              <ul className="flex flex-col gap-2">
                {crossed.map(({ written, latest, mine }) => (
                  <li key={written} className="wrap-anywhere">
                    <p className="font-medium">{written}</p>
                    <p>최신 값: {shown(latest, '지워짐')}</p>
                    <p>내 값: {shown(mine, '지움')}</p>
                  </li>
                ))}
              </ul>
            </>
          )}
          <button type="button" className={button} onClick={() => resolve(null)}>
            최신 값으로 바꾸기
          </button>
          <button type="button" className={button} onClick={() => resolve({ base: latest, rows: merged })}>
            내가 고친 것만 최신 사전에 합치기
          </button>
          <p className="text-sm text-muted">
            최신 값으로 바꾸면 내가 고친 것은 사라집니다. 고르기만 해서는 저장되지 않습니다. 항목을 확인한 뒤 저장을 누르세요.
          </p>
        </section>
      )}
    </>
  );
}

/** 칸 옆에 적은 이유는 알림에서 뺀다. */
function withoutCells(error: ApiError, sent: Row[]) {
  const { status, code, traceId, message, details, retryAfterSeconds } = error;
  if (code === null || traceId === null) return error;
  const rest = details.filter((detail) => toProblem(detail, sent) === null);
  return new ApiError(status, { code, traceId, message, details: rest }, retryAfterSeconds);
}

type RowProps = {
  row: Row;
  index: number;
  writtenError: string;
  spokenError: string;
  onEdit: (key: string, field: Field, value: string) => void;
  onRemove: (key: string, index: number) => void;
};

const EntryRow = memo(function EntryRow({ row, index, writtenError, spokenError, onEdit, onRemove }: RowProps) {
  const field = (name: Field, label: string, error: string) => (
    <TextField
      label={`${index + 1}번 ${label}`}
      value={row[name]}
      onChange={({ target }) => onEdit(row.key, name, target.value)}
      errors={error ? [error] : []}
      autoComplete="off"
    />
  );
  return (
    <li tabIndex={-1} className="grid gap-3 py-4 sm:grid-cols-[minmax(0,1fr)_minmax(0,1fr)_auto] sm:items-start">
      {field('written', '표기', writtenError)}
      {field('spoken', '읽기', spokenError)}
      {/* 넓은 화면에서는 이름표 높이만큼 내려 입력칸과 맞춘다 */}
      <button type="button" aria-label={`${index + 1}번 항목 지우기`} className={`${button} sm:mt-7`} onClick={() => onRemove(row.key, index)}>
        지우기
      </button>
    </li>
  );
});
