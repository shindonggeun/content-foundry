// 터치 영역은 44px(min-h-11) 이상, 입력 글자는 16px(text-base) 이상이다. 더 작으면 iOS 가 화면을 확대한다
const control = 'min-h-11 rounded-lg px-4 text-base';

export const page = 'mx-auto flex w-full max-w-2xl flex-col gap-4 px-4 py-6';
export const heading = 'text-xl font-semibold';
export const button = `${control} inline-flex items-center justify-center border border-line bg-panel disabled:opacity-60`;
export const primaryButton = `${control} inline-flex items-center justify-center bg-accent font-semibold text-on-accent disabled:opacity-60`;
export const input = `${control} w-full border border-line bg-panel aria-invalid:border-danger`;
