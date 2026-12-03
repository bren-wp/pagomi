#!/usr/bin/env bash
# Retry bounded dependency-resolution failures before instrumentation, never failed tests.
set -euo pipefail
mkdir -p build/device-ci
phase=device
case "${1:-}" in
  --prepare) phase=prepare; tasks=(:app:assembleDebug :app:assembleDebugAndroidTest) ;;
  "") tasks=(:app:connectedDebugAndroidTest) ;;
  *) echo "Unsupported invocation" >&2; exit 2 ;;
esac
for attempt in 1 2 3; do
  log="build/device-ci/${phase}-gradle-attempt-${attempt}.log"
  echo "Gradle ${phase} attempt ${attempt}/3"
  if ./gradlew "${tasks[@]}" -PsideBySide --no-daemon --stacktrace --info 2>&1 | tee "$log"; then
    exit 0
  else
    status=$?
  fi
  # A real build error or test failure must stay red, even if the same log
  # contains a network warning. Retry only known dependency-resolution errors.
  if (( attempt == 3 )) ||
     grep -Eq 'Running tests on devices|Starting [0-9]+ tests on|[0-9]+ tests completed, [0-9]+ failed|There were failing tests|AssertionError|^e: |Compilation error' "$log"; then
    exit "$status"
  fi
  if grep -Fq "Plugin [id: 'org.jetbrains.kotlin.plugin.compose', version: '2.4.21'" "$log" &&
     grep -Fq 'could not resolve plugin artifact' "$log"; then
    reason="Pinned Kotlin Compose plugin resolution failed"
  elif grep -Eq 'Could not resolve (all files|org\.)|Could not get resource|Could not download' "$log" &&
       grep -Eq 'Received status code (429|500|502|503|504)|HTTP (status )?(429|500|502|503|504)|Read timed out|Connection reset' "$log"; then
    reason="Transient dependency repository failure"
  else
    exit "$status"
  fi
  delay=$((60 * attempt))
  echo "$reason; retrying in ${delay}s."
  sleep "$delay"
done
