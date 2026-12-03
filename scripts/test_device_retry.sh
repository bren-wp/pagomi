#!/usr/bin/env bash
# Exercise the exact CI retry policy with simulated Gradle exit codes; no device needed.
set -euo pipefail
source_script="$(cd "$(dirname "$0")" && pwd)/run_device_tests.sh"
tmp="$(mktemp -d)"
trap 'rm -rf "$tmp"' EXIT
cd "$tmp"
mkdir bin
printf '#!/bin/sh\nexit 0\n' > bin/sleep
chmod +x bin/sleep
export PATH="$tmp/bin:$PATH"
cat > gradlew <<'SH'
#!/usr/bin/env bash
set -eu
n=0
[[ ! -f attempts ]] || n="$(cat attempts)"
n=$((n + 1))
echo "$n" > attempts
case "$SCENARIO" in
  recovered)
    if (( n == 1 )); then
      echo "Plugin [id: 'org.jetbrains.kotlin.plugin.compose', version: '2.4.21', apply: false] was not found"
      echo 'could not resolve plugin artifact'
      exit 1
    fi
    exit 0 ;;
  missing)
    echo "Plugin [id: 'org.jetbrains.kotlin.plugin.compose', version: '2.4.21', apply: false] was not found"
    echo 'could not resolve plugin artifact'
    exit 1 ;;
  failed-test)
    echo 'Running tests on devices'
    echo 'Could not get resource; Received status code 429'
    echo 'There were failing tests'
    exit 1 ;;
  compile-error)
    echo 'Could not get resource; Received status code 429'
    echo 'e: Unresolved reference'
    exit 1 ;;
  other-plugin)
    echo "Plugin [id: 'other.plugin', version: '1.0'] was not found"
    echo 'could not resolve plugin artifact'
    exit 1 ;;
esac
SH
chmod +x gradlew
check() {
  export SCENARIO="$1"
  rm -f attempts
  local code=0
  bash "$source_script" --prepare > policy.log 2>&1 || code=$?
  if [[ "$code" != "$2" || "$(cat attempts)" != "$3" ]]; then
    cat policy.log
    echo "Unexpected retry result: $SCENARIO status=$code attempts=$(cat attempts)" >&2
    exit 1
  fi
}
check recovered 0 2
check missing 1 3
check failed-test 1 1
check compile-error 1 1
check other-plugin 1 1
echo 'Gradle retry policy: all 5 scenarios passed.'
