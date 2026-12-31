'use client';

import { useQueryClient } from '@tanstack/react-query';
import Link from 'next/link';
import { useState } from 'react';
import { flushSync } from 'react-dom';
import { deleteAsset, getAsset, type ApiError, type Asset } from '@/api/client';
import { useSession } from '@/session/auth-gate';
import { UUID } from './asset-view';
import { ConfirmedAction } from './confirmed-action';
import { fileSize } from './file-parts';
import { StepHeading } from './focus';
import { alertBox, button } from './styles';

/** note 는 사용처를 없애는 방법, page 는 서버가 준 ID 로 열 수 있는 화면이다. */
type Use = { name: string; note?: string; page?: { path: string; label: string } };
type Reference = { kind: string; id: string };

const IN_USE: Record<string, Use> = {
  SCENE_VIDEO: {
    name: '장면 영상',
    note: "'장면 영상 만들기' 화면의 '이 장면 다시 만들기'로 연결을 풀 수 있습니다. 풀면 기존 렌더와 최종 영상 승인은 무효가 됩니다. 이전 대본이나 업로드 단계에 들어간 콘텐츠의 연결은 풀 수 없습니다",
  },
  MUSIC: { name: '음악으로 등록', page: { path: '/sounds/view', label: '음악' } },
  EFFECT: { name: '효과음으로 등록', page: { path: '/sounds/view', label: '효과음' } },
  RIGHTS_EVIDENCE: { name: '음악·효과음의 권리 증빙' },
  ASSET_RIGHTS: {
    name: '이 영상의 이용 권리 기록',
    note: '기록은 지울 수 없어 이 영상도 지울 수 없습니다. 권리를 거둬도 같습니다',
  },
  ASSET_RIGHTS_EVIDENCE: { name: '가져온 영상의 권리 증빙', note: '권리 기록은 지울 수 없어 증빙으로 쓴 이미지도 지울 수 없습니다' },
  SOUND_PLAN: { name: '대본의 소리 계획' },
  NARRATION_LINE: { name: '줄 음성' },
  CLAIM_EVIDENCE: { name: '조사 근거 자료' },
  RENDER_OUTPUT: { name: '완성본' },
  SCRIPT_APPROVAL_CONTEXT: { name: '이 파일을 쓰는 대본의 승인' },
  APPROVED_CONTENT_CONTEXT: { name: '승인된 콘텐츠', page: { path: '/contents/view', label: '승인된 콘텐츠' } },
  PUBLISHED_CONTENT_CONTEXT: { name: '공개한 콘텐츠', page: { path: '/contents/view', label: '공개한 콘텐츠' } },
};

const UNVERIFIED: Record<string, Use> = {
  ACTIVE_RENDER: {
    name: '끝나지 않은 최종 합성 작업',
    note: '작업이 실패하거나 취소되면 다시 지울 수 있습니다. 완성본이 만들어지면 이 파일은 지울 수 없습니다',
    page: { path: '/jobs/view', label: '합성 작업' },
  },
  RENDER_INPUT_UNVERIFIED: { name: '이 파일을 올린 뒤 만든 완성본', note: '완성본에 썼을 수 있어 계속 보관합니다' },
  APPROVED_MEDIA_UNVERIFIED: {
    name: '이 파일을 올린 뒤 합성·검수·공개 단계에 들어간 콘텐츠',
    page: { path: '/contents/view', label: '확인할 콘텐츠' },
  },
};

const KEPT = '지우지 않았습니다. 파일은 그대로 있습니다';
const REFERENCE = '/references/';
const referencesIn = ({ details }: ApiError): Reference[] =>
  details.flatMap(({ path, reason }) => (path.startsWith(REFERENCE) ? [{ kind: path.slice(REFERENCE.length), id: reason }] : []));

/** 화면에서 파일이 없어진 이유. CONFIRMED 는 응답을 잃은 뒤 다시 읽으니 없었던 것이다. */
export type Gone = 'DELETED' | 'CONFIRMED' | 'MISSING';

export function AssetDelete({ asset, onGone }: { asset: Asset; onGone: (gone: Gone) => void }) {
  const { user: { userId } } = useSession();
  const client = useQueryClient();
  const [references, setReferences] = useState<Reference[]>([]);
  /** 응답을 잃은 뒤 다시 읽어 파일이 남아 있는 것을 봤다. */
  const [remains, setRemains] = useState(false);
  /** 저장소를 쓸 수 없거나 삭제가 꺼져 있다. 서버 문구의 '다시 시도합니다'는 삭제에 맞지 않아 보이지 않는다. */
  const [unavailable, setUnavailable] = useState(false);
  const { assetId, channelId, sourceMode, sourceNote, sizeBytes } = asset;

  if (sourceMode !== 'MANUAL_IMPORT') return <p className="text-sm text-muted">앱이 만든 파일은 여기서 지울 수 없습니다</p>;

  async function send(csrfToken: string): Promise<Gone | Reference[]> {
    setReferences([]);
    setRemains(false);
    setUnavailable(false);
    try {
      await deleteAsset(assetId, csrfToken);
      return 'DELETED';
    } catch (failure) {
      const error = failure as ApiError;
      if (error.code === 'RESOURCE_NOT_FOUND') return 'MISSING';
      const found = error.code === 'ASSET_STATE_CONFLICT' ? referencesIn(error) : [];
      if (found.length > 0) return found;
      if (error.code === 'STORAGE_UNAVAILABLE') {
        setUnavailable(true);
        return [];
      }
      if (error.outcomeUnknown) return checkLost(error);
      throw error;
    }
  }

  /** 지우는 요청은 다시 보내지 않고 파일이 남았는지만 한 번 읽는다. */
  async function checkLost(lost: ApiError): Promise<Gone> {
    try {
      await getAsset(assetId, new AbortController().signal);
    } catch (failure) {
      const error = failure as ApiError;
      if (error.status === 401) throw error;
      if (error.code === 'RESOURCE_NOT_FOUND') return 'CONFIRMED';
      throw lost;
    }
    setRemains(true);
    throw lost;
  }

  function finish(result: Gone | Reference[]) {
    if (typeof result !== 'string') return setReferences(result);
    // 상세 화면을 먼저 내려야 비운 조회가 지운 파일을 다시 요청하지 않는다
    flushSync(() => onGone(result));
    // 기다리는 동안 보관함으로 옮겼으면 떠 있는 목록을 다시 읽게 한다. removeQueries 는 떠 있는 화면에 알리지 않는다
    for (const queryKey of [
      ['asset', userId, assetId],
      ['asset-content', userId, assetId],
      ['assets', userId, channelId],
      ['storage-usage', userId, channelId],
    ]) void client.resetQueries({ queryKey });
  }

  function hint(error: ApiError) {
    if (error.code === 'CHANNEL_ACCESS_DENIED') return <p>채널 소유자만 지울 수 있습니다. 채널 소유자에게 요청하세요.</p>;
    if (!error.outcomeUnknown) return null;
    return remains ? (
      <p>지금은 파일이 남아 있습니다. 다시 지워도 두 번 지워지지 않습니다.</p>
    ) : (
      <p>파일이 남아 있는지도 확인하지 못했습니다. 연결을 먼저 확인하세요.</p>
    );
  }

  return (
    <>
      <ConfirmedAction label="파일 지우기" send={send} onSuccess={finish} onError={() => {}} hint={hint}>
        <p className="font-semibold wrap-anywhere">
          {sourceNote ?? '출처 메모 없음'} ({fileSize(sizeBytes)})
        </p>
        <p>지우면 되돌릴 수 없습니다. 목록과 저장 용량에서 바로 빠집니다.</p>
        <p>쓰이는 곳이 있으면 지우지 않고 어디인지 알려 드립니다.</p>
      </ConfirmedAction>
      {references.length > 0 && <Uses references={references} />}
      {unavailable && (
        <div role="alert" className={alertBox}>
          <p className="font-semibold text-danger">{KEPT}</p>
          <p>저장소를 쓸 수 없거나 이 서버에서 파일 삭제를 켜지 않은 상태입니다. 나중에 저절로 지워지지 않습니다. 운영 담당자에게 확인하세요.</p>
        </div>
      )}
    </>
  );
}

function Uses({ references }: { references: Reference[] }) {
  const found = (uses: Record<string, Use>) =>
    Object.entries(uses).map(([kind, use]) => ({ ...use, ids: references.flatMap((of) => (of.kind === kind ? [of.id] : [])) }));
  // 서버에 새 종류가 먼저 생길 수 있다
  const others = references.filter(({ kind }) => !Object.hasOwn(IN_USE, kind) && !Object.hasOwn(UNVERIFIED, kind));
  // 확인할 수 없는 곳은 서버가 종류마다 최근 하나만 준다. 전체 개수로 읽지 않게 개수를 보이지 않는다
  const groups: [title: string, uses: (Use & { ids: string[] })[], latest?: string][] = [
    ['쓰이는 곳', [...found(IN_USE), { name: '그 밖의 사용처', ids: others.map(({ id }) => id) }]],
    ['썼는지 확인할 수 없는 곳', found(UNVERIFIED), '종류마다 가장 최근 것만 보입니다'],
  ];
  return (
    <div role="alert" className={alertBox}>
      <p className="font-semibold text-danger">{KEPT}</p>
      {groups.map(([title, uses, latest]) => {
        const shown = uses.filter(({ ids }) => ids.length > 0);
        return shown.length > 0 && (
          <div key={title} className="flex w-full flex-col gap-2">
            <p className="font-semibold">{title}</p>
            {latest && <p className="text-sm text-muted">{latest}</p>}
            <ul aria-label={title} className="flex list-disc flex-col gap-2 pl-5">
              {shown.map(({ name, note, page, ids }) => (
                <li key={name}>
                  {name}{!latest && ` ${ids.length}건`}
                  {note && <p className="text-sm text-muted">{note}</p>}
                  {page && <UseLinks {...page} ids={ids.filter((id) => UUID.test(id))} />}
                </li>
              ))}
            </ul>
          </div>
        );
      })}
    </div>
  );
}

function UseLinks({ path, label, ids }: { path: string; label: string; ids: string[] }) {
  return (
    <div className="mt-1 flex flex-wrap gap-2 empty:hidden">
      {ids.map((id, index) => (
        <Link key={id} href={`${path}?id=${id}`} className={button}>
          {label} {ids.length > 1 && `${index + 1} `}열기
        </Link>
      ))}
    </div>
  );
}

const ENDINGS: Record<Gone, { title: string; text: string }> = {
  DELETED: { title: '파일을 지웠습니다', text: '목록과 저장 용량에서 빠졌습니다.' },
  CONFIRMED: { title: '파일이 더는 조회되지 않습니다', text: '응답은 받지 못했습니다. 파일이 지워졌거나 볼 권한이 없어졌습니다.' },
  MISSING: { title: '파일이 없습니다', text: '이미 지워졌거나 볼 권한이 없습니다.' },
};

export function AssetGone({ gone, channelId }: { gone: Gone; channelId: string }) {
  const { title, text } = ENDINGS[gone];
  return (
    <>
      <StepHeading>{title}</StepHeading>
      <p>{text}</p>
      <Link href={`/channels/files?id=${channelId}`} className={button}>
        이 채널의 파일 보관함
      </Link>
    </>
  );
}
