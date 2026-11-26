import { test } from 'node:test'
import assert from 'node:assert/strict'
import {
  formatCount,
  formatDateTime,
  formatTrendLabel,
  isoWeekBounds,
  levelLabel,
  pct,
  sentClass,
  shortPath,
  statusLabel,
  trendNote
} from '../src/utils/display.mjs'

function dash(v) {
  return v === null || v === undefined || v === '' ? '—' : v
}

test('null price and psi display as dash', () => {
  assert.equal(dash(null), '—')
  assert.equal(dash(undefined), '—')
  assert.equal(dash(0), 0)
})

test('pct returns null when total is 0 or a zero string, avoiding NaN', () => {
  assert.equal(pct(0, 0), null)
  assert.equal(pct(0, '0'), null)
  assert.equal(pct(3, 0), null)
  assert.equal(pct(421, 421), 100)
  assert.equal(pct('1', '4'), 25)
})

test('shortPath shows ancestors only and does not repeat the leaf tag', () => {
  assert.equal(shortPath('产品 / 气味体验 / 气味体验评价 / 气味体验正向'), '产品 / 气味体验 / 气味体验评价')
  assert.equal(shortPath('产品 / 气味体验'), '产品')
  assert.equal(shortPath('气味体验正向'), '—')
  assert.equal(shortPath(''), '—')
})

test('sentClass uses sentiment labels and tolerates numeric polarity', () => {
  assert.equal(sentClass('好评'), 'good')
  assert.equal(sentClass('差评'), 'bad')
  assert.equal(sentClass('中评'), 'mid')
  assert.equal(sentClass(1), 'good')
  assert.equal(sentClass(-1), 'bad')
  assert.equal(sentClass(0), 'mid')
})

test('formatDateTime drops milliseconds and uses a space separator', () => {
  assert.equal(formatDateTime('2026-11-13T11:04:39.489946'), '2026-11-13 11:04')
  assert.equal(formatDateTime('2026-11-13 11:04:39.248532'), '2026-11-13 11:04')
  assert.equal(formatDateTime('2026-11-12'), '2026-11-12')
  assert.equal(formatDateTime(null), '—')
})

test('level and status labels are translated to Chinese', () => {
  assert.equal(levelLabel('HIGH'), '高')
  assert.equal(levelLabel('MEDIUM'), '中')
  assert.equal(levelLabel('LOW'), '低')
  assert.equal(statusLabel('RESOLVED'), '已解决')
  assert.equal(statusLabel('NEW'), '待核查')
})

test('formatCount thousand-separates numeric strings', () => {
  assert.equal(formatCount(5400), '5,400')
  assert.equal(formatCount('5400'), '5,400')
  assert.equal(formatCount(null), '—')
})

test('week axis labels become date ranges and mark incomplete weeks', () => {
  assert.deepEqual(isoWeekBounds('2026-W42'), { start: '2026-10-12', end: '2026-10-18' })
  assert.equal(
    formatTrendLabel('2026-W42', 'week', '2026-10-15', '2026-11-13'),
    '10-15至10-18（不足一周）'
  )
  assert.equal(
    formatTrendLabel('2026-W43', 'week', '2026-10-15', '2026-11-13'),
    '10-19至10-25'
  )
  assert.equal(
    formatTrendLabel('2026-W46', 'week', '2026-10-15', '2026-11-13'),
    '11-09至11-13（不足一周）'
  )
  assert.equal(formatTrendLabel('2026-10-15', 'day', '2026-10-15', '2026-11-13'), '2026-10-15')
})

test('trend note follows the selected period', () => {
  assert.match(trendNote('day'), /按日展示/)
  assert.match(trendNote('week'), /按周汇总/)
  assert.match(trendNote('month'), /按月汇总/)
  assert.equal(trendNote('week').includes('默认按周汇总'), false)
})
