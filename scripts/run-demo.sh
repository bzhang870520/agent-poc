#!/usr/bin/env bash
# Standalone, synthetic, local-only demo. No credentials or existing database required.
set -euo pipefail
cd "$(dirname "$0")/.."
scenario="${1:-both}"
mode="${2:-}"
case "$scenario" in both|a2a|plan|project) ;; *) echo "Usage: bash scripts/run-demo.sh [both|a2a|plan|project] [--offline]" >&2; exit 2;; esac
case "$mode" in "") offline=();; --offline) offline=(--offline);; *) echo "Unknown mode: $mode" >&2; exit 2;; esac
[[ $# -le 2 ]] || exit 2
for command in java mvn node npm; do command -v "$command" >/dev/null || { echo "Missing $command" >&2; exit 2; }; done
[[ "$(id -u)" != 0 ]] || { echo "Embedded PostgreSQL needs a non-root user." >&2; exit 2; }
java_version="$(java -version 2>&1)"
[[ "$java_version" == *'version "25.'* || "$java_version" == *'version "25"'* ]] || { echo "JDK 25 required." >&2; exit 2; }
node -e 'const [a,b,c]=process.versions.node.split(".").map(Number);if(!((a===24&&(b>22||(b===22&&c>=3)))||(a===26&&(b>13||(b===13&&c>=1)))||a>26))process.exit(2)'
unset OPENAI_API_KEY POC_OPENAI_API_KEY POC_OPENAI_MODEL POC_OPENAI_REASONING_EFFORT
# Do not use user's application configuration, database or credentials.
unset POC_DB_URL POC_DB_USER POC_DB_PASSWORD SPRING_APPLICATION_JSON SPRING_CONFIG_LOCATION SPRING_CONFIG_ADDITIONAL_LOCATION
export POC_OPENAI_ENABLE_LIVE=false
(cd dsh-worker && npm ci "${offline[@]}" --ignore-scripts --no-audit --no-fund --registry=https://registry.npmjs.org)
mvn_args=(-B -ntp "${offline[@]}" -Pembabel,agentscope,dsh,demo "-Dpoc.demo.scenario=$scenario" "-Dpoc.dsh.node=$(command -v node)" -Dpoc.openai.enabled=false)
if [[ -n "${MAVEN_REPO_LOCAL:-}" ]]; then mvn_args+=("-Dmaven.repo.local=$MAVEN_REPO_LOCAL"); fi
if [[ -n "${MAVEN_SETTINGS:-}" ]]; then mvn_args+=(-s "$MAVEN_SETTINGS"); fi
# Compiles the opt-in standalone launcher but does not run JUnit. Launches a separate JVM.
mvn "${mvn_args[@]}" test-compile exec:exec
