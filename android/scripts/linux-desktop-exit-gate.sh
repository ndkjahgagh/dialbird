#!/usr/bin/env bash
# Run through the Gradle task :app-desktop:linuxDesktopExitGate, which supplies the
# test classpath, packaged libmpv and staged notices. Exercise both per-class
# shutdown and shared native process teardown without System.exit.
set -euo pipefail
: "${CLASSPATH:?Set CLASSPATH to app-desktop test runtimeClasspath}"
: "${DIALBIRD_MPV_DIR:?Set DIALBIRD_MPV_DIR to the staged libmpv directory}"
: "${DIALBIRD_STAGED_NOTICES:?Set DIALBIRD_STAGED_NOTICES to the staged notices file}"
repeat=${1:-3}
[[ "$repeat" =~ ^[1-9][0-9]*$ ]] || exit 2
dir=$(mktemp -d)
trap 'rm -f "$dir"/NativeExitGate*; rmdir "$dir" || true' EXIT
cat > "$dir/NativeExitGate.java" <<'JAVA'
import org.junit.runner.*;
import org.junit.runner.notification.*;
public class NativeExitGate {
    // Skipping this suite would leave native teardown untested.
    static final String NATIVE_SUITE = "V343DesktopGlReadbackOrientationTest";
    public static void main(String... args) throws Exception {
        Class<?>[] tests = new Class<?>[args.length];
        for (int i = 0; i < args.length; ++i) tests[i] = Class.forName(args[i]);
        int[] nativeSkips = {0};
        JUnitCore core = new JUnitCore();
        core.addListener(new RunListener() {
            @Override public void testAssumptionFailure(Failure failure) {
                System.out.println("Skipped " + failure.getTestHeader() + ": " + failure.getMessage());
                recordSkip(failure.getDescription());
            }
            @Override public void testIgnored(Description test) {
                recordSkip(test);
            }
            private void recordSkip(Description test) {
                if (test.getClassName() != null && test.getClassName().endsWith("." + NATIVE_SUITE)) nativeSkips[0]++;
            }
        });
        Result result = core.run(tests);
        System.out.printf("started=%d failed=%d assumptions=%d ignored=%d%n",
            result.getRunCount(), result.getFailureCount(), result.getAssumptionFailureCount(), result.getIgnoreCount());
        result.getFailures().forEach(failure -> System.err.println(failure.getTestHeader() + ": " + failure.getMessage()));
        if (!result.wasSuccessful() || result.getRunCount() == 0) throw new AssertionError("test gate failed");
        if (nativeSkips[0] > 0) throw new AssertionError("native libmpv tests were skipped");
    }
}
JAVA
javac "$dir/NativeExitGate.java"
names=(DesktopOsBridgesHardeningTest DesktopPlayIconTest player.V343DesktopGlReadbackOrientationTest Wave6BDesktopOsIntegrationTest)
classes=("${names[@]/#/com.dialbird.app.windows.desktop.}")
failures=0
probe() {
  echo "Running $*"
  local rc=0
  # The app rejects software renderers for speed. Build hosts have no GPU, so allow one here;
  # otherwise the native rendering test could never run.
  timeout 180s java -Xmx900m -Duser.home="$HOME" -Dfile.encoding=UTF-8 -Ddialbird.mpv.allowSoftwareGlPbo=true \
    -Ddialbird.mpv.dir="$DIALBIRD_MPV_DIR" -Ddialbird.test.stagedNotices="$DIALBIRD_STAGED_NOTICES" -cp "$dir:$CLASSPATH" NativeExitGate "$@" || rc=$?
  echo "JVM exit $rc"
  if ((rc != 0)); then failures=$((failures+1)); fi
}
for test in "${classes[@]}"; do probe "$test"; done
for ((i=0;i<repeat;i++)); do probe "${classes[@]}"; done
echo "Failing JVM exits $failures"
((failures == 0))
