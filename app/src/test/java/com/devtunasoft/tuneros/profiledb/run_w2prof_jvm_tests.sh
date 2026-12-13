#!/usr/bin/env bash
# W2-profiles JVM harness. Compiles ONLY the new profile-selection sources plus their
# core policy and runs the app-JVM persistence tests with the real android.jar
# (android-35) on the classpath. The repo-wide :app:testDebugUnitTest task cannot be
# used: app/src/test contains per-feature stub trees that redeclare android classes
# and collide under Gradle (157 compile errors on clean main too — verified by the
# task author). This harness follows the repo's existing isolated-JVM pattern
# (see ux03/run_ux03_jvm_tests.sh) but with the SDK android.jar instead of stubs,
# since these tests use fakes, never Android runtime behavior.
set -uo pipefail

export JAVA_HOME="${JAVA_HOME:-C:/Program Files/Eclipse Adoptium/jdk-17.0.21.10002-hotspot}"
JAVACMD="${JAVACMD:-$JAVA_HOME/bin/java.exe}"
ANDROID_HOME="${ANDROID_HOME:-C:/Users/X2/Android}"
ANDROID_JAR="$ANDROID_HOME/platforms/android-35/android.jar"
KOTLINC_JAR="${KOTLINC_JAR:-C:/Users/X2/.gradle/wrapper/dists/gradle-8.9-bin/90cnw93cvbtalezasaz0blq0a/gradle-8.9/lib/kotlin-compiler-embeddable-1.9.23.jar}"
STDLIB="${STDLIB:-C:/Users/X2/.gradle/wrapper/dists/gradle-8.9-bin/90cnw93cvbtalezasaz0blq0a/gradle-8.9/lib/kotlin-stdlib-1.9.23.jar}"
COROUTINES="${COROUTINES:-C:/Users/X2/.gradle/caches/modules-2/files-2.1/org.jetbrains.kotlinx/kotlinx-coroutines-core-jvm/1.6.4/2c997cd1c0ef33f3e751d3831929aeff1390cb30/kotlinx-coroutines-core-jvm-1.6.4.jar}"
TROVE="${TROVE:-C:/Users/X2/.gradle/wrapper/dists/gradle-8.9-bin/90cnw93cvbtalezasaz0blq0a/gradle-8.9/lib/trove4j-1.0.20200330.jar}"
ANNOTATIONS="${ANNOTATIONS:-C:/Users/X2/.gradle/wrapper/dists/gradle-8.9-bin/90cnw93cvbtalezasaz0blq0a/gradle-8.9/lib/annotations-24.0.1.jar}"
JUNIT="${JUNIT:-C:/Users/X2/.gradle/caches/modules-2/files-2.1/junit/junit/4.13.2/8ac9e16d933b6fb43bc7f576336b8f4d7eb5ba12/junit-4.13.2.jar}"
HAMCREST="${HAMCREST:-C:/Users/X2/.gradle/caches/modules-2/files-2.1/org.hamcrest/hamcrest-core/1.3/42a25dc3219429f0e5d060061f71acb49bf010a0/hamcrest-core-1.3.jar}"

HERE="$(cd "$(dirname "$0")" && pwd)"
REPO="$(cd "$HERE/../../../../../../../.." && pwd)"
native() { echo "$1" | sed 's#^/c/#C:/#'; }
REPO_N="$(native "$REPO")"
HERE_N="$(native "$HERE")"
APP="$REPO_N/app/src/main/java/com/devtunasoft/tuneros"
SCRATCH="${W2PROF_SCRATCH:-$TMPDIR/w2prof_jvm_runner}"
mkdir -p "$SCRATCH/classes" "$SCRATCH/test-classes"

kotlinc() {
  "$JAVACMD" -Xmx1g -cp "$KOTLINC_JAR;$STDLIB;$COROUTINES;$TROVE;$ANNOTATIONS" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler "$@"
}

echo "[w2prof] compiling profile sources"
kotlinc -jvm-target 17 -nowarn -Xfriend-modules="$SCRATCH/classes" \
  -cp "$(native "$ANDROID_JAR");$(native "$STDLIB")" \
  -d "$(native "$SCRATCH/classes")" \
  "$REPO_N/core/src/main/kotlin/com/devtunasoft/tuneros/core/ProfilePolicy.kt" \
  "$APP/ProfileStore.kt" \
  "$APP/CurrentProfileStore.kt" \
  "$APP/ProfileSelection.kt" || exit 2

echo "[w2prof] compiling persistence tests"
kotlinc -jvm-target 17 -nowarn -Xfriend-paths="$(native "$SCRATCH/classes")" \
  -cp "$(native "$SCRATCH/classes");$(native "$ANDROID_JAR");$(native "$STDLIB");$(native "$JUNIT")" \
  -d "$(native "$SCRATCH/test-classes")" \
  "$HERE_N/ProfileSelectionPersistenceTest.kt" || exit 2

echo "[w2prof] compiling foundation source-pin test"
kotlinc -jvm-target 17 -nowarn \
  -cp "$(native "$STDLIB");$(native "$JUNIT")" \
  -d "$(native "$SCRATCH/test-classes")" \
  "$HERE_N/ProfileDbFoundationTest.kt" || exit 2

echo "[w2prof] running tests"
"$JAVACMD" -cp "$(native "$SCRATCH/test-classes");$(native "$SCRATCH/classes");$(native "$STDLIB");$(native "$JUNIT");$(native "$HAMCREST");$(native "$ANDROID_JAR")" \
  org.junit.runner.JUnitCore \
  com.devtunasoft.tuneros.profiledb.ProfileSelectionPersistenceTest \
  com.devtunasoft.tuneros.profiledb.ProfileDbFoundationTest
