#!/usr/bin/env bash
# Schema-migration JVM harness (schemamig). Compiles the real
# RecordingCatalog + RecordingScheduleStore against the fake-SQLite stubs in
# stubs/ and runs the migration behavioural tests on a plain JVM.
# No Android SDK, device, provider URL or real data is used; all fixtures
# are synthetic scratch values defined in the tests.
#
# Toolchain is resolved from the local Gradle cache (the same Kotlin 2.0.21
# the Android build uses) so no extra download is needed. Override with
# JAVA_HOME / KOTLIN_COMPILER_JAR / KOTLIN_STDLIB_JAR / JUNIT_JAR.
set -uo pipefail

export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot}"
JAVACMD="${JAVACMD:-$JAVA_HOME/bin/java.exe}"
test -x "$JAVACMD" || { echo "[schemamig] java not found: $JAVACMD" >&2; exit 2; }

GRADLE_CACHE="${GRADLE_USER_HOME:-$HOME/.gradle}/caches/modules-2/files-2.1"
find_jar() { find "$GRADLE_CACHE/$1" -name "$2" 2>/dev/null | head -1; }
KOTLIN_COMPILER_JAR="${KOTLIN_COMPILER_JAR:-$(find_jar org.jetbrains.kotlin/kotlin-compiler-embeddable/2.0.21 'kotlin-compiler-embeddable-*.jar')}"
KOTLIN_STDLIB_JAR="${KOTLIN_STDLIB_JAR:-$(find_jar org.jetbrains.kotlin/kotlin-stdlib/2.0.21 'kotlin-stdlib-*.jar')}"
JUNIT_JAR="${JUNIT_JAR:-$(find_jar junit/junit/4.13.2 'junit-*.jar')}"
HAMCREST_JAR="${HAMCREST_JAR:-$(find_jar org.hamcrest/hamcrest-core/1.3 'hamcrest-core-*.jar')}"
# The embeddable compiler also needs kotlinx-coroutines on its classpath.
COROUTINES_JAR="${COROUTINES_JAR:-$(find_jar org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.6.4 'kotlinx-coroutines-core-jvm-*.jar')}"
TROVE_JAR="${TROVE_JAR:-$(find_jar org.jetbrains.intellij.deps/trove4j/1.0.20200330 'trove4j-*.jar')}"
ANNOTATIONS_JAR="${ANNOTATIONS_JAR:-$(find_jar org.jetbrains/annotations/23.0.0 'annotations-*.jar')}"
for j in "$KOTLIN_COMPILER_JAR" "$KOTLIN_STDLIB_JAR" "$JUNIT_JAR" "$HAMCREST_JAR"; do
  test -n "$j" && test -f "$j" || { echo "[schemamig] missing jar: $j" >&2; exit 2; }
done
# Native java.exe needs Windows-style paths; find_jar returns MSYS /c/... paths.
KOTLIN_COMPILER_JAR="$(echo "$KOTLIN_COMPILER_JAR" | sed 's#^/c/#C:/#')"
KOTLIN_STDLIB_JAR="$(echo "$KOTLIN_STDLIB_JAR" | sed 's#^/c/#C:/#')"
JUNIT_JAR="$(echo "$JUNIT_JAR" | sed 's#^/c/#C:/#')"
HAMCREST_JAR="$(echo "$HAMCREST_JAR" | sed 's#^/c/#C:/#')"
COROUTINES_JAR="$(echo "$COROUTINES_JAR" | sed 's#^/c/#C:/#')"
TROVE_JAR="$(echo "$TROVE_JAR" | sed 's#^/c/#C:/#')"
ANNOTATIONS_JAR="$(echo "$ANNOTATIONS_JAR" | sed 's#^/c/#C:/#')"

native() { echo "$1" | sed 's#^/c/#C:/#'; }
HERE="$(cd "$(dirname "$0")" && pwd)"
# $0 is app/src/test/java/com/devtunasoft/tuneros/schemamig/run_*.sh; the
# repo root is eight levels up from this directory.
REPO="$(cd "$HERE/../../../../../../../.." && pwd)"
APP="$REPO/app/src/main/java/com/devtunasoft/tuneros"
TEST="$HERE"
SCRATCH_N="${SCHEMAMIG_SCRATCH:-C:/Users/X2/AppData/Local/hermes/cache/scratch/schemamig_jvm}"
SCRATCH="$(echo "$SCRATCH_N" | sed 's#^C:/#/c/#')"
rm -rf "$SCRATCH" && mkdir -p "$SCRATCH/classes"
OUT_N="$SCRATCH_N/classes"

kotlinc() {
  # The embeddable compiler jar needs kotlin-stdlib + coroutines + trove4j on
  # its own classpath, and -no-stdlib/-no-reflect since there is no Kotlin home.
  "$JAVACMD" -Xmx1g -cp "$KOTLIN_COMPILER_JAR;$KOTLIN_STDLIB_JAR;$COROUTINES_JAR;$TROVE_JAR;$ANNOTATIONS_JAR" \
    org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect "$@"
}

echo "[schemamig] compiling RecordingCatalog + RecordingScheduleStore with schemamig stubs"
# SeriesRuleStore.kt is NOT compiled in: RecordingScheduleStore only needs
# its SeriesDerivedSchedule data class, supplied by stubs/SeriesTypesStub.kt.
# Compiling the real store would drag in DatabaseUtils, transactions and the
# whole :core graph, none of which this fake models.
kotlinc -jvm-target 17 -nowarn -cp "$JUNIT_JAR;$KOTLIN_STDLIB_JAR" -d "$OUT_N" \
  "$(native "$TEST/stubs/AndroidContextStubs.kt")" \
  "$(native "$TEST/stubs/AndroidCursorStubs.kt")" \
  "$(native "$TEST/stubs/AndroidStubs.kt")" \
  "$(native "$TEST/stubs/SeriesTypesStub.kt")" \
  "$(native "$APP/RecordingCatalog.kt")" \
  "$(native "$APP/RecordingScheduleStore.kt")" \
  "$(native "$TEST/SchemaMigrationRecordingCatalogTest.kt")" \
  "$(native "$TEST/SchemaMigrationRecordingScheduleTest.kt")" || exit 2
CP="$OUT_N;$KOTLIN_COMPILER_JAR;$KOTLIN_STDLIB_JAR;$JUNIT_JAR;$HAMCREST_JAR"
CP="$(echo "$CP" | sed 's#^/c/#C:/#g')"

echo "[schemamig] running migration tests"
"$JAVACMD" -cp "$CP" org.junit.runner.JUnitCore \
  com.devtunasoft.tuneros.schemamig.SchemaMigrationRecordingCatalogTest \
  com.devtunasoft.tuneros.schemamig.SchemaMigrationRecordingScheduleTest
RC=$?
echo "[schemamig] exit code: $RC"
exit $RC
