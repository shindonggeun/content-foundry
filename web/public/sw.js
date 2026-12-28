// fetch 를 듣지 않고 Cache API 를 쓰지 않는다. API 응답이나 화면을 저장하면 로그아웃한 뒤에도 기기에 남는다

const PAGE = /^\/notifications\/[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}$/;

const textOr = (value, fallback) => (typeof value === 'string' && value !== '' ? value : fallback);
const pathOr = (value, fallback) => (typeof value === 'string' && PAGE.test(value) ? value : fallback);

// 옛 버전이 떠 있는 탭을 기다리지 않고 바로 바꾼다
self.addEventListener('install', () => self.skipWaiting());

self.addEventListener('push', (event) => {
  let message = null;
  try {
    message = event.data?.json();
  } catch {
    // 깨진 본문이어도 띄운다. iOS 는 받고도 띄우지 않으면 권한을 거둔다
  }
  event.waitUntil(
    self.registration.showNotification(textOr(message?.title, 'Content Foundry'), {
      body: textOr(message?.body, '새 알림이 있습니다'),
      // 같은 알림이 두 번 와도 기기에서 겹친다
      tag: textOr(message?.tag, 'content-foundry'),
      icon: '/icon-192.png',
      data: { url: pathOr(message?.url, '/') },
    }),
  );
});

// 열려 있는 창을 찾아 옮기지 않고 새로 연다. 옮기면 쓰던 내용과 올리던 파일을 잃는다. 창이 하나인 설치 앱에서는
// 운영체제가 그 창을 옮길 수 있다
self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  event.waitUntil(self.clients.openWindow(pathOr(event.notification.data?.url, '/')));
});
