import Link from 'next/link';
import type { Content } from '@/api/conversations';
import { primaryButton, sectionHeading } from './styles';

type Step = '영상 제작 준비' | '영상 제작 중' | '대본·장면' | '영상 검수' | '검수 완료' | '진행 중단';
type Guide = { step: Step; note: string; label: string; href: string };

function guideFor({ state, channelId, contentId, currentRevision }: Content): Guide {
  const jobs = `/channels/jobs?id=${channelId}`;
  const draft = `/channels/conversations?id=${channelId}&draft=1&content=${contentId}`;
  const check = (step: Step, note: string): Guide => ({ step, note, label: '작업 내역 확인', href: jobs });
  const making = { step: '영상 제작 중' as const, label: '진행 상황 확인', href: `/contents/first-review?id=${contentId}#approval` };
  const reviewing = { step: '영상 검수' as const, href: `/contents/final-review?id=${contentId}` };
  switch (state) {
    case 'DRAFT':
    case 'RESEARCH_READY':
    case 'CLAIMS_VERIFIED':
    case 'SCRIPT_READY':
      return {
        step: '대본·장면',
        note: currentRevision
          ? '저장한 대본을 아래에서 읽어 보세요. 고칠 부분이 있으면 작업실에서 대본 전체나 한 장면을 수정하고, 다 읽었으면 대본 아래에서 검수를 요청하세요.'
          : '주제를 바탕으로 대본을 작성하세요. ChatGPT를 연결하지 않아도 요청을 복사하고 외부 답변을 가져올 수 있습니다.',
        label: currentRevision ? '대본·장면 수정하기' : '대본 작성하기',
        href: draft,
      };
    case 'AWAITING_SCRIPT_REVIEW':
      return currentRevision ? {
        step: '대본·장면', note: '대본과 각 장면을 읽고 변경 사항을 확인한 뒤 승인하거나 반려하세요.',
        label: '대본 검수하기', href: '#script',
      } : check('대본·장면', '검수할 대본이 보이지 않습니다. 작업 내역에서 진행 상황을 확인하세요.');
    case 'ASSETS_PENDING':
      return check('영상 제작 준비', '대본을 승인했습니다. 영상에 필요한 파일을 준비하는 단계입니다. 대본 승인만으로 시작되는 작업은 없습니다. 완성본을 반려했으면 아래의 ‘앞의 완성본과 결정 보기’에서 이유를 볼 수 있습니다.');
    case 'RENDER_READY':
      return { ...making, note: '완성본 제작을 접수했습니다. 합성이 시작됐는지, 멈췄으면 무엇을 해야 하는지 확인하세요.' };
    case 'RENDERING':
      return { ...making, note: '장면을 한 편의 영상으로 합치는 단계입니다. 합성이 멈춰도 이 상태로 남으니 진행 상황을 확인하세요.' };
    case 'REVIEW_REQUIRED':
      return { ...reviewing, label: '완성본 확인하기', note: '완성된 영상을 확인할 차례입니다. 끝까지 보고 승인하거나 반려하세요.' };
    case 'APPROVED':
      // 권리나 근거가 바뀌면 상태는 그대로인데 승인이 끝난다
      return { ...reviewing, label: '승인 상태 확인하기', note: '완성본을 승인한 영상입니다. 그 뒤 권리나 근거가 바뀌면 승인이 끝나니 아직 유효한지 확인하세요. 업로드와 공개는 아직 할 수 없습니다.' };
    case 'UPLOAD_PRIVATE_PENDING':
    case 'PRIVATE_UPLOADED':
    case 'PUBLISH_APPROVAL_REQUIRED':
    case 'SCHEDULED':
    case 'PUBLISHED':
      return check('검수 완료', '영상 검수가 끝났습니다. 아래 상태와 작업 내역에서 이후 진행 상황을 확인하세요.');
    case 'CORRECTION_REQUIRED':
      return check('진행 중단', '수정이 필요합니다. 작업 내역을 확인하고 채널 관리자에게 수정할 부분을 알려 주세요.');
    case 'BLOCKED':
      return check('진행 중단', '제작이 멈췄습니다. 작업을 열어 차단 사유와 오류 코드를 확인하세요.');
    case 'CANCELLED':
      return {
        step: '진행 중단', note: '이 영상의 제작은 취소되었습니다. 다른 주제로 새로 시작할 수 있습니다.',
        label: '새 주제 입력', href: `/contents/new?channel=${channelId}`,
      };
  }
}

export function VideoGuide({ content }: { content: Content }) {
  const { step, note, label, href } = guideFor(content);
  const reviewed = step === '검수 완료';
  const scriptDone = reviewed || step === '영상 제작 준비' || step === '영상 제작 중' || step === '영상 검수';
  return (
    <section aria-label="영상 제작 안내" className="flex flex-col gap-3 rounded-xl bg-surface p-4">
      <div className="grid grid-cols-3 gap-2 text-sm">
        {['주제', '대본·장면', '영상 검수'].map((title, index) => {
          const done = index === 0 || (index === 1 ? scriptDone : reviewed);
          return (
            <span key={title} aria-current={title === step ? 'step' : undefined}
              className={`border-t-4 pt-2 ${done || title === step ? 'border-accent' : 'border-line text-muted'}`}>
              {title}
              <span className="block font-semibold">{done ? '완료' : title === step ? '현재' : step === '진행 중단' ? '확인 필요' : '대기'}</span>
            </span>
          );
        })}
      </div>
      <h2 className={sectionHeading}>{step === '대본·장면' || step === '영상 검수' ? '다음 할 일' : step}</h2>
      <p>{note}</p>
      <Link className={primaryButton} href={href}>{label}</Link>
    </section>
  );
}
