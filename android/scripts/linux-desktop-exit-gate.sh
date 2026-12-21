#!/usr/bin/env bash
# Run from android/app-desktop with the test runtime classpath. Exercise both
# per-class shutdown and shared native process teardown without System.exit.
set -euo pipefail
: "${CLASSPATH:?Set CLASSPATH to app-desktop test runtimeClasspath}"
repeat=${1:-3}
[[ "$repeat" =~ ^[1-9][0-9]*$ ]] || exit 2
dir=$(mktemp -d)
trap 'rm -f "$dir/NativeExitGate.java" "$dir/NativeExitGate.class"; rmdir "$dir" || true' EXIT
cat > "$dir/NativeExitGate.java" <<'JAVA'
import org.junit.runner.*;
public class NativeExitGate {
    public static void main(String... args) throws Exception {
        Class<?>[] tests = new Class<?>[args.length];
        for (int i = 0; i < args.length; ++i) tests[i] = Class.forName(args[i]);
        Result result = new JUnitCore().run(tests);
        System.out.printf("started=%d failed=%d assumptions=%d ignored=%d%n",
            result.getRunCount(), result.getFailureCount(), result.getAssumptionFailureCount(), result.getIgnoreCount());
        result.getFailures().forEach(failure -> System.err.println(failure.getTestHeader()));
        if (!result.wasSuccessful() || result.getRunCount() == 0) throw new AssertionError("test gate failed");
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
  timeout 180s java -Xmx900m -Duser.home="$HOME" -Dfile.encoding=UTF-8 -cp "$dir:$CLASSPATH" NativeExitGate "$@" || rc=$?
  echo "JVM exit $rc"
  if ((rc != 0)); then failures=$((failures+1)); fi
}
for test in "${classes[@]}"; do probe "$test"; done
for ((i=0;i<repeat;i++)); do probe "${classes[@]}"; done
echo "Failing JVM exits $failures"
((failures == 0))
