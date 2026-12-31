import { screen } from '@testing-library/react';
import { expect, test } from 'vitest';
import { ApprovalContext } from '@/jobs/approval-context';
import { NOT_REVIEWED, ScriptReview } from '@/jobs/script-review';
import { revision, withScript } from './content-helpers';
import { CHANNEL_ID, renderApp, reply, session, stubApi } from './helpers';

const settings = `GET /api/v1/channels/${CHANNEL_ID}/production-settings`;
const auth = { 'GET /api/v1/auth/session': () => reply(200, session()) };

test('현재 버전의 소재와 장면 출처를 연결하고 채널 기본값과 미제공 정보를 구분한다', async () => {
  const script = revision();
  script.source = {
    conversationId: 'conversation', messageId: 'message', sceneSeq: 2,
    template: null, provider: null, model: null, importedFrom: 'OTHER',
  };
  stubApi({ ...auth, [settings]: () => reply(200, {
    channelId: CHANNEL_ID, usingDefaults: true,
    settings: { productionModePriority: ['IMAGE_CENTRIC', 'AI_VIDEO_INCLUDED'] },
  }) });
  const { client, user } = renderApp(<ApprovalContext revision={script} />);
  client.setQueryData(['content', session().user.userId, script.contentId], withScript('문자 발명'));
  await screen.findByText('이미지 중심 → AI 영상 포함 (기본값)');
  screen.getByText('문자 발명');
  screen.getByText(script.title);
  screen.getByText('장면 2 · 가져온 답변 연결');
  screen.getByText(/검증된 근거는/);
  screen.getByText(/승인하면 위의 제작 우선순위가 이 대본에 고정됩니다/);
  screen.getByText(/승인한 뒤 대본 위의 ‘제작 계획 미리보기’에서/);
  screen.getByText(/대본 승인만으로 제작이나 공개가 시작되지 않습니다/);
  expect(screen.queryByText(/제공되지 않습니다/)).toBeNull();
  await user.click(screen.getByText(/장면 2개 · 목표 10.5초/));
  expect(screen.getByText(/첫 줄/).textContent).toContain('첫 줄\n둘째 줄');
  screen.getByText('자막 · <b>1443년</b>');
  screen.getByText('이미지 프롬프트 · 궁궐');
});

test('버전 해시가 다른 소재와 설정은 표시하지 않고 승인 권한을 추가하지 않는다', async () => {
  const script = { ...revision(), revisionNo: 1 };
  const api = stubApi(auth);
  const { client } = renderApp(
    <ScriptReview
      revision={script} version={1} channelId={CHANNEL_ID} canApprove={false} onRefresh={() => {}} onDenied={() => {}}
      memory={NOT_REVIEWED} onMemory={() => {}} onRejected={() => {}} focusedRef={{ current: null }}
    />,
  );
  client.setQueryData(['content', session().user.userId, script.contentId], withScript('다른 소재', {
    currentRevision: { ...script, contentHash: 'd'.repeat(64) },
  }));
  await screen.findByText('연결된 대화 답변 없음');
  screen.getByText('소재를 확인할 수 없습니다.');
  expect(screen.queryByText('다른 소재')).toBeNull();
  expect(screen.queryByRole('button', { name: '대본과 장면 승인' })).toBeNull();
  expect(api.callsTo(settings)).toHaveLength(0);
});

test('다른 채널의 제작 방식은 노출하지 않는다', async () => {
  stubApi({ ...auth, [settings]: () => reply(200, {
    channelId: 'other', settings: { productionModePriority: ['AI_VIDEO_INCLUDED'] },
  }) });
  const script = revision();
  const { client } = renderApp(<ApprovalContext revision={script} />);
  client.setQueryData(['content', session().user.userId, script.contentId], withScript('소재'));
  await screen.findByText('채널 설정을 확인할 수 없습니다.');
  expect(screen.queryByText(/AI 영상 포함/)).toBeNull();
});

test('설정 재조회 중과 접근 거부 뒤에는 저장된 우선순위를 숨긴다', async () => {
  let deny!: () => void;
  const response = new Promise<Response>(resolve => {
    deny = () => resolve(reply(403, { code: 'CHANNEL_ACCESS_DENIED', message: '권한 없음', details: [] }));
  });
  stubApi({ ...auth, [settings]: () => response });
  const script = revision();
  const { client } = renderApp(<ApprovalContext revision={script} />);
  client.setQueryData(['content', session().user.userId, script.contentId], withScript('소재'));
  client.setQueryData(['production-settings', session().user.userId, CHANNEL_ID], {
    channelId: CHANNEL_ID, settings: { productionModePriority: ['AI_VIDEO_INCLUDED'] },
  });
  await screen.findByText('채널 설정 확인 중');
  expect(screen.queryByText(/AI 영상 포함/)).toBeNull();
  deny();
  await screen.findByText('채널 설정을 확인할 수 없습니다.');
  expect(screen.queryByText(/AI 영상 포함/)).toBeNull();
});
