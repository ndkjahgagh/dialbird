import importlib.util
import os
from pathlib import Path, PurePosixPath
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

    def test_runtime_abi_versions_come_from_elf_needs_and_compare_numerically(self):
        (self.stage / "launcher").write_bytes(b"\x7fELF")
        output = """Version definition section:
  Name: GLIBC_9.99
Version needs section '.gnu.version_r':
  Name: GLIBC_2.9
  Name: GLIBC_2.34
  Name: GLIBCXX_3.4.30
"""
        with patch.object(closure.subprocess, "run", return_value=subprocess.CompletedProcess([], 0, output)):
            versions = closure.required_abi_versions(self.stage)
        self.assertEqual({"GLIBC": "2.34", "GLIBCXX": "3.4.30"}, versions)
        with patch.object(closure.subprocess, "check_output", return_value=" GLIBCXX_3.4.30@GLIBCXX_3.4.30 12"):
            deps = closure.deb_versioned_dependencies(versions)
        self.assertIn("libc6 (>= 2.34)", deps)
        self.assertIn("libstdc++6 (>= 12)", deps)
        rpm = closure.rpm_requires_list("x86_64", versions)
        self.assertEqual(rpm, closure.rpm_requires_value("x86_64", versions).split(","))
        self.assertIn("libc.so.6(GLIBC_2.34)(64bit)", rpm)
        self.assertIn("libstdc++.so.6(GLIBCXX_3.4.30)(64bit)", rpm)

    def test_deb_depends_emits_single_whitespace_free_argfile_token(self):
        val = closure.deb_depends_value()
        self.assertFalse(any(ch.isspace() for ch in val), f"Unexpected whitespace in --deb-depends output: {val!r}")
        self.assertIn("libc6", val.split(","))
        self.assertIn("ca-certificates", val.split(","))
        self.assertIn("python3", val.split(","))
        self.assertIn("python3-gi", val.split(","))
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


    def test_rpm_requires_mirror_every_deb_host_package_as_soname_capability(self):
        val = closure.rpm_requires_value("x86_64")
        self.assertFalse(any(ch.isspace() for ch in val), f"Unexpected whitespace in --rpm-requires output: {val!r}")
        entries = val.split(",")
        for package in [*closure.HOST_ABI_PACKAGES, *closure.ADDITIONAL_DEB_DEPENDENCIES]:
            if package in closure.RPM_SONAME_BY_PACKAGE:
                self.assertIn(f"{closure.RPM_SONAME_BY_PACKAGE[package]}()(64bit)", entries)
        self.assertIn("libc.so.6()(64bit)", entries)
        self.assertIn("libXtst.so.6()(64bit)", entries)
        self.assertIn("ca-certificates", entries)
        self.assertIn("python3", entries)
        self.assertIn("python3-gobject", entries)
        self.assertIn("xdg-utils", entries)
        self.assertFalse(any(name in entries for name in ("libc6", "libflac8", "libpcre3")))
        self.assertEqual(closure.rpm_capability("libc.so.6", "armv7hl"), "libc.so.6")
        self.assertTrue(set(closure.HOST_ABI_PACKAGES) <= set(closure.RPM_SONAME_BY_PACKAGE))

    def test_verify_stage_checks_rpm_requires_capabilities(self):
        ldd = {self.library: {"libc.so.6": self.hostlib}, self.companion: {"libc.so.6": self.hostlib}}
        with patch.object(closure, "dependencies", side_effect=lambda lib: ldd[lib]):
            with patch.object(closure, "direct_needed", side_effect=lambda lib: ["libc.so.6"]):
                closure.verify_stage(self.stage, None, {"libc.so.6()(64bit)"}, "x86_64")
                with self.assertRaisesRegex(ValueError, r"RPM Requires omits libc.so.6\(\)\(64bit\)"):
                    closure.verify_stage(self.stage, None, {"glibc"}, "x86_64")

    def test_build_rpm_spec_keeps_metadata_files_and_scriptlets_with_portable_requires(self):
        spec = closure.build_rpm_spec(
            header={"NAME": "dialbird", "VERSION": "3.4.3", "RELEASE": "1", "EPOCH": "", "SUMMARY": "Dialbird 100%",
                    "LICENSE": "Proprietary", "VENDOR": "Dialbird", "URL": "", "GROUP": "", "PACKAGER": "",
                    "ARCH": "x86_64"},
            description="Desktop app",
            prefixes=["/opt"],
            provides=["dialbird", "dialbird = 3.4.3-1"],
            requires=closure.rpm_requires_list("x86_64"),
            scriptlets={"%post": ("/bin/sh", "xdg-desktop-menu install /opt/dialbird/lib/dialbird.desktop"),
                        "%preun": ("/usr/bin/lua", "print(1)")},
            files=[(0o40755, "root", "root", 0, "/opt/dialbird"),
                   (0o100755, "root", "root", 0, "/opt/dialbird/bin/Dialbird"),
                   (0o120777, "root", "root", 0, "/opt/dialbird/lib/libmpv.so"),
                   (0o100644, "root", "root", closure.RPMFILE_CONFIG | closure.RPMFILE_NOREPLACE,
                    "/opt/dialbird/lib/app/Dialbird.cfg")],
            staging_dir=PurePosixPath("/tmp/payload"),
        )
        lines = spec.splitlines()
        self.assertIn("AutoReqProv: no", lines)
        self.assertIn("Summary: Dialbird 100%%", lines)
        self.assertIn("Prefix: /opt", lines)
        self.assertIn("Requires: libc.so.6()(64bit)", lines)
        self.assertIn("Requires: xdg-utils", lines)
        self.assertEqual(len([l for l in lines if l.startswith("Requires:")]), len(closure.rpm_requires_list("x86_64")))
        self.assertIn('%dir %attr(0755,root,root) "/opt/dialbird"', lines)
        self.assertIn('%attr(0755,root,root) "/opt/dialbird/bin/Dialbird"', lines)
        self.assertIn('%attr(-,root,root) "/opt/dialbird/lib/libmpv.so"', lines)
        self.assertIn('%config(noreplace) %attr(0644,root,root) "/opt/dialbird/lib/app/Dialbird.cfg"', lines)
        self.assertIn("%post", lines)
        self.assertIn("%preun -p /usr/bin/lua", lines)
        self.assertIn('cp -a -- /tmp/payload/. "%{buildroot}/"', lines)
        self.assertIn("%global __os_install_post %{nil}", lines)
        with self.assertRaisesRegex(ValueError, "Unsupported character"):
            closure.build_rpm_spec({"NAME": "x", "VERSION": "1", "RELEASE": "1"}, "", [], [], [], {},
                                   [(0o100644, "root", "root", 0, "/opt/x/a*b")], Path("/tmp/p"))

    def test_build_rpm_spec_prevents_shell_macro_and_header_injection(self):
        # VP1-OPS-08: staging path with $(), backticks, $VAR, quotes, and % must be single-quoted via shlex.quote
        # with % escaped to %% so neither bash nor rpmbuild expands it.
        tricky_stage = PurePosixPath('/tmp/dir $(id) `uname` $HOME "q" 100%')
        spec = closure.build_rpm_spec(
            header={"NAME": "dialbird", "VERSION": "3.5.4", "RELEASE": "1", "EPOCH": "2", "SUMMARY": "App",
                    "LICENSE": "Proprietary", "VENDOR": "", "URL": "", "GROUP": "", "PACKAGER": "", "ARCH": "x86_64"},
            description="Desc",
            prefixes=[],
            provides=[],
            requires=[],
            scriptlets={"%post": ("/bin/sh", "echo ok")},
            files=[(0o100644, "root", "root", 0, "/opt/dialbird/app")],
            staging_dir=tricky_stage,
        )
        self.assertIn("Epoch: 2", spec.splitlines())
        self.assertIn(
            """cp -a -- '/tmp/dir $(id) `uname` $HOME "q" 100%%/.' "%{buildroot}/" """.rstrip(),
            spec.splitlines(),
        )
        with self.assertRaisesRegex(ValueError, "Invalid non-integer RPM Epoch"):
            closure.build_rpm_spec(
                {"NAME": "x", "VERSION": "1", "RELEASE": "1", "EPOCH": "1\n%post\nid"},
                "", [], [], [], {}, [(0o100644, "root", "root", 0, "/opt/x/a")], PurePosixPath("/tmp/p"),
            )
        with self.assertRaisesRegex(ValueError, "Unsupported RPM scriptlet program"):
            closure.build_rpm_spec(
                {"NAME": "x", "VERSION": "1", "RELEASE": "1"},
                "", [], [], [], {"%post": ("/bin/sh -c id", "echo hi")},
                [(0o100644, "root", "root", 0, "/opt/x/a")], PurePosixPath("/tmp/p"),
            )
        with self.assertRaisesRegex(ValueError, "Unsupported control character"):
            closure.build_rpm_spec(
                {"NAME": "x", "VERSION": "1\n%post", "RELEASE": "1"},
                "", [], [], [], {}, [(0o100644, "root", "root", 0, "/opt/x/a")], PurePosixPath("/tmp/p"),
            )

    def test_normalize_rpm_dependencies_rebuilds_payload_with_portable_requires(self):
        rpm_path = self.stage / "dialbird-3.4.3-1.x86_64.rpm"
        rpm_path.write_bytes(b"original-rpm")
        captured = {}
        header_values = ["dialbird", "3.4.3", "1", "(none)", "Dialbird", "Proprietary", "Dialbird", "(none)",
                         "(none)", "(none)", "x86_64"]

        def fake_run(cmd, *args, **kwargs):
            if cmd[:2] == ["rpm", "-qp"]:
                fmt = cmd[cmd.index("--qf") + 1]
                if fmt.startswith("%{NAME}"):
                    out = "\x1f".join(header_values)
                elif fmt == "%{DESCRIPTION}":
                    out = "Dialbird Desktop"
                elif "PREFIXES" in fmt:
                    out = "/opt\n"
                elif "PROVIDENEVRS" in fmt:
                    out = "dialbird\ndialbird = 3.4.3-1\n"
                elif fmt == "%{POSTIN}":
                    out = "xdg-desktop-menu install /opt/dialbird/lib/dialbird-Dialbird.desktop"
                elif fmt == "%{POSTINPROG}":
                    out = "/bin/sh"
                elif "FILEMODES" in fmt:
                    out = "16877\troot\troot\t0\t/opt/dialbird\n33261\troot\troot\t0\t/opt/dialbird/bin/Dialbird\n"
                else:
                    out = "(none)"
                return subprocess.CompletedProcess(cmd, 0, out, "")
            if cmd[0] == "cpio":
                self.assertIn("--no-absolute-filenames", cmd)
                return subprocess.CompletedProcess(cmd, 0)
            if cmd[0] == "rpmbuild":
                spec_file = Path(cmd[-1])
                captured["spec"] = spec_file.read_text(encoding="utf-8")
                captured["cmd"] = cmd
                rpmdir = Path(next(arg.split(" ", 1)[1] for arg in cmd if arg.startswith("_rpmdir ")))
                rpmdir.mkdir(parents=True, exist_ok=True)
                (rpmdir / "normalized.rpm").write_bytes(b"rebuilt-rpm")
                return subprocess.CompletedProcess(cmd, 0)
            raise AssertionError(f"Unexpected subprocess command: {cmd}")

        class FakePopen:
            def __init__(self, cmd, stdout=None):
                assert cmd[0] == "rpm2cpio"
                self.stdout = open(os.devnull, "rb")

            def __enter__(self):
                return self

            def __exit__(self, *exc):
                self.stdout.close()
                return False

            def wait(self, timeout=None):
                return 0

        with patch.object(closure.subprocess, "run", side_effect=fake_run):
            with patch.object(closure.subprocess, "Popen", FakePopen):
                closure.normalize_rpm_dependencies(rpm_path)

        self.assertEqual(rpm_path.read_bytes(), b"rebuilt-rpm")
        spec = captured["spec"]
        self.assertIn("Requires: libc.so.6()(64bit)", spec)
        self.assertIn("AutoReqProv: no", spec)
        self.assertNotIn("Epoch:", spec)
        self.assertIn("%post\nxdg-desktop-menu install", spec)
        self.assertIn('%attr(0755,root,root) "/opt/dialbird/bin/Dialbird"', spec)
        self.assertEqual(captured["cmd"][:5], ["rpmbuild", "-bb", "--quiet", "--target", "x86_64"])


if __name__ == "__main__":
    unittest.main()
