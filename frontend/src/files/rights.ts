import type { QueryClient } from '@tanstack/react-query';
import type { Asset, AssetRightsRecord } from '@/api/client';
import { dayOf, rightsBody, rightsDraft, tidy, type RightsBody, type RightsDraft, type RightsRecord } from '@/sounds/track';

/** 권리를 기록하는 파일은 가져와서 확정한 영상뿐이다. 서버도 나머지는 받지 않는다. */
export const takesRights = ({ kind, sourceMode, status }: Asset) =>
  kind === 'VIDEO' && sourceMode === 'MANUAL_IMPORT' && status === 'READY';

export const videoDraft = (last: RightsRecord | null): RightsDraft => ({
  ...rightsDraft(last),
  toolName: last?.toolName ?? '',
});

export function videoBody(draft: RightsDraft, last: RightsRecord | null): RightsBody {
  const body = rightsBody(draft);
  if (body.decision !== 'CLEARED') return body;
  return { ...body, toolName: tidy(draft.toolName ?? ''), lastRightsId: last?.rightsId ?? null };
}

/**
 * 다른 영상의 기록에서 채울 칸. 만료 시각이 하루의 중간이면 앞의 기한보다 길어지지 않게 그 전날로 줄인다. 이미 지난
 * 날이면 비운다. 메모는 그 영상에만 맞는 말일 수 있어 옮기지 않는다.
 */
export function copyOf(rights: AssetRightsRecord, now: number): Partial<RightsDraft> {
  const { toolName, licenseName, source, attributionText, evidenceAssetId, expiresAt } = rights;
  let lastDay = '';
  if (expiresAt !== null) {
    const expiry = new Date(expiresAt);
    lastDay = dayOf(new Date(expiry.getFullYear(), expiry.getMonth(), expiry.getDate() - 1).getTime());
    if (rights.expired || lastDay < dayOf(now)) lastDay = '';
  }
  return {
    toolName: toolName ?? '',
    licenseName: licenseName ?? '',
    source: source ?? '',
    attributionText: attributionText ?? '',
    evidenceAssetId: evidenceAssetId ?? '',
    lastDay,
  };
}

type Memory = {
  /** 기록할 권한이 없다는 답을 받은 채널. 역할을 주지 않는 이전 API 나, 역할을 읽은 뒤에 바뀐 권한도 여기에 남는다. */
  denied: Set<string>;
  /** 채널마다 이번에 사용 가능으로 기록한 마지막 영상. */
  recent: Map<string, Asset>;
};

const memories = new WeakMap<QueryClient, Memory>();

/** 화면을 옮겨 다니는 동안만 기억한다. 키는 사용자와 채널이다. 새로고침하면 사라진다. */
export function rightsMemory(client: QueryClient): Memory {
  let memory = memories.get(client);
  if (!memory) memories.set(client, (memory = { denied: new Set(), recent: new Map() }));
  return memory;
}
