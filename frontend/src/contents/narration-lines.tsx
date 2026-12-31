'use client';

import { keepPreviousData, useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useRef } from 'react';
import type { Revision } from '@/api/contents';
import { denied } from '@/api/jobs';
import { getNarrationPlan, type NarrationPlan } from '@/api/revisions';
import { ErrorNotice } from '@/components/error-notice';
import { voiceName, VOICES } from '@/components/setup-readiness';
import { openFile, seconds } from '@/components/sound-parts';
import { alertBox, badge, button, rows } from '@/components/styles';
import { useSession } from '@/session/auth-gate';

/** 이유는 앞에서부터 이만큼만 온다. */
const MAX_PROBLEMS = 100;
const NAME = '앱 음성으로 읽을 문구';

type Target = { revision: Revision; channelId: string; version: number };
/** 새 버전을 기다리는 동안 화면이 통째로 다시 그려져, 연 상태는 콘텐츠 화면이 갖는다. */
export type LinesView = { open: boolean; onOpen: (open: boolean) => void; onRefresh: () => void };
type Line = NarrationPlan['lines'][number];

/** 줄마다 화면에 나올 자막과 앱 음성이 읽을 문구. 줄이 많을 수 있어 열 때만 읽는다. */
export function NarrationLines({ open, onOpen, ...props }: Target & LinesView) {
  return (
    <>
      <button type="button" className={button} aria-expanded={open} onClick={() => onOpen(!open)}>{NAME}</button>
      {open && <Plan {...props} />}
    </>
  );
}

function Plan({ revision, channelId, version, onRefresh }: Target & Pick<LinesView, 'onRefresh'>) {
  const section = useRef<HTMLElement>(null);
  const { user } = useSession();
  const { revisionId } = revision;
  const { data, error, isFetching, refetch } = useQuery({
    // 승인하거나 반려하면 콘텐츠의 버전이 바뀐다. 발음 사전은 새 창에서 고치고 돌아올 때 다시 읽는다
    queryKey: ['narration-plan', user.userId, revisionId, version],
    queryFn: ({ signal }) => getNarrationPlan(revisionId, signal),
    placeholderData: keepPreviousData,
    refetchOnWindowFocus: true,
    // 닫은 사이 승인이나 설정이 바뀌었을 수 있어, 다시 열 때 앞의 내용을 먼저 보이지 않는다
    gcTime: 0,
  });
  const gone = error?.status === 404;
  const plan = denied(error) ? undefined : data;
  return (
    <section ref={section} tabIndex={-1} aria-label={NAME} className="flex min-w-0 flex-col gap-4">
      {/* 줄이 많으면 아래에 둔 표시는 보이지 않아, 고치기 전 문구를 새 문구로 읽는다 */}
      <p role="status" className="text-sm text-muted">
        {isFetching && (plan ? '문구를 다시 읽는 중입니다' : '문구를 불러오는 중입니다')}
      </p>
      {error && (
        <ErrorNotice error={error}>
          {gone && <p>그사이 대본이 바뀌었거나 이 콘텐츠를 볼 권한이 없어졌을 수 있습니다. 새로 고침해 지금 내용을 확인하세요.</p>}
          {plan && <p>다시 읽지 못했습니다. 아래는 앞서 읽은 내용입니다.</p>}
          <button
            type="button"
            className={button}
            onClick={() => {
              // 처음부터 읽지 못했으면 다시 읽는 동안 누른 버튼이 사라진다
              section.current?.focus();
              if (gone) onRefresh();
              else void refetch();
            }}
          >
            {gone ? '콘텐츠 새로 고침' : '문구 다시 시도'}
          </button>
        </ErrorNotice>
      )}
      {!gone && (plan || error) && plan?.voiceSource !== 'SCENE_VIDEO' && (
        <Link href={`/channels/pronunciation?id=${channelId}`} target="_blank" rel="noopener" className={button}>
          발음 사전 열기 (새 창)
        </Link>
      )}
      {plan && !error && <button type="button" className={button} onClick={() => void refetch()}>문구 다시 읽기</button>}
      {plan && <Contents plan={plan} revision={revision} />}
    </section>
  );
}

function Contents({ plan, revision }: { plan: NarrationPlan; revision: Revision }) {
  const { approved, voiceSource, voiceId, problems, lines } = plan;
  const basis = approved ? '승인한 음성' : '지금 제작 설정의 음성';
  if (voiceSource === 'SCENE_VIDEO') {
    return <p>{basis}: {VOICES.SCENE_VIDEO}. 장면 영상의 목소리를 그대로 쓰므로 이 대본에는 해당하지 않습니다.</p>;
  }
  return (
    <>
      <p className="break-words">
        {basis}: {voiceName(voiceSource, voiceId)}
        {approved ? '. ' : '. 대본을 승인하기 전에 설정을 바꾸면 달라질 수 있습니다. '}
        읽는 문구는 승인한 뒤에도 가장 최근에 저장한 발음 사전으로 계산합니다.
      </p>
      {problems.length > 0 ? <Problems problems={problems} /> : revision.scenes.map(({ sceneId, seq }) => (
        <SceneLines key={sceneId} seq={seq} lines={lines.filter((line) => line.sceneId === sceneId)} />
      ))}
    </>
  );
}

function Problems({ problems }: Pick<NarrationPlan, 'problems'>) {
  return (
    <div className={alertBox}>
      <h3 className="font-semibold text-danger">앱 음성으로 만들 수 없는 이유</h3>
      <ul className="w-full min-w-0 list-disc pl-5">
        {problems.map(({ sceneSeq, lineNo, reason }, index) => (
          <li key={index}>
            {sceneSeq !== null && <strong>장면 {sceneSeq}{lineNo !== null && ` · ${lineNo}번째 줄`}: </strong>}
            {reason}
          </li>
        ))}
      </ul>
      {/* 음성 방식이나 음색이 문제면 서버는 대본을 보지 않고 그 이유 하나만 준다 */}
      {problems.length === 1 && problems[0].sceneSeq === null && <p>고친 뒤 다시 읽으면 다른 이유가 나올 수 있습니다.</p>}
      {problems.length >= MAX_PROBLEMS && <p>앞의 {MAX_PROBLEMS}개까지만 보입니다. 이유가 더 있을 수 있습니다.</p>}
    </div>
  );
}

function SceneLines({ seq, lines }: { seq: number; lines: Line[] }) {
  return (
    <div>
      <h3 className="pb-2 font-semibold">장면 {seq}에서 읽을 문구</h3>
      <ol aria-label={`장면 ${seq}의 줄`} className={rows}>
        {lines.map((line, index) => <LineItem key={line.lineNo} line={line} name={`장면 ${seq} ${index + 1}번째 줄`} />)}
      </ol>
    </div>
  );
}

function LineItem({ line, name }: { line: Line; name: string }) {
  const { displayText, narrationText, spokenText, audio } = line;
  const changed = narrationText !== spokenText;
  const texts = [
    ['자막', displayText],
    ...(changed ? [['대본에 적은 문구', narrationText]] : []),
    ['읽는 문구', spokenText],
  ];
  return (
    <li className="flex flex-col gap-2 py-4">
      {changed && <span className={badge}>발음 사전이 바꾼 줄</span>}
      <dl className="flex flex-col gap-2">
        {texts.map(([term, text]) => (
          <div key={term}>
            <dt className="text-sm text-muted">{term}</dt>
            <dd className="break-words whitespace-pre-wrap">{text}</dd>
          </div>
        ))}
      </dl>
      {audio && (
        <p className="flex flex-wrap items-center gap-x-3">
          만든 음성 {seconds(audio.durationMs)}
          <Link href={`/files/view?id=${audio.assetId}`} aria-label={`${name} 음성 파일 열기`} className={openFile}>음성 파일 열기</Link>
        </p>
      )}
    </li>
  );
}
