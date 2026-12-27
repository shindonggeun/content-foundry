import { request as httpRequest, type IncomingHttpHeaders, type OutgoingHttpHeaders, type Server } from 'node:http';
import { request as httpsRequest } from 'node:https';
import type { Socket } from 'node:net';
import type { NextApiRequest, NextApiResponse } from 'next';
import { apiOrigin, HOST_REJECTED, isAllowedHost } from './upstream';

/** API 는 한 번의 올리기를 30분까지 받는다. 그보다 먼저 끊지 않는다. */
const REQUEST_TIMEOUT_MS = 31 * 60_000;

/** 계약에 있는 메서드만 넘긴다. */
const METHODS = { content: ['GET', 'HEAD', 'PUT'], complete: ['POST'] };

/** 연결 하나에만 뜻이 있어 넘기지 않는 헤더. */
const HOP_BY_HOP = [
  'connection',
  'expect',
  'keep-alive',
  'proxy-authenticate',
  'proxy-authorization',
  'te',
  'trailer',
  'transfer-encoding',
  'upgrade',
];

const endToEnd = (headers: IncomingHttpHeaders) =>
  Object.fromEntries(Object.entries(headers).filter(([name]) => !HOP_BY_HOP.includes(name)));

/**
 * 파일 바이트를 메모리에 쌓지 않고 API 로 넘긴다. proxy.ts 의 rewrite 는 본문을 다 받을 때까지 쌓고 10MB 에서
 * 자르며 30초 동안 답이 없으면 끊는다. Route Handler 도 받는 쪽 속도에 맞추지 않아 파일 크기만큼 메모리를 쓴다.
 */
export const relay = (action: 'content' | 'complete') => (req: NextApiRequest, res: NextApiResponse) => {
  if (!isAllowedHost(req.headers.host)) {
    res.status(400).setHeader('Content-Type', 'text/plain; charset=utf-8').end(HOST_REJECTED);
    return;
  }
  if (!METHODS[action].includes(req.method ?? '')) {
    res.status(405).setHeader('Allow', METHODS[action].join(', ')).end();
    return;
  }
  // Node 는 요청 하나를 5분까지만 받고 408 로 끊는다. 서버 전체에 적용되지만 헤더를 받는 시간은 그대로 60초다
  (req.socket as Socket & { server: Server }).server.requestTimeout = REQUEST_TIMEOUT_MS;

  const target = new URL(apiOrigin);
  // req.url 을 그대로 쓰면 /../ 같은 모양이 다른 API 경로가 될 수 있다
  const search = /\?.*$/.exec(req.url ?? '')?.[0] ?? '';
  const headers: OutgoingHttpHeaders = { ...endToEnd(req.headers), host: target.host };
  // GET 은 이 헤더가 없으면 Node 가 본문을 길이 표시 없이 보내, API 가 본문을 다음 요청으로 읽을 수 있다
  if (req.headers['transfer-encoding']) headers['transfer-encoding'] = 'chunked';
  const upstream = (target.protocol === 'https:' ? httpsRequest : httpRequest)(target, {
    method: req.method,
    path: `/api/v1/assets/${encodeURIComponent(String(req.query.assetId))}/${action}${search}`,
    headers,
    // 연결을 다시 쓰면 API 가 막 닫은 연결로 보내다 실패할 수 있다
    agent: false,
  });

  let answered = false;
  upstream.on('response', (answer) => {
    answered = true;
    res.writeHead(answer.statusCode ?? 502, endToEnd(answer.headers));
    answer.pipe(res);
    // 길이를 채우지 못한 채 정상으로 끝난 것처럼 보이지 않게 한다
    answer.on('error', () => res.destroy());
  });
  // API 는 본문을 다 받기 전에 거절하고 연결을 닫기도 한다. 답이 이미 왔으면 끝까지 보내고, 오기 전에 끊기면 이유를 알 수 없어 502 다
  upstream.on('error', () => {
    if (!answered) res.status(502).setHeader('Content-Type', 'text/plain; charset=utf-8').end('API 에 연결하지 못했습니다\n');
  });
  // 거절되거나 끊겨 남은 본문은 읽어 버린다. 남겨 두면 브라우저가 같은 연결로 보낸 다음 요청이 그 뒤에서 멈춘다
  upstream.on('close', () => req.unpipe(upstream).resume());
  // 브라우저가 끊었으면 API 쪽도 끊는다
  res.on('close', () => upstream.destroy());
  // pipeline 은 API 가 먼저 닫으면 브라우저 연결까지 끊어 거절한 이유가 사라진다
  req.pipe(upstream);
};
