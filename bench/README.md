# Benchmarks / evidence scripts

All commands run from the repo root after `mvn -o -DskipTests package`.

## Main benchmark harness (AeroSQL vs SQLite JDBC)

Builds benchmark DBs and runs the point-read/insert workload (BenchHarness is not part of `src/`):

```sh
python3 bench/build_databases.py
javac -cp "target/aerosql.jar:$(mvn -q dependency:build-classpath -DincludeScope=test -Dmdep.outputFile=/tmp/cp.txt && cat /tmp/cp.txt)" -d /tmp bench/BenchHarness.java
java -cp "/tmp:target/aerosql.jar:$(cat /tmp/cp.txt)" BenchHarness <mode> <db-or-args>
python3 bench/summarize.py   # summarizes harness output
```

`keys_100k.txt` / `keys_1m.txt` are the fixed key sets used by the harness.

## Recovery evidence (fixed corruption cases)

Builds a reproducible dbpage-enabled sqlite3 (pinned amalgamation 3.45.1) and compares AeroSQL `--recover` against `sqlite3 .recover` on fixed corruption cases:

```sh
./bench/build_sqlite3_recover.sh          # builds /tmp/aerosql-sqlite3-build/sqlite3-dbpage
python3 bench/recovery_evidence.py        # regenerates docs/RECOVERY.md evidence table
```

`recovery_evidence.py` uses `SQLITE3_BIN` if set, otherwise the script above.

## Recovery yield comparison (seeded fuzz, AeroSQL vs sqlite3 .recover)

Compares per-case recovery yield (recovered/altered/missing/lost_and_found rows) for the seeded corruption stream used by `RecoveryFuzzTest`:

```sh
mvn -o -DskipTests test-compile
mvn -o -q dependency:build-classpath -DincludeScope=test -Dmdep.outputFile=/tmp/cp.txt
javac -cp "target/classes:target/test-classes:$(cat /tmp/cp.txt)" -d /tmp bench/RecoveryYieldHarness.java
# one seed (500 cases): prints per-case lines + SUMMARY + indices
java -cp "/tmp:target/classes:target/test-classes:$(cat /tmp/cp.txt)" RecoveryYieldHarness <seed> 500 /tmp/aerosql-sqlite3-build/sqlite3-dbpage
```

Seeds reported in docs: 987654321, 20261225, 424242, 777001, 314159265, 271828182, 135791357 (500 cases each).

## Fuzz tests (correctness / safety)

```sh
mvn -o test -Dtest=RecoveryFuzzTest                                    # default (50 cases/seed + named regressions)
FUZZ_CASES=500 FUZZ_SEED=987654321 mvn -o test -Dtest=RecoveryFuzzTest # full single-seed run
```

Environment: `FUZZ_SEED`, `FUZZ_CASES`. The scheduled workflow `.github/workflows/fuzz.yml` runs the 4 original seeds x 500 cases weekly.
