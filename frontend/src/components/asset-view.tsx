'use client';

import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useRef, useState } from 'react';
import { ApiError, assetContentPath, checkAssetContent, getAsset, type Asset } from '@/api/client';
import { getRevision, listContentsIn } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { getSceneVideos, linkSceneVideo, type VideoInput } from '@/api/scene-video-links';
import { currentCsrfToken, currentUserId } from '@/session/session';
import { KIND_NAMES } from '@/files/formats';
import { takesRights } from '@/files/rights';
import { useSession } from '@/session/auth-gate';
import { AssetDelete, AssetGone, type Gone } from './asset-delete';
import { sameVoice, savedVoice, usesClipVoice, voiceFields, VoiceField, type Voice } from '@/video-import/voice-check';
import { ErrorNotice } from './error-notice';
import { fileSize, localTime, Rights, StorageHint } from './file-parts';
import { RightsLink, VideoRights } from './rights-entry';
import { button, heading, input, primaryButton, section, sectionHeading } from './styles';

export const UUID = /^[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

const STATUSES: Record<Asset['status'], string> = {
  PENDING: '확정 전',
  READY: '확정됨',
  EXPIRED: '기한이 지나 가져오지 못함',
};

const SOURCES: Record<Asset['sourceMode'], string> = {
  MOCK: '시험용 공급사',
  MANUAL_IMPORT: '직접 가져옴',
  LOCAL: '로컬에서 만듦',
  OFFICIAL_API: '공급사 API',
};

export function AssetView() {
  const assetId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      <h1 className={heading}>파일</h1>
      {/* key 가 없으면 다른 파일로 옮겨도 앞 파일의 재생 실패가 남는다 */}
      {UUID.test(assetId) ? <Details key={assetId} assetId={assetId} /> : <p>파일을 찾을 수 없습니다. 주소를 확인하세요</p>}
      <Link href="/files" className={button}>
        파일 가져오기
      </Link>
    </>
  );
}

function Details({ assetId }: { assetId: string }) {
  const [ended, setEnded] = useState<{ gone: Gone; channelId: string } | null>(null);
  // 지운 뒤에는 조회를 두지 않는다. 다시 읽으면 404 가 결과를 가린다
  return ended ? <AssetGone {...ended} /> : <Loaded assetId={assetId} onGone={setEnded} />;
}

function Loaded({ assetId, onGone }: { assetId: string; onGone: (ended: { gone: Gone; channelId: string }) => void }) {
  const { user } = useSession();
  const { data: asset, error, refetch } = useQuery({
    queryKey: ['asset', user.userId, assetId],
    queryFn: ({ signal }) => getAsset(assetId, signal),
    // 탭을 옮겼다 돌아온 사이의 오류로 보던 영상이 사라지지 않게 한다
    refetchOnWindowFocus: false,
  });

  if (error) {
    return (
      <ErrorNotice error={error}>
        {error.status !== 404 && (
          <button type="button" className={button} onClick={() => void refetch()}>
            다시 시도
          </button>
        )}
      </ErrorNotice>
    );
  }
  if (!asset) return <p role="status">파일을 불러오는 중입니다</p>;

  if (asset.assetId !== assetId) return <p role="alert">파일을 찾을 수 없습니다.</p>;
  const { status, readyAt, durationMs } = asset;
  const facts: [string, string][] = [
    ['상태', STATUSES[status]],
    ['종류', KIND_NAMES[asset.kind]],
    ['형식', asset.mediaType],
    ['크기', fileSize(asset.sizeBytes)],
    ...(durationMs === null ? [] : [['길이', `${durationMs / 1000}초 (가져올 때 적은 값)`] as [string, string]]),
    ['출처', SOURCES[asset.sourceMode]],
    ['출처 메모', asset.sourceNote ?? '없음'],
    ['접수', localTime(asset.createdAt)],
    ...(readyAt === null ? [] : [['확정', localTime(readyAt)] as [string, string]]),
    ...(status === 'PENDING' ? [['확정 기한', localTime(asset.expiresAt)] as [string, string]] : []),
  ];
  return (
    <>
      {takesRights(asset) ? (
        <VideoRights asset={asset} />
      ) : (
        <p>
          <Rights status={asset.rightsStatus} />
        </p>
      )}
      {asset.kind === 'AUDIO' && asset.rightsStatus === 'CLEARED' && (
        <p className="text-sm text-muted">
          사람이 기록한 판정입니다. 이용 기한이 지났는지는 반영되지 않습니다. 음악과 효과음은 채널의 &ldquo;음악과 효과음&rdquo;에서 확인하세요.
        </p>
      )}
      {asset.kind === 'IMAGE' && asset.rightsStatus !== 'CLEARED' && (
        <p className="text-sm text-muted">
          이 이미지를 영상에 쓸 권리를 말합니다. 증빙으로 쓴 이미지라면 그 소리나 영상의 권리와는 상관없습니다.
        </p>
      )}
      {status === 'READY' ? <Preview asset={asset} /> : <p>확정한 파일만 볼 수 있습니다</p>}
      {takesRights(asset) && <RightsLink asset={asset} />}
      {/* 앱이 만든 줄 음성은 서버가 등록을 거절한다 */}
      {status === 'READY' && asset.kind === 'AUDIO' && asset.sourceMode === 'MANUAL_IMPORT' && (
        <Link href={`/sounds/new?asset=${assetId}`} className={button}>
          음악·효과음으로 등록
        </Link>
      )}
      <dl className="flex flex-col gap-3 border-y border-line py-4">
        {facts.map(([name, value]) => (
          <div key={name} className="flex gap-3">
            <dt className="w-20 shrink-0 text-muted">{name}</dt>
            <dd className="min-w-0 break-words">{value}</dd>
          </div>
        ))}
      </dl>
      {status === 'READY' && <AssetDelete asset={asset} onGone={(gone) => onGone({ gone, channelId: asset.channelId })} />}
      <Link href={`/channels/files?id=${asset.channelId}`} className={button}>
        이 채널의 파일 보관함
      </Link>
    </>
  );
}

export function Preview({ asset, linkable = true }: { asset: Asset; linkable?: boolean }) {
  const { user } = useSession();
  const [broken, setBroken] = useState(false);
  const { error, isPending, isFetching, refetch } = useQuery({
    queryKey: ['asset-content', user.userId, asset.assetId],
    queryFn: ({ signal }) => checkAssetContent(asset.assetId, signal),
    refetchOnWindowFocus: false,
  });
  const path = assetContentPath(asset.assetId);

  if (isPending || (broken && isFetching)) return <p role="status">파일을 볼 수 있는지 확인하는 중입니다</p>;

  const reopen = () => {
    setBroken(false);
    void refetch();
  };
  if (error) {
    return (
      <ErrorNotice error={error}>
        <StorageHint error={error} />
        <button type="button" className={button} onClick={reopen}>
          다시 시도
        </button>
      </ErrorNotice>
    );
  }

  const onError = () => {
    setBroken(true);
    void refetch();
  };
  return (
    <>
      {broken ? (
        <div role="alert" className="flex flex-col items-start gap-2">
          <p>파일은 받을 수 있지만 이 브라우저가 재생하지 못하는 형식입니다. 내려받아 확인하세요.</p>
          <button type="button" className={button} onClick={reopen}>
            다시 열기
          </button>
        </div>
      ) : (
        <Media asset={asset} path={path} linkable={linkable} onError={onError} />
      )}
      {/* download 가 있으면 503 이 와도 화면이 오류 본문으로 바뀌지 않는다 */}
      <a href={`${path}?download`} download className={button}>
        내려받기
      </a>
    </>
  );
}

type MediaProps = { asset: Asset; path: string; linkable: boolean; onError: () => void };

function Media({ asset, path, linkable, onError }: MediaProps) {
  switch (asset.kind) {
    case 'IMAGE':
      // next/image 는 쿠키 없이 서버에서 다시 받아 캐시에 남긴다
      // eslint-disable-next-line @next/next/no-img-element
      return <img src={path} alt="미리보기" className="w-full max-h-[70dvh] rounded-lg object-contain" onError={onError} />;
    case 'VIDEO':
      return <VideoPreview asset={asset} path={path} linkable={linkable} onError={onError} />;
    case 'AUDIO':
      return <audio src={path} aria-label="미리듣기" className="w-full" onError={onError} controls preload="metadata" />;
    case 'CAPTION':
      return <p>자막은 내려받아 확인합니다</p>;
  }
}

function VideoPreview({ asset, path, linkable, onError }: MediaProps) {
  const video = useRef<HTMLVideoElement>(null);
  const [media, setMedia] = useState<Measurements | null>(null);
  const [choosing, setChoosing] = useState(false);
  const canSeek = media !== null;

  const readMetadata = () => {
    const media = video.current;
    setMedia(media && media.readyState >= HTMLMediaElement.HAVE_METADATA && Number.isFinite(media.duration) && media.duration > 0
      ? { width: media.videoWidth, height: media.videoHeight, durationMs: Math.ceil(media.duration * 1000) } : null);
  };
  const seek = (seconds: number) => {
    const media = video.current;
    if (media && canSeek && Number.isFinite(media.duration)) {
      media.currentTime = Math.min(media.duration, Math.max(0, media.currentTime + seconds));
    }
  };

  return (
    <div className="flex flex-col gap-2">
      {/* 70dvh 면 360×740 화면에서 세로 영상의 이동 막대가 첫 화면 아래로 잘린다 */}
      <video
        ref={video}
        src={path}
        aria-label="미리보기"
        className="w-full max-h-[60dvh] rounded-lg"
        onError={onError}
        onLoadedMetadata={readMetadata}
        onDurationChange={readMetadata}
        onEmptied={() => setMedia(null)}
        controls
        playsInline
        preload="metadata"
      />
      <div role="group" aria-label="영상 재생 위치" className="flex flex-wrap gap-2">
        <button type="button" className={`${button} flex-1 sm:flex-none`} disabled={!canSeek} onClick={() => seek(-10)}>
          10초 뒤로
        </button>
        <button type="button" className={`${button} flex-1 sm:flex-none`} disabled={!canSeek} onClick={() => seek(10)}>
          10초 앞으로
        </button>
      </div>
      {linkable && asset.mediaType === 'video/mp4' && UUID.test(asset.channelId) && (
        choosing ? <SceneLinker asset={asset} media={media} close={() => setChoosing(false)} />
          : <button type="button" className={primaryButton} onClick={() => setChoosing(true)}>장면에 연결하기</button>
      )}
    </div>
  );
}

type Measurements = Pick<VideoInput, 'width' | 'height' | 'durationMs'>;
type LinkProps = { asset: Asset; media: Measurements | null; close: () => void };

function SceneLinker({ asset, media, close }: LinkProps) {
  const { user } = useSession();
  const [contentId, setContentId] = useState('');
  const [unavailable, setUnavailable] = useState(false);
  const [saving, setSaving] = useState(false);
  const contents = useInfiniteQuery({
    queryKey: ['library-targets', user.userId, asset.channelId],
    queryFn: ({ pageParam, signal }) => listContentsIn(asset.channelId, { state: null, cursor: pageParam }, signal),
    initialPageParam: null as string | null,
    getNextPageParam: page => page.nextCursor,
    refetchOnWindowFocus: false, refetchOnReconnect: false, gcTime: 0,
  });
  const choices = contents.error ? [] : contents.data?.pages.flatMap(page => page.items).filter(item =>
    item.channelId === asset.channelId && UUID.test(item.contentId) && !item.archivedAt &&
    item.currentRevision && UUID.test(item.currentRevision.revisionId)) ?? [];
  const chosen = choices.find(item => item.contentId === contentId);
  function reloadTargets() {
    setContentId('');
    setUnavailable(true);
    void contents.refetch();
  }

  return <section className={section} aria-label="영상 연결">
    <h2 className={sectionHeading}>장면에 연결하기</h2>
    <p>이 파일과 같은 채널에서 대본을 저장한 콘텐츠를 선택하세요.</p>
    {unavailable && <p role="alert">파일이나 대본을 찾을 수 없습니다. 최신 목록에서 다시 선택하세요.</p>}
    {contents.error && <ErrorNotice error={contents.error}>
      <button type="button" className={button} onClick={() => void contents.refetch()}>목록 다시 불러오기</button>
    </ErrorNotice>}
    <label className="grid min-w-0 gap-1">콘텐츠
      <select className={input} value={contentId} disabled={saving || contents.isFetching || !choices.length}
        onChange={e => { setUnavailable(false); setContentId(e.target.value); }}>
        <option value="">콘텐츠 선택</option>
        {choices.map(item => <option key={item.contentId} value={item.contentId}>
          {item.currentRevision?.title} · 대본 버전 {item.currentRevision?.revisionNo}
        </option>)}
      </select>
    </label>
    {contents.isFetching && <p role="status">콘텐츠를 불러오는 중입니다.</p>}
    {contents.hasNextPage && <button type="button" className={button} disabled={saving || contents.isFetching}
      onClick={() => void contents.fetchNextPage()}>콘텐츠 더 보기</button>}
    {contents.isSuccess && !choices.length && !contents.hasNextPage && <p>연결할 대본이 없습니다.</p>}
    {chosen?.currentRevision && <SceneChoice key={chosen.currentRevision.revisionId} asset={asset} media={media}
      contentId={chosen.contentId} revision={chosen.currentRevision} setSaving={setSaving} reloadTargets={reloadTargets} />}
    <button type="button" className={button} disabled={saving} onClick={close}>연결 닫기</button>
  </section>;
}

type SceneProps = Pick<LinkProps, 'asset' | 'media'> & {
  contentId: string;
  revision: NonNullable<Content['currentRevision']>;
  reloadTargets: () => void;
  setSaving: (busy: boolean) => void;
};

function SceneChoice({ asset, media, contentId, revision, setSaving, reloadTargets }: SceneProps) {
  const { user: { userId } } = useSession();
  const client = useQueryClient();
  const [sceneId, setSceneId] = useState('');
  const [tool, setTool] = useState<VideoInput['tool'] | ''>('');
  const [watermark, setWatermark] = useState('');
  const [voice, setVoice] = useState<Voice | ''>('');
  const [review, setReview] = useState<string | null>(null);
  const [message, setMessage] = useState('');
  const { revisionId, revisionNo } = revision;
  const script = useQuery({
    queryKey: ['content-revision', userId, contentId, revisionNo],
    queryFn: ({ signal }) => getRevision(contentId, revisionNo, signal),
    refetchOnWindowFocus: false,
  });
  const queryKey = ['scene-video-links', userId, contentId, revisionId];
  const links = useQuery({
    queryKey, queryFn: ({ signal }) => getSceneVideos(revisionId, signal),
    refetchOnWindowFocus: false, refetchOnReconnect: false, retry: false, gcTime: 0,
  });
  const status = links.data;
  const voiced = usesClipVoice(status);
  const scenes = script.data?.contentId === contentId && script.data.revisionId === revisionId ? script.data.scenes : [];
  const scene = scenes.find(item => item.sceneId === sceneId);
  const row = status?.scenes.find(item => item.sceneId === sceneId);
  const current = row?.video;
  const same = current?.assetId === asset.assetId;
  const reviewed = !!current && !!status && review === status.etag;

  const save = useMutation({
    mutationFn: async (body: VideoInput) => {
      const csrf = currentCsrfToken(client);
      if (!csrf || currentUserId(client) !== userId) throw new ApiError(401, null);
      if (!status || !scene || (current && !reviewed)) throw new ApiError(409, null);
      const next = await linkSceneVideo(status, sceneId, body, csrf, new AbortController().signal);
      const updated = next.scenes.find(item => item.sceneId === sceneId);
      if (!updated?.ready || updated.video?.assetId !== asset.assetId ||
          updated.video.tool !== body.tool || updated.video.visibleWatermark !== body.visibleWatermark ||
          updated.video.durationMs !== body.durationMs || updated.video.width !== body.width ||
          updated.video.height !== body.height || !sameVoice(updated.video, body)) throw new ApiError(200, null);
      return next;
    },
    onSuccess: next => {
      if (currentUserId(client) !== userId) return;
      client.setQueryData(queryKey, next);
      setMessage(`장면 ${scene?.seq}에 연결했습니다.`);
      for (const key of [['content', userId, contentId], ['contents', userId, asset.channelId], ['scene-video-guide', userId, contentId]]) {
        void client.invalidateQueries({ queryKey: key });
      }
    },
    onError: async error => {
      if (currentUserId(client) !== userId) return;
      if (error.status === 404) {
        reloadTargets();
        return;
      }
      if (error.code === 'VERSION_CONFLICT' || error.outcomeUnknown) {
        setMessage(error.code === 'VERSION_CONFLICT' ? '다른 곳에서 연결 상태가 변경되었습니다. 최신 상태를 확인하세요.'
          : '결과를 확인하지 못했습니다. 다시 연결하기 전에 최신 상태를 확인하세요.');
        await links.refetch();
      }
    },
    onSettled: () => { setReview(null); setSaving(false); },
  });

  function resetReview() {
    setReview(null);
    setMessage('');
    save.reset();
  }
  function submit() {
    if (!media || !tool || !watermark || (voiced && !voice) || save.isPending) return;
    setSaving(true);
    setMessage('');
    save.mutate({ ...media, assetId: asset.assetId, tool, visibleWatermark: watermark === 'yes',
      ...(voiced && voice && voiceFields(voice)) });
  }

  const error = script.error ?? links.error;
  if (error) return <ErrorNotice error={error}>
    <button type="button" className={button} onClick={() => {
      resetReview();
      if (error.status === 404) return reloadTargets();
      void script.refetch();
      void links.refetch();
    }}>장면 다시 불러오기</button>
  </ErrorNotice>;
  if (!script.data || !status) return <p role="status">장면을 불러오는 중입니다.</p>;
  if (!scenes.length || scenes.length !== status.scenes.length || scenes.some(item => {
    const state = status.scenes.find(entry => entry.sceneId === item.sceneId);
    return !state || state.seq !== item.seq || state.durationMs !== item.durationMs ||
      (state.ready === true ? !state.video || !UUID.test(state.video.assetId) : state.ready !== false || state.video !== null);
  })) return <p role="alert">대본과 연결 상태가 일치하지 않습니다. 콘텐츠를 다시 선택하세요.</p>;

  const problem = !media || !media.width || !media.height ? '영상 크기와 길이를 확인할 수 없습니다.'
    : media.durationMs > 2147483647 ? '영상 길이가 허용 범위를 넘습니다.'
    : media.width * 16 !== media.height * 9 ? '세로 9:16 영상만 연결할 수 있습니다.'
    : scene && (!asset.durationMs || Math.min(asset.durationMs, media.durationMs) < scene.durationMs)
      ? '영상이 장면보다 짧습니다. 더 긴 영상을 선택하세요.' : null;
  const busy = save.isPending || links.isFetching || script.isFetching;
  const disabled = busy || !tool || !watermark || (voiced && !voice) || !!problem;
  return <>
    <fieldset className="grid min-w-0 gap-3" disabled={busy || reviewed}>
      <label className="grid min-w-0 gap-1">장면
        <select className={input} value={sceneId} onChange={e => { resetReview(); setVoice(''); setSceneId(e.target.value); }}>
          <option value="">장면 선택</option>
          {scenes.map(item => <option key={item.sceneId} value={item.sceneId}>
            장면 {item.seq} · {item.durationMs / 1000}초 · {item.caption}
          </option>)}
        </select>
      </label>
      {scene && <p className="whitespace-pre-wrap break-words">장면 {scene.seq} · {scene.caption}</p>}
      {current && <figure className="grid min-w-0 gap-2">
        <figcaption>현재 연결 영상 · {current.tool === 'MUSE' ? 'Muse' : 'Google Flow'} · {current.durationMs / 1000}초
          {' · '}워터마크 {current.visibleWatermark ? '있음' : '없음'}{voiced && ` · ${savedVoice(current)}`}</figcaption>
        {!same && <video key={current.assetId} src={assetContentPath(current.assetId)} aria-label="현재 연결 영상"
          className="max-h-64 w-full rounded-lg bg-black object-contain" controls playsInline muted={!voiced} preload="metadata" />}
      </figure>}
      {scene && !current && <p>아직 연결된 영상이 없습니다.</p>}
      {scene && !same && <>
        <label className="grid min-w-0 gap-1">제작 도구
          <select className={input} value={tool} onChange={e => { resetReview(); setTool(e.target.value as typeof tool); }}>
            <option value="">도구 선택</option><option value="MUSE">Muse</option><option value="GOOGLE_FLOW">Google Flow</option>
          </select>
        </label>
        <label className="grid min-w-0 gap-1">보이는 워터마크
          <select className={input} value={watermark} onChange={e => { resetReview(); setWatermark(e.target.value); }}>
            <option value="">여부 선택</option><option value="yes">있음</option><option value="no">없음</option>
          </select>
        </label>
        {voiced && <VoiceField narration={scene.narration} value={voice} onChange={value => { resetReview(); setVoice(value); }} />}
      </>}
    </fieldset>
    {message && <p role="status">{message}</p>}
    {save.error && !message && <ErrorNotice error={save.error} />}
    {same && !message && <p>이 영상이 이미 연결되어 있습니다.</p>}
    {same && voiced && !current.voiceChecked && <Link href={`/scene-videos?id=${contentId}`} className={button}>장면 영상 만들기에서 장면 {scene?.seq} 목소리 확인하기</Link>}
    {scene && !same && <>
      {problem && <p role="alert">{problem}</p>}
      <p>연결하면 대본 승인은 유지되지만 기존 합성 결과와 최종 영상 승인은 무효가 됩니다. 다시 합성하고 최종 검수와 승인을 받아야 합니다.</p>
      {reviewed ? <div className="grid gap-2 rounded-lg bg-surface p-4">
        <p>장면 {scene.seq}의 현재 영상을 위의 보관함 영상으로 교체할까요? 기존 파일은 보관함에 남습니다.</p>
        <button type="button" className={button} disabled={save.isPending} onClick={() => setReview(null)}>교체 취소</button>
        <button type="button" className={primaryButton} disabled={disabled} onClick={submit}>교체 확정</button>
      </div> : current ?
        <button type="button" className={primaryButton} disabled={disabled} onClick={() => setReview(status.etag)}>교체 검토</button>
        : <button type="button" className={primaryButton} disabled={disabled} onClick={submit}>이 장면에 연결</button>}
    </>}
  </>;
}
