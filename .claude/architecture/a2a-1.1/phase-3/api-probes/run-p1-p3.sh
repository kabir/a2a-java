#!/usr/bin/env bash
# P1-P3 API probes (P3-T20). Recreates the Phase 2 compile flags from phase-2/api-probes/pom.xml.
# Usage: bash run-p1-p3.sh <repo-root>
set -u
REPO="$1"
R="$REPO/.claude/architecture/a2a-1.1"
P3="$R/phase-3/api-probes"
E="$R/phase-3/evidence"
OUT="$E/api-probes-p1-p3"
rm -rf "$OUT"; mkdir -p "$OUT"

# Classpaths. Candidate: server-common Surefire report (recorded earlier).
CAND_CP="$(cat "$E/candidate-1.0-server-common.cp")"
PROC_CP="$(cat "$E/processor.cp")"
# Frozen: Phase 1 archive jars first, then the external (non-repo, non-a2a) dependencies of the candidate.
FROZEN_JARS=$(ls "$E"/frozen-1.0/*.jar | paste -sd: -)
EXT_DEPS=$(tr ':' '\n' <<<"$CAND_CP" | grep '/.m2/repository/' | grep -v 'org/a2aproject' | paste -sd: -)
FROZEN_CP="$FROZEN_JARS:$EXT_DEPS"
echo "$FROZEN_CP" > "$OUT/frozen-1.0.cp"
echo "$CAND_CP" > "$OUT/candidate-1.0.cp"

FLAGS=(
  -J--add-exports=jdk.compiler/com.sun.tools.javac.api=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.file=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.main=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.model=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.parser=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.processing=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.tree=ALL-UNNAMED
  -J--add-exports=jdk.compiler/com.sun.tools.javac.util=ALL-UNNAMED
  -J--add-opens=jdk.compiler/com.sun.tools.javac.code=ALL-UNNAMED
  -J--add-opens=jdk.compiler/com.sun.tools.javac.comp=ALL-UNNAMED
  --enable-preview --release 17 -XDcompilePolicy=simple --should-stop=ifError=FLOW -parameters
)
NULLAWAY='-Xplugin:ErrorProne -XepDisableAllChecks -Xep:NullAway:ERROR -XepOpt:NullAway:OnlyNullMarked=true -XepOpt:NullAway:JSpecifyMode=true -XepDisableWarningsInGeneratedCode'
SRC="$P3/src/main/java/phase2probe"

compile() { # name sdk-cp source-file
  local name="$1" cp="$2" src="$3" dir="$OUT/classes-$1"
  mkdir -p "$dir"
  javac "${FLAGS[@]}" -classpath "$cp" -processorpath "$PROC_CP" "$NULLAWAY" \
    -d "$dir" "$src" > "$OUT/compile-$name-$(basename "$src" .java).log" 2>&1
  local rc=$?
  echo "$name $(basename "$src") compile exit=$rc" | tee -a "$OUT/summary.txt"
}

run() { # name sdk-cp class
  local name="$1" cp="$2" cls="$3"
  java -cp "$OUT/classes-$name:$cp" "$cls" > "$OUT/run-$name-$cls.log" 2>&1
  echo "$name run $cls exit=$?" | tee -a "$OUT/summary.txt"
}

: > "$OUT/summary.txt"
# P1 source linkage: each source compiled alone, as in Phase 2
compile frozen "$FROZEN_CP" "$SRC/LegacyCaller.java"
run frozen "$FROZEN_CP" phase2probe.LegacyCaller
compile frozen "$FROZEN_CP" "$SRC/LegacySwitch.java"
compile candidate "$CAND_CP" "$SRC/LegacyCaller.java"
run candidate "$CAND_CP" phase2probe.LegacyCaller
compile candidate "$CAND_CP" "$SRC/LegacySwitch.java"

# P3 NullAway on the candidate caller is the candidate compile above (LegacyCaller dereferences message()).
# P2 binary linkage: retained Phase 1/2 legacy jar on candidate bytecode.
JAR="$R/phase-2/evidence/legacy-api-probes.jar"
# The jar has no Main-Class; Phase 2 ran phase2probe.LegacyCaller from it directly.
java -cp "$JAR:$CAND_CP" phase2probe.LegacyCaller > "$OUT/run-p2-legacy-jar.log" 2>&1
echo "P2 legacy jar LegacyCaller on candidate exit=$?" | tee -a "$OUT/summary.txt"
