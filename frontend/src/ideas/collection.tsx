import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import { useState } from 'react';
import { newKey } from '@/api/client';
import { archiveSource, listSources, recentRuns, registerSource } from '@/api/topic-sources';
import { importCandidates } from '@/api/topics';
import { UUID } from '@/components/asset-view';
import { ErrorNotice } from '@/components/error-notice';
import { localTime } from '@/components/file-parts';
import { badge, button, choiceButton, input, primaryButton, row, rows, sectionHeading } from '@/components/styles';
import { statuses } from '@/jobs/progress';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';

const panels = ['RSS 출처', 'CSV 가져오기', '최근 수집'] as const;
type CollectionProps = { channel: string; onCreated: () => void };

export function Collection({ channel, onCreated }: CollectionProps) {
  const [panel, setPanel] = useState<string>('');
  return <section className="min-w-0 space-y-3 wrap-anywhere">
    <h2 className={sectionHeading}>소재 수집</h2>
    <div className="flex flex-wrap gap-2">
      {panels.map(name => <button key={name} className={choiceButton + ' max-sm:px-2 max-sm:text-sm'}
        aria-pressed={panel === name} onClick={() => setPanel(panel === name ? '' : name)}>{name}</button>)}
    </div>
    <div hidden={panel !== 'RSS 출처'}><Sources channel={channel} enabled={panel === 'RSS 출처'} /></div>
    <div hidden={panel !== 'CSV 가져오기'}><Csv channel={channel} onCreated={onCreated} /></div>
    {panel === '최근 수집' && <Runs channel={channel} />}
  </section>;
}

function Sources({ channel, enabled }: { channel: string; enabled: boolean }) {
  const client = useQueryClient();
  const { user } = useSession();
  const queryKey = ['topic-sources', user.userId, channel];
  const list = useQuery({ queryKey, enabled, queryFn: ({ signal }) => listSources(channel, signal) });
  const active = list.data?.items.filter(s => s.channelId === channel && UUID.test(s.sourceId) && !s.archivedAt);
  const [name, setName] = useState('');
  const [url, setUrl] = useState('');
  const [key, setKey] = useState(newKey);
  const invalidUrl = !!url && !/^https:\/\/[^\s/?#@:\\]+(?:[/?#]\S*)?$/i.test(url.trim());
  const refresh = () => client.invalidateQueries({ queryKey });
  const add = useMutation({
    mutationFn: () => registerSource(channel, { name: name.trim(), url: url.trim() }, currentCsrfToken(client), key),
    onSuccess: refresh,
  });
  const archive = useMutation({
    mutationFn: (id: string) => archiveSource(id, currentCsrfToken(client)),
    onSuccess: refresh,
  });
  const busy = add.isPending || archive.isPending;
  function edit() {
    setKey(newKey());
    add.reset();
  }
  return <div className="space-y-3">
    <p className="text-sm text-muted">채널 소유자가 RSS 또는 Atom 출처를 20개까지 등록할 수 있습니다. 계정 정보와 포트가 없는 HTTPS 주소를 입력하세요. 주소는 채널에 공유되므로 비밀번호나 토큰을 넣지 마세요.</p>
    <form className="grid gap-2 sm:grid-cols-2" onSubmit={event => {
      event.preventDefault();
      archive.reset();
      add.mutate(undefined, { onSuccess: () => { setName(''); setUrl(''); setKey(newKey()); } });
    }}>
      <label>출처 이름<input required maxLength={100} disabled={busy} className={input}
        value={name} onChange={e => { edit(); setName(e.target.value); }} /></label>
      <label>피드 주소<input required type="url" maxLength={2048} placeholder="https://example.org/feed"
        disabled={busy} className={input} value={url} onChange={e => { edit(); setUrl(e.target.value); }} /></label>
      {invalidUrl && <p className="text-danger sm:col-span-2" role="alert">계정 정보와 포트가 없는 HTTPS 주소를 입력하세요.</p>}
      <button className={primaryButton} disabled={busy || invalidUrl || !name.trim() || !url.trim() || (active?.length ?? 0) >= 20}>출처 등록</button>
    </form>
    {add.error && <ErrorNotice error={add.error} />}
    {archive.error && <ErrorNotice error={archive.error} />}
    {add.isSuccess && <p role="status">등록했습니다. 다음 수집부터 읽습니다.</p>}
    {archive.isSuccess && <p role="status">보관했습니다. 다음 수집부터 제외합니다.</p>}
    {list.isPending ? <p role="status">출처 확인 중</p> : list.error ?
      <ErrorNotice error={list.error}><button className={button} onClick={() => void list.refetch()}>다시 확인</button></ErrorNotice> :
      !active?.length ? <p>등록한 출처가 없습니다.</p> : <ul className={rows}>
        {active.map(source => <li className={row} key={source.sourceId}>
          <strong>{source.name}</strong>
          <span className="text-sm text-muted">{source.url}</span>
          <button className={button} disabled={busy} onClick={() => {
            if (!window.confirm(source.name + ' 출처를 보관할까요? 다음 수집부터 제외하며 복원하려면 새로 등록해야 합니다.')) return;
            add.reset();
            archive.mutate(source.sourceId);
          }}>출처 보관</button>
        </li>)}
      </ul>}
  </div>;
}

const limit = 64 * 1024;
function Csv({ channel, onCreated }: CollectionProps) {
  const { user } = useSession();
  const client = useQueryClient();
  const [csv, setCsv] = useState('');
  const [key, setKey] = useState(newKey);
  const [reading, setReading] = useState(false);
  const [problem, setProblem] = useState('');
  const save = useMutation({
    mutationFn: () => importCandidates(channel, csv, currentCsrfToken(client), key),
    onSuccess: () => client.invalidateQueries({ queryKey: ['ideas', user.userId, channel] }),
  });
  const busy = reading || save.isPending;
  const oversized = new TextEncoder().encode(JSON.stringify({ csv })).length > limit;
  function edit(text: string) {
    save.reset();
    setCsv(text);
    setKey(newKey());
    setProblem('');
  }
  async function read(file: File) {
    save.reset();
    if (file.size > limit) return setProblem('파일이 64 KiB를 넘습니다.');
    setReading(true);
    try {
      edit(new TextDecoder('utf-8', { fatal: true }).decode(await file.arrayBuffer()));
    } catch {
      setProblem('UTF-8 파일을 읽지 못했습니다. 파일을 다시 선택하거나 내용을 직접 입력하세요.');
    } finally {
      setReading(false);
    }
  }
  return <div className="grid gap-3">
    <p className="text-sm text-muted">첫 줄은 question,memo,link 순서입니다. UTF-8 파일을 선택하거나 직접 입력하세요. 최대 200행이며 한 행이라도 잘못되면 전체를 저장하지 않습니다.</p>
    <input aria-label="CSV 파일" type="file" accept=".csv,text/csv" className="min-h-11 w-full min-w-0 file:mr-2 file:rounded-lg file:bg-surface file:p-2"
      disabled={busy} onChange={e => {
        const file = e.target.files?.[0];
        e.target.value = '';
        if (file) void read(file);
      }} />
    <label>CSV 내용<textarea className={input + ' py-2'} rows={5} disabled={busy} value={csv}
      placeholder={'question,memo,link\n하늘은 왜 파랄까?,빛의 산란,'} onChange={e => edit(e.target.value)} /></label>
    {problem ? <p role="alert">{problem}</p> : oversized && <p role="alert">요청 크기가 64 KiB를 넘습니다. 행을 나누어 가져오세요.</p>}
    <button className={primaryButton} disabled={busy || !!problem || !csv.trim() || oversized}
      onClick={() => save.mutate(undefined, { onSuccess: result => {
        setCsv('');
        setKey(newKey());
        if (result.created) onCreated();
      } })}>후보 가져오기</button>
    {save.error && <ErrorNotice error={save.error} />}
    {save.data && <p role="status">새 후보 {save.data.created}건 · 기존 후보에 묶음 {save.data.merged}건</p>}
  </div>;
}

const outcomes = { PICKED: '선택 완료', WAITING_LIMIT: '대기 한도 도달', NO_CANDIDATE: '후보 없음', SUPERSEDED: '다른 실행으로 대체' };
function Runs({ channel }: { channel: string }) {
  const { user } = useSession();
  const runs = useQuery({
    queryKey: ['discovery-runs', user.userId, channel], queryFn: ({ signal }) => recentRuns(channel, signal),
  });
  return <div className="space-y-3">
    <p className="text-sm text-muted">최근 20회까지 표시합니다. 읽은 항목에는 이미 저장한 소재도 포함됩니다.</p>
    <button className={button} disabled={runs.isFetching} onClick={() => void runs.refetch()}>수집 결과 새로고침</button>
    {runs.isPending ? <p role="status">수집 확인 중</p> : runs.error ? <ErrorNotice error={runs.error} /> :
      !runs.data.items.length ? <p>최근 수집 기록이 없습니다.</p> : <ol className={rows}>
        {runs.data.items.map(run => <li key={run.jobId} className={row}>
          <div className="flex flex-wrap items-center gap-2">
            <strong>{localTime(run.createdAt)}</strong>
            <span className={badge}>{statuses[run.status]}</span>
            <span>{run.runDate ? run.runDate + ' 예약' : '수동'}</span>
          </div>
          {run.pickOutcome && <span>{outcomes[run.pickOutcome]}</span>}
          {run.waitingCount !== null && <span>확인 대기 {run.waitingCount}건</span>}
          {!run.sources.length ? <p>읽기를 마친 출처가 없습니다.</p> : <ul>
            {run.sources.map(source => <li key={source.sourceId}>{source.name} · {source.errorCode ?
              <span className="text-danger">읽기 실패 ({source.errorCode})</span> :
              source.itemCount === null ? '미확인' : `${source.itemCount}건 읽음`}</li>)}
          </ul>}
        </li>)}
      </ol>}
  </div>;
}
