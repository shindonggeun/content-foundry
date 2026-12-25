import { defineConfig } from '@playwright/test';

const baseURL = 'http://127.0.0.1:3000';

// API 는 밖에서 띄워 둔다. 다른 주소면 API_ORIGIN 으로 알리고, 화면은 먼저 `npm run build` 로 빌드한다
export default defineConfig({
  testDir: './e2e',
  workers: 1,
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
  webServer: { command: 'npm run start', url: `${baseURL}/channels`, reuseExistingServer: false },
});
