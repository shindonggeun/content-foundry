'use client';

import { useInfiniteQuery, useIsMutating, useMutation, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useRouter, useSearchParams } from 'next/navigation';
import { useEffect, useState } from 'react';
import { channelLabels } from '@/api/channel-names';
import { denied } from '@/api/jobs';
import { newKey } from '@/api/client';
import { createConversation } from '@/api/conversations';
import { addIdea, listCandidates, type Candidate } from '@/api/topics';
import { writeDraft } from '@/conversations/drafts';
import { Score, states } from '@/ideas/candidate';
import { Review, type ResearchState } from '@/ideas/review';
import { Collection } from '@/ideas/collection';
import { useSession } from '@/session/auth-gate';
import { currentCsrfToken } from '@/session/session';
import { UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { badge, button, heading, input, primaryButton, rows, sectionHeading } from './styles';
import { useChannels } from './use-channels';

export function IdeaWorkspace() {
  const id = useSearchParams()?.get('id') ?? '';
  const channels = useChannels();
  const options = channelLabels(channels.data?.pages.flatMap(page => page.items).filter(c => !c.archivedAt) ?? []);
  const active = UUID.test(id) && options.some(({ channel }) => channel.channelId === id);
  const { fetchNextPage, isFetching, hasNextPage, error } = channels;
  const searching = UUID.test(id) && !active && hasNextPage && !error;
  useEffect(() => {
    if (searching && !isFetching) void fetchNextPage({ cancelRefetch: false });
  }, [searching, isFetching, fetchNextPage]);
  return <>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <h1 className={heading}>아이디어 노트</h1>
      <select aria-label="채널" className={input + ' min-w-0 sm:max-w-64'} value={active ? id : ''}
        onChange={event => window.history.replaceState(null, '', event.target.value ? '/ideas?id=' + event.target.value : '/ideas')}>
        <option value="">채널 선택</option>
        {options.map(({ channel, label }) => <option key={channel.channelId} value={channel.channelId}>{label}</option>)}
      </select>
    </div>
    {channels.error && <ErrorNotice error={channels.error}>
      <button className={button} onClick={() => void channels.refetch()}>다시 확인</button>
    </ErrorNotice>}
    {channels.hasNextPage && <button className={button} disabled={channels.isFetching}
      onClick={() => void channels.fetchNextPage()}>채널 더 보기</button>}
    {channels.isPending || searching ? <p role="status">채널을 확인하고 있습니다.</p> :
      !denied(channels.error) && (active ? <Board key={id} channel={id} /> : <>
        <p>{id ? '목록에서 사용할 수 있는 채널을 선택하세요.' : '아이디어를 적고 소재 후보를 살펴볼 채널을 선택하세요.'}</p>
        <Link className={button} href="/channels">채널 목록</Link>
      </>)}
  </>;
}

type NoteState = { text: string; key: string };
function Note({ channel, onSaved, note, setNote }: {
  channel: string; onSaved: (id: string) => void; note: NoteState; setNote: (value: NoteState) => void;
}) {
  const client = useQueryClient();
  const { user } = useSession();
  const router = useRouter();
  const [notice, setNotice] = useState('');
  const [question, ...rest] = note.text.trim().split(/\r?\n/);
  const memo = rest.join('\n').trim();
  const problem = [...question.trim()].length > 200 ? '첫 줄은 200자까지 입력하세요.' :
    [...memo].length > 2000 ? '설명은 2,000자까지 입력하세요.' : '';
  const mutationKey = ['idea-note', user.userId, channel];
  const save = useMutation({
    mutationKey,
    mutationFn: () => addIdea(channel, note.text, currentCsrfToken(client), note.key),
    onSuccess: () => void client.invalidateQueries({ queryKey: ['ideas', user.userId, channel] }),
  });
  const chat = useMutation({
    mutationKey,
    mutationFn: () => createConversation(channel, null, currentCsrfToken(client), note.key),
    onSuccess: () => void client.invalidateQueries({ queryKey: ['conversations', user.userId, channel] }),
  });
  const busy = save.isPending || chat.isPending;
  const error = save.error ?? chat.error;
  const mismatch = () => setNotice('이 채널의 응답을 확인할 수 없습니다. 목록을 다시 확인하세요.');
  function submit() {
    setNotice('');
    chat.reset();
    save.mutate(undefined, { onSuccess: ({ candidate, merged }) => {
      if (candidate.channelId !== channel || !UUID.test(candidate.candidateId)) return mismatch();
      const keep = merged && memo && memo !== candidate.memo;
      setNotice(merged ? `같은 후보에 묶었습니다. 현재 상태는 ‘${states[candidate.status]}’입니다.` +
        (keep ? ' 기존 설명이 있어 새 설명은 저장되지 않았습니다. 입력한 글을 남겨 두었습니다.' : '') : '소재 후보로 저장했습니다.');
      if (!keep) setNote({ text: '', key: newKey() });
      onSaved(candidate.candidateId);
    } });
  }
  function openDraft() {
    save.reset();
    setNotice('');
    chat.mutate(undefined, { onSuccess: conversation => {
      const { conversationId, contentId, channelId, createdBy } = conversation;
      if (!UUID.test(conversationId) || channelId !== channel || contentId !== null || createdBy !== user.userId) return mismatch();
      writeDraft(user.userId, conversationId, note.text.trim());
      router.push('/conversations/view?id=' + conversationId);
    } });
  }
  return <section className="space-y-3">
    <div className="rounded-xl border border-control p-4 focus-within:ring-2 focus-within:ring-accent">
      <label htmlFor="idea" className="font-semibold">아이디어 메모</label>
      <textarea id="idea" rows={3} className="mt-2 block w-full resize-y bg-transparent text-base outline-none"
        placeholder="예) 도시에서는 왜 별이 잘 안 보일까?" aria-describedby="hint" aria-invalid={!!problem}
        value={note.text} disabled={busy} onChange={e => {
          setNote({ text: e.target.value, key: newKey() });
          setNotice('');
          save.reset();
          chat.reset();
        }} />
      <p id="hint" className="border-t border-line pt-3 text-sm text-muted">첫 줄은 후보 제목, 다음 줄부터는 설명으로 저장합니다.</p>
      {problem && <p className="text-danger" role="alert">{problem}</p>}
    </div>
    <div className="flex flex-wrap gap-2">
      <button className={primaryButton} disabled={busy || !question || !!problem} onClick={submit}>
        {save.isPending ? '저장 중…' : '후보로 저장'}
      </button>
      <button className={button} disabled={busy || !question || [...note.text.trim()].length > 10000} onClick={openDraft}>
        GPT 초안 열기
      </button>
    </div>
    <p className="text-sm text-muted">GPT 초안은 새 대화에만 넣습니다. 보내기 전에 편집할 수 있습니다.</p>
    {notice && <p role="status" className="rounded-lg bg-surface p-3">{notice}</p>}
    {error && <ErrorNotice error={error} />}
  </section>;
}

function Board({ channel }: { channel: string }) {
  const { user } = useSession();
  const writing = useIsMutating({ mutationKey: ['idea-note', user.userId, channel] }) > 0;
  const [note, setNote] = useState(() => ({ text: '', key: newKey() }));
  const [status, setStatus] = useState<Candidate['status'] | ''>('');
  const [runs, setRuns] = useState<Record<string, ResearchState>>({});
  const [open, setOpen] = useState('');
  const list = useInfiniteQuery({
    queryKey: ['ideas', user.userId, channel, 'list', status],
    queryFn: ({ signal, pageParam }) => listCandidates(channel, status, pageParam, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
  });
  const items = new Map(list.data?.pages.flatMap(page => page.items)
    .filter(c => c.channelId === channel && UUID.test(c.candidateId)).map(c => [c.candidateId, c]));
  return <>
    <Note channel={channel} note={note} setNote={setNote} onSaved={id => { setOpen(id); setStatus(''); }} />
    <Collection channel={channel} onCreated={() => { setOpen(''); setStatus(''); }} />
    {open && !list.error && <Review writing={writing} key={open} channel={channel} id={open}
      run={runs[open]} onResearch={state => setRuns(previous => ({ ...previous, [open]: state }))}
      close={() => setOpen('')} reuse={text => {
      if (note.text && !window.confirm('입력 중인 메모를 이 후보로 바꿀까요?')) return;
      setNote({ text, key: newKey() });
      document.getElementById('idea')?.focus();
    }} />}
    <section className="space-y-3">
      <div className="flex items-center justify-between gap-2">
        <h2 className={sectionHeading}>소재 후보</h2>
        <select aria-label="후보 상태" className={input + ' max-w-36'} value={status}
          onChange={event => { setOpen(''); setStatus(event.target.value as typeof status); }}>
          <option value="">전체 상태</option>
          {Object.entries(states).map(([key, label]) => <option key={key} value={key}>{label}</option>)}
        </select>
      </div>
      {list.error ? <ErrorNotice error={list.error}>
        <button className={button} onClick={() => void list.refetch()}>다시 불러오기</button>
      </ErrorNotice> : list.isPending ? <p role="status">후보를 불러오는 중입니다.</p> :
        !items.size ? <p className="rounded-lg bg-surface p-5 text-center text-muted">
          {status ? '이 상태의 후보가 없습니다.' : '아직 후보가 없습니다. 첫 아이디어를 적어 보세요.'}
        </p> : <ul className={rows}>
          {[...items.values()].map(c => <li key={c.candidateId}>
            <button className="flex w-full items-center justify-between gap-3 py-4 text-left hover:text-accent aria-expanded:text-accent"
              aria-expanded={c.candidateId === open} onClick={() => setOpen(open === c.candidateId ? '' : c.candidateId)}>
              <span className="min-w-0">
                <span className="block wrap-anywhere font-semibold">{c.question}</span>
                <span className="mt-2 flex flex-wrap items-center gap-2"><span className={badge}>{states[c.status]}</span><Score score={c.score} /></span>
              </span>
              <span aria-hidden="true" className="text-xl">{open === c.candidateId ? '−' : '+'}</span>
            </button>
          </li>)}
        </ul>}
      {list.hasNextPage && <button className={button} disabled={list.isFetching} onClick={() => void list.fetchNextPage()}>후보 더 보기</button>}
    </section>
    <Link className="text-accent underline" href={'/channels/conversations?id=' + channel}>이 채널의 GPT 작업실</Link>
  </>;
}
