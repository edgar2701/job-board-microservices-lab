#!/bin/bash
# $1 = output log, $2 = iterations
for i in $(seq "$2"); do
  echo "=== $(date +%H:%M:%S)"
  docker stats --no-stream --format '{{.Name}} {{.MemUsage}} {{.MemPerc}}' 2>&1
  colima ssh -- free -m 2>&1 | grep -E '^(Mem|Swap)'
  sleep 2
done > "$1" 2>&1
echo SAMPLER_DONE >> "$1"
