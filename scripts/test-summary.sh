#!/usr/bin/env bash
set -euo pipefail
node scripts/test-summary.mjs
case "${GITHUB_JOB:-}" in
  build|device) python3 scripts/check-test-results.py "$GITHUB_JOB" ;;
esac
