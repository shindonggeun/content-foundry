'use client';

import { useEffect, useEffectEvent, useId, useRef, useState } from 'react';
import type { Scene } from '@/api/contents';
import { fileSize } from '@/components/file-parts';
import { button, input, primaryButton, section, sectionHeading } from '@/components/styles';
import { FolderPicker } from './folder-picker';
import { rejectedFile } from './folder-watch';
import { suggestSceneMatches } from './matches';
import { isEmpty, mediaProblem, useLinks, voiceFor, type Candidate, type Media, type Upload } from './use-links';
import { savedVoice, usesClipVoice, VoiceField } from './voice-check';

type MatchScene = Pick<Scene, 'sceneId' | 'seq' | 'caption' | 'narration' | 'durationMs'>;

type Props = {
  revisionNo: number;
  scenes: readonly MatchScene[];
  refreshFailed: boolean;
  userId: string;
  contentId: string;
  revisionId: string;
};

const VIDEO_ACCEPT = '.mp4,video/mp4';
const fileInput = `${input} min-w-0 py-2 file:mr-3 file:underline file:underline-offset-4`;

function fileIdentity(file: File): string {
  return JSON.stringify([file.name, file.size, file.lastModified]);
}

function selectedFiles(field: HTMLInputElement) {
  const files = Array.from(field.files ?? []);
  field.value = '';
  return files;
}

export function VideoFileSelection({ revisionNo, scenes, refreshFailed, userId, contentId, revisionId }: Props) {
  const scope = useId();
  const picker = useRef<HTMLInputElement>(null);
  const nextId = useRef(0);
  const focusCandidate = useRef<number | null>(null);
  const [candidates, setCandidates] = useState<Candidate[]>([]);
  const [issues, setIssues] = useState<string[]>([]);
  const { query, busy, confirm, errors, notice, upload, cancelUpload, uploaded, paused } =
    useLinks(userId, contentId, revisionId);
  const status = query.data;
  const voiced = usesClipVoice(status);
  const available = scenes.filter(scene => status && !query.error && isEmpty(status, scene));
  const matches = suggestSceneMatches(candidates, available);
  const pairs = matches.flatMap(({ file, scene }) => scene ? [{ file, scene }] : []);
  const matched = pairs.length;
  const retries = pairs.filter(({ file }) => errors[file.id]);
  const blocked = busy || refreshFailed || query.isFetching || !!query.error;
  const uploading = Object.values(uploaded).some(item => item?.state === 'sending');
  const next = blocked || uploading || paused ? undefined : pairs.find(({ file, scene }) =>
    file.auto && !uploaded[file.id] && !mediaProblem(file.media, scene))?.file;
  const nextUploadId = next?.id;
  const ready = ({ file, scene }: typeof pairs[number]) =>
    !!file.tool && file.watermark !== undefined && (!voiced || !!voiceFor(file, scene)) && !mediaProblem(file.media, scene);

  const uploadNext = useEffectEvent(() => { if (next) void upload(next); });
  useEffect(() => {
    if (nextUploadId !== undefined) uploadNext();
  }, [nextUploadId]);

  function waitReason({ media, checked }: Candidate, scene: MatchScene | null) {
    if (refreshFailed) return '최신 대본을 확인한 뒤 자동으로 올립니다.';
    if (!status || query.error) return '장면 연결 상태를 확인한 뒤 자동으로 올립니다.';
    if (!scene) return '비어 있는 장면이 없어 자동으로 올리지 않았습니다.';
    if (!media) return checked || !canPreview() ? '영상 크기와 길이를 확인할 수 없어 자동으로 올리지 않았습니다.'
      : '영상 크기와 길이가 확인되면 자동으로 올립니다.';
    if (mediaProblem(media, scene)) return '장면 조건에 맞지 않아 자동으로 올리지 않았습니다.';
    if (paused) return '자동 업로드를 멈췄습니다. 로그인과 채널 편집 권한을 확인한 뒤 다시 올리세요.';
    return '자동 업로드 대기 중…';
  }

  function update(id: number, patch: Partial<Candidate>) {
    setCandidates(items => items.map(item => item.id === id ? { ...item, ...patch } : item));
  }

  function connect(targets: typeof pairs) {
    void confirm(targets, completed => setCandidates(items => items.filter(item => item.id !== completed.id)));
  }

  function pick(files: File[], replaceId?: number, auto?: boolean) {
    if (!files.length) return;
    const identities = new Set(candidates.filter(candidate => candidate.id !== replaceId).map(candidate => candidate.identity));
    const accepted: Candidate[] = [];
    const errors: string[] = [];
    for (const file of files) {
      const identity = fileIdentity(file);
      const problem = rejectedFile(file);
      if (problem) errors.push(`${file.name} · ${problem}`);
      else if (identities.has(identity)) errors.push(`${file.name} · 같은 이름, 크기, 수정 시각의 파일이 이미 목록에 있습니다.`);
      else {
        identities.add(identity);
        accepted.push({ id: ++nextId.current, file, identity, auto });
      }
    }
    setIssues(errors);
    if (!accepted.length) return;
    const replacement = accepted[0];
    if (replaceId !== undefined) {
      focusCandidate.current = replacement.id;
      cancelUpload(replaceId);
    }
    setCandidates(items => replaceId === undefined ? [...items, ...accepted]
      : items.map(item => item.id === replaceId ? replacement : item));
  }

  function move(index: number, step: -1 | 1) {
    setCandidates(items => {
      const nextIndex = index + step;
      if (nextIndex < 0 || nextIndex >= items.length) return items;
      const order = [...items];
      [order[index], order[nextIndex]] = [order[nextIndex], order[index]];
      return order;
    });
  }

  function remove(id: number, index: number) {
    cancelUpload(id);
    const neighbor = candidates[index + 1] ?? candidates[index - 1];
    focusCandidate.current = neighbor?.id ?? null;
    setCandidates(items => items.filter(item => item.id !== id));
    setIssues([]);
    if (!neighbor) picker.current?.focus();
  }

  function stopWatching() {
    cancelUpload();
    setCandidates(items => items.map(item => ({ ...item, auto: false })));
  }

  return <section className={section} aria-labelledby={`${scope}-heading`}>
    <h2 id={`${scope}-heading`} className={sectionHeading}>영상 파일 고르기</h2>
    <p>대본 버전 {revisionNo}에서 영상이 비어 있는 장면만 제안합니다. 파일과 순서를 확인한 뒤 연결하세요.</p>
    {query.isPending && <p role="status">연결 상태 확인 중…</p>}
    {query.error && <p role="status">장면 연결 상태를 확인하지 못했습니다.</p>}
    {status && !query.error && <div aria-live="polite">
      <p>남은 장면 {status.remainingScenes}개</p>
      {status.scenes.map(row => row.ready && row.video && <p key={row.sceneId}>
        <strong>장면 {row.seq} 연결 완료</strong> · {row.video.tool === 'MUSE' ? 'Muse' : 'Google Flow'}
        {' · '}워터마크 {row.video.visibleWatermark ? '있음' : '없음'}{voiced && ` · ${savedVoice(row.video)}`}
      </p>)}
    </div>}
    <button className={button} type="button" disabled={busy || query.isFetching}
      onClick={() => void query.refetch()}>연결 상태 새로고침</button>
    {notice && <p role="status">{notice}</p>}
    <FolderPicker onFiles={files => pick(files, undefined, true)} onStop={stopWatching}
      pending={candidates.some(item => item.auto && uploaded[item.id]?.state !== 'done')} />
    <fieldset disabled={busy} className="flex min-w-0 flex-col gap-4">
      {refreshFailed && <p role="status" className="text-sm text-muted">최신 대본을 다시 확인하지 못했습니다. 마지막으로 읽은 버전의 제안입니다.</p>}
      <div className="flex min-w-0 flex-col gap-2">
        <label htmlFor={`${scope}-files`} className="font-medium">영상 파일 선택</label>
        <input id={`${scope}-files`} ref={picker} className={fileInput} type="file" accept={VIDEO_ACCEPT} multiple
          aria-describedby={`${scope}-hint`} onChange={event => pick(selectedFiles(event.currentTarget))} />
        <p className="text-sm text-muted" id={`${scope}-hint`}>MP4 파일을 한 번에 여러 개 고를 수 있습니다. 파일당 최대 512MiB입니다.
          아이폰 사진 앱에서 고른 영상이 MOV로 바뀌면 원본 MP4를 파일 앱에 저장한 뒤 파일 앱에서 고르세요.</p>
      </div>
      {issues.length > 0 && <ul role="alert" className="list-disc pl-5 text-danger wrap-anywhere">
        {issues.map((issue, index) => <li key={index}>{issue}</li>)}
      </ul>}
      {matches.length > 0 && <>
        <p role="status">파일 {matches.length}개 · 임시 배치 제안 {matched}개
          {matches.length > matched && ` · 남은 파일 ${matches.length - matched}개`}</p>
        <ol aria-label="영상 파일과 장면 제안" className="grid min-w-0 gap-4 sm:grid-cols-2">
          {matches.map(({ file: item, scene }, index) => {
            const { file, id, media } = item;
            const failed = uploaded[id]?.state === 'failed';
            const problem = scene && media && mediaProblem(media, scene);
            return <li key={id} aria-label={file.name}
              tabIndex={-1} ref={element => {
                if (element && focusCandidate.current === id) {
                  focusCandidate.current = null;
                  element.focus();
                }
              }}
              className="flex min-w-0 flex-col gap-3 rounded-xl bg-surface p-4">
              <div className="flex min-w-0 flex-col gap-1">
                <p className="font-semibold wrap-anywhere">{file.name}</p>
                <p className="text-sm text-muted">{fileSize(file.size)}</p>
                <p className="font-medium">{scene ? `장면 ${scene.seq}에 임시 배치 제안` : '배치할 장면 없음'}</p>
                {scene && <p className="text-sm text-muted wrap-anywhere">{scene.durationMs / 1000}초 · {scene.caption}</p>}
              </div>
              <VideoPreview file={file} measured={media => update(id, { media, checked: true })} />
              {media && <p className="text-sm">{media.width} × {media.height} · {media.durationMs / 1000}초</p>}
              {problem && <p className="text-danger">{problem}</p>}
              {!(failed && errors[id]) &&
                <UploadStatus upload={uploaded[id]} waiting={item.auto ? waitReason(item, scene) : undefined} />}
              {(failed || (paused && item.auto && !uploaded[id])) && <button type="button" className={button} aria-label={`${file.name} 다시 올리기`}
                disabled={blocked || uploading || !scene || !!mediaProblem(media, scene)}
                onClick={() => { focusCandidate.current = id; void upload(item); }}>다시 올리기</button>}
              {errors[id] && <p role="alert" className="text-danger">{errors[id]}</p>}
              <label>제작 도구
                <select className={input} aria-label={file.name + ' 제작 도구'} value={item.tool ?? ''}
                  onChange={e => update(id, { tool: e.target.value as Candidate['tool'] })}>
                  <option value="">도구 선택</option><option value="MUSE">Muse</option><option value="GOOGLE_FLOW">Google Flow</option>
                </select>
              </label>
              <label>보이는 워터마크
                <select className={input} aria-label={file.name + ' 워터마크'}
                  aria-describedby={item.tool === 'GOOGLE_FLOW' ? `${scope}-watermark-${id}` : undefined}
                  value={item.watermark === undefined ? '' : item.watermark ? 'yes' : 'no'}
                  onChange={e => update(id, { watermark: e.target.value === '' ? undefined : e.target.value === 'yes' })}>
                  <option value="">여부 선택</option><option value="yes">있음</option><option value="no">없음</option>
                </select>
              </label>
              {item.tool === 'GOOGLE_FLOW' && <p id={`${scope}-watermark-${id}`} className="text-sm text-muted">
                한국에서 만든 Flow 영상에는 화면에 보이는 워터마크가 붙을 수 있습니다. 위 미리보기를 끝까지 재생해 확인하세요.</p>}
              {voiced && scene && <VoiceField narration={scene.narration} value={voiceFor(item, scene) ?? ''}
                label={file.name + ' 영상의 목소리'}
                onChange={value => update(id, { voice: value ? { sceneId: scene.sceneId, value } : undefined })} />}
              <div className="flex flex-wrap gap-2">
                <button type="button" className={button} aria-label={`${file.name} 위로 이동`} disabled={index === 0}
                  onClick={() => move(index, -1)}>위로 이동</button>
                <button type="button" className={button} aria-label={`${file.name} 아래로 이동`} disabled={index === matches.length - 1}
                  onClick={() => move(index, 1)}>아래로 이동</button>
                <label className={`${button} cursor-pointer focus-within:outline-2 focus-within:outline-offset-2`}>
                  교체
                  <input className="sr-only" type="file" accept={VIDEO_ACCEPT} aria-label={`${file.name} 교체`}
                    onChange={event => pick(selectedFiles(event.currentTarget), id)} />
                </label>
                <button type="button" className={button} aria-label={`${file.name} 목록에서 빼기`} onClick={() => remove(id, index)}>
                  목록에서 빼기
                </button>
              </div>
            </li>;
          })}
        </ol>
        {matched > 0 && <>
          <p>세로 9:16 영상으로 장면 길이 이상이어야 합니다. 제작 도구와 워터마크{voiced && ', 목소리 확인 결과'}를 선택하세요.
            확인하면 아직 올리지 않은 파일을 올리고 장면에 연결합니다. 기존 렌더와 최종 영상 승인은 무효가 됩니다.</p>
          <button type="button" className={primaryButton} disabled={blocked || uploading || !pairs.some(ready)}
            aria-describedby={uploading ? `${scope}-uploading` : undefined}
            onClick={() => connect(pairs)}>확인하고 연결</button>
          {retries.length > 0 && <button type="button" className={button} disabled={blocked || uploading || !retries.some(ready)}
            aria-describedby={uploading ? `${scope}-uploading` : undefined}
            onClick={() => connect(retries)}>실패한 항목만 재시도</button>}
          {uploading && <p id={`${scope}-uploading`} className="text-sm text-muted">자동 업로드가 끝나면 연결할 수 있습니다.</p>}
        </>}
      </>}
    </fieldset>
    {busy && <p role="status">파일 확인 및 장면 연결 중… 다른 탭이 올리는 중이면 끝날 때까지 기다립니다.</p>}
  </section>;
}

const canPreview = () => typeof URL.createObjectURL === 'function';

function UploadStatus({ upload, waiting }: { upload?: Upload; waiting?: string }) {
  if (!upload && !waiting) return null;
  const failed = upload?.state === 'failed';
  return <p role="status" className={`text-sm ${failed ? 'text-danger' : 'text-muted'}`}>
    {failed ? `올리지 못했습니다. ${upload.reason}`
      : upload ? upload.state === 'done' ? '업로드 완료' : '올리는 중…' : waiting}
  </p>;
}

function VideoPreview({ file, measured }: { file: File; measured: (media?: Media) => void }) {
  const media = useRef<HTMLVideoElement>(null);
  const supported = canPreview();
  const [failed, setFailed] = useState(false);

  useEffect(() => {
    const element = media.current;
    if (!element || !supported) return;
    const url = URL.createObjectURL(file);
    element.src = url;
    return () => {
      element.removeAttribute('src');
      element.load();
      URL.revokeObjectURL(url);
    };
  }, [file, supported]);

  return <>
    {supported && <video ref={media} controls playsInline preload="metadata" aria-label={`${file.name} 미리보기`}
      className="aspect-video max-h-64 w-full min-w-0 rounded-md bg-black object-contain"
      onLoadedMetadata={({ currentTarget: video }) => measured({
        width: video.videoWidth, height: video.videoHeight, durationMs: Math.ceil(video.duration * 1000),
      })}
      onError={() => { setFailed(true); measured(); }} />}
    {(!supported || failed) && <p role="status" className="text-sm text-muted">이 브라우저에서 영상 미리보기를 열지 못했습니다.</p>}
  </>;
}
