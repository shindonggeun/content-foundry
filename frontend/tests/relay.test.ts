// @vitest-environment node
import { createServer, request, type IncomingMessage, type RequestListener, type Server } from 'node:http';
import { createServer as createTcpServer, type AddressInfo, type Server as TcpServer } from 'node:net';
import type { NextApiRequest, NextApiResponse } from 'next';
import { unstable_doesMiddlewareMatch as matches } from 'next/experimental/testing/server';
import { afterEach, describe, expect, it, vi } from 'vitest';
import { config } from '@/proxy';

const ID = '7d3c1a52-9b1e-4c6a-8f10-2b3c4d5e6f70';
const CONTENT = `/api/v1/assets/${ID}/content`;
const servers: (Server | TcpServer)[] = [];

afterEach(() => {
  vi.unstubAllEnvs();
  vi.resetModules();
  for (const server of servers.splice(0)) {
    server.close();
    if ('closeAllConnections' in server) server.closeAllConnections();
  }
});

async function listen(listener: RequestListener) {
  const server = createServer(listener);
  servers.push(server);
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  return { server, port: (server.address() as AddressInfo).port };
}

/** 받은 요청을 [api] 로 넘기는 화면 서버. Next 가 붙여 주는 query 와 status 만 흉내 낸다. */
async function web(api: RequestListener) {
  return webFor((await listen(api)).port);
}

async function webFor(port: number) {
  vi.stubEnv('API_ORIGIN', `http://127.0.0.1:${port}`);
  const { relay } = await import('@/server/relay');
  const front = await listen((req, res) => {
    const status = (code: number) => Object.assign(res, { statusCode: code });
    const nextReq = Object.assign(req, { query: { assetId: ID } }) as unknown as NextApiRequest;
    relay('content')(nextReq, Object.assign(res, { status }) as unknown as NextApiResponse);
  });
  return { ...front, apiPort: port };
}

const text = async (message: IncomingMessage) => {
  let all = '';
  for await (const chunk of message) all += chunk;
  return all;
};

function send(port: number, headers: Record<string, string | number>, body = '', path = CONTENT, method = 'PUT') {
  const sent = request({ host: '127.0.0.1', port, method, path, headers: { host: 'localhost:3000', ...headers } });
  const response = new Promise<IncomingMessage>((resolve, reject) => sent.on('response', resolve).on('error', reject));
  if (body) sent.write(body);
  return { sent, response };
}

describe('proxy.ts 가 빼는 경로', () => {
  it.each([CONTENT, `${CONTENT}?download`, `/api/v1/assets/${ID}/complete`])('%s 는 relay 가 맡는다', (url) => {
    expect(matches({ config, url })).toBe(false);
  });

  it.each([
    '/',
    '/files',
    '/_next/static/chunks/a.js',
    '/api/v1/assets/uploads',
    `/api/v1/assets/${ID}`,
    '/api/v1/assets/short/content',
    `/api/v1/assets/${ID}/contents`,
    `/api/v1/assets/${ID}/content/more`,
    `/api/v1/assets/${ID}/content%2F`,
    `/api/v1/assets/${ID}%2Fcontent`,
    `/api/v1/channels/${ID}/content`,
  ])('%s 는 그대로 proxy.ts 를 지난다', (url) => {
    expect(matches({ config, url })).toBe(true);
  });
});

describe('relay', () => {
  it('허용하지 않은 Host 는 API 에 보내지 않고 400 이다', async () => {
    const api = vi.fn<RequestListener>((_, res) => void res.end());
    const { port } = await web(api);
    const { sent, response } = send(port, { host: 'attacker.example:3000' });
    sent.end();
    expect((await response).statusCode).toBe(400);
    expect(api).not.toHaveBeenCalled();
  });

  it('계약에 없는 메서드는 API 에 보내지 않고 405 다', async () => {
    const api = vi.fn<RequestListener>((_, res) => void res.end());
    const { port } = await web(api);
    const { sent, response } = send(port, {}, '', CONTENT, 'DELETE');
    sent.end();
    const answer = await response;
    expect([answer.statusCode, answer.headers.allow]).toEqual([405, 'GET, HEAD, PUT']);
    expect(api).not.toHaveBeenCalled();
  });

  it('GET 에 붙은 본문도 길이를 알 수 있게 넘겨 다음 요청으로 읽히지 않는다', async () => {
    let raw = '';
    const api = createTcpServer((socket) =>
      socket.on('error', () => {}).on('data', (data) => {
        raw += data;
        if (raw.endsWith('0\r\n\r\n') || raw.endsWith('x: y\r\n\r\n')) {
          socket.end('HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n');
        }
      }),
    );
    servers.push(api);
    await new Promise<void>((resolve) => api.listen(0, '127.0.0.1', resolve));
    const { port } = await webFor((api.address() as AddressInfo).port);
    const inner = 'GET /actuator HTTP/1.1\r\nx: y\r\n\r\n';
    const { sent, response } = send(port, { 'transfer-encoding': 'chunked' }, inner, CONTENT, 'GET');
    sent.end();
    expect((await response).statusCode).toBe(200);
    expect(raw.toLowerCase()).toContain('transfer-encoding: chunked');
    expect(raw).toContain(`\r\n\r\n${inner.length.toString(16)}\r\n${inner}`);
  });

  it('본문과 헤더를 그대로 넘기고 Host 와 연결용 헤더만 바꾼다', async () => {
    const seen: Partial<IncomingMessage & { body: string }> = {};
    const { server, port, apiPort } = await web(async (req, res) => {
      Object.assign(seen, { url: req.url, headers: req.headers, body: await text(req) });
      res.writeHead(206, { 'Content-Security-Policy': 'sandbox', 'Content-Range': 'bytes 0-1/2' }).end('ok');
    });
    const headers = { 'content-length': 3, cookie: 'cf_session=a', 'x-csrf-token': 'b', te: 'trailers' };
    const { sent, response } = send(port, headers, 'abc', `${CONTENT}?download`);
    sent.end();
    const answer = await response;
    expect(answer.statusCode).toBe(206);
    expect(answer.headers).toMatchObject({ 'content-security-policy': 'sandbox', 'content-range': 'bytes 0-1/2' });
    expect(await text(answer)).toBe('ok');
    expect(seen).toMatchObject({ url: `${CONTENT}?download`, body: 'abc' });
    expect(seen.headers).toMatchObject({
      host: `127.0.0.1:${apiPort}`,
      'content-length': '3',
      cookie: 'cf_session=a',
      'x-csrf-token': 'b',
    });
    expect(seen.headers).not.toHaveProperty('te');
    // Node 의 기본값 5분으로는 API 가 받는 30분짜리 올리기가 끊긴다
    expect(server.requestTimeout).toBeGreaterThan(30 * 60_000);
  });

  it('본문을 다 받기 전에 거절한 이유를 돌려주고, 남은 본문을 읽어 연결을 다시 쓸 수 있게 한다', async () => {
    const { port } = await web((_, res) => void res.writeHead(422).end('이유'));
    // 소켓 버퍼에 다 들어가지 않는 크기여야 읽지 않았을 때 멈춘다
    const rest = Buffer.alloc(32 * 1024 * 1024);
    const { sent, response } = send(port, { 'content-length': 3 + rest.length }, 'abc');
    const answer = await response;
    expect(answer.statusCode).toBe(422);
    expect(await text(answer)).toBe('이유');
    await new Promise<void>((resolve) => sent.end(rest, resolve));
  });

  it('API 가 답 없이 끊으면 502, 답하다 끊으면 연결을 끊는다', async () => {
    const lost = await web((req) => void req.socket.destroy());
    const first = send(lost.port, { 'content-length': 3 }, 'abc');
    expect((await first.response).statusCode).toBe(502);

    vi.resetModules();
    const cut = await web((_, res) => {
      res.writeHead(200, { 'Content-Length': 10 }).write('abc', () => res.destroy());
    });
    const second = send(cut.port, { 'content-length': 3 }, 'abc');
    await expect(second.response.then(text)).rejects.toThrow();
  });

  it('브라우저가 끊으면 API 쪽도 끊는다', async () => {
    let closed: () => void = () => {};
    const apiClosed = new Promise<void>((resolve) => (closed = resolve));
    let received: () => void = () => {};
    const apiReceived = new Promise<void>((resolve) => (received = resolve));
    const { port } = await web((req) => {
      req.on('error', () => {}).on('close', closed).once('data', received);
    });
    const { sent, response } = send(port, { 'content-length': 1000 }, 'abc');
    response.catch(() => {});
    await apiReceived;
    sent.destroy();
    await apiClosed;
  });
});
