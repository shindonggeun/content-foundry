import { useQueryClient } from '@tanstack/react-query';
import type { Revision } from '@/api/contents';
import type { Content } from '@/api/conversations';
import { useSettings } from '@/components/setup-readiness';
import { seconds } from '@/components/sound-parts';
import { useSession } from '@/session/auth-gate';

export const modes = { IMAGE_CENTRIC: '이미지 중심', AI_VIDEO_INCLUDED: 'AI 영상 포함' };

/** revision 의 claimLinks 는 묶음이 있는지만 알려 주고 이어지지 않은 문구는 알려 주지 않는다. 어느 대본에서나 맞는 말로 적는다. */
export const UNLINKED_NOTICE =
  '주장과 연결되지 않은 대본이나 문구는 서버가 사실을 확인하지 않습니다. 이 대본에도 연결되지 않은 문구가 있을 수 있으니, 요청하거나 승인하는 사람이 사실이 맞는지 직접 확인해야 합니다.';

function ChannelPriority({ channelId }: { channelId: string }) {
  const { data, error, isPending, isFetching } = useSettings(channelId, true);
  if (isPending || isFetching) return '채널 설정 확인 중';
  if (error || data?.channelId !== channelId || !data.settings?.productionModePriority?.length) {
    return '채널 설정을 확인할 수 없습니다.';
  }
  return <>{data.settings.productionModePriority.map(mode => modes[mode]).join(' → ')}{data.usingDefaults && ' (기본값)'}</>;
}

export function ApprovalContext({ revision }: { revision: Revision }) {
  const { user } = useSession();
  const { contentId, source, scenes } = revision;
  // 콘텐츠 갱신은 상위 화면이 맡는다. 검수 중인 버전과 일치하는 캐시만 함께 표시한다.
  const snapshot = useQueryClient().getQueryState<Content>(['content', user.userId, contentId]);
  const data = snapshot?.error ? undefined : snapshot?.data;
  const linked = source?.conversationId && source.messageId;
  const current = data?.currentRevision;
  const content = data?.contentId === contentId && current?.contentHash &&
    current.revisionId === revision.revisionId &&
    current.revisionNo === revision.revisionNo && current.contentHash === revision.contentHash ? data : null;
  const duration = seconds(scenes.reduce((sum, scene) => sum + scene.durationMs, 0));

  return (
    <section aria-label="승인 전 확인" className="min-w-0 rounded-xl bg-surface p-4 text-sm wrap-anywhere">
      <h4 className="text-base font-semibold">승인 전 확인</h4>
      <dl className="divide-y divide-line">
        <div className="py-3">
          <dt className="text-muted">소재</dt>
          <dd>{content?.topic.title || '소재를 확인할 수 없습니다.'}</dd>
          <dt className="mt-2 text-muted">대본 · 버전 {revision.revisionNo}</dt>
          <dd className="font-semibold">{revision.title}</dd>
          <dt className="sr-only">장면</dt>
          <dd>
            <details>
              <summary className="min-h-11 cursor-pointer py-3 font-medium text-accent">
                장면 {revision.sceneCount}개 · 목표 {duration} · 내용 보기
              </summary>
              <ol className="space-y-3">
                {scenes.map(scene => (
                  <li key={scene.sceneId} className="whitespace-pre-wrap">
                    <strong>장면 {scene.seq} · {seconds(scene.durationMs)}</strong>
                    <p>내레이션 · {scene.narration}</p>
                    <p>자막 · {scene.caption || '없음'}</p>
                    {scene.imagePrompt && <p>이미지 프롬프트 · {scene.imagePrompt}</p>}
                    {scene.videoPrompt && <p>영상 프롬프트 · {scene.videoPrompt}</p>}
                  </li>
                ))}
              </ol>
            </details>
          </dd>
        </div>
        <div className="py-3">
          <dt className="font-semibold">대본 출처와 근거</dt>
          <dd>{linked
            ? <>{source.sceneSeq === null ? '대본 전체' : `장면 ${source.sceneSeq}`} · {source.importedFrom ? '가져온 답변' : '대화 답변'} 연결</>
            : '연결된 대화 답변 없음'}</dd>
          <dd className="mt-1 text-muted">
            검증된 근거는 이 화면에서 확인할 수 없습니다.{' '}
            {linked ? '위의 ‘문장별 근거 살펴보기’에서 원문 후보를 확인하세요.' : '이 버전에서 대조할 원문 후보를 조회할 수 없습니다.'}
          </dd>
          <dd className="mt-1 font-medium">{UNLINKED_NOTICE}</dd>
        </div>
        <div className="py-3">
          <dt className="font-semibold">채널 제작 우선순위</dt>
          <dd>{content ? <ChannelPriority channelId={content.channelId} /> : '채널을 확인할 수 없습니다.'}</dd>
          <dt className="mt-2 font-semibold">제작 계획</dt>
          <dd>승인하면 위의 제작 우선순위가 이 대본에 고정됩니다. 두 제작안의 예상 사용량은 승인한 뒤 견줘 볼 수 있습니다.</dd>
          <dt className="mt-2 font-semibold">사용 한도</dt>
          <dd>승인한 뒤 대본 위의 ‘제작 계획 미리보기’에서 두 제작안이 지금 한도에 맞는지 확인할 수 있습니다.</dd>
        </div>
      </dl>
      <p className="border-t border-line pt-3 font-medium">대본과 장면만 승인합니다. 대본 승인만으로 제작이나 공개가 시작되지 않습니다.</p>
    </section>
  );
}
