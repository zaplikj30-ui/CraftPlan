#!/usr/bin/env bash
# Export validated Android test evidence independently of the Perfetto shutdown.
set -euo pipefail
out=$1
scope=$2
candidate=$3
python3 .github/scripts/check-m1-qa-results.py "$out/junit" .github/scripts/m1-editor-performance-expected.txt
files=(cases.csv frames.csv diagnostics.txt)
if [[ "$scope" == screen || ("$scope" == full && "$candidate" == I) ]]; then
  files+=(label-parity.csv label-parity-{fit,zoom}-{A,"$candidate"}.png)
  if [[ "$scope" == full ]]; then
    files+=(label-parity-{fit,zoom}-500-{A,"$candidate"}.png)
  fi
fi
for file in "${files[@]}"; do
  mapfile -d '' -t matches < <(find "$out/additional-output" -type f -path "*/craftplan-motion-$scope/$file" -print0)
  [[ ${#matches[@]} == 1 ]] || { echo "Missing/ambiguous $scope $file"; exit 1; }
  cp -- "${matches[0]}" "$out/$file"
done
python3 .github/scripts/check-m1-motion-results.py "$out" "$scope" "$candidate"
(cd "$out" && sha256sum "${files[@]}" window-summary.json > SHA256SUMS)
