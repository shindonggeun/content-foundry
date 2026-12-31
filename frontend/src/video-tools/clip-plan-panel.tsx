import { useState } from 'react';
import type { Scene } from '@/api/contents';
import type { VideoToolInfo } from '@/api/video-tools';
import { button, choiceButton, input } from '@/components/styles';
import { clipPlan, clipRange, modeLengthMs, readingMs, sceneSplit } from './clip-planning';
import { seconds } from './manual-tools';
import { VoiceLengthInput } from './voice-length';

function Suggestion({ target, length, minimum }: { target: number; length: number; minimum: number }) {
  const plan = clipPlan(target, length);
  if (!plan) return null;
  const split = sceneSplit(target, length, minimum);
  if (split) return <p>
    한 클립으로는 {seconds(target - length)} 부족합니다. {seconds(length)} 클립 2개를 만들어 이어 붙이세요.
    {plan.trim > 0 && ` 두 번째 보조 클립은 ${seconds(plan.last)}만 남기고 ${seconds(plan.trim)}를 다듬으세요.`}
    {` 또는 대본에서 장면을 ${seconds(split[0])}와 ${seconds(split[1])}로 나누세요.`}
  </p>;
  return <p>
    {plan.count > 1
      ? `한 클립으로는 ${seconds(target - length)} 부족합니다. 장면을 나누거나 클립 ${plan.count}개를 만들어 이어 붙이세요.`
      : '클립 1개로 맞출 수 있습니다.'}
    {plan.trim > 0 && ` 마지막 클립은 ${seconds(plan.last)}만 남기고 ${seconds(plan.trim)}를 다듬으세요.`}
  </p>;
}

type PlanProps = {
  scene: Scene;
  tools: VideoToolInfo[];
  selected?: VideoToolInfo;
  contentId: string;
  /** 사용자가 잰 실제 음성 길이. 넣지 않았으면 0 이다. */
  voiceMs: number;
  onVoice: (ms: number) => void;
};

export function ClipPlanPanel(props: PlanProps) {
  const { scene, selected } = props;
  // 도구 적용과 독립된 미리보기다. 장면이나 적용 도구가 바뀌면 새 계획으로 시작한다.
  return <Plan key={`${scene.sceneId}:${selected?.tool}`} {...props} />;
}

function Plan({ scene, tools, selected, contentId, voiceMs, onVoice }: PlanProps) {
  const [preview, setPreview] = useState<VideoToolInfo['tool']>();
  const [lengths, setLengths] = useState<Partial<Record<VideoToolInfo['tool'], string>>>({});
  const available = tools.filter(tool => clipRange(tool));
  const canCompare = available.some(tool => tool.tool !== selected?.tool);
  const current = available.find(tool => tool.tool === preview) ?? selected;
  // 실제 음성을 넣으면 낭독 추정 대신 그 길이로 계산한다.
  const needed = voiceMs || readingMs(scene.narration);
  const basis = voiceMs ? '실제 음성' : '예상 낭독';
  const word = voiceMs ? '음성' : '낭독';
  const target = scene.durationMs;
  const range = current && clipRange(current);
  const custom = current ? lengths[current.tool] ?? '' : '';
  const length = range ? modeLengthMs(custom, range) : null;
  const outsideRange = range && (target < range.min || target > range.max);
  return <div className="flex flex-col gap-2 rounded-xl border border-line p-4">
    <h3 className="font-semibold">장면과 클립 길이</h3>
    <p>장면은 대본과 화면을 맞추는 단위입니다. 클립은 외부 도구에서 한 번에 만드는 영상입니다.</p>
    <VoiceLengthInput value={voiceMs} onChange={onVoice} />
    <p>{basis} <strong>{seconds(needed)}</strong> · 저장한 장면 <strong>{seconds(target)}</strong></p>
    {voiceMs ? <>
      <p>{voiceMs > target ? `음성이 장면보다 ${seconds(voiceMs - target)} 깁니다. 대본에서 장면 길이를 늘리거나 문장을 줄이세요.`
        : voiceMs < target ? `음성 뒤 ${seconds(target - voiceMs)} 남습니다. 화면을 더 보여 주거나 장면 길이를 줄이세요.`
          : '음성과 장면 길이가 같습니다.'}</p>
      {/* 별도 문서로 열어 뒤로 가기에서도 저장 전 beforeunload 확인을 받는다. */}
      {voiceMs !== target && <a href={`/contents/edit?id=${contentId}`} className={button}>대본에서 장면 길이 고치기</a>}
    </> : <>
      <p className="text-sm text-muted">공백 제외 초당 5자로 추정합니다. 실제 음성을 들으며 최종 장면 길이와 자막 시점을 확인하세요.</p>
      {needed > target && <p>낭독이 장면보다 약 {seconds(needed - target)} 깁니다. 대본을 줄이거나 장면을 나누는 방법을 검토하세요.</p>}
      {needed < target && <p>낭독 뒤 약 {seconds(target - needed)} 남습니다. 화면을 더 보여 주거나 끝을 다듬으세요.</p>}
    </>}
    {canCompare && <>
      <div role="group" aria-label="도구별 클립 길이 비교" className="grid gap-2 sm:grid-cols-2">
        {available.map(tool => (
          <button type="button" key={tool.tool} className={choiceButton} aria-pressed={tool.tool === current?.tool}
            onClick={() => setPreview(tool.tool)}>{tool.name} 길이 비교</button>
        ))}
      </div>
      <p className="text-sm text-muted">길이만 비교합니다. 적용한 도구와 편집 중인 문구는 그대로입니다.</p>
    </>}
    {range && current ? <>
      <p>{current.name} · 앱 허용 범위 {seconds(range.min)}~{seconds(range.max)}</p>
      {target < range.min && <p>앱의 최소 길이보다 짧습니다. 이 도구를 적용하려면 대본에서 장면 길이를 늘리세요.</p>}
      {target > range.max && <p>앱의 최대 길이를 넘습니다. 이 도구를 적용하려면 대본에서 장면을 나누세요.</p>}
      <label className="flex flex-col gap-1">모델에서 확인한 클립 길이(초)
        <input className={input} type="text" inputMode="decimal" value={custom}
          aria-invalid={length === null} placeholder={`예시 ${range.max / 1000}`}
          onChange={event => setLengths({ ...lengths, [current.tool]: event.target.value })} />
      </label>
      <p className="text-sm text-muted">비우면 앱의 상한으로 계산합니다. 실제 생성 단위와 시작 프레임 지원은 모델 화면에서 확인하세요. 계산은 저장한 장면을 바꾸지 않습니다.</p>
      <div aria-live="polite" className="flex flex-col gap-2">
        {length !== null ? <>
          <p className="font-medium">
            {outsideRange ? '외부 편집 예시 · ' : custom === '' ? '상한 예시 · ' : ''}
            {seconds(length)} 클립으로 장면 {seconds(target)} 맞추기
          </p>
          <div role="group" aria-label="저장한 장면 기준">
            <Suggestion target={target} length={length} minimum={range.min} />
          </div>
          {needed > target && <div role="group" aria-label={`${basis} 기준`}>
            <p className="font-medium">{basis} {seconds(needed)}에 맞춰 늘린다면</p>
            {needed < range.min && <p>{word}에 맞춰도 앱 최소 길이보다 짧습니다. 아래 계산은 외부 편집용입니다.</p>}
            {needed > range.max && <p>{word} 길이가 앱 상한을 넘습니다. 적용하려면 대본에서 장면을 나누세요.</p>}
            <Suggestion target={needed} length={length} minimum={range.min} />
          </div>}
        </> : <p>앱 허용 범위 안의 초를 입력하세요. 소수는 셋째 자리까지 쓸 수 있습니다.</p>}
      </div>
    </> : <p>도구의 클립 길이를 확인할 수 없습니다.</p>}
    {tools.map(tool => {
      const other = clipRange(tool);
      if (!other || tool.tool === current?.tool || target <= other.max) return null;
      return <div key={tool.tool} className="text-sm text-muted">
        <p>{tool.name}의 앱 상한 {seconds(other.max)}를 넘습니다. 이 도구를 적용하려면 대본에서 먼저 장면을 나누세요.</p>
        <Suggestion target={target} length={other.max} minimum={other.min} />
      </div>;
    })}
  </div>;
}
