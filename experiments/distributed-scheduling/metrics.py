"""Read completed fairness or scaling directories without changing them."""

import argparse
from collections import defaultdict
from pathlib import Path


def summarize(folder):
    events = defaultdict(list)
    for path in folder.glob("*.log"):
        raw = path.read_bytes()
        encoding = "utf-16" if raw.startswith(b"\xff\xfe") else "utf-8-sig"
        for line in raw.decode(encoding, errors="replace").splitlines():
            if line.startswith("EV "):
                _, stamp, _, _, action, detail = line.split(",", 5)
                events[action].append((int(stamp), detail))

    proofs = {}
    for _, row in events["proof"]:
        task, key, ledger, _ = row.split(",")
        proofs[task] = key, ledger
    consumed = {row for _, row in events["consume"]}
    expected = {f"{task},{ledger}" for task, (_, ledger) in proofs.items()}
    if len(proofs) != 36 or len(events["consume"]) != 36 or consumed != expected:
        raise ValueError(f"{folder}: expected 36 unique matching settlements")
    if events["stale"] or events["error"] or events["dup"][0][1] != "0":
        raise ValueError(f"{folder}: inspect stale writes, HTTP errors or duplicate submissions")

    queued = {key: ms for ms, key in events["queued"]}
    claims = {row.split(",")[0]: ms for ms, row in events["claimDueHandoffs"]}
    waits = [max(0, claims[task] - queued[key]) for task, (key, _) in proofs.items()
             if "-950001-" not in key]
    if len(waits) != 12:
        raise ValueError(f"{folder}: expected twelve light-user tasks")
    elapsed = max(ms for ms, _ in events["consume"]) - events["open"][0][0]
    print(f"{folder.name}  {36000 / elapsed:.4f} tasks/s  light P95 {max(waits)} ms")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folders", type=Path, nargs="+")
    for directory in parser.parse_args().folders:
        summarize(directory)
