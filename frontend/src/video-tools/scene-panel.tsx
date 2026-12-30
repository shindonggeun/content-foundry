import { useId, useState, type ReactNode } from 'react';
import type { SceneVideoPrompt, VideoTool, VideoToolInfo } from '@/api/video-tools';
import { button, input, primaryButton } from '@/components/styles';
import { sceneToolProblem, type GuideScene } from './guide-data';
import { manualTool, seconds, toolProblem } from './manual-tools';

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
  prompt: SceneVideoPrompt;
  tools: VideoToolInfo[];
  busy: boolean;
  hasUnappliedChoice: boolean;
};

export function ScenePrompt({ prompt, tools, busy, hasUnappliedChoice }: PromptProps) {
  const [copy, setCopy] = useState('');
  const { durationMs, aspectRatio, text, selection } = prompt;
  const info = tools.find(tool => tool.tool === selection.tool);
  const known = manualTool(selection.tool);
  const name = known?.name;
  const safeUrl = known && info?.openUrl === known.url ? known.url : null;
  const problem = prompt.problem ?? (info ? toolProblem(info, durationMs) : '현재 도구 정보를 불러올 수 없습니다.');

  async function copyAndOpen() {
    if (!text || busy || hasUnappliedChoice || problem || !safeUrl) return;
    const clipboard = navigator.clipboard;
    if (!clipboard?.writeText) {
      setCopy('복사할 프롬프트를 직접 선택해 복사한 뒤 아래 링크를 사용하세요.');
      return;
    }
    try {
      await clipboard.writeText(text);
    } catch {
      setCopy('복사하지 못했습니다. 프롬프트를 직접 선택해 복사한 뒤 아래 링크를 사용하세요.');
      return;
    }
    // 비동기 복사 뒤 새 창을 차단하는 브라우저에서는 같은 주소의 직접 링크를 쓴다.
    setCopy('프롬프트를 복사했습니다. 새 탭이 열리지 않으면 아래 링크를 사용하세요.');
    window.open(safeUrl, '_blank', 'noopener,noreferrer');
  }

  return <div className="flex flex-col gap-3 rounded-xl bg-surface p-4">
    <h3 className="font-semibold">{name ? `${name}에서 영상 만들기` : '수동 영상 만들기'}</h3>
    {hasUnappliedChoice && <p>고른 도구를 적용하면 해당 도구의 프롬프트를 복사할 수 있습니다.</p>}
    {problem && <p>{problem}</p>}
    {!problem && !safeUrl && <p>이 도구의 주소를 확인할 수 없습니다.</p>}
    {text && !problem && !hasUnappliedChoice && <>
      <label className="flex flex-col gap-1">
        복사할 프롬프트
        <textarea className={`${input} py-2`} value={text} rows={5} readOnly />
      </label>
      <p className="text-sm text-muted">복사하기 전에 개인 정보나 인증 정보가 없는지 확인하세요.</p>
    </>}
    {name && <button className={primaryButton} type="button" disabled={busy || hasUnappliedChoice || !text || !!problem || !safeUrl}
      onClick={copyAndOpen}>프롬프트 복사하고 {name} 열기</button>}
    {copy && !hasUnappliedChoice && <p role="status">{copy}</p>}
    {safeUrl && text && !busy && !hasUnappliedChoice && !problem &&
      <a className="flex min-h-11 items-center underline" href={safeUrl} target="_blank" rel="noopener noreferrer">
        {name} 직접 열기 (새 탭)
      </a>}
    {name && <ol className="list-decimal space-y-2 pl-5">
      <li>{selection.tool === 'GOOGLE_FLOW'
        ? 'Flow에서 영상 만들기를 열고 프롬프트를 붙여넣으세요.'
        : 'Meta AI에서 Muse 영상 만들기가 보이면 프롬프트를 붙여넣으세요. 메뉴가 없으면 다른 도구를 선택하세요.'}</li>
      <li>세로 {aspectRatio}, 목표 길이 {seconds(durationMs)}, 무음으로 직접 만드세요. 설정할 수 없는 항목은 내려받은 뒤 편집기에서 조정하세요.</li>
      <li>MP4로 내려받고 길이와 비율을 확인하세요. 아이폰에서 MOV로 저장되면 파일 앱에 원본 MP4를 저장하거나 편집기에서 MP4로 내보내세요.</li>
    </ol>}
    {selection.tool === 'GOOGLE_FLOW' &&
      <p>한국에서 만든 Flow 영상에는 화면에 보이는 워터마크가 붙을 수 있습니다. 내려받은 영상을 재생해 확인하세요.</p>}
  </div>;
}
