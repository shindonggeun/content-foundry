import type { Scene } from '@/api/contents';
import type { LinkedOutline, LinkedScene } from '@/prompts/outline-handoff';
import { PostWork } from '@/prompts/production-outline-preview';
import { seconds } from './manual-tools';
import { outlineSceneGuidance } from './outline-scene-guidance';

/** 합친 장면은 제작안의 여러 장면 지시를 순서대로 잇는다. 시간은 저장한 장면을 따른다. */
export function linkedGuidance(common: string, { outline }: LinkedScene, durationMs: number) {
  const join = (key: 'video' | 'emphasis' | 'effects') =>
    outline.map(scene => scene[key].trim()).filter(Boolean).join('\n');
  return outlineSceneGuidance(common, {
    video: join('video'), emphasis: join('emphasis'), effects: join('effects'), durationMs,
  });
}

type Props = { linked: LinkedOutline; from: LinkedScene; scene: Scene };

export function ImportedOutline({ linked: { exact, guidance }, from, scene }: Props) {
  const { outline, split } = from;
  const planned = outline.some(item => item.durationMs === null) ? null
    : outline.reduce((sum, item) => sum + (item.durationMs ?? 0), 0);
  const video = outline.map(item => item.video.trim()).filter(Boolean).join('\n');
  return <section aria-label="가져온 제작안" className="grid min-w-0 gap-3 rounded-xl border border-line p-4 [overflow-wrap:anywhere]">
    <h3 className="font-semibold">가져온 제작안</h3>
    {!exact && <p>제작안을 가져온 뒤 대본이 바뀌었습니다. 내레이션이 같은 장면만 연결했습니다.</p>}
    {outline.length === 0 ? <p>이 장면은 연결된 제작안이 없습니다.</p> : <>
      <ul className="font-medium">
        {outline.map((item, index) => <li key={index}>장면 {item.number}{item.title && ` · ${item.title}`}</li>)}
      </ul>
      <p>제작안 계획 {planned === null ? '확인 필요' : seconds(planned)} · 저장한 장면 {seconds(scene.durationMs)}</p>
      {planned !== null && planned !== scene.durationMs &&
        <p>제작안과 저장한 장면의 길이가 다릅니다. 영상은 저장한 장면 길이에 맞추세요.</p>}
      {split && <p>나눈 장면이 같은 지시를 함께 씁니다. 필요한 부분만 남기세요.</p>}
      {guidance && <details>
        <summary className="min-h-11 cursor-pointer py-2 font-medium">공통 제작 지침</summary>
        <p className="whitespace-pre-wrap text-sm">{guidance}</p>
      </details>}
      <div>
        <h4 className="font-semibold">이 장면의 영상 지시</h4>
        <p className="whitespace-pre-wrap">{video || '지정 없음'}</p>
      </div>
      <PostWork {...linkedGuidance(guidance, from, scene.durationMs).post} heading="h4" />
    </>}
  </section>;
}
