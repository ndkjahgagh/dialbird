from contextlib import redirect_stdout
from io import StringIO
import pathlib
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import require_executed_tests  # noqa: E402


class RequireExecutedTestsTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.results = pathlib.Path(tmp.name)

    def _report(self, suite: str, tests: int, skipped: int, package: str = "com.example") -> None:
        (self.results / f"TEST-{package}.{suite}.xml").write_text(
            f'<testsuite name="{package}.{suite}" tests="{tests}" skipped="{skipped}" failures="0" errors="0"/>',
            encoding="utf-8",
        )

    def _run(self, *args: str) -> tuple[int, str]:
        with redirect_stdout(StringIO()) as output:
            code = require_executed_tests.main([str(self.results), *args])
        return code, output.getvalue()

    def test_executed_suites_pass_without_annotations(self) -> None:
        self._report("NativeTest", 3, 0)
        self._report("GlTest", 2, 0)
        code, output = self._run("--require", "NativeTest", "--warn-skipped", "GlTest")
        self.assertEqual(code, 0)
        self.assertNotIn("::", output)

    def test_skip_in_required_suite_fails(self) -> None:
        self._report("NativeTest", 3, 1)
        code, output = self._run("--require", "NativeTest")
        self.assertEqual(code, 1)
        self.assertIn("::error::1 required test(s) skipped in NativeTest", output)

    def test_skip_in_host_dependent_suite_warns(self) -> None:
        self._report("GlTest", 2, 1)
        code, output = self._run("--warn-skipped", "GlTest")
        self.assertEqual(code, 0)
        self.assertIn("::warning::1 test(s) skipped in GlTest", output)

    def test_missing_empty_ambiguous_or_unreadable_results_fail_for_both_kinds(self) -> None:
        self._report("EmptyTest", 0, 0)
        self._report("TwiceTest", 1, 0, "com.a")
        self._report("TwiceTest", 1, 0, "com.b")
        (self.results / "TEST-com.example.BrokenTest.xml").write_text("<testsuite", encoding="utf-8")
        for option in ("--require", "--warn-skipped"):
            for suite in ("AbsentTest", "EmptyTest", "TwiceTest", "BrokenTest"):
                with self.subTest(option=option, suite=suite):
                    code, output = self._run(option, suite)
                    self.assertEqual(code, 1)
                    self.assertIn("::error::", output)


if __name__ == "__main__":
    unittest.main()
