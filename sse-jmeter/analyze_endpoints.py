import sys
import glob
import os
import re
import pandas as pd

DEFAULT_DIR = os.path.join(os.path.dirname(os.path.abspath(__file__)), "results_endpoints")
RESULTS_DIR = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_DIR

def get_energy_and_duration(eb_csv_path):
    df = pd.read_csv(eb_csv_path)

    # Individuazione automatica della colonna energia di EnergiBridge (Windows/Linux)
    energy_col = next((c for c in df.columns if "PACKAGE_ENERGY" in c or "CPU_ENERGY" in c), None)
    time_col = next((c for c in df.columns if "Time" in c or "time" in c), None)

    if not energy_col:
        raise ValueError(f"Colonna energia non trovata in {eb_csv_path}. Colonne: {list(df.columns)}")

    # EnergiBridge registra energia cumulativa in Joule (gestisce eventuale wrap-around)
    diffs = df[energy_col].diff().dropna()
    diffs = diffs[diffs >= 0]
    total_joules = diffs.sum()

    # Durata in secondi (Time in EnergiBridge è solitamente in millisecondi)
    if time_col:
        duration_s = (df[time_col].iloc[-1] - df[time_col].iloc[0]) / 1000.0
    else:
        duration_s = len(df) * 0.2  # fallback su interval=200ms

    return total_joules, max(duration_s, 0.001)

def get_jmeter_stats(jtl_path):
    df = pd.read_csv(jtl_path)
    ok_df = df[df["success"] == True]

    req_count = len(ok_df)
    err_count = len(df) - req_count
    avg_latency_ms = ok_df["elapsed"].mean() if req_count > 0 else 0.0
    p95_latency_ms = ok_df["elapsed"].quantile(0.95) if req_count > 0 else 0.0
    avg_kb = (ok_df["bytes"].mean() / 1024.0) if ("bytes" in ok_df.columns and req_count > 0) else 0.0

    return req_count, err_count, avg_latency_ms, p95_latency_ms, avg_kb

def main():
    eb_files = sorted(glob.glob(os.path.join(RESULTS_DIR, "eb_*.csv")))
    if not eb_files:
        print(f"Nessun file trovato in {RESULTS_DIR}")
        return

    records = []
    # Pattern: eb_<phase>_<endpoint>_run<N>_<timestamp>.csv
    pattern = re.compile(r"^eb_(?P<phase>.+?)_(?P<endpoint>.+?)_run(?P<run>\d+)_(?P<ts>.+)\.csv$")

    for eb_path in eb_files:
        fname = os.path.basename(eb_path)
        m = pattern.match(fname)
        if not m:
            continue

        phase = m.group("phase")
        endpoint = m.group("endpoint")
        run_num = int(m.group("run"))
        ts = m.group("ts")

        jtl_path = os.path.join(RESULTS_DIR, f"jm_{phase}_{endpoint}_run{run_num}_{ts}.jtl")
        if not os.path.exists(jtl_path):
            print(f"[WARN] File JTL mancante per {fname}")
            continue

        joules, duration_s = get_energy_and_duration(eb_path)
        reqs, errs, lat_avg, lat_p95, kb_avg = get_jmeter_stats(jtl_path)

        records.append({
            "Endpoint": endpoint,
            "Run": run_num,
            "Energia_Tot_J": joules,
            "Potenza_Media_W": joules / duration_s,
            "Richieste_OK": reqs,
            "Errori": errs,
            "Throughput_req_s": reqs / duration_s,
            "Joule_per_Req": (joules / reqs) if reqs > 0 else float("nan"),
            "Latenza_Media_ms": lat_avg,
            "Latenza_P95_ms": lat_p95,
            "Payload_Medio_KB": kb_avg
        })

    if not records:
        print("Nessuna coppia CSV/JTL valida elaborata.")
        return

    df_runs = pd.DataFrame(records)

    # Aggregazione per endpoint (media sulle run) ordinarata dal più costoso (Joule/Req)
    summary = df_runs.groupby("Endpoint", as_index=False).agg(
        Runs=("Run", "count"),
        Joule_per_Req=("Joule_per_Req", "mean"),
        Joule_per_Req_Std=("Joule_per_Req", "std"),
        Potenza_Media_W=("Potenza_Media_W", "mean"),
        Latenza_Media_ms=("Latenza_Media_ms", "mean"),
        Latenza_P95_ms=("Latenza_P95_ms", "mean"),
        Throughput_req_s=("Throughput_req_s", "mean"),
        Payload_Medio_KB=("Payload_Medio_KB", "mean"),
        Errori_Tot=("Errori", "sum")
    ).sort_values(by="Joule_per_Req", ascending=False)

    print("\n=== RIEPILOGO CONFRONTO ENDPOINT (ordinato per consumo per richiesta) ===\n")
    print(summary.to_string(index=False, float_format=lambda x: f"{x:.3f}"))

    out_csv = os.path.join(RESULTS_DIR, "summary_endpoints.csv")
    summary.to_csv(out_csv, index=False)
    print(f"\nTabella salvata anche in: {out_csv}")

if __name__ == "__main__":
    main()