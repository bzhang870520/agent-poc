#!/usr/bin/env bash
# One reproducible acceptance entry point. No provider key, no live model call, no deployment.
set -euo pipefail
cd "$(dirname "$0")/.."
db="${1:-pg18}"
mode="${2:-}"
case "$db" in
  pg18) profiles="embabel,agentscope,dsh" ;;
  pg14-legacy) profiles="embabel,agentscope,dsh,pg14-legacy" ;;
  *) echo "Usage: bash scripts/verify-poc.sh [pg18|pg14-legacy] [--offline]" >&2; exit 2 ;;
esac
case "$mode" in
  "") offline=() ;;
  --offline) offline=(--offline) ;;
  *) echo "Unknown mode: $mode" >&2; exit 2 ;;
esac
if [[ $# -gt 2 ]]; then exit 2; fi
for tool in java mvn node npm; do command -v "$tool" >/dev/null || { echo "Missing $tool" >&2; exit 2; }; done
if [[ "$(id -u)" -eq 0 ]]; then echo "Embedded PostgreSQL requires non-root execution." >&2; exit 2; fi
java_version="$(java -version 2>&1)"
if [[ "$java_version" != *'version "25.'* && "$java_version" != *'version "25"'* ]]; then
  echo "JDK 25 is required." >&2; exit 2
fi
node -e 'const [a,b,c]=process.versions.node.split(".").map(Number);if(!((a===24&&(b>22||(b===22&&c>=3)))||(a===26&&(b>13||(b===13&&c>=1)))||a>26))process.exit(2)'
# Never pass provider credentials or enablement from the caller to the tests.
unset OPENAI_API_KEY POC_OPENAI_API_KEY POC_OPENAI_MODEL POC_OPENAI_REASONING_EFFORT
export POC_OPENAI_ENABLE_LIVE=false
printf 'Acceptance target: %s; Node %s\n' "$db" "$(node --version)"
mvn --version
(
  cd dsh-worker
  npm ci "${offline[@]}" --ignore-scripts --no-audit --no-fund --registry=https://registry.npmjs.org
  npm test
)
# Allow isolated build cache/settings, without storing or printing them in the repo.
mvn_args=(-B -ntp "${offline[@]}" "-P$profiles" "-Dpoc.dsh.node=$(command -v node)" -Dpoc.openai.enabled=false)
if [[ -n "${MAVEN_REPO_LOCAL:-}" ]]; then mvn_args+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL"); fi
if [[ -n "${MAVEN_SETTINGS:-}" ]]; then mvn_args+=(-s "$MAVEN_SETTINGS"); fi
# Surefire runs *Test, not paid *IT. Clean prevents stale compiled/profile artifacts.
mvn "${mvn_args[@]}" clean test
