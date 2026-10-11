#!/bin/bash
# Generic parallel driver for the single-cell experiment runners.
# Usage: ./run_cells_parallel.sh <cells-file> <out-dir> [max-parallel]
# Each non-empty line of <cells-file> is "<MainClass> <arg1> <arg2> ...", e.g.
#   CrossValidationExperiment kafka hybrid-minus-NDEV 7
# One output file per cell is written to <out-dir> (stdout to .csv, stderr to
# .log); cells whose .csv already exists and is non-empty are skipped, so an
# interrupted run can be resumed. At the end all .csv rows are concatenated,
# in cells-file order, into <out-dir>/combined.csv (without a header).
cd "$(dirname "$0")"

CELLS_FILE=$1
OUT_DIR=$2
MAX_PARALLEL=${3:-6}
if [ -z "$CELLS_FILE" ] || [ -z "$OUT_DIR" ]; then
  echo "Usage: $0 <cells-file> <out-dir> [max-parallel]"
  exit 1
fi

CP="target/classes:$(mvn -q dependency:build-classpath -Dmdep.outputFile=/dev/stdout 2>/dev/null | tail -1)"
mkdir -p "$OUT_DIR"

cell_name() {
  echo "$*" | tr ' ' '_'
}

run_cell() {
  name=$(cell_name "$@")
  if [ -s "$OUT_DIR/$name.csv" ]; then
    return
  fi
  cls=$1; shift
  java -cp "$CP" "org.tymz.main.$cls" "$@" > "$OUT_DIR/$name.csv" 2> "$OUT_DIR/$name.log"
  echo "[$(date +%H:%M:%S)] DONE $name -> $(cat "$OUT_DIR/$name.csv")"
}

wait_for_slot() {
  while [ "$(jobs -rp | wc -l | tr -d ' ')" -ge "$MAX_PARALLEL" ]; do
    sleep 2
  done
}

start_ts=$(date +%s)
while read -r line; do
  [ -z "$line" ] && continue
  wait_for_slot
  run_cell $line &
done < "$CELLS_FILE"
wait
end_ts=$(date +%s)
echo "Total wall time: $((end_ts - start_ts)) seconds"

: > "$OUT_DIR/combined.csv"
while read -r line; do
  [ -z "$line" ] && continue
  f="$OUT_DIR/$(cell_name $line).csv"
  [ -s "$f" ] && cat "$f" >> "$OUT_DIR/combined.csv"
done < "$CELLS_FILE"
echo "Wrote $OUT_DIR/combined.csv ($(wc -l < "$OUT_DIR/combined.csv") rows)"
