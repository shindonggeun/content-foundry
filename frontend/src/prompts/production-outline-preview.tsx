import { useState } from 'react';
import { choiceButton, input, primaryButton, rows, sectionHeading } from '@/components/styles';
import { canCopyOutlinePrompt, outlineSceneGuidance } from '@/video-tools/outline-scene-guidance';
import { RenderLimitNotice } from '@/video-tools/render-limit';
import { CopyButton } from '@/video-tools/scene-panel';
import { missingOutlineFields, type ProductionOutline } from './production-outline';

const seconds = (value: number) => `${Number(value.toFixed(1))}초`;

type Props = {
  outline: ProductionOutline;
  disabled: boolean;
  onReview: () => void;
  resume?: boolean;
  title: string;
  titleLocked: boolean;
  onTitle: (title: string) => void;
};

export function ProductionOutlinePreview({ outline, disabled, onReview, resume, title, titleLocked, onTitle }: Props) {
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
    <RenderLimitNotice plannedMs={planned} planned="원문의 전체 계획이" />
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
      <p className="text-sm">다음 단계에서 빠진 시간은 장면 길이(초)에 입력하세요. 새로 쓴 내레이션은 자막 초안에도 반영됩니다.
        원문은 그대로 남습니다.</p>
    </div>}
    {titles.length > 0 && <div>
      <h4 className="font-semibold">제목 후보</h4>
      <ul className={`mt-2 ${rows}`}>{titles.map((candidate, index) => (
        <li key={index} className="flex flex-col gap-2 py-3 sm:flex-row sm:items-center sm:justify-between">
          <span className="min-w-0">{candidate}</span>
          <button type="button" className={`${choiceButton} shrink-0`} aria-label={`제목으로 사용 · ${candidate}`}
            aria-pressed={candidate === title} disabled={titleLocked} onClick={() => onTitle(candidate)}>제목으로 사용</button>
        </li>
      ))}</ul>
    </div>}
    {guidance && <details>
      <summary className="cursor-pointer py-2 font-medium">공통 제작 지침</summary>
      <p className="whitespace-pre-wrap text-sm">{guidance}</p>
    </details>}
    <p className="text-sm text-muted">내레이션을 자막 초안으로 복사하고 계획 길이를 적용합니다.
      제목은 직접 입력하거나 제목 후보에서 고르세요. 빠진 길이와 문장은 저장 전에 채워 주세요. 제작 지침과 연출 정보는 대본에 저장되지 않습니다.
      저장하면 이 기기의 장면 영상 만들기에서 이어 쓸 수 있고, 다른 기기나 로그아웃 뒤에는 다시 붙여넣어야 합니다.</p>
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
        {(scene.video || scene.emphasis || scene.effects) && <SceneDirections common={guidance} scene={scene} />}
      </li>)}
    </ol>
  </section>;
}

function SceneDirections({ common, scene }: { common: string; scene: ProductionOutline['scenes'][number] }) {
  const [open, setOpen] = useState(false);
  return <details name="outline-directions" onToggle={event => setOpen(event.currentTarget.open)}>
    <summary className="min-h-11 cursor-pointer py-2 font-medium">연출 정보</summary>
    {open && <GuidancePanel {...outlineSceneGuidance(common, scene)} />}
  </details>;
}

function GuidancePanel({ prompts, post }: ReturnType<typeof outlineSceneGuidance>) {
  const [imageFirst, setImageFirst] = useState(true);
  return <div className="grid min-w-0 gap-4 rounded-xl bg-surface p-4">
    {prompts ? <>
      <div className="grid gap-2 sm:grid-cols-2">
        <button type="button" className={choiceButton} aria-pressed={imageFirst}
          onClick={() => setImageFirst(true)}>이미지 먼저 만들기</button>
        <button type="button" className={choiceButton} aria-pressed={!imageFirst}
          onClick={() => setImageFirst(false)}>텍스트로 영상 만들기</button>
      </div>
      <p className="text-sm text-muted">공통 지침과 이 장면의 영상 설명을 반영했습니다. 도구에서 지원하는 화면 설정과 길이를 확인하세요.</p>
      {imageFirst && <>
        <Prompt label="시작 이미지" text={prompts.image} />
        <p>만든 이미지를 영상 도구의 시작 프레임으로 지정하세요.</p>
      </>}
      <Prompt label="영상" text={imageFirst ? prompts.fromImage : prompts.direct} />
    </> : <p>원문의 이 장면에 영상 지시를 추가하면 제작 프롬프트를 확인할 수 있습니다.</p>}
    <PostWork {...post} />
  </div>;
}

export function PostWork({ emphasis, effects, heading: Heading = 'h5' }: { emphasis: string; effects: string; heading?: 'h4' | 'h5' }) {
  return <div className="grid min-w-0 gap-2 border-t border-line pt-3">
    <Heading className="font-semibold">후반 작업</Heading>
    <dl className="grid gap-2 text-sm">
      <div><dt className="font-medium text-muted">강조 자막</dt>
        <dd className="whitespace-pre-wrap">{emphasis || '지정 없음'}</dd></div>
      <div><dt className="font-medium text-muted">효과음 및 전환</dt>
        <dd className="whitespace-pre-wrap">{effects || '지정 없음'}</dd></div>
    </dl>
    <p className="text-sm text-muted">전체 자막은 저장한 대본과 대조하고, 표시 시점은 실제 음성에 맞춰 확인하세요.</p>
  </div>;
}

function Prompt({ label, text }: { label: string; text: string }) {
  const allowed = canCopyOutlinePrompt(text);
  return <div className="grid min-w-0 gap-2">
    <label className="grid min-w-0 gap-1 font-medium">{label} 프롬프트
      <textarea className={`${input} py-2 font-normal`} readOnly rows={6} value={text} />
    </label>
    <CopyButton key={text} label={label + ' 프롬프트 복사'} value={text} disabled={!allowed} />
    {!allowed && <p className="text-sm">원문의 공통 지침과 영상 지시에서 주소, 인증 정보, 지원하지 않는 특수 문자를 확인하세요.</p>}
  </div>;
}
