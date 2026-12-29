#!/usr/bin/env bash
set +x
set -euo pipefail
cd "$(dirname "$0")/.."
echo "Paid OpenAI API smoke test: five fixed synthetic cases, at most six model requests in one JVM."
echo "Each request is limited to 1024 output tokens (including reasoning); no tools or real business data."
echo "The model API bills input and output separately. Key stays in process environment, never printed or saved."
read -r -p "Accessible OpenAI model ID [gpt-6-luna]: " POC_OPENAI_MODEL
POC_OPENAI_MODEL="${POC_OPENAI_MODEL:-gpt-6-luna}"
read -r -p "Requested reasoning effort [low] (type default to omit): " POC_OPENAI_REASONING_EFFORT
POC_OPENAI_REASONING_EFFORT="${POC_OPENAI_REASONING_EFFORT:-low}"
if [[ "$POC_OPENAI_REASONING_EFFORT" == "default" ]]; then POC_OPENAI_REASONING_EFFORT=""; fi
IFS= read -r -s -p "Paste your dedicated test API key (hidden): " POC_OPENAI_API_KEY
echo
if [[ -z "$POC_OPENAI_API_KEY" ]]; then echo "No key entered; stopped."; exit 1; fi
# The Java transport trims surrounding whitespace and checks format without printing credential fragments.
echo "Credential received in memory; one upstream HTTP rejection stops remaining model calls."
trap 'unset POC_OPENAI_API_KEY POC_OPENAI_ENABLE_LIVE POC_OPENAI_MODEL POC_OPENAI_REASONING_EFFORT' EXIT
export POC_OPENAI_MODEL POC_OPENAI_API_KEY POC_OPENAI_REASONING_EFFORT
export POC_OPENAI_ENABLE_LIVE=true
# Explicit test class only; never runs in normal mvn test.
mvn -B -Pembabel -Dtest=LivePlannerComparisonIT test
