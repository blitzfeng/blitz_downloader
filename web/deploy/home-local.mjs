// 回环预览服务。只转发媒体库读请求，令牌与签名不落盘。
import http from 'node:http'
import https from 'node:https'
import { readFile } from 'node:fs/promises'

const nas = new URL(process.argv[2])
if (nas.protocol !== 'https:' || nas.username || nas.password || nas.href !== nas.origin + '/')
  throw Error('请指定 NAS HTTPS 源')
const local = '127.0.0.1:8732'
const origin = 'http://' + local
const server = http.createServer(async (req, res) => {
  const fail = (code = 403) => {
    if (!res.headersSent) res.writeHead(code)
    res.end()
  }
  const h = req.headers
  if (
    h.host !== local ||
    (h.origin && h.origin !== origin) ||
    !['same-origin', 'none', undefined].includes(h['sec-fetch-site'])
  )
    return fail()
  res.setHeader('Cache-Control', 'no-store')
  res.setHeader('Referrer-Policy', 'no-referrer')
  res.setHeader('X-Content-Type-Options', 'nosniff')
  res.setHeader(
    'Content-Security-Policy',
    "default-src 'self'; style-src 'self' 'unsafe-inline'; frame-ancestors 'none'; object-src 'none'",
  )
  try {
    const path = req.url
    const url = new URL(path, origin)
    if (url.origin !== origin || !path.startsWith('/') || path.startsWith('//')) return fail()
    const get = req.method === 'GET'
    if (get && path === '/') {
      res.writeHead(302, { location: nas.href })
      return res.end()
    }
    if (get && (path === '/library/' || /^\/library\/assets\/[\w-]+\.(css|js)$/.test(path))) {
      const name = path === '/library/' ? 'index.html' : path.slice(9)
      const content = await readFile(new URL('../dist-home/' + name, import.meta.url))
      res.setHeader(
        'Content-Type',
        name.endsWith('.js')
          ? 'text/javascript'
          : name.endsWith('.css')
            ? 'text/css'
            : 'text/html; charset=utf-8',
      )
      return res.end(content)
    }
    const api = get
      ? path === '/api/me'
      : req.method === 'POST' && ['/api/fs/get', '/api/fs/list', '/api/auth/login'].includes(path)
    const file =
      get && /^\/(d|p)\/(Media|Collections|\.blitz)\//.test(url.pathname) && url.searchParams.get('sign')
    if (!api && !file) return fail(404)
    const headers = {}
    let body
    if (api) {
      if (h.authorization) headers.authorization = h.authorization
      if (!get) {
        if (h.origin !== origin || h['content-type'] !== 'application/json') return fail()
        const parts = []
        let length = 0
        for await (const part of req) {
          if ((length += part.length) > 65536) return fail(413)
          parts.push(part)
        }
        const data = JSON.parse(Buffer.concat(parts))
        if (path.startsWith('/api/fs/')) {
          if (
            !/^\/(Media|Collections|\.blitz)\//.test(data.path) ||
            data.path.split('/').includes('..') ||
            data.refresh
          )
            return fail()
        }
        body = JSON.stringify(data)
        headers['content-type'] = 'application/json'
      }
    } else if (h.range) headers.range = h.range
    const upstream = https.request(
      nas.origin + path,
      { method: req.method, headers, timeout: 45000 },
      async (reply) => {
        try {
          const status = reply.statusCode
          if (status >= 300 && status < 400) {
            reply.resume()
            return fail(502)
          }
          if (path === '/api/fs/get' && status === 200) {
            const chunks = []
            for await (const chunk of reply) chunks.push(chunk)
            const result = JSON.parse(Buffer.concat(chunks))
            if (result.data?.raw_url) {
              const link = new URL(result.data.raw_url, nas)
              if (link.origin !== nas.origin || link.username || link.password) return fail()
              result.data.raw_url = link.pathname + link.search
            }
            res.setHeader('Content-Type', 'application/json')
            return res.end(JSON.stringify(result))
          }
          for (const key of [
            'content-type',
            'content-length',
            'content-range',
            'accept-ranges',
            'content-disposition',
          ])
            if (reply.headers[key]) res.setHeader(key, reply.headers[key])
          if (file && !/^(image|video|audio)\//.test(reply.headers['content-type'] || ''))
            res.setHeader('Content-Type', 'application/octet-stream')
          res.writeHead(status)
          reply.on('error', () => res.destroy()).pipe(res)
        } catch {
          fail(502)
        }
      },
    )
    upstream.on('timeout', () => upstream.destroy()).on('error', () => fail(502))
    res.on('close', () => upstream.destroy())
    upstream.end(body)
  } catch {
    fail(400)
  }
})
server.listen(8732, '127.0.0.1', () => console.log(origin + '/library/'))
