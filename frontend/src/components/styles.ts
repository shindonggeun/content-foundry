// 터치 영역은 44px(min-h-11) 이상, 입력 글자는 16px(text-base) 이상이다. 더 작으면 iOS 가 화면을 확대한다
const control = 'min-h-11 rounded-lg px-4 text-base';
// 폰에서는 폭을 채우고, 넓은 화면에서는 글자만큼만 차지한다
const action = `${control} inline-flex items-center justify-center font-medium transition-colors sm:w-fit disabled:opacity-50`;

export const page = 'mx-auto flex w-full max-w-2xl flex-col gap-5 px-4 py-6 lg:max-w-3xl lg:px-8 lg:pt-12';
export const heading = 'text-2xl font-bold tracking-tight';
export const sectionHeading = 'text-lg font-semibold';
export const button = `${action} bg-surface hover:bg-surface-strong`;
export const primaryButton = `${action} bg-accent text-on-accent hover:opacity-90`;
/** 여럿 가운데 하나를 고르는 버튼. 색을 못 봐도 채운 정도로 구분된다. */
export const choiceButton = `${action} bg-surface hover:bg-surface-strong aria-pressed:bg-ink aria-pressed:text-page`;
export const input = `${control} w-full border border-control bg-page aria-invalid:border-danger`;

/** 목록은 상자 대신 선으로 나눈다. */
export const rows = 'flex flex-col divide-y divide-line border-y border-line';
export const row = 'relative flex flex-col gap-1 py-4';
/** 행 어디를 눌러도 열린다. 행에 relative 가 있어야 한다. min-w-0 이 없으면 띄어쓰기 없는 긴 제목이 화면을 넓힌다. */
export const rowLink = 'min-w-0 text-base font-semibold break-words after:absolute after:inset-0 hover:text-accent';
export const section = 'flex flex-col gap-4 border-t border-line pt-6';
/** 안의 버튼은 옅은 빨강에 묻히지 않게 바탕색으로 채운다. */
export const alertBox = '[--color-surface:var(--color-page)] flex flex-col items-start gap-2 rounded-lg bg-danger-soft p-4 break-words';

const badgeShape = 'inline-block w-fit shrink-0 rounded-md px-2 py-0.5 text-sm font-medium';
export const badge = `${badgeShape} bg-surface text-muted`;
export const dangerBadge = `${badgeShape} bg-danger-soft text-danger`;
