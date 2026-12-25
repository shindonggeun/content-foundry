import type { NextConfig } from 'next';

const securityHeaders = [
  {
    key: 'Content-Security-Policy',
    // script-src 는 두지 않는다. nonce 를 쓰려면 요청마다 HTML 을 만들어야 하는데 모든 화면은 정적이다
    value: "frame-ancestors 'none'; base-uri 'self'; form-action 'self'; object-src 'none'; connect-src 'self'",
  },
  { key: 'X-Content-Type-Options', value: 'nosniff' },
  { key: 'Referrer-Policy', value: 'same-origin' },
];

const nextConfig: NextConfig = {
  poweredByHeader: false,
  // 압축을 켜면 프록시를 지나는 SSE(#22)가 버퍼에 모였다가 한꺼번에 도착한다
  compress: false,
  // 둘 다 끄지 않으면 next dev 가 web/AGENTS.md 를 만들어 저장소 지침과 섞인다
  agentRules: false,
  experimental: { agentUpgrade: false },
  headers: async () => [{ source: '/:path*', headers: securityHeaders }],
};

export default nextConfig;
