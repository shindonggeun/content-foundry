'use client';

import { sha256 } from '@noble/hashes/sha2.js';
import { bytesToHex } from '@noble/hashes/utils.js';
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useCallback, useEffect, useMemo, useState } from 'react';
import { getSceneVideos } from '@/api/scene-video-links';
import type { VideoToolInfo } from '@/api/video-tools';
import { UUID } from '@/components/asset-view';
import { badge, button, heading, rows, section, sectionHeading } from '@/components/styles';
import { readDraft, useDraft, writeDraft } from '@/conversations/drafts';
import { handoffKey, outlineForRevision, readHandoffs } from '@/prompts/outline-handoff';
import { useSession } from '@/session/auth-gate';
import { usesClipVoice } from '@/video-import/voice-check';
import { ClipPlanPanel } from './clip-plan-panel';
import { DescribeScenes } from './describe-scenes';
import { applyTool, linksKey, loadGuide, sceneProgress, sceneState, type GuideData, type GuideScene } from './guide-data';
import { ImportedOutline, linkedGuidance } from './imported-outline';
import { seconds, videoError } from './manual-tools';
import { RenderLimitNotice } from './render-limit';
import { CopyButton, LinkedVideo, ScenePrompt, ToolPicker, VoiceReview } from './scene-panel';
import { SceneVideoChangeResult, useSceneVideoChange } from './scene-remake';
import { changeVoiceLength, readVoiceLengths, voiceKey, VoiceSummary, voiceTotals } from './voice-length';

export function SceneVideoGuide() {
  const contentId = useSearchParams()?.get('id') ?? '';
  const { user } = useSession();
  const valid = UUID.test(contentId);
  return <>
    <h1 className={heading}>장면 영상 만들기</h1>
    {valid
      ? <Guide key={`${user.userId}:${contentId}`} contentId={contentId} userId={user.userId} />
      : <p role="alert">콘텐츠를 찾을 수 없습니다. 대본 짜기에서 저장한 콘텐츠를 고르세요.</p>}
    <Link href="/scripts" className={button}>대본 짜기로 돌아가기</Link>
  </>;
}

const guideKey = (userId: string, contentId: string) => ['scene-video-guide', userId, contentId] as const;

/** 저장한 뒤 화면이 새 대본으로 바뀌며 잃은 포커스를 결과 안내로 옮긴다. */
const focusOnMount = (element: HTMLElement | null) => element?.focus();

function Guide({ contentId, userId }: { contentId: string; userId: string }) {
  const client = useQueryClient();
  const { data, error, isPending, isFetching, refetch } = useQuery({
    queryKey: guideKey(userId, contentId),
    queryFn: ({ signal }) => loadGuide(contentId, signal),
    refetchOnWindowFocus: false,
  });

  const [described, setDescribed] = useState<{ revisionId: string; count: number }>();
  const revisionId = data?.revision.revisionId;
  const refreshGuide = useCallback(() => {
    void refetch({ cancelRefetch: false });
    if (revisionId) void client.refetchQueries({
      queryKey: linksKey(userId, contentId, revisionId), exact: true,
    }, { cancelRefetch: false });
  }, [client, userId, contentId, revisionId, refetch]);

  useEffect(() => {
    function refresh() {
      if (document.visibilityState === 'visible') refreshGuide();
    }
    document.addEventListener('visibilitychange', refresh);
    window.addEventListener('focus', refresh);
    window.addEventListener('pageshow', refresh);
    return () => {
      document.removeEventListener('visibilitychange', refresh);
      window.removeEventListener('focus', refresh);
      window.removeEventListener('pageshow', refresh);
    };
  }, [refreshGuide]);

  return <>
    {error && <p role="alert">{videoError(error)}</p>}
    {isPending && <p role="status">현재 대본과 영상 도구를 불러오는 중입니다.</p>}
    {data === null && !error && <p>저장한 대본이 없습니다. 대본을 먼저 저장하세요.</p>}
    {described && described.revisionId === revisionId && <p key={revisionId} role="status" tabIndex={-1} ref={focusOnMount}>
      장면 {described.count}개의 설명을 새 대본 버전으로 저장했습니다. 장면을 골라 프롬프트를 복사하세요.</p>}
    {data && !error && <Workspace key={data.revision.revisionId} guide={data} userId={userId} refreshing={isFetching}
      refresh={refreshGuide} onDescribed={async saved => {
        setDescribed(saved);
        await refetch();
      }} />}
    {error && <button className={button} type="button" disabled={isFetching} onClick={refreshGuide}>다시 불러오기</button>}
  </>;
}

type WorkspaceProps = {
  guide: GuideData;
  userId: string;
  refreshing: boolean;
  refresh: () => void;
  onDescribed: (saved?: { revisionId: string; count: number }) => Promise<unknown>;
};

function Workspace({ guide, userId, refreshing, refresh, onDescribed }: WorkspaceProps) {
  const { revision, tools, scenes } = guide;
  const client = useQueryClient();
  const links = useQuery({
    queryKey: linksKey(userId, revision.contentId, revision.revisionId),
    queryFn: ({ signal }) => getSceneVideos(revision.revisionId, signal),
    enabled: false,
    select: status => {
      const found = sceneProgress(revision, status);
      return found && { ...found, status };
    },
  });
  const progress = links.error ? null : links.data;
  const voiced = usesClipVoice(progress?.status);
  const unheard = voiced && progress ? progress.status.scenes.filter(row => row.video && !row.video.voiceChecked).length : 0;
  const remakes = scenes.filter(({ scene }) => sceneState(progress?.byId.get(scene.sceneId)) === '다시 만들기');
  const [unplayable, setUnplayable] = useState('');
  const search = useSearchParams();
  const scope = bytesToHex(sha256(new TextEncoder().encode(`${userId}:${revision.contentId}:${revision.revisionId}`))).slice(0, 24);
  const current = scenes.find(({ scene }) => search?.get('scene') === `${scope}.${scene.seq}`) ?? scenes[0];
  const handoff = useDraft(userId, handoffKey(revision.contentId)).text;
  const outline = useMemo(() => outlineForRevision(readHandoffs(handoff), revision), [handoff, revision]);
  const voiceDraft = voiceKey(revision.contentId);
  const voices = readVoiceLengths(useDraft(userId, voiceDraft).text, revision.revisionId);
  const queryKey = guideKey(userId, revision.contentId);
  const apply = useMutation({
    mutationFn: ({ tool, targets }: { tool: VideoToolInfo; targets: GuideScene[] }) =>
      applyTool(client, userId, revision.revisionId, tool, targets),
    onSuccess: async results => {
      await client.cancelQueries({ queryKey, exact: true });
      client.setQueryData<GuideData | null>(queryKey, latest => {
        if (!latest || latest.revision.revisionId !== revision.revisionId) return latest;
        const updated = new Map(results.filter(result => 'video' in result).map(result => [result.scene.sceneId, result.video]));
        return {
          ...latest,
          scenes: latest.scenes.map(item => {
            const video = updated.get(item.scene.sceneId);
            return video ? { scene: item.scene, video, error: null } : item;
          }),
        };
      });
      // 충돌하거나 응답을 잃은 경우에도 쓰기를 다시 보내지 않고 서버에서 현재 상태를 읽는다.
      await client.invalidateQueries({ queryKey, exact: true });
    },
  });

  const change = useSceneVideoChange({
    userId, revision,
    reread: async () => {
      const { data, error } = await links.refetch();
      return error ? null : data ?? null;
    },
    reloadGuide: () => void client.invalidateQueries({ queryKey, exact: true }),
  });

  const [describing, setDescribing] = useState(false);
  if (!current) return <p>이 대본에 장면이 없습니다.</p>;
  const busy = refreshing || apply.isPending || change.isPending || describing;
  const issues = apply.data?.filter(result => 'message' in result) ?? [];
  const applied = (apply.data?.length ?? 0) - issues.length;
  const { scene, video } = current;
  const from = outline?.scenes[scenes.indexOf(current)];
  const linked = progress?.byId.get(scene.sceneId)?.video;

  // 목소리를 넣을 장면은 저장한 설명이 있어야 서버가 프롬프트를 만든다. 앱 음성은 제작안으로 초안을 바로 채운다.
  const speaks = scenes.some(item => item.video?.prompt.audio);
  const plannedMs = scenes.reduce((sum, item) => sum + item.scene.durationMs, 0);
  const totals = voiceTotals(scenes.map(item => item.scene), voices);

  function remakeScene() {
    if (progress && window.confirm(
      `장면 ${scene.seq}의 영상을 다시 만들까요? 영상 연결이 풀리고 파일은 채널에 남습니다. 기존 렌더와 최종 영상 승인은 무효가 됩니다.`,
    )) change.mutate({ scene, status: progress.status });
  }

  function selectScene(seq: number) {
    setUnplayable('');
    const params = new URLSearchParams(window.location.search);
    params.set('scene', `${scope}.${seq}`);
    window.history.replaceState(null, '', `?${params}`);
  }

  return <>
    <div className="flex flex-wrap items-center justify-between gap-3">
      <p className="min-w-0 break-words">{revision.title} · 대본 버전 {revision.revisionNo}</p>
      <button type="button" className={button} disabled={busy || links.isFetching} onClick={refresh}>최신 상태 불러오기</button>
    </div>
    <p className="text-sm text-muted">클립은 장면 번호와 순서가 보이도록 이름을 붙여 기기에 보관하세요.</p>
    <nav aria-label="장면 목록" className="flex flex-wrap gap-2">
      <p className="basis-full text-sm text-muted">장면 {scenes.length}개 · 전체 계획 {seconds(plannedMs)}</p>
      <VoiceSummary {...totals} all={scenes.length} />
      <RenderLimitNotice plannedMs={plannedMs} voiceMs={totals.count === scenes.length ? totals.voiceMs : 0} />
      <p role="status" className="basis-full font-medium">
        {progress ? <>남은 장면 <strong>{progress.remaining}개</strong></>
          : links.isPending ? '영상 연결 확인 중…' : '연결 상태를 확인할 수 없습니다. 최신 상태를 불러오세요.'}
      </p>
      {remakes.length > 0 && <p className="basis-full">
        이 가운데 다시 만들 장면 <strong>{remakes.length}개</strong>(장면 {remakes.map(({ scene }) => scene.seq).join(', ')}) ·
        {' '}영상 연결을 푼 뒤 새 영상을 연결하지 않았습니다.
      </p>}
      {unheard > 0 && <p className="basis-full">목소리를 확인할 장면 <strong>{unheard}개</strong></p>}
      {scenes.map(({ scene: item, video: snapshot }) => (
        <button key={item.sceneId} type="button"
          className={`${button} flex-col py-1 aria-[current=step]:bg-ink aria-[current=step]:text-page`}
          aria-describedby={`tool-${item.seq} progress-${item.seq}`} aria-label={`장면 ${item.seq}`}
          aria-current={item.sceneId === scene.sceneId ? 'step' : undefined}
          onClick={() => selectScene(item.seq)}>
          장면 {item.seq}
          <span className="text-xs" id={`tool-${item.seq}`}>
            {tools.find(tool => tool.tool === snapshot?.prompt.selection.tool)?.name ?? '조회 실패'}
          </span>
          <span className="text-sm font-semibold" id={`progress-${item.seq}`}>
            {progress ? sceneState(progress.byId.get(item.sceneId))
              : links.isPending ? '확인 중' : '확인 불가'}
            {voiced && progress?.byId.get(item.sceneId)?.video?.voiceChecked === false && <span className="block text-xs">목소리 확인 전</span>}
          </span>
        </button>
      ))}
    </nav>
    <section className={section} aria-labelledby="all-scene-tools">
      <h2 className={sectionHeading} id="all-scene-tools">전체 장면 도구 바꾸기</h2>
      <ToolPicker tools={tools} targets={scenes} all busy={busy}
        onApply={tool => apply.mutate({ tool, targets: scenes })} />
    </section>
    {apply.isPending && <p role="status">영상 도구 선택을 저장하는 중입니다.</p>}
    {apply.data && !apply.isPending && <>
      {applied > 0 && <p role="status">{applied}개 장면의 도구를 적용했습니다.</p>}
      {issues.length > 0 && (
        <div role="alert" className="rounded-lg bg-danger-soft p-4">
          <p className="font-semibold">확인이 필요한 장면 {issues.length}개</p>
          <ul className="mt-2 list-disc pl-5">
            {issues.map(({ scene, message }) => <li key={scene.sceneId}>장면 {scene.seq} · {message}</li>)}
          </ul>
        </div>
      )}
    </>}
    {outline && speaks && <DescribeScenes userId={userId} guide={guide} outline={outline}
      links={progress ? { count: scenes.length - progress.remaining, etag: progress.status.etag } : undefined}
      disabled={busy || links.isFetching} onSaving={setDescribing} onChanged={onDescribed} />}
    <section className={section} aria-labelledby="scene-details">
      <h2 className={sectionHeading} id="scene-details" tabIndex={-1}>장면 {scene.seq} <span className="font-normal text-muted">· {seconds(scene.durationMs)}</span></h2>
      <SceneVideoChangeResult result={change.isPending ? undefined : change.data} sceneId={scene.sceneId} headingId="scene-details"
        video={linked} voiced={voiced} />
      <div className={linked ? 'grid items-start gap-4 sm:grid-cols-[minmax(0,2fr)_minmax(0,3fr)]' : ''}>
        {linked && <LinkedVideo key={scene.sceneId + linked.assetId} seq={scene.seq} video={linked} voiced={voiced}
          failed={unplayable === linked.assetId} onFailed={failed => setUnplayable(failed ? linked.assetId : '')}
          disabled={busy || links.isFetching} remaking={change.isPending && !change.variables.listened} onRemake={remakeScene} />}
        <dl className={linked ? 'grid min-w-0 gap-4' : 'grid gap-4 sm:grid-cols-2'}>
          <div className="min-w-0"><dt className="font-semibold">자막</dt><dd className="whitespace-pre-wrap break-words">{scene.caption}</dd></div>
          <div className="min-w-0"><dt className="font-semibold">내레이션</dt><dd className="whitespace-pre-wrap break-words">{scene.narration}</dd></div>
        </dl>
      </div>
      {/* 다른 영상으로 바뀌거나 저장된 확인이 달라지면 고른 값을 버린다. */}
      {linked && progress && voiced && <VoiceReview key={[scene.sceneId, linked.assetId, linked.hasAudio, linked.voiceChecked].join()}
        narration={scene.narration} video={linked} unplayable={unplayable === linked.assetId} disabled={busy || links.isFetching}
        saving={change.isPending && !!change.variables.listened}
        onSave={voice => change.mutate({ scene, status: progress.status, listened: { video: linked, voice } })} />}
      <CopyButton key={scene.sceneId} label="저장한 내레이션 복사" value={scene.narration} disabled={busy} />
      <ClipPlanPanel key={`plan:${scene.sceneId}:${video?.etag}`} scene={scene} tools={tools}
        selected={tools.find(tool => tool.tool === video?.prompt.selection.tool)}
        contentId={revision.contentId} voiceMs={voices[scene.sceneId] ?? 0}
        onVoice={ms => writeDraft(userId, voiceDraft,
          changeVoiceLength(readDraft(userId, voiceDraft).text, revision.revisionId, scene.sceneId, ms))} />
      {outline && from && <ImportedOutline key={`outline:${scene.sceneId}`} linked={outline} from={from} scene={scene} />}
      {current.error && <p role="alert">{videoError(current.error)}</p>}
      {video && <ToolPicker key={`picker:${scene.sceneId}:${video.etag}`} tools={tools} targets={[current]} busy={busy}
        onApply={tool => apply.mutate({ tool, targets: [current] })}>
        {/* 음성 방식이 바뀌면 ETag 가 같아도 문구가 달라진다. 이전 문구를 남기지 않는다. */}
        {hasUnappliedChoice => <ScenePrompt key={`prompt:${scene.sceneId}:${video.etag}:${video.prompt.audio}:${video.prompt.problem}`}
          contentId={revision.contentId} scene={scene} prompt={video.prompt}
          imported={outline && from && linkedGuidance(outline.guidance, from, scene.durationMs).prompts}
          tools={tools} busy={busy} hasUnappliedChoice={hasUnappliedChoice} />}
      </ToolPicker>}
    </section>
    {!!outline?.titles.length && <section className={section} aria-labelledby="title-candidates">
      <h2 className={sectionHeading} id="title-candidates">게시 준비 · 제목 후보</h2>
      <p className="text-sm text-muted">게시할 제목은 게시 단계에서 다시 정하세요. 복사해도 대본과 게시 정보는 바뀌지 않습니다.</p>
      <ul className={rows}>{outline.titles.map(title => (
        <li key={title} className="flex min-w-0 flex-col items-start gap-2 py-3 [overflow-wrap:anywhere]">
          <span className="min-w-0">{title}</span>
          {title === revision.title.normalize() && <span className={badge}>대본 제목</span>}
          <CopyButton value={title} label="제목 복사" name={`제목 복사 · ${title}`} disabled={false} />
        </li>
      ))}</ul>
    </section>}
  </>;
}
