import { useId, useRef, useState, type ReactNode } from 'react';
import { assetContentPath } from '@/api/client';
import type { VideoInput } from '@/api/scene-video-links';
import type { Scene } from '@/api/contents';
import type { SceneVideoPrompt, VideoTool, VideoToolInfo } from '@/api/video-tools';
import { button, input, primaryButton } from '@/components/styles';
import { sameVoice, savedVoice, voiceFields, VoiceField, type Voice } from '@/video-import/voice-check';
import { promptDrafts, safePrompt } from './clip-planning';
import { sceneToolProblem, type GuideScene } from './guide-data';
import { manualTool, seconds, toolProblem } from './manual-tools';
import { canCopyOutlinePrompt, type outlineSceneGuidance } from './outline-scene-guidance';

// 서버(SceneTool.prompt)가 설명이 없는 장면에만 돌려주는 문구.
const MISSING_VISUAL = '장면에 영상 또는 이미지 설명을 적어 주세요';

type PickerProps = {
  tools: VideoToolInfo[];
  targets: GuideScene[];
  all?: boolean;
  busy: boolean;
  onApply: (tool: VideoToolInfo) => void;
  children?: (hasUnappliedChoice: boolean) => ReactNode;
};

export function ToolPicker({ tools, targets, all, busy, onApply, children }: PickerProps) {
  const describedBy = useId();
  const selection = all ? undefined : targets[0]?.video?.prompt.selection;
  const [value, setValue] = useState<VideoTool | ''>(selection?.tool ?? '');
  const options = tools.map(tool => {
    const blocked = targets.flatMap(target => {
      const reason = sceneToolProblem(tool, target);
      return reason ? [{ seq: target.scene.seq, reason }] : [];
    });
    return { tool, blocked, disabled: blocked.length === targets.length };
  });
  const chosen = options.find(option => option.tool.tool === value);

  return <div className="flex flex-col gap-3">
    {selection && <p>
      현재 도구 · {tools.find(tool => tool.tool === selection.tool)?.name ?? '확인할 수 없음'}
      {selection.version === 0 && ' (채널 기본값)'}
    </p>}
    <label className="flex flex-col gap-1">
      {all ? '전체 장면의 영상 도구' : '이 장면의 영상 도구'}
      <select className={input} aria-describedby={describedBy} value={value}
        onChange={event => setValue(event.target.value as VideoTool | '')} disabled={busy}>
        <option value="">영상 도구 선택</option>
        {options.map(({ tool, disabled }) => (
          <option key={tool.tool} value={tool.tool} disabled={disabled}>{tool.name}</option>
        ))}
      </select>
    </label>
    <div id={describedBy} className="flex flex-col gap-1 text-sm text-muted">
      {options.filter(({ disabled }) => disabled).map(({ tool, blocked }) => (
        <p key={tool.tool}>{tool.name} · {toolProblem(tool) ?? blocked[0]?.reason}</p>
      ))}
      {all && chosen && !chosen.disabled && chosen.blocked.length > 0 &&
        <p>장면 {chosen.blocked.map(({ seq }) => seq).join(', ')}은 건너뜁니다. {chosen.blocked[0].reason}</p>}
    </div>
    <button type="button" className={button} disabled={busy || !chosen || chosen.disabled}
      onClick={() => { if (chosen) onApply(chosen.tool); }}>
      {all ? '전체 장면에 적용' : '이 장면에 적용'}
    </button>
    {children?.(value !== selection?.tool)}
  </div>;
}

type PromptProps = {
  contentId: string;
  scene: Scene;
  prompt: SceneVideoPrompt;
  /** 가져온 제작안으로 만든 초안. 저장한 설명이 없는 장면에만 쓴다. */
  imported?: ReturnType<typeof outlineSceneGuidance>['prompts'];
  tools: VideoToolInfo[];
  busy: boolean;
  hasUnappliedChoice: boolean;
};

type CopyProps = { value: string; label: string; name?: string; disabled: boolean; url?: string };

export function CopyButton({ value, label, name, disabled, url }: CopyProps) {
  const [message, setMessage] = useState('');
  const buttonRef = useRef<HTMLButtonElement>(null);
  async function copy() {
    try {
      await navigator.clipboard.writeText(value);
    } catch {
      setMessage('복사하지 못했습니다. 글을 직접 선택해 복사하거나 다시 시도하세요.');
      return;
    }
    // 복사가 끝나기 전 장면이나 도구를 바꿨으면 이전 도구를 열지 않는다.
    if (!buttonRef.current || buttonRef.current.disabled) return;
    setMessage(url ? '프롬프트를 복사했습니다. 새 탭이 열리지 않으면 아래 링크를 사용하세요.' : '복사했습니다.');
    if (url) window.open(url, '_blank', 'noopener,noreferrer');
  }
  return <>
    <button ref={buttonRef} className={url ? primaryButton : button} type="button" aria-label={name}
      disabled={disabled} onClick={copy}>
      {label}
    </button>
    {message && !disabled && <p role="status">{message}</p>}
  </>;
}

export function ScenePrompt({ contentId, scene, prompt, imported, tools, busy, hasUnappliedChoice }: PromptProps) {
  const { durationMs, aspectRatio, audio, text, selection } = prompt;
  const info = tools.find(tool => tool.tool === selection.tool);
  const known = manualTool(selection.tool);
  const name = known?.name;
  const safeUrl = known && info?.openUrl === known.url ? known.url : null;
  const [first, setFirst] = useState(false);
  const undescribed = !scene.imagePrompt && !scene.videoPrompt && !text;
  // 직접 쓴 초안에는 읽을 내레이션이 없다. 목소리를 넣을 장면은 설명을 저장해 서버의 문구를 받게 한다.
  // 목소리를 넣지 못하는 도구는 audio 가 false 여도 서버가 다른 이유로 막으므로 초안을 열지 않는다.
  const drafting = undescribed && !audio && (!prompt.problem || prompt.problem === MISSING_VISUAL);
  // 편집 중에 다른 탭이 기록을 바꿔도 채운 초안과 안내를 그대로 둔다.
  const [filled] = useState(() => drafting && imported ? { ...imported, motion: imported.fromImage } : null);
  const [drafts, setDrafts] = useState(() => filled ?? promptDrafts(scene, text ?? ''));
  const mode = first ? 'motion' : 'direct';
  const video = drafts[mode];
  const canCopy = filled ? canCopyOutlinePrompt : safePrompt;
  // 서버가 준 문구는 서버가 검사했다. 내레이션의 % 나 따옴표가 있어도 고치지 않았으면 그대로 복사한다.
  const received = !filled && text ? promptDrafts(scene, text)[mode] : null;
  const valid = video === received || canCopy(video);
  // 서버가 거절한 설명을 원문으로 대체하지 않는다. 설명 자체가 없는 장면만 빈 편집기를 연다.
  const blank = drafting && info && !toolProblem(info, durationMs);
  const serverProblem = blank && filled && prompt.problem === MISSING_VISUAL ? null : prompt.problem;
  const problem = serverProblem ?? (info ? toolProblem(info, durationMs) : '현재 도구 정보를 불러올 수 없습니다.');
  const ready = !!text && !problem && !hasUnappliedChoice;
  const openable = ready || (blank && filled && !problem && !hasUnappliedChoice);

  return <div className="flex flex-col gap-3 rounded-xl bg-surface p-4">
    <h3 className="font-semibold">{name ? `${name}에서 영상 만들기` : '수동 영상 만들기'}</h3>
    {hasUnappliedChoice && <p>고른 도구를 적용하면 해당 도구의 프롬프트를 복사할 수 있습니다.</p>}
    {problem && <p>{problem}</p>}
    {undescribed && audio && <>
      <p>목소리를 넣어 만들 장면입니다. 내레이션을 읽는 프롬프트는 대본에 저장한 설명으로 만듭니다. 이 장면의 영상 설명을 먼저 저장하세요.{imported && ' 위에서 제작안 지시를 검토해 저장할 수 있습니다.'}</p>
      {/* 별도 문서로 열어 뒤로 가기에서도 저장 전 beforeunload 확인을 받는다. */}
      <a href={`/contents/edit?id=${contentId}`} className={button}>대본에서 영상 설명 저장하기</a>
    </>}
    {!problem && !safeUrl && <p>이 도구의 주소를 확인할 수 없습니다.</p>}
    {blank && <p>{filled ? '가져온 제작안의 공통 지침과 이 장면의 영상 지시로 채웠습니다.'
      : '자막과 내레이션에서 대상과 배경을 골라 직접 입력하세요. 도구로 열려면 대본 짜기에서 설명을 저장하세요.'}</p>}
    {(ready || (blank && !hasUnappliedChoice)) && <>
      <div role="group" aria-label="제작 경로" className="grid gap-2 sm:grid-cols-2">
        {[true, false].map(image => (
          <button type="button" key={String(image)} aria-pressed={first === image}
            className="min-h-11 rounded-lg border border-line px-2 aria-pressed:bg-ink aria-pressed:text-page"
            onClick={() => setFirst(image)}>
            {image ? '이미지 먼저 만들기' : '텍스트로 영상 만들기'}
          </button>
        ))}
      </div>
      <p className="text-sm text-muted">수정한 문구는 이 화면에서만 사용합니다. 장면이나 도구를 바꾸기 전에 복사하세요. 개인 정보나 인증 정보는 빼세요.</p>
      {first && <>
        <p>1. 아래 구도를 검토해 이미지 도구에서 세로 이미지를 만드세요. 참조 이미지가 있다면 같은 대상의 색과 형태를 유지하세요.</p>
        {!scene.imagePrompt && scene.videoPrompt && <p>영상 설명을 가져왔습니다. 동작 대신 첫 순간의 자세와 구도를 적으세요.</p>}
        <label className="flex flex-col gap-1">시작 이미지 프롬프트
          <textarea className={`${input} py-2`} rows={4} value={drafts.image}
            placeholder="예시 · 세로 9:16 지구 위에 GPS 위성을 중앙에 배치한다."
            onChange={event => setDrafts({ ...drafts, image: event.target.value })} />
        </label>
        {!canCopy(drafts.image) && <p>주소나 인증 정보 없이 대상과 구도를 입력하세요.</p>}
        <CopyButton key={drafts.image} value={drafts.image} label="이미지 프롬프트 복사" disabled={busy || !canCopy(drafts.image)} />
        <p>2. 만든 이미지를 시작 프레임으로 지정하고 동작과 카메라 움직임을 확인하세요.</p>
      </>}
      {!first && <p>시작 이미지 없이 영상 도구에 바로 붙여넣으세요. 대상의 동작과 카메라 방향을 확인하세요.</p>}
      <p className="text-sm text-muted">초안의 길이는 저장한 장면 전체 기준입니다. 여러 클립으로 나눌 때는 복사 전 각 클립의 길이와 동작{audio && ', 읽을 문장'}을 따로 적으세요.</p>
      <label className="flex flex-col gap-1">영상 프롬프트
        <textarea className={`${input} py-2`} value={video} rows={6}
          placeholder="예시 · 지구 위의 GPS 위성을 중앙에 두고 카메라가 위성 궤도를 따라간다."
          onChange={event => setDrafts({ ...drafts, [mode]: event.target.value })} />
      </label>
      {!valid && <p>주소나 인증 정보 없이 한글, 영문, 숫자와 기본 문장 부호로 장면 설명을 입력하세요.</p>}
      {!valid && received && <>
        {!canCopy(received) && <p>내레이션에 %나 따옴표 같은 기호가 있으면 고친 문구는 복사할 수 없습니다. 받은 문구로 되돌리거나 대본에서 설명을 고치세요.</p>}
        <button type="button" className={button}
          onClick={() => setDrafts({ ...drafts, [mode]: received })}>받은 문구로 되돌리기</button>
      </>}
      <CopyButton key={mode + video} value={video} label="영상 프롬프트 복사" disabled={busy || !valid} />
      {!blank && <details>
        <summary className="min-h-11 cursor-pointer py-2">저장한 원문 확인 및 복사</summary>
        {([['이미지 설명', scene.imagePrompt], ['영상 설명', scene.videoPrompt]] as const)
          .map(([title, original]) => original && <div key={title} className="mb-3">
            <p className="font-medium">{title} 원문</p>
            <textarea readOnly aria-label={title + ' 원문'} className={`${input} py-2`} value={original} rows={2} />
            <CopyButton label={title + ' 원문 복사'} value={original} disabled={busy || !safePrompt(original)} />
          </div>)}
      </details>}
    </>}
    {name && !blank && <CopyButton key={selection.tool + mode + video} value={video} label={`프롬프트 복사하고 ${name} 열기`}
      disabled={busy || !ready || !valid || !safeUrl} url={safeUrl ?? undefined} />}
    {safeUrl && openable && !busy && valid &&
      <a className="flex min-h-11 items-center underline" href={safeUrl} target="_blank" rel="noopener noreferrer">
        {name} 직접 열기 (새 탭)
      </a>}
    {name && ready && <ol className="list-decimal space-y-2 pl-5">
      <li>{selection.tool === 'GOOGLE_FLOW'
        ? 'Flow에서 영상 만들기를 열고 프롬프트를 붙여넣으세요.'
        : 'Meta AI에서 Muse 영상 만들기가 보이면 프롬프트를 붙여넣으세요. 메뉴가 없으면 다른 도구를 선택하세요.'}</li>
      <li>세로 {aspectRatio}, {audio
        ? '내레이션을 읽는 목소리를 넣어 만드세요. 배경 음악과 효과음은 빼고, 내려받은 뒤 목소리가 내레이션과 같은지 들어 보세요.'
        : '무음으로 만드세요.'} 편집 후 장면 전체의 목표 길이는 {seconds(durationMs)}입니다. 설정할 수 없는 항목은 내려받은 뒤 편집기에서 조정하세요.</li>
      <li>MP4로 내려받고 길이와 비율을 확인하세요. 아이폰에서 MOV로 저장되면 파일 앱에 원본 MP4를 저장하거나 편집기에서 MP4로 내보내세요.</li>
    </ol>}
    {selection.tool === 'GOOGLE_FLOW' &&
      <p>한국에서 만든 Flow 영상에는 화면에 보이는 워터마크가 붙을 수 있습니다. 내려받은 영상을 재생해 확인하세요.</p>}
  </div>;
}

type LinkedProps = {
  seq: number; video: VideoInput; voiced: boolean; disabled: boolean; remaking: boolean; onRemake: () => void;
  failed: boolean; onFailed: (failed: boolean) => void;
};

export function LinkedVideo({ seq, video, voiced, disabled, remaking, onRemake, failed, onFailed }: LinkedProps) {
  return <figure className="flex min-w-0 flex-col gap-2">
    {failed ? <div className="flex flex-col gap-2 rounded-xl bg-surface p-3">
      <p role="status">연결 영상을 재생할 수 없습니다.</p>
      <button type="button" className={button} onClick={() => onFailed(false)}>미리보기 다시 시도</button>
    </div> : <video controls playsInline muted={!voiced} preload="metadata" aria-label={`장면 ${seq} 연결 영상`}
      src={assetContentPath(video.assetId)} onError={() => onFailed(true)}
      className="aspect-[9/16] max-h-96 w-full rounded-xl bg-black object-contain" />}
    <figcaption className="text-sm text-muted">
      {video.tool === 'GOOGLE_FLOW' ? 'Google Flow' : 'Muse'} · {seconds(video.durationMs)}
      {' · '}워터마크 {video.visibleWatermark ? '있음' : '없음'}{voiced && ` · ${savedVoice(video)}`}
    </figcaption>
    <button type="button" className={button} disabled={disabled} onClick={onRemake}>
      {remaking ? '연결 푸는 중…' : '이 장면 다시 만들기'}
    </button>
  </figure>;
}

type ReviewProps = {
  narration: string; video: VideoInput; unplayable: boolean; disabled: boolean; saving: boolean; onSave: (voice: Voice) => void;
};

/** 연결한 영상의 목소리를 듣고 확인한다. 연결할 때 미룬 확인도 여기서 마친다. */
export function VoiceReview({ narration, video, unplayable, disabled, saving, onSave }: ReviewProps) {
  const [voice, setVoice] = useState<Voice | ''>(video.voiceChecked ? 'checked' : video.hasAudio ? 'sound' : '');
  // 소리 없음은 적은 적이 없는 영상과 구분되지 않으므로 언제나 저장할 수 있다.
  const unchanged = !voice || (voice !== 'none' && sameVoice(video, voiceFields(voice)));
  return <div role="group" aria-label="목소리 확인" className="flex flex-col gap-3 rounded-xl border border-line p-4">
    <h3 className="font-semibold">목소리 확인</h3>
    <VoiceField narration={narration} value={voice} onChange={setVoice} />
    {unplayable && <p>영상을 재생할 수 없어 듣고 확인한 결과를 저장할 수 없습니다. 미리보기를 다시 시도하세요.</p>}
    <p className="text-sm text-muted">확인 결과를 바꿔 저장하면 기존 렌더와 최종 영상 승인은 무효가 됩니다. 대본 승인은 유지됩니다.</p>
    <button type="button" className={button} disabled={disabled || unchanged || (unplayable && voice === 'checked')}
      onClick={() => { if (voice) onSave(voice); }}>{saving ? '저장하는 중…' : '목소리 확인 저장'}</button>
  </div>;
}
