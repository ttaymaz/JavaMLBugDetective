#!/bin/bash
# Parallel driver for org.tymz.main.TemporalValidationExperiment (single-cell CLI mode).
# Usage: ./run_temporal_validation_parallel.sh <project1> [project2] [project3]
# Environment: OUT_DIR (default /tmp/temporal_validation_out), MAX_PARALLEL (default 6),
#              FEATURESETS, SCHEMES, SEEDS (space-separated overrides).
cd "$(dirname "$0")"

CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout 2>/dev/null | tail -1)"

PROJECTS="$@"
if [ -z "$PROJECTS" ]; then
  echo "Usage: $0 <project> [project...]"
  exit 1
fi

FEATURESETS=${FEATURESETS:-"static process hybrid process-minus-AGE hybrid-minus-AGE"}
SCHEMES=${SCHEMES:-"rolling holdout"}
SEEDS=${SEEDS:-$(seq 1 30)}
MAX_PARALLEL=${MAX_PARALLEL:-6}

OUT_DIR=${OUT_DIR:-/tmp/temporal_validation_out}
mkdir -p "$OUT_DIR"

run_cell() {
  project=$1; fs=$2; scheme=$3; seed=$4
  base="$OUT_DIR/${project}_${fs}_${scheme}_${seed}"
  if [ -s "$base.csv" ]; then
    return
  fi
  java -cp "$CP" org.tymz.main.TemporalValidationExperiment "$project" "$fs" "$scheme" "$seed" > "$base.csv" 2> "$base.log"
  echo "[$(date +%H:%M:%S)] DONE $project $fs $scheme $seed -> $(cat "$base.csv")"
}

wait_for_slot() {
  while [ "$(jobs -rp | wc -l | tr -d ' ')" -ge "$MAX_PARALLEL" ]; do
    sleep 2
  done
}

start_ts=$(date +%s)
for p in $PROJECTS; do
  for fs in $FEATURESETS; do
    for sc in $SCHEMES; do
      for s in $SEEDS; do
        wait_for_slot
        run_cell "$p" "$fs" "$sc" "$s" &
      done
    done
  done
done
wait
end_ts=$(date +%s)
echo "Total wall time: $((end_ts - start_ts)) seconds"

{
  echo "Project,FeatureSet,Scheme,Seed,TP,FP,TN,FN,Precision,Recall,F1,MCC,ROC_AUC,PR_AUC"
  for p in $PROJECTS; do
    for fs in $FEATURESETS; do
      for sc in $SCHEMES; do
        for s in $SEEDS; do
          f="$OUT_DIR/${p}_${fs}_${sc}_${s}.csv"
          [ -s "$f" ] && cat "$f"
        done
      done
    done
  done
} > "$OUT_DIR/temporal_validation_raw.csv"

{
  echo "Project,FeatureSet,Scheme,Seed,Step,TrainSize,TestSize,TestPositives,FirstTestDate,LastTestDate,MCC,ROC_AUC,PR_AUC"
  for p in $PROJECTS; do
    for fs in $FEATURESETS; do
      for sc in $SCHEMES; do
        for s in $SEEDS; do
          f="$OUT_DIR/${p}_${fs}_${sc}_${s}.log"
          [ -s "$f" ] && grep '^STEP,' "$f" | sed "s/^STEP,/$p,$fs,$sc,$s,/"
        done
      done
    done
  done
} > "$OUT_DIR/temporal_validation_steps.csv"

echo "Wrote $OUT_DIR/temporal_validation_raw.csv ($(wc -l < "$OUT_DIR/temporal_validation_raw.csv") lines)"
