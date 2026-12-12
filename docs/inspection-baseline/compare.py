"""Validate the fixed workload before comparing healthy operations' queue times."""
import argparse
import csv
from collections import defaultdict
from pathlib import Path
from statistics import median


def summarize(path):
    rounds = defaultdict(list)
    with path.open(encoding="utf-8", newline="") as stream:
        for row in csv.DictReader(stream):
            rounds[row["group"], int(row["round"])].append(row)
    keys = [(group, n) for n in range(1, 4) for group in ("normal", "slow")]
    if list(rounds) != keys:
        raise ValueError(f"{path}: expected three interleaved pairs")

    print(path)
    print("group round n healthy p95_us round_us queue_peak rejected pending max_heap_bytes")
    p95 = defaultdict(list)
    order = None
    for (group, n), rows in rounds.items():
        expected = {("inspect", h) for h in range(40)} | {("operate", h) for h in range(10, 30)}
        tasks = [(r["task"], int(r["host"])) for r in rows]
        if len(tasks) != len(expected) or set(tasks) != expected or (order and tasks != order):
            raise ValueError(f"{group}/{n}: missing, reordered or duplicate task")
        order = tasks
        for r in rows:
            slow = group == "slow" and int(r["host"]) < 10
            if r["delay"] != ("slow" if slow else "normal"):
                raise ValueError(f"{group}/{n}: unexpected slow host set")
            if not 0 <= int(r["queue_us"]) <= int(r["round_us"]) or int(r["worker_heap_bytes"]) <= 0:
                raise ValueError(f"{group}/{n}: invalid time or heap")
        totals = {tuple(int(r[k]) for k in ("round_us", "queue_peak", "rejected", "pending")) for r in rows}
        if len(totals) != 1:
            raise ValueError(f"{group}/{n}: inconsistent counters")
        elapsed, peak, rejected, pending = totals.pop()
        if rejected or pending or not 0 <= peak <= 200:
            raise ValueError(f"{group}/{n}: rejected={rejected}, pending={pending}, peak={peak}")
        waits = sorted(int(r["queue_us"]) for r in rows if r["task"] == "operate")
        percentile = waits[(95 * len(waits) - 1) // 100]
        p95[group].append(percentile)
        heap = max(int(r["worker_heap_bytes"]) for r in rows)
        print(group, n, len(rows), len(waits), percentile, elapsed, peak, rejected, pending, heap)
    result = median(p95["normal"]), max(p95["normal"]), median(p95["slow"])
    print("normal_median_us, normal_max_us, slow_median_us =", result)
    # 同一次运行内慢组与正常组的差值，抵消跨机器、跨负载的整体偏移。
    print("slow_minus_normal_median_us =", result[2] - result[0])
    return result, order


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("sample", type=Path)
    parser.add_argument("--baseline", type=Path)
    args = parser.parse_args()
    current, current_order = summarize(args.sample)
    if args.baseline:
        prior, prior_order = summarize(args.baseline)
        if current_order != prior_order:
            parser.error("submission order changed")
        print("normal_median_within_baseline_max =", current[0] <= prior[1])
        print("slow_minus_normal_delta_us =", (current[2] - current[0]) - (prior[2] - prior[0]))
