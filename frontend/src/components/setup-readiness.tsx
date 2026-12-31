'use client';

import { useQuery } from '@tanstack/react-query';
import Link from 'next/link';
import { useState } from 'react';
import { channelLabels } from '@/api/channel-names';
import { getProductionSettings, type ProductionSettings, type ProductionSettingsValues, type ProviderConnection } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { button, input, sectionHeading } from './styles';
import { useChannels } from './use-channels';

export type VoiceSource = NonNullable<ProductionSettingsValues['voiceSource']>;
/** 음성 방식을 부르는 이름. 설정, 요약, 승인 화면이 함께 쓴다. */
export const VOICES: Record<VoiceSource, string> = {
  SCENE_VIDEO: '장면 영상에 든 목소리',
  APP_SPEECH: '앱이 만드는 음성',
};

/** 승인에 고정할 음성을 한 줄로 적는다. 음색은 앱이 음성을 만들 때만 쓴다. */
export const voiceName = (source: VoiceSource, voiceId: string | null) =>
  source === 'APP_SPEECH' ? `${VOICES[source]} · 음색 ${voiceId ?? '없음'}` : VOICES[source];

const action = 'inline-flex min-h-11 items-center font-medium text-accent underline underline-offset-4';

export function SetupReadiness({ connection, failed }: { connection?: ProviderConnection; failed: boolean }) {
  const connected = connection?.status === 'CONNECTED';
  const unknown = failed ? '확인 실패' : '확인 중';
  const account = !connection ? unknown : connected ? '연결 완료' :
    connection.status === 'RELOGIN_REQUIRED' ? '재로그인 필요' : '로그인 필요';
  const consent = !connection ? unknown : !connected ? '연결 후 확인' :
    connection.scheduledUseConsentedAt ? '동의 완료' : '미동의';
  return (
    <section aria-labelledby="setup" className="flex flex-col gap-3 rounded-xl bg-surface p-4">
      <h2 id="setup" className={sectionHeading}>첫 설정 확인</h2>
      <ul className="divide-y divide-line">
        <li className="flex flex-wrap items-center justify-between gap-x-3">
          <span>ChatGPT 연결 · <strong>{account}</strong></span>
          <a className={action} href="#chatgpt">{!connection || connected ? '연결 확인' : '로그인하기'}</a>
        </li>
        <li className="flex flex-wrap items-center justify-between gap-x-3">
          <span>예약 작업 동의 · <strong>{consent}</strong></span>
          <a className={action} href={connected ? '#scheduled-use' : '#chatgpt'}>
            {connected ? '동의 관리' : '연결 확인부터'}
          </a>
        </li>
        <li className="flex flex-col gap-2 pt-3">
          <ChannelSetup />
        </li>
      </ul>
      <p className="text-sm text-muted">
        구독 없이도 대본을 붙여넣고 직접 편집할 수 있습니다. <Link href="/scripts" className={action}>대본 짜기로 이동</Link>
      </p>
    </section>
  );
}

function ChannelSetup() {
  const channels = useChannels();
  const [selected, setSelected] = useState('');
  const choices = channelLabels(channels.data?.pages.flatMap((page) => page.items) ?? []);
  const id = selected || choices[0]?.channel.channelId;
  if (channels.isPending) return <p>제작 설정 · 채널 확인 중</p>;
  if (channels.error) return (
    <div>제작 설정 · 채널 확인 실패{' '}
      <button type="button" className={action} onClick={() => void channels.refetch()}>채널 다시 읽기</button>
    </div>
  );
  if (choices.length === 0 && !channels.hasNextPage) return (
    <div>제작 설정 · 채널 없음 <Link href="/channels" className={action}>채널 목록 열기</Link></div>
  );
  const available = choices.some(({ channel }) => channel.channelId === id);
  return (
    <>
      <label className="flex min-w-0 flex-col gap-1 font-medium">
        제작 설정을 확인할 채널
        <select className={input} value={available ? id : ''} onChange={(event) => setSelected(event.target.value)}>
          {!available && <option value="" disabled>채널을 선택하세요</option>}
          {choices.map(({ channel, label }) => <option key={channel.channelId} value={channel.channelId}>{label}</option>)}
        </select>
      </label>
      {channels.hasNextPage && (
        <button type="button" className={button} disabled={channels.isFetching} onClick={() => void channels.fetchNextPage()}>
          채널 더 보기
        </button>
      )}
      {available && <ChannelStatus channelId={id} />}
    </>
  );
}

export function useSettings(channelId: string, refetchOnMount: boolean, enabled = true) {
  const { user } = useSession();
  const queryKey = ['production-settings', user.userId, channelId];
  const queryFn = ({ signal }: { signal: AbortSignal }) => getProductionSettings(channelId, signal);
  const query = useQuery({ queryKey, queryFn, refetchOnMount, enabled });
  return { queryKey, queryFn, ...query };
}

function ChannelStatus({ channelId }: { channelId: string }) {
  const { data, error, refetch } = useSettings(channelId, true);
  return (
    <div className="flex flex-wrap items-center justify-between gap-x-3">
      <div aria-live="polite">
        {error ? (
          <div>제작 설정 · 확인 실패{' '}
            <button type="button" className={action} onClick={() => void refetch()}>설정 다시 읽기</button>
          </div>
        ) : data ? <ProductionStatus saved={data} /> : <p>제작 설정 · 확인 중</p>}
      </div>
      <Link href={`/channels/settings?id=${channelId}`} className={action}>제작 설정 열기</Link>
    </div>
  );
}

/** 저장된 설정만 요약한다. 예약 동의와 실제 실행 여부는 이 응답으로 판단하지 않는다. */
export function ProductionStatus({ saved }: { saved: ProductionSettings }) {
  const { settings, usingDefaults, voiceSourceChosen } = saved;
  const speech = settings.voiceSource === 'APP_SPEECH';
  const state = usingDefaults ? '기본값 사용 중' : speech && !settings.voiceId ? '음색 선택 필요' : '저장한 값 사용 중';
  return (
    <div>
      <p>제작 설정 · <strong>{state}</strong></p>
      <p className="text-sm text-muted">
        {!voiceSourceChosen && '음성 방식 고르지 않음 · 지금은 '}
        {settings.voiceSource && VOICES[settings.voiceSource]} ·{' '}
        {speech && (settings.voiceId ? '음색 지정 · ' : '대본 승인 전 음색 ID 필요 · ')}
        {settings.discoveryTime ? `소재 수집 ${settings.discoveryTime} (${saved.zoneId})` : '예약 수집 시각 미설정'}
      </p>
    </div>
  );
}
