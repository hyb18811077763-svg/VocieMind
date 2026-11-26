#!/usr/bin/env python3
"""把美妆演示评论的发布时间重新分布，让按周/按日趋势有起伏。

只改 publishedAt（以及正文里的「使用记录：MM-DD」日期戳），
不改条数、skuId、情感、标签、正文观点。

用法：
    python3 scripts/reshape-beauty-demo-distribution.py --dry-run   # 只自检，不写文件
    python3 scripts/reshape-beauty-demo-distribution.py             # 写回 01-results.jsonl
"""

from __future__ import annotations

import argparse
import collections
import json
import re
import sys
from datetime import datetime, timedelta, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
JSONL = ROOT / "backend/src/main/resources/demo/beauty/01-results.jsonl"

SKU_A = "beauty-demo-0-a"              # 演示护肤精华A：最后三天锁定
SKU_FOUNDATION_A = "beauty-demo-1-a"   # 演示粉底液A：承担 W44 质量下滑
SENTIMENTS = ("POSITIVE", "NEUTRAL", "NEGATIVE")

# 每天（上海业务日）的好评/中评/差评条数。合计 = 4021 / 540 / 839。
DAILY = {
    "2026-10-15": (90, 12, 8),
    "2026-10-16": (106, 14, 10),
    "2026-10-17": (113, 16, 11),
    "2026-10-18": (112, 16, 12),
    "2026-10-19": (158, 20, 22),
    "2026-10-20": (188, 25, 27),
    "2026-10-21": (219, 29, 32),
    "2026-10-22": (235, 31, 34),
    "2026-10-23": (203, 27, 30),
    "2026-10-24": (171, 23, 26),
    "2026-10-25": (135, 21, 24),
    "2026-10-26": (143, 15, 12),
    "2026-10-27": (113, 15, 62),
    "2026-10-28": (125, 15, 70),
    "2026-10-29": (121, 15, 64),
    "2026-10-30": (123, 15, 42),
    "2026-10-31": (117, 15, 28),
    "2026-11-01": (98, 16, 36),
    "2026-11-02": (115, 17, 18),
    "2026-11-03": (114, 17, 19),
    "2026-11-04": (125, 17, 18),
    "2026-11-05": (133, 17, 20),
    "2026-11-06": (125, 17, 18),
    "2026-11-07": (125, 17, 18),
    "2026-11-08": (118, 16, 16),
    "2026-11-09": (120, 18, 12),
    "2026-11-10": (118, 18, 14),
    "2026-11-11": (117, 16, 47),
    "2026-11-12": (116, 15, 49),
    "2026-11-13": (125, 15, 40),
}

WEEK_TARGET = {
    "2026-W42": (520, 421, 58, 41),
    "2026-W43": (1680, 1309, 176, 195),
    "2026-W44": (1260, 840, 106, 314),
    "2026-W45": (1100, 855, 118, 127),
    "2026-W46": (840, 596, 82, 162),
}

# 精华A 最后三天：每天 30 条 = 9 好 / 3 中 / 18 差
LOCKED_DAYS = {
    "2026-11-11": (9, 3, 18),
    "2026-11-12": (9, 3, 18),
    "2026-11-13": (9, 3, 18),
}

FOUNDATION_DIP_DAYS = ["2026-10-27", "2026-10-28", "2026-10-29", "2026-10-30", "2026-10-31"]
FOUNDATION_DIP_MIN = 82

STAMP = re.compile(r"(使用记录[：:]\s*)(\d{2}-\d{2})")


def week_key(day: str) -> str:
    d = datetime.strptime(day, "%Y-%m-%d").date()
    y, w, _ = d.isocalendar()
    return f"{y}-W{w:02d}"


def split(amount: int, weights: dict[str, float]) -> dict[str, int]:
    """把 amount 按 weights 比例拆成整数，总和严格等于 amount。"""
    total = sum(weights.values())
    if amount == 0:
        return {k: 0 for k in weights}
    if total <= 0:
        raise SystemExit("权重全为 0，无法拆分")
    raw = {k: amount * v / total for k, v in weights.items()}
    out = {k: int(raw[k]) for k in raw}
    left = amount - sum(out.values())
    for k in sorted(raw, key=lambda x: raw[x] - out[x], reverse=True):
        if left <= 0:
            break
        out[k] += 1
        left -= 1
    if left != 0:  # 理论上不会发生
        raise SystemExit(f"拆分未对齐：剩 {left}")
    return out


def allocate(sentiment_index: int, supply: dict[str, int]) -> dict[str, list[str]]:
    days = list(DAILY)
    skus = list(supply)
    weeks = sorted({week_key(d) for d in days})
    week_days = {w: [d for d in days if week_key(d) == w] for w in weeks}

    # ---- 固定位置：精华A 最后三天、粉底液A 谷底 ----
    fixed_sku_day: dict[str, dict[str, int]] = {d: collections.Counter() for d in days}
    for day, lock in LOCKED_DAYS.items():
        fixed_sku_day[day][SKU_A] += lock[sentiment_index]

    if sentiment_index == 2:
        placed = split(FOUNDATION_DIP_MIN, {d: DAILY[d][2] for d in FOUNDATION_DIP_DAYS})
        for day, cnt in placed.items():
            fixed_sku_day[day][SKU_FOUNDATION_A] += cnt

    fixed_week = {s: collections.Counter() for s in skus}
    for day in days:
        for sku, cnt in fixed_sku_day[day].items():
            fixed_week[sku][week_key(day)] += cnt

    residual_day = {d: DAILY[d][sentiment_index] - sum(fixed_sku_day[d].values()) for d in days}
    residual_week = {w: sum(residual_day[d] for d in week_days[w]) for w in weeks}
    if any(v < 0 for v in residual_day.values()):
        raise SystemExit("固定位置超过当天条数")

    rem_supply = {s: supply[s] - sum(fixed_week[s].values()) for s in skus}
    if any(v < 0 for v in rem_supply.values()):
        raise SystemExit(f"固定位置超过 SKU 配额：{rem_supply}")
    if sum(rem_supply.values()) != sum(residual_week.values()):
        raise SystemExit("周/日剩余条数与 SKU 配额不匹配")

    # ---- 第一层：SKU × 周 ----
    alloc_week = {s: {} for s in skus}
    for s in skus:
        part = split(rem_supply[s], residual_week)
        for w, c in part.items():
            alloc_week[s][w] = c

    col = {w: sum(alloc_week[s][w] for s in skus) for w in weeks}
    for _ in range(10000):
        over = [w for w in weeks if col[w] > residual_week[w]]
        under = [w for w in weeks if col[w] < residual_week[w]]
        if not over and not under:
            break
        w1, w2 = over[0], under[0]
        moved = False
        for s in skus:
            if alloc_week[s][w1] > 0:
                alloc_week[s][w1] -= 1
                alloc_week[s][w2] += 1
                col[w1] -= 1
                col[w2] += 1
                moved = True
                break
        if not moved:
            raise SystemExit("周配平失败")
    else:
        raise SystemExit("周配平迭代超限")

    # ---- 第二层：周内 SKU × 天（锁定的最后三天对精华A 不开放）----
    assigned: dict[str, list[str]] = {}
    for w in weeks:
        week_skus = {s: alloc_week[s][w] for s in skus}
        cell = {s: {d: 0 for d in week_days[w]} for s in skus}
        for s in skus:
            allowed = {d: residual_day[d] for d in week_days[w] if not (d in LOCKED_DAYS and s == SKU_A)}
            if week_skus[s] and not allowed:
                raise SystemExit(f"{s} 在 {w} 无可分配的天")
            part = split(week_skus[s], allowed) if allowed else {}
            for d, c in part.items():
                cell[s][d] = c

        for _ in range(10000):
            col_d = {d: sum(cell[s][d] for s in skus) for d in week_days[w]}
            over = [d for d in week_days[w] if col_d[d] > residual_day[d]]
            under = [d for d in week_days[w] if col_d[d] < residual_day[d]]
            if not over and not under:
                break
            d1, d2 = over[0], under[0]
            moved = False
            for s in skus:
                if cell[s][d1] > 0 and not (d2 in LOCKED_DAYS and s == SKU_A):
                    cell[s][d1] -= 1
                    cell[s][d2] += 1
                    moved = True
                    break
            if not moved:
                raise SystemExit(f"{w} 日配平失败")
        else:
            raise SystemExit("日配平迭代超限")

        for d in week_days[w]:
            slots: list[str] = []
            for s in skus:
                slots += [s] * cell[s][d]
            for s, cnt in fixed_sku_day[d].items():
                slots += [s] * cnt
            if len(slots) != DAILY[d][sentiment_index]:
                raise SystemExit(f"{d} 条数 {len(slots)} != {DAILY[d][sentiment_index]}")
            assigned[d] = slots

    total = collections.Counter()
    for d in days:
        total.update(assigned[d])
    for s in skus:
        if total[s] != supply[s]:
            raise SystemExit(f"{s} 合计 {total[s]} != {supply[s]}")
    return assigned


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    rows = [json.loads(line) for line in JSONL.read_text(encoding="utf-8").splitlines() if line.strip()]
    if len(rows) != 5400:
        raise SystemExit(f"期望 5400 行，实际 {len(rows)}")

    by_sent = {s: [r for r in rows if r["sentiment"] == s] for s in SENTIMENTS}
    supply = {s: collections.Counter(r["skuId"] for r in by_sent[s]) for s in SENTIMENTS}
    for s in SENTIMENTS:
        print(f"供给 {s}: {dict(sorted(supply[s].items()))} 合计 {sum(supply[s].values())}")

    per_day_sku = {s: allocate(i, supply[s]) for i, s in enumerate(SENTIMENTS)}

    pools = {s: {sku: [r for r in by_sent[s] if r["skuId"] == sku] for sku in supply[s]} for s in SENTIMENTS}
    cursor = {s: {sku: 0 for sku in pools[s]} for s in SENTIMENTS}

    times = sorted({r["publishedAt"][11:19] for r in rows})
    day_rows: dict[str, list[dict]] = collections.defaultdict(list)

    for s in SENTIMENTS:
        for day in DAILY:
            for sku in per_day_sku[s][day]:
                lst = pools[s][sku]
                i = cursor[s][sku]
                if i >= len(lst):
                    raise SystemExit(f"{s} {sku} 分配超出供给")
                day_rows[day].append(lst[i])
                cursor[s][sku] = i + 1

    for s in pools:
        for sku, lst in pools[s].items():
            if cursor[s][sku] != len(lst):
                raise SystemExit(f"{s} {sku} 有 {len(lst) - cursor[s][sku]} 条未分配")

    for day, day_list in day_rows.items():
        if len(day_list) != sum(DAILY[day]):
            raise SystemExit(f"{day} 条数 {len(day_list)} != {sum(DAILY[day])}")
        for idx, row in enumerate(day_list):
            hhmmss = times[idx % len(times)]
            row["publishedAt"] = f"{day}T{hhmmss}.000Z"
            stamp = day[5:]
            for key in ("contentClean", "contentOriginal"):
                row[key] = STAMP.sub(lambda m: m.group(1) + stamp, row.get(key) or "")

    # ---------------- 自检 ----------------
    day_cnt = collections.Counter(r["publishedAt"][:10] for r in rows)
    week = collections.defaultdict(collections.Counter)
    sku_total = collections.Counter()
    for r in rows:
        d = r["publishedAt"][:10]
        week[week_key(d)][r["sentiment"]] += 1
        week[week_key(d)]["total"] += 1
        sku_total[r["skuId"]] += 1

    def psi(p: int, n: int) -> float:
        return (p - n) / (p + n) * 100 if (p + n) else 0.0

    print("\n每日（条数 / 好 / 中 / 差 / PSI）")
    for d in sorted(day_cnt):
        p, u, n = (sum(1 for r in rows if r["publishedAt"][:10] == d and r["sentiment"] == s) for s in SENTIMENTS)
        print(f"  {d}  {day_cnt[d]:4d}  {p:4d} {u:3d} {n:3d}  PSI {psi(p, n):6.2f}")

    print("\n每周（接口必须一致）")
    ok = True
    for w in sorted(week):
        v = week[w]
        t = WEEK_TARGET.get(w)
        got_psi = psi(v["POSITIVE"], v["NEGATIVE"])
        line = f"  {w} total={v['total']} P={v['POSITIVE']} U={v['NEUTRAL']} N={v['NEGATIVE']} PSI={got_psi:.2f}"
        if t:
            hit = (v["total"], v["POSITIVE"], v["NEUTRAL"], v["NEGATIVE"]) == t
            hit = hit and abs(got_psi - psi(t[1], t[3])) <= 0.01
            ok = ok and hit
            line += f"  目标 {t[0]}/{t[1]}/{t[2]}/{t[3]} PSI {psi(t[1], t[3]):.2f} -> {'OK' if hit else 'MISMATCH'}"
        print(line)

    print("\n每 SKU 总量")
    for sku, c in sorted(sku_total.items()):
        print(f"  {sku} {c}")

    print("\n精华A 最后三天")
    for d in ("2026-11-11", "2026-11-12", "2026-11-13"):
        cnt = collections.Counter(r["sentiment"] for r in rows if r["skuId"] == SKU_A and r["publishedAt"][:10] == d)
        print(f"  {d} total={sum(cnt.values())} P={cnt['POSITIVE']} U={cnt['NEUTRAL']} N={cnt['NEGATIVE']}")

    dip = sum(1 for r in rows if r["skuId"] == SKU_FOUNDATION_A and r["sentiment"] == "NEGATIVE"
              and r["publishedAt"][:10] in FOUNDATION_DIP_DAYS)
    print(f"\n粉底液A 10-27~10-31 差评 {dip} 条（要求 >= {FOUNDATION_DIP_MIN}）")

    same = [d for d in sorted(day_cnt) if day_cnt[d] == 180]
    print(f"当天 180 条的天数：{len(same)} -> {same}")

    if not ok:
        raise SystemExit("周目标不一致，未写文件")
    if dip < FOUNDATION_DIP_MIN:
        raise SystemExit("粉底液A 谷底差评不足")
    if any(c != 900 for c in sku_total.values()):
        raise SystemExit(f"SKU 总量不是 900：{dict(sku_total)}")

    if args.dry_run:
        print("\n[DRY RUN] 未写文件")
        return 0

    text = "\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\n"
    JSONL.write_text(text, encoding="utf-8")
    print(f"\n已写回 {JSONL}（{len(rows)} 行，{len(text.encode('utf-8'))} 字节）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
