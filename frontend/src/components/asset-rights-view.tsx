'use client';

import { useQuery, useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useSearchParams } from 'next/navigation';
import { useEffect, useRef, useState, type ReactNode } from 'react';
import {
  confirmAssetRights,
  getAsset,
  getAssetRights,
  type ApiError,
  type Asset,
  type AssetRights,
} from '@/api/client';
import { KIND_NAMES } from '@/files/formats';
import { rightsMemory, takesRights, videoBody, videoDraft } from '@/files/rights';
import { useSession } from '@/session/auth-gate';
import { recordOf } from '@/sounds/track';
import { Preview, UUID } from './asset-view';
import { ErrorNotice } from './error-notice';
import { localTime, RIGHTS } from './file-parts';
import { RightsCopy } from './rights-copy';
import { useAssetRights } from './rights-entry';
import { RightsForm } from './rights-form';
import { Facts, openFile, RightsBadge, RightsDisclaimer, RightsFacts, seconds, type RightsNames } from './sound-parts';
import { alertBox, button, heading, sectionHeading } from './styles';
import { useChannelName, useRightsRole } from './use-channels';
import { useNow } from './use-now';

const NAMES: RightsNames = {
  toolName: '만든 도구',
  licenseName: '이용 조건의 이름',
  source: '이용 조건을 본 곳',
};

export function AssetRightsView() {
  const assetId = useSearchParams()?.get('id') ?? '';
  return (
    <>
      <h1 className={heading}>영상의 이용 권리</h1>
      {UUID.test(assetId) ? (
        <File key={assetId} assetId={assetId} />
      ) : (
        <>
          <p>파일을 찾을 수 없습니다. 주소를 확인하세요</p>
          <Link href="/channels" className={button}>
            채널 목록
          </Link>
        </>
      )}
    </>
  );
}

function File({ assetId }: { assetId: string }) {
  const { user } = useSession();
  const { data: asset, error, refetch } = useQuery({
    queryKey: ['asset', user.userId, assetId],
    queryFn: ({ signal }) => getAsset(assetId, signal),
    refetchOnWindowFocus: false,
  });
  // 기록하던 입력을 잃지 않게, 읽어 둔 파일이 있으면 다시 읽다 실패해도 남긴다. 실패는 권리 조회가 알린다
  if (error && !asset) return <Failed error={error} retry={() => void refetch()} />;
  if (!asset) return <p role="status">파일을 불러오는 중입니다</p>;
  if (asset.assetId !== assetId) return <p role="alert">파일을 찾을 수 없습니다.</p>;
  return (
    <>
      <About asset={asset} />
      {takesRights(asset) ? <Record asset={asset} /> : <NotRecorded asset={asset} />}
      <Link href={`/channels/files?id=${asset.channelId}`} className={button}>
        이 채널의 파일 보관함
      </Link>
    </>
  );
}

/** keep 은 읽어 둔 내용이 아직 화면에 있다는 뜻이다. 그때는 404 도 잠깐의 일일 수 있어 다시 읽을 길을 둔다. */
type FailedProps = { error: ApiError; retry: () => void; keep?: boolean; children?: ReactNode };

function Failed({ error, retry, keep = false, children }: FailedProps) {
  return (
    <ErrorNotice error={error}>
      {children}
      {(keep || error.status !== 404) && (
        <button type="button" className={button} onClick={retry}>
          다시 시도
        </button>
      )}
    </ErrorNotice>
  );
}

function About({ asset }: { asset: Asset }) {
  const nameOfChannel = useChannelName(asset.channelId);
  return (
    <>
      {asset.kind === 'VIDEO' && asset.status === 'READY' && <Preview asset={asset} linkable={false} />}
      <Facts
        facts={[
          ['출처 메모', asset.sourceNote ?? '없음'],
          ...(asset.durationMs === null ? [] : [['길이', seconds(asset.durationMs)] as [string, string]]),
          ['채널', nameOfChannel],
          ...(asset.readyAt === null ? [] : [['확정', localTime(asset.readyAt)] as [string, string]]),
          [
            '파일',
            <Link key="file" href={`/files/view?id=${asset.assetId}`} className={openFile}>
              파일 열기
            </Link>,
          ],
        ]}
      />
    </>
  );
}

/** 서버가 받지 않는 파일이다. 어디로 가야 하는지 알린다. */
function NotRecorded({ asset: { kind, sourceMode, status, channelId } }: { asset: Asset }) {
  if (kind === 'AUDIO') {
    return (
      <>
        <p>소리의 이용 권리는 음악이나 효과음으로 등록한 뒤 그 화면에서 기록합니다.</p>
        <Link href={`/channels/sounds?id=${channelId}`} className={button}>
          이 채널의 음악과 효과음
        </Link>
      </>
    );
  }
  if (kind !== 'VIDEO') return <p>이용 권리는 가져온 영상에만 기록합니다. 이 파일의 종류는 {KIND_NAMES[kind]}입니다.</p>;
  if (sourceMode !== 'MANUAL_IMPORT') {
    return (
      <>
        <p>앱이 만든 영상에는 이용 권리를 기록할 수 없습니다. 공개할 영상에는 장면마다 직접 가져온 영상을 연결하세요.</p>
        <Link href={`/channels/contents?id=${channelId}`} className={button}>
          이 채널의 콘텐츠
        </Link>
      </>
    );
  }
  if (status === 'EXPIRED') {
    return (
      <>
        <p>가져오기 기한이 지났습니다. 이 채널로 다시 가져오세요.</p>
        <Link href="/files" className={button}>
          파일 가져오기
        </Link>
      </>
    );
  }
  return <p>아직 확정하지 않은 영상입니다. 가져오기를 끝낸 뒤에 기록할 수 있습니다.</p>;
}

/** 이 화면에서 기록한 횟수와 마지막으로 남긴 기록. 기록할 때마다 폼을 새로 연다. */
type Recorded = { count: number; record: string | null };

function Record({ asset }: { asset: Asset }) {
  const { assetId, channelId } = asset;
  const { user } = useSession();
  const client = useQueryClient();
  const now = useNow();
  const { data, error, refetch, queryKey } = useAssetRights(asset);
  // 조회와 같은 곳에 둔다. 아래에 두면 새로 여는 폼이 한 번은 앞의 기록을 기준으로 삼는다
  const [recorded, setRecorded] = useState<Recorded>({ count: 0, record: null });
  const memory = rightsMemory(client);
  const here = `${user.userId}/${channelId}`;
  /** 권한이 없다는 답을 받았다. 역할을 읽은 뒤에 권한이 바뀌었을 수 있어 역할과 따로 본다. */
  const [refused, setRefused] = useState(() => memory.denied.has(here));
  const role = useRightsRole(channelId);
  const recent = memory.recent.get(here);
  const title = useRef<HTMLHeadingElement>(null);
  useEffect(() => {
    if (recorded.count > 0) title.current?.focus();
  }, [recorded.count]);

  // 읽어 둔 기록이 있으면 적던 입력과 결과를 모르는 요청의 확인을 남긴다
  if (error?.status === 404 && !data) {
    return (
      <div role="alert" className={alertBox}>
        <p>서버가 아직 이용 권리 기록을 제공하지 않거나 파일이 지워졌습니다. 지금은 기록할 수 없습니다.</p>
      </div>
    );
  }

  function finish(saved: AssetRights) {
    void client.invalidateQueries({ queryKey: ['asset', user.userId, assetId] });
    if (saved.rights?.decision === 'CLEARED') memory.recent.set(here, asset);
    else if (recent?.assetId === assetId) memory.recent.delete(here);
    setRecorded(({ count }) => ({ count: count + 1, record: recordOf(saved) }));
  }

  return (
    <>
      {error && (
        <Failed error={error} retry={() => void refetch()} keep={Boolean(data)}>
          {data && <p>최신 내용을 읽지 못해 앞서 읽은 내용을 보이고 있습니다.</p>}
        </Failed>
      )}
      {!data && !error && <p role="status">권리 기록을 불러오는 중입니다</p>}
      {data && (
        <>
          <section className="flex flex-col gap-4">
            <h2 ref={title} tabIndex={-1} className={sectionHeading}>
              마지막 권리 기록
            </h2>
            {/* 그 뒤 다른 사람이 남긴 기록을 내가 한 것으로 읽지 않게 한다 */}
            {recorded.count > 0 && recorded.record === recordOf(data) && (
              <>
                <p key={recorded.count} role="status">
                  기록했습니다
                </p>
                <Link href={`/channels/files?id=${channelId}&kind=VIDEO&rights=REVIEW_REQUIRED`} className={button}>
                  이 채널의 다른 영상 찾기
                </Link>
                <p className="text-sm text-muted">기한을 적어 확인한 영상도 그 목록에는 &ldquo;확인 안 됨&rdquo;으로 나옵니다.</p>
              </>
            )}
            <p>
              <RightsBadge rights={data.rights} now={now} />
            </p>
            {data.rights ? (
              <>
                <RightsFacts rights={data.rights} names={NAMES} />
                <p className="text-sm text-muted">
                  그 앞의 기록이 있으면 서버에 남아 있지만 아직 이 화면에서 볼 수 없습니다.
                </p>
              </>
            ) : (
              data.rightsStatus !== 'REVIEW_REQUIRED' && (
                <p>
                  파일에는 &ldquo;{RIGHTS[data.rightsStatus]}&rdquo;으로 적혀 있지만 사람이 확인한 기록이 없습니다.
                </p>
              )
            )}
            <RightsDisclaimer />
          </section>
          <RightsForm
            key={recorded.count}
            target={{
              id: assetId,
              channelId,
              queryKey,
              read: () => getAssetRights(assetId),
              send: (body, csrfToken, key) => confirmAssetRights(assetId, body, csrfToken, key),
              toDraft: videoDraft,
              toBody: videoBody,
              names: NAMES,
              sourceHint: '이용 조건을 읽은 주소나 이름. 500자까지',
              evidenceNote: '영상을 만든 도구의 이용 조건',
              warningOf: (decision, last) => {
                if (decision === 'NOT_PUBLISHABLE') {
                  return '이 영상이 든 완성본의 최종 영상 승인이 모두 끝나고, 승인하거나 공개할 수 없게 됩니다. 뒤에 다시 확인해도 앞의 승인은 살아나지 않습니다.';
                }
                return decision === 'CLEARED' && last?.decision === 'CLEARED'
                  ? '이미 확인한 영상입니다. 기한만 늘려도 새 기록이라, 이 영상이 든 완성본의 최종 영상 승인이 모두 끝나고 살아나지 않습니다.'
                  : null;
              },
              video: {
                withdrawing: '사용 불가(앞의 확인 거두기)',
                statement: '이용 조건을 직접 읽었고, 이 영상을 공개해도 된다고 내가 판단했습니다',
                copier: (props) => (
                  <RightsCopy {...props} asset={asset} recent={recent && recent.assetId !== assetId ? recent : null} now={now} />
                ),
                denied: refused || role.cannotRecord,
                deny: () => {
                  memory.denied.add(here);
                  setRefused(true);
                },
                reopen: () => {
                  memory.denied.delete(here);
                  setRefused(false);
                  void role.refetch();
                },
                rechecking: role.isFetching,
              },
            }}
            saved={data}
            now={now}
            onRecorded={finish}
          />
        </>
      )}
    </>
  );
}
