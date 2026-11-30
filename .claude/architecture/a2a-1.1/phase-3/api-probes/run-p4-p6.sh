#!/usr/bin/env bash
# P4-P6 runtime probes (P3-T20). Compiles the phase3probe sources against the candidate classpath
# and runs each probe in its own JVM. Usage: bash run-p4-p6.sh <repo-root>
set -u
REPO="$1"
R="$REPO/.claude/architecture/a2a-1.1"
P3="$R/phase-3/api-probes"
E="$R/phase-3/evidence"
OUT="$E/api-probes-p4-p6"
rm -rf "$OUT"; mkdir -p "$OUT/classes"
CAND_CP="$(cat "$E/candidate-1.0-server-common.cp")"
: > "$OUT/summary.txt"

javac --release 17 -classpath "$CAND_CP" -d "$OUT/classes" "$P3"/src/main/java/phase3probe/*.java > "$OUT/compile.log" 2>&1
rc=$?
echo "compile exit=$rc" | tee -a "$OUT/summary.txt"
[ "$rc" -eq 0 ] || exit "$rc"

for probe in LegacyStoreProbe AtomicStoreProbe EmitterProbe RawQueueProbe RefreshProbe; do
  timeout 120 java -cp "$OUT/classes:$CAND_CP" "phase3probe.$probe" > "$OUT/run-$probe.log" 2>&1
  rc=$?
  echo "$probe exit=$rc :: $(grep -E 'PASS|Exception|Error' "$OUT/run-$probe.log" | head -1)" | tee -a "$OUT/summary.txt"
done
