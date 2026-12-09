import importlib.util
import os
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("linux_native_closure", Path(__file__).with_name("linux-native-closure.py"))
closure = importlib.util.module_from_spec(spec)
spec.loader.exec_module(closure)


class LinuxNativeClosureTest(unittest.TestCase):
    def setUp(self):
        scratch = tempfile.TemporaryDirectory()
        self.addCleanup(scratch.cleanup)
        root = Path(scratch.name).resolve()
        self.stage = root / "with spaces"
        self.stage.mkdir()
        self.library = self.stage / "libmpv.so.2"
        self.library.touch()
        self.companion = self.stage / "libcodec.so.1"
        self.companion.touch()
        self.system = root / "system"
        self.system.mkdir()
        self.hostlib = self.system / "libc.so.6"
        self.hostlib.touch()
        mock = patch.object(closure, "SYSTEM_DIRS", (self.system,))
        mock.start()
        self.addCleanup(mock.stop)

    def loader(self, output, needed=None):
        needed_map = needed or {}

        def fake_run(cmd, *args, **kwargs):
            tool = cmd[0]
            target = Path(cmd[-1]).resolve()
            if tool == "ldd":
                return subprocess.CompletedProcess(cmd, 0, output, "")
            if tool == "readelf":
                entries = needed_map.get(target, ())
                lines = [
                    f" 0x0000000000000001 (NEEDED)             Shared library: [{soname}]"
                    for soname in entries
                ]
                return subprocess.CompletedProcess(cmd, 0, "\n".join(lines) + "\n", "")
            raise AssertionError(f"Unexpected subprocess tool: {cmd}")

        return patch.object(closure.subprocess, "run", side_effect=fake_run)

    def test_direct_needed_parses_readelf_dynamic_section_and_strips_ld_env(self):
        readelf_stdout = (
            "Dynamic section at offset 0x2dd8 contains 27 entries:\n"
            "  Tag        Type                         Name/Value\n"
            " 0x0000000000000001 (NEEDED)             Shared library: [libavcodec.so.61]\n"
            " 0x0000000000000001 (NEEDED)             Shared library: [libfreetype.so.6]\n"
            " 0x000000000000000e (SONAME)             Library soname: [libmpv.so.2]\n"
            " 0x000000000000001d (RUNPATH)            Library runpath: [$ORIGIN]\n"
        )
        with patch.dict(os.environ, {"LD_LIBRARY_PATH": "/bad/path", "LD_PRELOAD": "/bad/preload.so"}):
            with patch.object(
                closure.subprocess,
                "run",
                return_value=subprocess.CompletedProcess(["readelf", "-d", str(self.library)], 0, readelf_stdout, ""),
            ) as runner:
                self.assertEqual(closure.direct_needed(self.library), ["libavcodec.so.61", "libfreetype.so.6"])
            env = runner.call_args.kwargs["env"]
            self.assertEqual(env["LC_ALL"], "C")
            self.assertFalse(any(key.startswith("LD_") for key in env))

    def test_loader_missing_dependency_is_an_error_even_with_success_status(self):
        with self.loader("libnative.so.1 => not found\n"):
            with self.assertRaisesRegex(ValueError, "Unresolved dependency.*libnative.so.1"):
                closure.collect(self.library)

    def test_collect_preserves_paths_with_spaces_and_excludes_only_host_abi(self):
        # The ldd format uses absolute POSIX paths. Linux CI executes this fixture.
        if os.name != "posix":
            self.skipTest("Requires POSIX ldd paths")
        output = f"libcodec.so.1 => {self.companion} (0x01)\nlibc.so.6 => {self.hostlib} (0x02)\n"
        needed = {
            self.library: ("libcodec.so.1", "libc.so.6"),
            self.companion: ("libc.so.6",),
        }
        with self.loader(output, needed=needed) as loader:
            self.assertEqual(set(closure.collect(self.library, bundled_only=True)), {self.library, self.companion})
        ldd_calls = [call for call in loader.call_args_list if call.args[0][0] == "ldd"]
        self.assertEqual(ldd_calls[0].kwargs["env"]["LD_LIBRARY_PATH"], str(self.stage))

    def test_staged_nonbase_dependency_cannot_resolve_from_builder(self):
        builder_lib = self.hostlib.parent / "libcodec.so.1"
        builder_lib.touch()
        with patch.object(closure, "dependencies", return_value={"libcodec.so.1": builder_lib}):
            with patch.object(
                closure,
                "direct_needed",
                side_effect=lambda lib: ["libcodec.so.1"] if lib == self.library else [],
            ):
                with self.assertRaisesRegex(ValueError, "unbundled libcodec.so.1"):
                    closure.verify_stage(self.stage)
        with patch.dict(os.environ, {"LD_LIBRARY_PATH": str(builder_lib.parent)}):
            with patch.object(closure, "dependencies", return_value={"libc.so.6": self.hostlib}) as loader:
                with patch.object(closure, "direct_needed", return_value=["libc.so.6"]):
                    closure.verify_stage(self.stage)
                    self.assertTrue(all(not call.kwargs for call in loader.call_args_list))

    def test_packaged_host_dependency_must_be_declared_in_deb_metadata(self):
        hostlib = self.hostlib.parent / "libvulkan.so.1"
        hostlib.touch()
        with patch.object(closure, "dependencies", return_value={"libvulkan.so.1": hostlib}):
            with patch.object(closure, "direct_needed", return_value=["libvulkan.so.1"]):
                with self.assertRaisesRegex(ValueError, "Debian Depends omits libvulkan1"):
                    closure.verify_stage(self.stage, {"libc6"})
                with patch.object(closure.subprocess, "check_output", return_value="libc6 (>= 2.35), libvulkan1"):
                    declared = closure.deb_package_dependencies(self.stage / "dialbird.deb")
                closure.verify_stage(self.stage, declared)

    def test_collect_bundled_only_stops_at_host_abi_edges_while_traversing_bundled_children(self):
        self.companion.unlink()
        avcodec = self.stage / "libavcodec.so.61"
        avcodec.touch()
        dav1d = self.system / "libdav1d.so.7"
        dav1d.touch()
        freetype = self.system / "libfreetype.so.6"
        freetype.touch()
        libpng = self.system / "libpng16.so.16"
        libpng.touch()

        ldd_map = {
            "libavcodec.so.61": avcodec,
            "libdav1d.so.7": dav1d,
            "libfreetype.so.6": freetype,
            "libpng16.so.16": libpng,
            "libc.so.6": self.hostlib,
        }
        needed_graph = {
            self.library: ["libavcodec.so.61", "libfreetype.so.6", "libc.so.6"],
            avcodec: ["libdav1d.so.7", "libc.so.6"],
            dav1d: ["libc.so.6"],
        }

        def fake_direct_needed(lib):
            if lib not in needed_graph:
                raise AssertionError(f"Should not inspect DT_NEEDED of host ABI library {lib}")
            return needed_graph[lib]

        with patch.object(closure, "dependencies", return_value=ldd_map):
            with patch.object(closure, "direct_needed", side_effect=fake_direct_needed):
                self.assertEqual(
                    set(closure.collect(self.library, bundled_only=False)),
                    {self.library, avcodec, dav1d, freetype, libpng, self.hostlib},
                )
                self.assertEqual(
                    set(closure.collect(self.library, bundled_only=True)),
                    {self.library, avcodec, dav1d},
                )

        with patch.object(closure, "dependencies", return_value={"libc.so.6": self.hostlib}):
            with patch.object(closure, "direct_needed", return_value=["libavcodec.so.61"]):
                with self.assertRaisesRegex(ValueError, "Missing ldd resolution for DT_NEEDED libavcodec.so.61"):
                    closure.collect(self.library, bundled_only=True)

    def test_verify_stage_allows_host_abi_private_subdeps_and_rejects_direct_unbundled_deps(self):
        self.companion.unlink()
        avcodec = self.stage / "libavcodec.so.61"
        avcodec.touch()
        staged_dav1d = self.stage / "libdav1d.so.7"
        staged_dav1d.touch()
        system_dav1d = self.system / "libdav1d.so.7"
        system_dav1d.touch()
        freetype = self.system / "libfreetype.so.6"
        freetype.touch()
        libpng = self.system / "libpng16.so.16"
        libpng.touch()

        ldd_by_lib = {
            self.library: {
                "libavcodec.so.61": avcodec,
                "libdav1d.so.7": staged_dav1d,
                "libfreetype.so.6": freetype,
                "libpng16.so.16": libpng,
                "libc.so.6": self.hostlib,
            },
            avcodec: {
                "libdav1d.so.7": staged_dav1d,
                "libc.so.6": self.hostlib,
            },
            staged_dav1d: {
                "libc.so.6": self.hostlib,
            },
        }
        needed_by_lib = {
            self.library: ["libavcodec.so.61", "libfreetype.so.6", "libc.so.6"],
            avcodec: ["libdav1d.so.7", "libc.so.6"],
            staged_dav1d: ["libc.so.6"],
        }

        with patch.object(closure, "dependencies", side_effect=lambda lib: ldd_by_lib[lib]):
            with patch.object(closure, "direct_needed", side_effect=lambda lib: needed_by_lib[lib]):
                closure.verify_stage(self.stage, {"libc6", "libfreetype6"})
                with self.assertRaisesRegex(ValueError, "Debian Depends omits libfreetype6"):
                    closure.verify_stage(self.stage, {"libc6"})

            # Direct non-host DT_NEEDED on libmpv.so.2 must still fail closed.
            direct_png_needed = {**needed_by_lib, self.library: [*needed_by_lib[self.library], "libpng16.so.16"]}
            with patch.object(closure, "direct_needed", side_effect=lambda lib: direct_png_needed[lib]):
                with self.assertRaisesRegex(ValueError, "libmpv.so.2 requires unbundled libpng16.so.16"):
                    closure.verify_stage(self.stage, {"libc6", "libfreetype6"})

        # Direct non-host DT_NEEDED on bundled child libavcodec.so.61 resolving outside stage must fail closed.
        staged_dav1d.unlink()
        unbundled_ldd = {
            self.library: {
                "libavcodec.so.61": avcodec,
                "libdav1d.so.7": system_dav1d,
                "libfreetype.so.6": freetype,
                "libpng16.so.16": libpng,
                "libc.so.6": self.hostlib,
            },
            avcodec: {
                "libdav1d.so.7": system_dav1d,
                "libc.so.6": self.hostlib,
            },
        }
        with patch.object(closure, "dependencies", side_effect=lambda lib: unbundled_ldd[lib]):
            with patch.object(closure, "direct_needed", side_effect=lambda lib: needed_by_lib[lib]):
                with self.assertRaisesRegex(ValueError, "libavcodec.so.61 requires unbundled libdav1d.so.7"):
                    closure.verify_stage(self.stage, {"libc6", "libfreetype6"})

    def test_deb_depends_emits_single_whitespace_free_argfile_token(self):
        val = closure.deb_depends_value()
        self.assertFalse(any(ch.isspace() for ch in val), f"Unexpected whitespace in --deb-depends output: {val!r}")
        self.assertIn("libc6", val.split(","))
        self.assertIn("ca-certificates", val.split(","))
        self.assertIn("xdg-utils", val.split(","))

    def test_normalize_deb_dependencies_strips_folded_depends_and_uses_root_owner_group(self):
        deb_path = self.stage / "dialbird-desktop.deb"
        deb_path.write_bytes(b"original-deb")
        control_text = (
            "Package: dialbird-desktop\n"
            "Version: 3.4.1\n"
            "Architecture: amd64\n"
            "Depends: libc6 (>= 2.34),\n"
            " libflac8,\n"
            "\tlibpcre3\n"
            "Maintainer: Dialbird\n"
            "Description: Dialbird Desktop\n"
            " Multiline description continuation must be preserved.\n"
        )
        observed_cmds = []
        written_control = {}

        def fake_run(cmd, *args, **kwargs):
            observed_cmds.append(cmd)
            if cmd[:2] == ["dpkg-deb", "-R"]:
                unpack_dir = Path(cmd[3])
                control_file = unpack_dir / "DEBIAN" / "control"
                control_file.parent.mkdir(parents=True, exist_ok=True)
                control_file.write_text(control_text, encoding="utf-8")
                return subprocess.CompletedProcess(cmd, 0)
            if cmd[:3] == ["dpkg-deb", "--root-owner-group", "-b"]:
                unpack_dir = Path(cmd[3])
                staged_out = Path(cmd[4])
                written_control["text"] = (unpack_dir / "DEBIAN" / "control").read_text(encoding="utf-8")
                staged_out.write_bytes(b"repacked-deb")
                return subprocess.CompletedProcess(cmd, 0)
            raise AssertionError(f"Unexpected subprocess command: {cmd}")

        with patch.object(closure.subprocess, "run", side_effect=fake_run):
            with patch.object(closure.shutil, "which", return_value=None):
                closure.normalize_deb_dependencies(deb_path)

        self.assertEqual(deb_path.read_bytes(), b"repacked-deb")
        self.assertEqual(len(observed_cmds), 2)
        self.assertEqual(observed_cmds[1][:3], ["dpkg-deb", "--root-owner-group", "-b"])
        self.assertNotIn("fakeroot", observed_cmds[1])
        out_lines = written_control["text"].splitlines()
        depends_lines = [line for line in out_lines if line.startswith("Depends:")]
        self.assertEqual(len(depends_lines), 1)
        self.assertNotIn("libflac8", written_control["text"])
        self.assertNotIn("libpcre3", written_control["text"])
        self.assertIn(" Multiline description continuation must be preserved.", out_lines)


if __name__ == "__main__":
    unittest.main()
