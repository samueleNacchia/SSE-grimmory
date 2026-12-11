import json
import sys
from pathlib import Path

JMH_DIR = Path(__file__).resolve().parent / "sse-reports/jmh"
BASELINE_FILE = JMH_DIR / "jmh-baseline.json"
IMPROVEMENTS_FILE = JMH_DIR / "jmh-improvements.json"

UNIT_TO_US = {
    "ns/op": 1e-3,
    "us/op": 1.0,
    "µs/op": 1.0,
    "ms/op": 1e3,
    "s/op": 1e6,
}

OPTIMIZED_ONLY = [
    ("BookController (Cache hit)", "BookControllerSerializationBenchmark.cachedJsonHit"),
    ("BookController (Cached response build)", "BookControllerSerializationBenchmark.cachedResponseBuild"),
]

COMPARISONS = [
    (
        "1a. BookMapperV2 (Full DTO)",
        "BookMapperBenchmark.fullDtoMapping",
        "BookMapperBenchmark.fullDtoMapping",
    ),
    (
        "1b. BookMapperV2 (ListView DTO)",
        "BookMapperBenchmark.fullDtoMapping",
        "BookMapperBenchmark.improvementsListViewDtoMapping",
    ),
    (
        "2a. ComicMetadataMapper (Full)",
        "ComicMetadataMapperBenchmark.mapFullComicMetadata",
        "ComicMetadataMapperBenchmark.mapFullComicMetadata",
    ),
    (
        "2b. ComicMetadataMapper (ListView)",
        "ComicMetadataMapperBenchmark.mapFullComicMetadata",
        "ComicMetadataMapperBenchmark.mapListViewComicMetadata",
    ),
    (
        "3. BookMetadataEntity.areAllFieldsLocked",
        "BookQueryMetadataLockBenchmark.computeAllMetadataLockedFromEntity",
        "BookQueryMetadataLockBenchmark.computeAllMetadataLockedFromEntity",
    ),
    (
        "4. BookService.getBookDTOs",
        "BookListPostProcessingBenchmark.postProcessing",
        "BookListPostProcessingBenchmark.postProcessing",
    ),
    (
        "5a. BookController (Cache Miss)",
        "BookControllerSerializationBenchmark.cacheMissBuild",
        "BookControllerSerializationBenchmark.cacheMissBuild",
    ),
]


def load_scores_us(path: Path) -> dict[str, float]:
    with path.open(encoding="utf-8") as f:
        data = json.load(f)

    scores = {}
    for entry in data:
        key = ".".join(entry["benchmark"].split(".")[-2:])
        metric = entry["primaryMetric"]
        unit = metric["scoreUnit"]
        if unit not in UNIT_TO_US:
            raise ValueError(f"Unità JMH non supportata: {unit}")
        scores[key] = metric["score"] * UNIT_TO_US[unit]
    return scores


def main() -> None:
    base = load_scores_us(BASELINE_FILE) if BASELINE_FILE.exists() else {}
    opt = load_scores_us(IMPROVEMENTS_FILE) if IMPROVEMENTS_FILE.exists() else {}

    print(f"{'Benchmark':<44} {'Base (µs)':>11} {'Opt (µs)':>11} {'Speedup (%)':>12}")
    print("-" * 79)

    for label, b_key, o_key in COMPARISONS:
        if BASELINE_FILE.exists() and b_key not in base:
            print(f"Benchmark baseline non trovato: {b_key}", file=sys.stderr)
        if IMPROVEMENTS_FILE.exists() and o_key not in opt:
            print(f"Benchmark ottimizzato non trovato: {o_key}", file=sys.stderr)
        if b_key not in base or o_key not in opt:
            continue
        b_us = base[b_key]
        o_us = opt[o_key]
        speedup_pct = ((b_us - o_us) / b_us) * 100 if b_us > 0 else float("nan")
        print(f"{label:<44} {b_us:>11,.3f} {o_us:>11,.3f} {speedup_pct:>11,.2f}%")

    if IMPROVEMENTS_FILE.exists():
        print(f"\n{'Benchmark ottimizzati senza equivalente baseline':<44} {'Opt (µs)':>11}")
        print("-" * 57)
        for label, key in OPTIMIZED_ONLY:
            if key not in opt:
                print(f"Benchmark ottimizzato non trovato: {key}", file=sys.stderr)
                continue
            print(f"{label:<44} {opt[key]:>11,.3f}")


if __name__ == "__main__":
    main()