from contextlib import redirect_stdout
from io import StringIO
import pathlib
import subprocess
import sys
import tempfile
import unittest

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import ci_guards  # noqa: E402


def _write_xml(path: pathlib.Path, body: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(f'<?xml version="1.0" encoding="utf-8"?>\n<resources>\n{body}\n</resources>\n', encoding="utf-8")


class CiGuardsTest(unittest.TestCase):
    def _build_valid_res_tree(self, res_root: pathlib.Path) -> None:
        base_strings = (
            '    <string name="hello">Hello %1$s</string>\n'
            '    <plurals name="items"><item quantity="one">%d item</item><item quantity="other">%d items</item></plurals>'
        )
        split_xml = (
            '    <string name="group_title">Group %1$s (%2$d)</string>\n'
            '    <plurals name="group_count"><item quantity="one">%d group</item><item quantity="other">%d groups</item></plurals>'
        )
        for loc in sorted(ci_guards.EXPECTED_LOCALE_DIRS):
            _write_xml(res_root / loc / "strings.xml", base_strings)
            _write_xml(res_root / loc / "channel_grouping.xml", split_xml)
        # Non-translatable resource XML in values/ only (like colors.xml / themes.xml) must be allowed.
        _write_xml(res_root / "values" / "colors.xml", '    <color name="bg">#000000</color>')

    def test_locale_xml_parity_passes_when_all_split_xmls_match(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            self.assertIsNone(ci_guards.check_locale_xml_parity(res_root))

    def test_locale_xml_parity_catches_missing_split_xml_file(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            (res_root / "values-fr" / "channel_grouping.xml").unlink()
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Locale XML file-set drift", err)
            self.assertIn("channel_grouping.xml", err)

    def test_locale_xml_parity_catches_missing_key_format_mismatch_and_libvlc_in_split_xml(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            res_root = pathlib.Path(tmp) / "composeResources"
            self._build_valid_res_tree(res_root)
            # Missing key in split XML
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Missing keys", err)
            self.assertIn("group_title", err)

            # Printf format mismatch in split XML
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                '    <string name="group_title">Grupo %1$s</string>\n'
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Format mismatch", err)

            # Banned obsolete engine name in split XML
            banned = "Lib" + "VLC"
            _write_xml(
                res_root / "values-es" / "channel_grouping.xml",
                f'    <string name="group_title">Grupo {banned} %1$s (%2$d)</string>\n'
                '    <plurals name="group_count"><item quantity="one">%d grupo</item><item quantity="other">%d grupos</item></plurals>',
            )
            err = ci_guards.check_locale_xml_parity(res_root)
            self.assertIsNotNone(err)
            self.assertIn("Stale LibVLC string", err)

    def test_unused_shared_strings_ignore_tests_and_accept_enum_names(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            android = pathlib.Path(tmp)
            _write_xml(
                android / "shared-ui/src/commonMain/composeResources/values/strings.xml",
                "".join(f'    <string name="{key}">x</string>\n' for key in ("used", "err_enum", "only_test", "used_v2")),
            )
            for source_set, text in (
                ("commonMain", "Res.string.used\nVmStringKey.ERR_ENUM"),
                ("jvmTest", "Res.string.only_test"),
            ):
                source = android / "core-vm/src" / source_set / "A.kt"
                source.parent.mkdir(parents=True)
                source.write_text(text, encoding="utf-8")
            self.assertEqual(["only_test", "used_v2"], ci_guards.find_unused_shared_strings(android))

    def test_credentials_scans_repo_wide_and_supports_include_untracked(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            repo = pathlib.Path(tmp)
            subprocess.run(["git", "init", "-q"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.email", "test@example.invalid"], cwd=repo, check=True)
            subprocess.run(["git", "config", "user.name", "Test"], cwd=repo, check=True)

            # Tracked file outside android/apple/windows (e.g. .github/workflows/) must be scanned (`VP1-OPS-09`).
            wf = repo / ".github" / "workflows" / "test.yml"
            wf.parent.mkdir(parents=True, exist_ok=True)
            leaked_url = "https://iptv.realprovider.net/" + "live/alice/s3cr3t/101.ts"
            wf.write_text(f"env:\n  STREAM: {leaked_url}\n", encoding="utf-8")
            subprocess.run(["git", "add", ".github/workflows/test.yml"], cwd=repo, check=True)

            # GitHub interprets a printed ::error:: as a live workflow annotation.
            # Assert the expected diagnostics locally for these synthetic failures.
            with redirect_stdout(StringIO()) as tracked:
                result = ci_guards.cmd_credentials(include_untracked=False, root=repo)
            self.assertEqual(result, 1)
            self.assertIn(".github/workflows/test.yml:2 [xtream_path]", tracked.getvalue())
            self.assertIn("::error::", tracked.getvalue())
            self.assertNotIn(leaked_url, tracked.getvalue())

            # Fix tracked file; add untracked file in docs/ containing a token.
            wf.write_text("env:\n  STREAM: https://example.invalid/live/u/p/1.ts\n", encoding="utf-8")
            self.assertEqual(ci_guards.cmd_credentials(include_untracked=False, root=repo), 0)

            doc = repo / "docs" / "notes.md"
            doc.parent.mkdir(parents=True, exist_ok=True)
            leaked_tok = "X-Plex-" + "Token: RealLeakedToken98765"
            doc.write_text(f"Example: {leaked_tok}\n", encoding="utf-8")

            # Tracked-only stays clean; --include-untracked catches it.
            self.assertEqual(ci_guards.cmd_credentials(include_untracked=False, root=repo), 0)
            with redirect_stdout(StringIO()) as untracked:
                result = ci_guards.cmd_credentials(include_untracked=True, root=repo)
            self.assertEqual(result, 1)
            self.assertIn("docs/notes.md:1 [plex_token]", untracked.getvalue())
            self.assertIn("::error::", untracked.getvalue())
            self.assertNotIn(leaked_tok, untracked.getvalue())


if __name__ == "__main__":
    unittest.main()
