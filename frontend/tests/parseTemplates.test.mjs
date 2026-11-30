// 解析模板向导的纯逻辑契约（node:test，零依赖）。
// 这些函数决定「贴一行日志 → 选中哪个模板 / 字段怎么映射进平台契约」，
// 出错会让用户存下错误的解析规则，属于高风险纯函数。
import { test } from 'node:test'
import assert from 'node:assert/strict'

import {
  CONTRACT_FIELDS, PARSE_TEMPLATES, defaultMapping, detectTemplate, findTemplate, pickAlias, ruleCode,
} from '../src/utils/parseTemplates.js'

test('findTemplate 只认已知 key，未知返回 null', () => {
  assert.equal(findTemplate('nginx').key, 'nginx')
  assert.equal(findTemplate('NOPE'), null)
  assert.equal(findTemplate(''), null)
})

test('detectTemplate 识别 JSON 对象，但不把数组当 JSON 日志', () => {
  assert.equal(detectTemplate('{"ts":"2026-11-21T22:10:00+08:00","level":"INFO"}').key, 'json')
  assert.equal(detectTemplate('[1,2,3]'), null)
  // 伪 JSON（缺右括号）不能识别成 json：含日志级别时退到 java，无级别特征则识别不出
  assert.equal(detectTemplate('{"level":"INFO"').key, 'java')
  assert.equal(detectTemplate('{"a":1'), null)
})

test('detectTemplate 识别 nginx 访问日志', () => {
  const line = '10.1.1.20 - - [21/Nov/2026:22:10:00 +0800] "GET /api/orders?id=42 HTTP/1.1" 200 1234 "-" "curl/7.68.0"'
  assert.equal(detectTemplate(line).key, 'nginx')
})

test('detectTemplate 识别 logback 线程日志', () => {
  const line = '2026-11-21 22:10:00.123 [http-nio-8080-exec-3] INFO  c.s.i.order.OrderController - 开始处理订单'
  assert.equal(detectTemplate(line).key, 'java')
})

test('detectTemplate 识别 RFC3164 syslog', () => {
  const line = 'Nov 21 22:10:00 node-01 authpriv.warn sshd: Failed password for root from 10.1.1.9 port 22 ssh2'
  assert.equal(detectTemplate(line).key, 'syslog')
})

test('detectTemplate 识别键值对日志', () => {
  const line = 'ts=2026-11-21T22:10:00 level=INFO service=order-service msg="订单创建成功"'
  assert.equal(detectTemplate(line).key, 'kv')
})

test('detectTemplate 空串与无关文本返回 null', () => {
  assert.equal(detectTemplate(''), null)
  assert.equal(detectTemplate('   '), null)
  assert.equal(detectTemplate('随便一行没有结构的日志'), null)
})

test('pickAlias 大小写不敏感且按别名顺序取', () => {
  assert.equal(pickAlias({ Severity: 'WARN', Level: 'INFO' }, 'level'), 'Level')
  assert.equal(pickAlias({ Status_Code: 500 }, 'status'), 'Status_Code')
  assert.equal(pickAlias({ other: 1 }, 'level'), '')
})

test('pickAlias 别名缺失时用 fallback', () => {
  assert.equal(pickAlias({ code: 200 }, 'status', 'code'), 'code')
  assert.equal(pickAlias({}, 'message', 'msg'), '')
})

test('defaultMapping 把 status 标成 int，ts 归入 attrs.body_ts', () => {
  const fields = { Level: 'INFO', Service: 'order', msg: 'ok', status: '500', ts: '22:10:00' }
  const map = defaultMapping(fields, findTemplate('kv'))
  assert.equal(map.level, 'Level')
  assert.equal(map.source, 'Service')
  assert.equal(map.message, 'msg')
  assert.equal(map.status, 'status:int')
  assert.equal(map['attrs.body_ts'], 'ts')
  assert.equal(map['attrs.status'], undefined, 'status 已进契约字段，不应再重复进 attrs')
})

test('defaultMapping 保留模板已有 attrs，且不重复映射同一来源', () => {
  const tpl = findTemplate('nginx')
  const map = defaultMapping({ method: 'GET', custom: 'x', clientip: '10.0.0.1' }, tpl)
  assert.equal(map['attrs.method'], 'method')
  assert.equal(map['attrs.clientip'], 'clientip')
  assert.equal(map['attrs.custom'], 'custom')
  const sources = Object.values(map).map((v) => String(v).split(':')[0])
  assert.equal(new Set(sources).size, sources.length, '同一字段不得映射两次')
})

test('defaultMapping 对空字段返回模板自带 attrs 副本', () => {
  const tpl = findTemplate('syslog')
  const map = defaultMapping({}, tpl)
  assert.equal(map['attrs.facility'], 'facility')
  assert.equal(map['attrs.custom'], undefined)
})

test('ruleCode 生成可区分的 parser/rule 编号', () => {
  const a = ruleCode('nginx')
  const b = ruleCode('nginx')
  assert.ok(a.parser.startsWith('tpl-nginx-'))
  assert.ok(a.rule.startsWith('rule-nginx-'))
  assert.notEqual(a.parser, b.parser)
})

test('模板库契约完整：每个模板都有 key/name/sample/parser', () => {
  for (const t of PARSE_TEMPLATES) {
    assert.ok(t.key && t.name && t.sample && t.parser, `模板 ${t.key} 缺字段`)
    assert.ok(['grok', 'json', 'kv'].includes(t.parser.type), `模板 ${t.key} 解析类型未知`)
  }
  assert.deepEqual(CONTRACT_FIELDS.map((f) => f.key), ['level', 'source', 'host', 'message', 'status'])
})
