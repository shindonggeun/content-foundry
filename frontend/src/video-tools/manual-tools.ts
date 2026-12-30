import { ApiError } from '@/api/client';
import type { VideoTool, VideoToolInfo } from '@/api/video-tools';

const manualTools = {
  GOOGLE_FLOW: { name: 'Flow', url: 'https://labs.google/fx/tools/flow' },
  MUSE: { name: 'Muse', url: 'https://www.meta.ai/' },
} as const;

export function manualTool(tool: VideoTool) {
  return tool === 'MUSE' || tool === 'GOOGLE_FLOW' ? manualTools[tool] : undefined;
}

export const seconds = (ms: number) => `${ms / 1000}초`;

export function toolProblem(info: VideoToolInfo, durationMs?: number): string | null {
  if (!info.enabled || !info.manual || !manualTool(info.tool)) return '아직 연결되지 않은 도구입니다.';
  if (!info.aspectRatios.includes('9:16')) return '세로 9:16 영상을 지원하지 않습니다.';
  const { minDurationMs: min, maxDurationMs: max } = info;
  if (min === null || max === null) return '지원 길이를 확인할 수 없습니다.';
  if (durationMs !== undefined && (durationMs < min || durationMs > max)) {
    return `지원 길이 ${seconds(min)}~${seconds(max)}. 장면 길이를 수정하거나 다른 도구를 고르세요.`;
  }
  return null;
}

export function videoError(error: ApiError): string {
  if (error.status === 409) return '다른 곳에서 먼저 바꿨습니다. 현재 선택을 확인한 뒤 다시 적용하세요.';
  if (error.status === 403 && error.code !== 'CSRF_TOKEN_INVALID') return '채널에서 도구를 변경할 권한을 확인하세요.';
  if (error.status === 404) return '현재 대본의 장면을 찾을 수 없습니다. 최신 대본을 다시 확인하세요.';
  return error.details.map(({ reason }) => reason).join(' ') || error.message;
}
