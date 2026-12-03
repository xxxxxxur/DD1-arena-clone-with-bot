"""Summarize a balanced Astra mirror CSV; optionally compare the same games vs the same opponent."""
import argparse
import csv
import random
from pathlib import Path


def load(path):
    scores = {}
    with path.open(encoding="utf-8-sig", newline="") as f:
        for row in csv.DictReader(f):
            seat, winner = int(row["astra_seat"]), int(row["winner"])
            key = row["team"], int(row["seed"]), seat
            if seat not in (0, 1) or winner not in (-1, 0, 1) or key in scores:
                raise ValueError(f"Invalid or duplicate game: {key}")
            scores[key] = .5 if winner == -1 else float(winner == seat)
    teams, seeds = sorted({k[0] for k in scores}), sorted({k[1] for k in scores})
    if not teams or len(scores) != 2 * len(teams) * len(seeds):
        raise ValueError("Incomplete grid: every lineup and seed must appear in both seats")
    return scores, teams, seeds


def interval(seed_means):
    # Resample a whole seed, keeping both seats and all catalog lineups together.
    rng = random.Random(63087)
    samples = sorted(sum(rng.choices(seed_means, k=len(seed_means))) / len(seed_means) for _ in range(10000))
    return samples[250], samples[9749]


def main():
    p = argparse.ArgumentParser()
    p.add_argument("candidate", type=Path)
    p.add_argument("--reference", type=Path, help="same opponent, budgets, lineups, seeds and seats")
    args = p.parse_args()
    results, teams, seeds = load(args.candidate)
    ref = None if not args.reference else load(args.reference)[0]
    if ref is not None and results.keys() != ref.keys():
        raise ValueError("Reference game keys differ")
    print(f"{len(results)} games, {len(teams)} lineups, {len(seeds)} paired seeds")
    for label, data in [("candidate", results)] + ([] if ref is None else [
            ("reference", ref), ("difference", {k: v-ref[k] for k,v in results.items()})]):
        by_seed = [sum(data[t,s,i] for t in teams for i in (0,1))/(2*len(teams)) for s in seeds]
        lo, hi = interval(by_seed)
        print(f"{label}: {sum(data.values()):g}/{len(data)}, {100*sum(by_seed)/len(seeds):.2f}% "
              f"(seed-block 95% interval {100*lo:.2f} to {100*hi:.2f})")
    for t in teams:
        wins = sum(results[t,s,i] for s in seeds for i in (0,1))
        print(t, f"{wins:g}/{2*len(seeds)}",
              "" if ref is None else f"previous {sum(ref[t,s,i] for s in seeds for i in (0,1)):g}")
if __name__ == "__main__":
    main()

