// 「无 AI 能力」最小桩服务：用于冒烟验证 V3-1 的 llmUnsupported 三面板降级路径。
// 行为：/ 与 /fireescape.html 吐灰度页；/state 吐合法 JSON；/command 返回 ok；
// 其余路径（含 /llm/*）与老式一体化引擎一致 → HTTP 200 + 首页 HTML（非 JSON）。
// 用法: node noai-stub.mjs <port> <pageHtmlPath>
import http from 'node:http';
import fs from 'node:fs';
import path from 'node:path';

const port = Number(process.argv[2] || 18203);
const pagePath = process.argv[3] || path.resolve(import.meta.dirname, '..', 'dist', 'fireescape.html');
const pageHtml = fs.readFileSync(pagePath, 'utf8');
const CORS = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'Content-Type',
  'Access-Control-Allow-Methods': 'GET,POST,OPTIONS'
};

const srv = http.createServer((req, res) => {
  const url = (req.url || '/').split('?')[0];
  if (req.method === 'OPTIONS') {
    res.writeHead(204, CORS);
    res.end();
    return;
  }
  if (url === '/' || url === '/fireescape.html' || url === '/index.html') {
    res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', ...CORS });
    res.end(pageHtml);
    return;
  }
  if (url === '/state') {
    const body = JSON.stringify({
      step: 0, currentTime: 0, active: 3, total: 3, escaped: 0, deadFire: 0, deadSmoke: 0,
      width: 10, height: 8, depth: 1, terminated: false
    });
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', ...CORS });
    res.end(body);
    return;
  }
  if (url === '/command') {
    res.writeHead(200, { 'Content-Type': 'application/json; charset=utf-8', ...CORS });
    res.end(JSON.stringify({ ok: true }));
    return;
  }
  // 未知路径（含 /llm/*）→ 回退首页 HTML（200），与没有 AI 能力的一体化引擎一致
  res.writeHead(200, { 'Content-Type': 'text/html; charset=utf-8', ...CORS });
  res.end('<!DOCTYPE html><html><body>fallback</body></html>');
});
srv.listen(port, '127.0.0.1', () => console.log('[noai-stub] listening on ' + port));