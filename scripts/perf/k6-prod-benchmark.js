import http from 'k6/http'
import { check, sleep } from 'k6'
import { Trend } from 'k6/metrics'

const readDuration = new Trend('mugsun_read_duration', true)
const writeDuration = new Trend('mugsun_write_duration', true)

const BASE = __ENV.K6_BASE_URL || 'http://127.0.0.1:8080'
const TOKEN = __ENV.K6_AUTH_TOKEN || ''

export const options = {
  stages: [
    { duration: '5s', target: 15 },
    { duration: '20s', target: 25 },
    { duration: '5s', target: 0 }
  ],
  thresholds: {
    http_req_failed: ['rate<0.005'],
    mugsun_read_duration: ['p(95)<300'],
    mugsun_write_duration: ['p(95)<500']
  }
}

const headers = {
  Authorization: TOKEN,
  'Tenant-Id': '000000',
  'Content-Type': 'application/json'
}

const READ_URLS = [
  '/system/oper-log/page?pageNum=1&pageSize=20',
  '/system/api-log/page?pageNum=1&pageSize=20',
  '/system/login-log/page?pageNum=1&pageSize=20',
  '/system/user/page?pageNum=1&pageSize=20',
  '/system/post/page?pageNum=1&pageSize=20',
  '/system/workbench/overview'
]

export default function () {
  // 1. 读压测（14.7 万行高频分页与工作台汇总）
  const url = READ_URLS[(__VU + __ITER) % READ_URLS.length]
  const r = http.get(`${BASE}${url}`, { headers })
  readDuration.add(r.timings.duration)
  check(r, {
    'read HTTP 200': (res) => res.status === 200,
    'read biz 200': (res) => {
      try {
        return JSON.parse(res.body).code === 200
      } catch {
        return false
      }
    }
  })

  // 2. 写压测（每 6 轮插删 1 条隔离压测岗位，避免污染业务数据）
  if (__ITER % 6 === 0) {
    const uniq = `K6_${__VU}_${__ITER}_${Date.now() % 100000}`
    const w = http.post(
      `${BASE}/system/post/submit`,
      JSON.stringify({
        postCode: uniq,
        postName: `压测岗位_${uniq}`,
        category: 'manage',
        sort: 99,
        status: 1
      }),
      { headers }
    )
    writeDuration.add(w.timings.duration)
    let createdId = null
    check(w, {
      'write HTTP 200': (res) => res.status === 200,
      'write biz 200': (res) => {
        try {
          const j = JSON.parse(res.body)
          if (j.code === 200 && j.data && j.data.id) createdId = j.data.id
          return j.code === 200
        } catch {
          return false
        }
      }
    })
    if (createdId) {
      const del = http.post(`${BASE}/system/post/remove`, JSON.stringify([createdId]), { headers })
      writeDuration.add(del.timings.duration)
      check(del, { 'cleanup HTTP 200': (res) => res.status === 200 })
    }
  }

  sleep(0.05)
}
