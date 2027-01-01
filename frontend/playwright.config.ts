import { defineConfig } from '@playwright/test';

const baseURL = 'http://127.0.0.1:3000';
// files.spec.ts 가 띄우는 가짜 API 에 붙는 화면. 실제 API 의 저장소는 꺼져 있을 수 있다
const fakeStorageURL = 'http://127.0.0.1:3001';
// 그 화면이 보는 가짜 API 를 18081 에 여는 시험. 같은 포트라 한 번에 한 파일만 돈다
const fakeApiTests = /\/(conversations|files|jobs|security|sounds)\.spec\.ts$/;

// API 는 밖에서 띄워 둔다. 다른 주소면 API_ORIGIN 으로 알리고, 화면은 먼저 `npm run build` 로 빌드한다
export default defineConfig({
  testDir: './e2e',
  // 시험마다 자기 채널을 만들어 쓴다. 계정의 설정처럼 함께 쓰는 것은 한 파일에서만 바꾼다
  workers: 2,
  projects: [
    { name: 'fake-api', testMatch: fakeApiTests, workers: 1 },
    { name: 'app', testIgnore: fakeApiTests },
  ],
  forbidOnly: Boolean(process.env.CI),
  reporter: 'list',
  use: {
    baseURL,
    viewport: { width: 360, height: 740 },
    // trace 에는 비밀번호와 세션 쿠키가 그대로 남는다
    trace: 'off',
    screenshot: 'only-on-failure',
    launchOptions: { executablePath: process.env.PLAYWRIGHT_CHROMIUM },
  },
  webServer: [
    { command: 'npm run start', url: `${baseURL}/channels`, reuseExistingServer: false },
    {
      command: 'npx next start -H 127.0.0.1 -p 3001',
      url: `${fakeStorageURL}/channels`,
      env: { API_ORIGIN: 'http://127.0.0.1:18081' },
      reuseExistingServer: false,
    },
  ],
});
