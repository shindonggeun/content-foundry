/**
 * 운영자가 재료를 바꿔 풀 수 있는 거절 이유. 뜻은 docs/media-and-publication.md 에 있고 Kotlin 의 RenderProblemCode 와 같다.
 * TIMELINE_INVALID 와 OUTPUT_INVALID 는 이유를 나누지 않은 나머지다.
 */
export type ProblemCode =
  | 'INPUT_FILE_UNUSABLE' | 'SCENE_VIDEO_SHORT' | 'SCENE_VOICE_MISSING' | 'SCENE_VOICE_CUT' | 'VOICE_UNDER_MUSIC' | 'CAPTION_OVERFLOW'
  | 'TIMELINE_INVALID'
  | 'VIDEO_SILENT' | 'PEAK_TOO_HIGH' | 'BLACK_SCREEN' | 'OUTPUT_INVALID';

export interface Problem {
  readonly code: ProblemCode;
  /** 1부터 센 장면 번호. 영상 전체의 문제거나 장면을 모르면 없다. */
  readonly sceneNo?: number;
  /** VOICE_UNDER_MUSIC 에서 음악을 더 낮춰야 하는 크기. 0.1 LU 로 올림한다. 재지 못했으면 없다. */
  readonly shortLu?: number;
  /** 대본 문구가 섞일 수 있어 DB 와 애플리케이션 로그에 넣지 않는다. */
  readonly message: string;
}

/** 거절 이유를 코드까지 담은 오류. */
export class ProblemsError extends Error {
  readonly problems: readonly Problem[];

  constructor(message: string, problems: readonly Problem[], options?: ErrorOptions) {
    super(message, options);
    this.problems = problems;
  }
}

/** 디스크가 찼거나 FFmpeg 이 강제로 끝났으면 입력의 문제가 아니다. */
export function isEnvironmentFailure(error: unknown): boolean {
  if (!(error instanceof Error)) return false;
  const {errno, signal, cause} = error as NodeJS.ErrnoException & {signal?: string};
  return typeof errno === 'number' || Boolean(signal) || isEnvironmentFailure(cause);
}

/** 원인을 남겨야 디스크 부족이나 강제로 끝난 FFmpeg 을 거절과 구별한다. */
export function unusableFile(cause: unknown, sceneNo?: number): ProblemsError {
  const message = cause instanceof Error ? cause.message : String(cause);
  return new ProblemsError(message, [{code: 'INPUT_FILE_UNUSABLE', sceneNo, message}], {cause});
}

/** 코드를 붙이지 않은 오류는 이유를 나누지 않은 것이다. */
export const problemsOf = (error: unknown): readonly Problem[] =>
  error instanceof ProblemsError ? error.problems
    : [{code: 'TIMELINE_INVALID', message: error instanceof Error ? error.message : String(error)}];
