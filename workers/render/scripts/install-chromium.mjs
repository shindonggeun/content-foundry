import assert from 'node:assert/strict';
import {execFileSync} from 'node:child_process';
import {mkdirSync, writeFileSync} from 'node:fs';
import {createRequire} from 'node:module';
import {basename, dirname, join} from 'node:path';
import {fileURLToPath} from 'node:url';

/**
 * 이미지를 만들 때 미리 받은 Chromium 을 Remotion 이 찾는 자리에 푼다. 공개 API 는 직접 내려받기만 하고 해시를
 * 확인하지 않아 내부 모듈을 쓴다. Remotion 을 올린 뒤 render.Dockerfile 을 고치지 않았으면 여기서 실패한다.
 */
const [archive, version] = process.argv.slice(2);
const workerDir = fileURLToPath(new URL('../', import.meta.url));
const {getRevisionInfo} = createRequire(import.meta.url)(
  join(workerDir, 'node_modules/@remotion/renderer/dist/browser/BrowserFetcher.js'),
);
const revision = () => getRevisionInfo({chromeMode: 'headless-shell', version: null});

const {folderPath, url} = revision();
assert(url.includes(`-${version}.zip`), `Remotion expects ${url}, but the image pins Chromium ${version}`);
mkdirSync(folderPath, {recursive: true});
execFileSync('unzip', ['-q', archive, '-d', folderPath]);
const versionFolder = dirname(folderPath);
writeFileSync(join(versionFolder, 'VERSION'), basename(versionFolder));

const {local, executablePath} = revision();
assert(local, `Remotion does not find Chromium at ${executablePath}`);
console.log(`Chromium ${version}: ${executablePath}`);
