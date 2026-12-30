import { useState } from 'react';
import type { Scene } from '@/api/contents';
import type { VideoToolInfo } from '@/api/video-tools';
import { input } from '@/components/styles';
import { clipPlan, clipRange, readingMs } from './clip-planning';
import { seconds } from './manual-tools';

function Suggestion({ target, length }: { target: number; length: number }) {
  const plan = clipPlan(target, length);
  if (!plan) return null;
  return <p>
    {plan.count > 1
      ? `한 클립으로는 ${seconds(target - length)} 부족합니다. 장면을 나누거나 클립 ${plan.count}개를 만들어 이어 붙이세요.`
      : '클립 1개로 맞출 수 있습니다.'}
    {plan.trim > 0 && ` 마지막 클립은 ${seconds(plan.last)}만 남기고 ${seconds(plan.trim)}를 다듬으세요.`}
  </p>;
}

export function ClipPlanPanel({ scene, tools, selected }: {
  scene: Scene; tools: VideoToolInfo[]; selected?: VideoToolInfo;
}) {
  const [custom, setCustom] = useState('');
  const reading = readingMs(scene.narration);
  const target = scene.durationMs;
  const range = selected && clipRange(selected);
  const length = custom === '' ? range?.max :
    /^\d+(?:\.\d{1,3})?$/.test(custom) ? Math.round(Number(custom) * 1000) : 0;
  return <div className="flex flex-col gap-2 rounded-xl border border-line p-4">
    <h3 className="font-semibold">장면과 클립 길이</h3>
    <p>장면은 대본과 화면을 맞추는 단위입니다. 클립은 외부 도구에서 한 번에 만드는 영상입니다.</p>
    <p>예상 낭독 <strong>{seconds(reading)}</strong> · 저장한 장면 <strong>{seconds(target)}</strong></p>
    <p className="text-sm text-muted">공백 제외 초당 5자로 추정합니다. 실제 음성을 들으며 최종 장면 길이와 자막 시점을 확인하세요.</p>
    {reading > target && <p>낭독이 장면보다 약 {seconds(reading - target)} 깁니다. 대본을 줄이거나 장면을 나누는 방법을 검토하세요.</p>}
    {reading < target && <p>낭독 뒤 약 {seconds(target - reading)} 남습니다. 화면을 더 보여 주거나 끝을 다듬으세요.</p>}
    {range && target < range.min && <p>앱의 최소 길이보다 짧습니다. 대본에서 장면 길이를 조정하거나 다른 도구를 선택하세요.</p>}
    {range && target > range.max && <p>앱의 최대 길이를 넘습니다. 대본에서 장면을 나누거나 다른 도구를 선택하세요.</p>}
    {range && selected && length !== undefined ? <>
      <p>{selected.name} · 앱 허용 범위 {seconds(range.min)}~{seconds(range.max)}</p>
      <label className="flex flex-col gap-1">모델에서 확인한 클립 길이(초)
        <input className={input} type="text" inputMode="decimal" value={custom}
          placeholder={`예시 ${range.max / 1000}`} onChange={event => setCustom(event.target.value)} />
      </label>
      <p className="text-sm text-muted">비우면 앱의 상한으로 계산합니다. 실제 생성 단위와 시작 프레임 지원은 모델 화면에서 확인하세요. 계산은 저장한 장면을 바꾸지 않습니다.</p>
      <div aria-live="polite" className="flex flex-col gap-2">
        {Number.isSafeInteger(length) && length >= range.min && length <= range.max ? <>
          <p className="font-medium">{seconds(length)} 클립으로 장면 {seconds(target)} 맞추기</p>
          <Suggestion target={target} length={length} />
          {reading > target && reading > length && <div>
            <p className="font-medium">예상 낭독 {seconds(reading)}에 맞춰 늘린다면</p>
            <Suggestion target={reading} length={length} />
          </div>}
        </> : <p>앱 허용 범위 안의 초를 입력하세요. 다른 길이는 도구 변경이나 편집을 검토하세요.</p>}
      </div>
    </> : <p>도구의 클립 길이를 확인할 수 없습니다.</p>}
    {tools.map(tool => {
      const other = clipRange(tool);
      if (!other || tool.tool === selected?.tool || target <= other.max) return null;
      return <div key={tool.tool} className="text-sm text-muted">
        <p>{tool.name}의 앱 상한 {seconds(other.max)}를 넘습니다. 이 도구를 적용하려면 대본에서 먼저 장면을 나누세요.</p>
        <Suggestion target={target} length={other.max} />
      </div>;
    })}
  </div>;
}
