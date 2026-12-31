import { primaryButton, rows, sectionHeading } from '@/components/styles';
import { missingOutlineFields, type ProductionOutline } from './production-outline';

const seconds = (value: number) => `${Number(value.toFixed(1))}초`;

type Props = {
  outline: ProductionOutline;
  disabled: boolean;
  onReview: () => void;
  resume?: boolean;
};

export function ProductionOutlinePreview({ outline, disabled, onReview, resume }: Props) {
  const { scenes, titles, guidance } = outline;
  const planned = scenes.reduce((sum, scene) => sum + (scene.durationMs ?? 0), 0);
  const reading = scenes.reduce((sum, scene) => sum + scene.readingSeconds, 0);
  const missingTime = scenes.some(scene => scene.durationMs == null);
  const missingText = scenes.some(scene => !scene.narration.trim());
  const warnings = scenes.filter(scene => scene.warnings.length > 0);

  return <section aria-label="제작안 미리보기" className="grid min-w-0 gap-4 [overflow-wrap:anywhere]">
    <h3 className={sectionHeading}>제작안 미리보기 · 장면 {scenes.length}개</h3>
    <dl className="grid grid-cols-2 gap-3 rounded-xl bg-surface p-4">
      <div>
        <dt className="text-sm text-muted">{missingTime ? '확인된 계획 시간' : '전체 계획 시간'}</dt>
        <dd className="text-xl font-semibold tabular-nums">{planned ? seconds(planned / 1000) : '확인 필요'}</dd>
      </div>
      <div>
        <dt className="text-sm text-muted">{missingText ? '입력된 문장 낭독 추정' : '전체 추정 낭독 시간'}</dt>
        <dd className="text-xl font-semibold tabular-nums">{reading ? seconds(reading) : '확인 필요'}</dd>
      </div>
    </dl>
    <p className="text-sm text-muted">계획 시간은 장면 구간의 합입니다. 낭독 시간은 공백을 제외하고 초당 5자,
      쉼표나 마침표 등 문장부호마다 0.3초씩 쉬는 것으로 추정합니다.</p>
    {warnings.length > 0 && <p role="status" className="font-medium text-danger">
      확인할 장면 {warnings.map(scene => scene.number).join(', ')} · 아래에서 이유를 확인하세요.
    </p>}
    {(missingTime || missingText) && <div className="rounded-lg border border-control p-4">
      <h4 className="font-semibold">원문에서 보완할 항목</h4>
      <ul className="my-2 list-disc pl-5">
        {scenes.map((scene, index) => {
          const missing = missingOutlineFields(scene);
          return missing.length > 0 && <li key={index}>장면 {scene.number} · {missing.join(', ')}</li>;
        })}
      </ul>
      <p className="text-sm">다음 단계에서 빠진 시간은 길이(ms)로 입력하세요. 새로 쓴 내레이션은 자막 초안에도 반영됩니다.
        원문은 그대로 남습니다.</p>
    </div>}
    {titles.length > 0 && <div>
      <h4 className="font-semibold">제목 후보</h4>
      <ul className="mt-1 list-disc pl-5">{titles.map((title, index) => <li key={index}>{title}</li>)}</ul>
    </div>}
    {guidance && <details>
      <summary className="cursor-pointer py-2 font-medium">공통 제작 지침</summary>
      <p className="whitespace-pre-wrap text-sm">{guidance}</p>
    </details>}
    <p className="text-sm text-muted">내레이션을 자막 초안으로 복사하고 계획 길이를 적용합니다.
      제목은 편집 단계에서 정하세요. 빠진 길이와 문장은 저장 전에 채워 주세요. 제작 지침과 연출 정보는 원문에만 남고 대본에는 저장되지 않습니다.</p>
    {scenes.length > 60 ? <p role="alert">한 번에 60개 장면까지만 편집할 수 있습니다. 원문을 나누어 주세요.</p>
      : <button type="button" className={primaryButton} disabled={disabled} onClick={onReview}>
        {resume ? '편집 중인 장면으로 이동' : '다음 · 장면 검토하기'}
      </button>}
    <ol className={rows}>
      {scenes.map((scene, index) => <li key={index} className="grid min-w-0 gap-2 py-4">
        <h4 className="font-semibold">장면 {scene.number}{scene.title && ` · ${scene.title}`}</h4>
        <p className="text-sm tabular-nums text-muted">
          {scene.range && `${scene.range} · `}계획 {scene.durationMs == null ? '확인 필요' : seconds(scene.durationMs / 1000)}
          {' · '}추정 낭독 {scene.narration ? seconds(scene.readingSeconds) : '확인 필요'}
        </p>
        {scene.warnings.map(warning => <p key={warning} className="text-sm text-danger">{warning}</p>)}
        {scene.narration && <p className="whitespace-pre-wrap">{scene.narration}</p>}
        {(scene.video || scene.emphasis || scene.effects) && <details>
          <summary className="cursor-pointer py-2 text-sm font-medium">연출 정보</summary>
          <dl className="grid gap-2 rounded-lg bg-surface p-3 text-sm">
            {([['영상', scene.video], ['강조 자막', scene.emphasis], ['효과음 및 전환', scene.effects]] as const)
              .map(([label, value]) => value && <div key={label}>
                <dt className="font-medium text-muted">{label}</dt>
                <dd className="whitespace-pre-wrap">{value}</dd>
              </div>)}
          </dl>
        </details>}
      </li>)}
    </ol>
  </section>;
}
