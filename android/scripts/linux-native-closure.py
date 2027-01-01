"""Resolve Linux desktop dependencies and verify the packaged loader closure."""
import argparse
from collections import deque
import os
from pathlib import Path
import re
import shlex
import shutil
import stat
import subprocess
import sys
import tempfile


HOST_ABI_PACKAGES = {
    "libc6": ("ld-linux", "libc.so.", "libm.so.", "libdl.so.", "librt.so.", "libpthread.so.",
              "libresolv.so.", "libutil.so.", "libanl.so.", "libBrokenLocale.so."),
    "libgcc-s1": ("libgcc_s.so.",),
    "libstdc++6": ("libstdc++.so.",),
    "zlib1g": ("libz.so.",),
    "libexpat1": ("libexpat.so.",),
    "libfontconfig1": ("libfontconfig.so.",),
    "libfreetype6": ("libfreetype.so.",),
    "libgl1": ("libGL.so.",),
    "libglx0": ("libGLX.so.",),
    "libglvnd0": ("libGLdispatch.so.",),
    "libegl1": ("libEGL.so.",),
    "libopengl0": ("libOpenGL.so.",),
    "libgbm1": ("libgbm.so.",),
    "libdrm2": ("libdrm.so.",),
    "libvulkan1": ("libvulkan.so.",),
    "libwayland-client0": ("libwayland-client.so.",),
    "libwayland-server0": ("libwayland-server.so.",),
    "libwayland-egl1": ("libwayland-egl.so.",),
    "libx11-6": ("libX11.so.",),
    "libx11-xcb1": ("libX11-xcb.so.",),
    "libxext6": ("libXext.so.",),
    "libxfixes3": ("libXfixes.so.",),
    "libxrandr2": ("libXrandr.so.",),
    "libxrender1": ("libXrender.so.",),
    "libxcursor1": ("libXcursor.so.",),
    "libxi6": ("libXi.so.",),
    "libxinerama1": ("libXinerama.so.",),
    "libxss1": ("libXss.so.",),
    "libxxf86vm1": ("libXxf86vm.so.",),
    "libxau6": ("libXau.so.",),
    "libxdmcp6": ("libXdmcp.so.",),
    "libxcb1": ("libxcb.so.",),
    "libxkbcommon0": ("libxkbcommon.so.",),
    "libasound2": ("libasound.so.",),
    "libpulse0": ("libpulse.so.", "libpulsecommon-"),
    "libpipewire-0.3-0": ("libpipewire-0.3.so.",),
    "libdbus-1-3": ("libdbus-1.so.",),
    "libsystemd0": ("libsystemd.so.",),
    "libudev1": ("libudev.so.",),
}
ADDITIONAL_DEB_DEPENDENCIES = ("ca-certificates", "libxtst6", "python3", "python3-gi", "xdg-utils")
# RPM equivalents: RPM distributions name library packages differently (and per distribution), so the portable
# form is the soname capability each library package provides, one per HOST_ABI_PACKAGES entry.
RPM_SONAME_BY_PACKAGE = {
    "libc6": "libc.so.6",
    "libgcc-s1": "libgcc_s.so.1",
    "libstdc++6": "libstdc++.so.6",
    "zlib1g": "libz.so.1",
    "libexpat1": "libexpat.so.1",
    "libfontconfig1": "libfontconfig.so.1",
    "libfreetype6": "libfreetype.so.6",
    "libgl1": "libGL.so.1",
    "libglx0": "libGLX.so.0",
    "libglvnd0": "libGLdispatch.so.0",
    "libegl1": "libEGL.so.1",
    "libopengl0": "libOpenGL.so.0",
    "libgbm1": "libgbm.so.1",
    "libdrm2": "libdrm.so.2",
    "libvulkan1": "libvulkan.so.1",
    "libwayland-client0": "libwayland-client.so.0",
    "libwayland-server0": "libwayland-server.so.0",
    "libwayland-egl1": "libwayland-egl.so.1",
    "libx11-6": "libX11.so.6",
    "libx11-xcb1": "libX11-xcb.so.1",
    "libxext6": "libXext.so.6",
    "libxfixes3": "libXfixes.so.3",
    "libxrandr2": "libXrandr.so.2",
    "libxrender1": "libXrender.so.1",
    "libxcursor1": "libXcursor.so.1",
    "libxi6": "libXi.so.6",
    "libxinerama1": "libXinerama.so.1",
    "libxss1": "libXss.so.1",
    "libxxf86vm1": "libXxf86vm.so.1",
    "libxau6": "libXau.so.6",
    "libxdmcp6": "libXdmcp.so.6",
    "libxcb1": "libxcb.so.1",
    "libxkbcommon0": "libxkbcommon.so.0",
    "libasound2": "libasound.so.2",
    "libpulse0": "libpulse.so.0",
    "libpipewire-0.3-0": "libpipewire-0.3.so.0",
    "libdbus-1-3": "libdbus-1.so.3",
    "libsystemd0": "libsystemd.so.0",
    "libudev1": "libudev.so.1",
    "libxtst6": "libXtst.so.6",
}
# Same package names on Fedora/RHEL and openSUSE.
ADDITIONAL_RPM_PACKAGES = ("ca-certificates", "python3", "python3-gobject", "xdg-utils")
RPM_64BIT_ARCHES = frozenset({"x86_64", "amd64", "aarch64", "arm64", "ppc64", "ppc64le", "s390x", "riscv64"})
RPM_SCRIPTLETS = (("PRETRANS", "%pretrans"), ("PREIN", "%pre"), ("POSTIN", "%post"),
                  ("PREUN", "%preun"), ("POSTUN", "%postun"), ("POSTTRANS", "%posttrans"))
ALLOWED_RPM_SCRIPTLET_PROGRAMS = frozenset({
    "",
    "/bin/sh",
    "/bin/bash",
    "/usr/bin/sh",
    "/usr/bin/bash",
    "/bin/lua",
    "/usr/bin/lua",
    "/sbin/ldconfig",
    "/usr/sbin/ldconfig",
    "<lua>",
})
RPM_HEADER_TAGS = ("NAME", "VERSION", "RELEASE", "EPOCH", "SUMMARY", "LICENSE", "VENDOR", "URL", "GROUP",
                   "PACKAGER", "ARCH")
RPMFILE_CONFIG = 1 << 0
RPMFILE_NOREPLACE = 1 << 4
RPMFILE_GHOST = 1 << 6
SYSTEM_DIRS = tuple(Path(path).resolve() for path in ("/lib", "/lib64", "/usr/lib", "/usr/lib64"))
LOADER_PATH = re.compile(r"^(?:(?P<name>\S+)\s+=>\s+)?(?P<path>/.*?)\s+\(0x[0-9a-fA-F]+\)$")
NEEDED_LIBRARY = re.compile(r"\(NEEDED\)\s+Shared library:\s*\[([^\]]+)\]")


def direct_needed(library: Path) -> list[str]:
    env = {key: value for key, value in os.environ.items() if not key.startswith("LD_")}
    env["LC_ALL"] = "C"
    result = subprocess.run(["readelf", "-d", str(library)], env=env, text=True, capture_output=True, timeout=15)
    if result.returncode:
        raise ValueError(f"Could not inspect ELF dynamic section of {library}: {(result.stderr or result.stdout).strip()}")
    return NEEDED_LIBRARY.findall(result.stdout)


def dependencies(library, search_directory=None):
    env = {key: value for key, value in os.environ.items() if not key.startswith("LD_")}
    env["LC_ALL"] = "C"
    if search_directory is not None:
        env["LD_LIBRARY_PATH"] = str(search_directory)
    result = subprocess.run(["ldd", str(library)], env=env, text=True, capture_output=True, timeout=15)
    if result.returncode:
        raise ValueError(f"Could not inspect {library}: {(result.stderr or result.stdout).strip()}")
    resolved = {}
    for raw_line in result.stdout.splitlines():
        line = raw_line.strip()
        if not line or line.startswith("linux-vdso"):
            continue
        match = LOADER_PATH.fullmatch(line)
        if not match:
            raise ValueError(f"Unresolved dependency for {library}: {line}")
        raw_path = Path(match["path"])
        path = raw_path.resolve(strict=True)
        resolved[match["name"] or raw_path.name] = path
    if not resolved:
        raise ValueError(f"No dynamic dependencies inspected for {library}")
    return resolved


def host_package(soname, path):
    if any(path.is_relative_to(root) for root in SYSTEM_DIRS):
        return next((package for package, prefixes in HOST_ABI_PACKAGES.items() if soname.startswith(prefixes)), None)
    return None


def _lookup_needed(soname, resolved, library):
    path = resolved.get(soname)
    if path is None and "/" in soname:
        path = resolved.get(Path(soname).name)
    if path is None:
        raise ValueError(f"Missing ldd resolution for DT_NEEDED {soname} of {library}")
    return path.resolve(strict=True)


def collect(main, bundled_only=False):
    main = main.absolute()
    main_resolved = main.resolve(strict=True)
    resolved = dependencies(main, search_directory=main.parent)
    libs = {main_resolved}
    if not bundled_only:
        libs.update(resolved.values())
        return sorted(libs)
    queue = deque([main_resolved])
    visited = {main_resolved}
    while queue:
        current = queue.popleft()
        for soname in direct_needed(current):
            if soname in (main.name, main_resolved.name) or (
                (main.parent / soname).exists() and (main.parent / soname).resolve() == main_resolved
            ):
                continue
            path = _lookup_needed(soname, resolved, current)
            if host_package(soname, path) is not None:
                continue
            libs.add(path)
            if path not in visited:
                visited.add(path)
                queue.append(path)
    return sorted(libs)


def verify_stage(directory, declared_packages=None, declared_rpm_requires=None, rpm_arch=None):
    directory = directory.resolve(strict=True)
    if not any((directory / name).is_file() for name in ("libmpv.so.2", "libmpv.so")):
        raise ValueError(f"No packaged libmpv in {directory}")
    packaged = sorted({p.resolve(strict=True) for p in directory.glob("*.so*")})
    for library in packaged:
        if not library.is_relative_to(directory):
            raise ValueError(f"Packaged library points outside {directory}: {library}")
    packaged_set = set(packaged)
    for library in packaged:
        resolved = dependencies(library)
        for soname in direct_needed(library):
            if soname == library.name or (
                (directory / soname).exists() and (directory / soname).resolve() == library
            ):
                continue
            path = _lookup_needed(soname, resolved, library)
            if path in packaged_set:
                continue
            package = host_package(soname, path)
            if package is None:
                raise ValueError(f"Packaged library {library.name} requires unbundled {soname}: {path}")
            if declared_packages is not None and package not in declared_packages:
                raise ValueError(f"Debian Depends omits {package} required by {library.name} for {soname}")
            if declared_rpm_requires is not None:
                capability = rpm_capability(RPM_SONAME_BY_PACKAGE[package], rpm_arch)
                if capability not in declared_rpm_requires:
                    raise ValueError(f"RPM Requires omits {capability} required by {library.name} for {soname}")


def deb_package_dependencies(path):
    dependencies = subprocess.check_output(["dpkg-deb", "-f", str(path), "Depends"], text=True, timeout=15)
    return {match[1] for entry in dependencies.split(",")
            if "|" not in entry and (match := re.match(r"\s*([a-z0-9][a-z0-9+.-]+)", entry))}


def deb_depends_value() -> str:
    # No spaces: Compose Multiplatform writes freeArgs unquoted into jpackage @argfiles,
    # where whitespace splits tokens and breaks --linux-package-deps.
    return ",".join(sorted([*HOST_ABI_PACKAGES, *ADDITIONAL_DEB_DEPENDENCIES]))


def required_abi_versions(root: Path) -> dict[str, str]:
    """Collect requirements, ignoring versions merely defined by a bundled ELF."""
    maxima = {}
    for candidate in root.rglob("*"):
        if candidate.is_symlink() or not candidate.is_file():
            continue
        with candidate.open("rb") as src:
            if src.read(4) != b"\x7fELF":
                continue
        result = subprocess.run(
            ["readelf", "--wide", "--version-info", str(candidate)], check=True,
            capture_output=True, text=True, env={**os.environ, "LC_ALL": "C"}, timeout=30,
        )
        needs = False
        for line in result.stdout.splitlines():
            if line.startswith("Version "):
                needs = line.startswith("Version needs section")
            if needs and (match := re.search(r"\bName:\s+(GLIBCXX|GLIBC)_([0-9]+(?:\.[0-9]+)+)\b", line)):
                family, version = match.groups()
                maxima[family] = max(maxima.get(family, ()), tuple(map(int, version.split("."))))
    return {name: ".".join(map(str, version)) for name, version in maxima.items()}


def deb_versioned_dependencies(versions: dict[str, str]) -> str:
    dependencies = {name: name for name in [*HOST_ABI_PACKAGES, *ADDITIONAL_DEB_DEPENDENCIES]}
    if "GLIBC" in versions:
        dependencies["libc6"] = f"libc6 (>= {versions['GLIBC']})"
    if "GLIBCXX" in versions:
        # GLIBCXX_3.4.* versions are symbol names, not libstdc++6 package versions.
        symbols = subprocess.check_output(
            ["dpkg-query", "--control-show", "libstdc++6", "symbols"], text=True, timeout=15,
        )
        marker = f"GLIBCXX_{versions['GLIBCXX']}"
        entry = re.search(rf"^\s*{re.escape(marker)}@{re.escape(marker)}\s+(\S+)", symbols, re.MULTILINE)
        if not entry:
            raise ValueError(f"Unable to establish libstdc++6 package version for {marker}")
        dependencies["libstdc++6"] = f"libstdc++6 (>= {entry.group(1)})"
    return ", ".join(dependencies[name] for name in sorted(dependencies))


def normalize_deb_dependencies(deb_path: Path) -> None:
    """Replace jpackage's builder-specific transitive ldd Depends (e.g. libflac8/libpcre3)
    with the portable HOST_ABI_PACKAGES + ADDITIONAL_DEB_DEPENDENCIES set."""
    deb_path = deb_path.resolve(strict=True)
    with tempfile.TemporaryDirectory(prefix="dialbird-deb-norm-") as tmp:
        unpack_dir = Path(tmp) / "pkg"
        subprocess.run(["dpkg-deb", "-R", str(deb_path), str(unpack_dir)], check=True, timeout=120)
        clean_depends = deb_versioned_dependencies(required_abi_versions(unpack_dir))
        control_path = unpack_dir / "DEBIAN" / "control"
        lines = control_path.read_text(encoding="utf-8").splitlines()
        replaced = False
        skipping_depends_continuation = False
        out_lines = []
        for line in lines:
            if skipping_depends_continuation:
                if line.startswith((" ", "\t")):
                    continue
                skipping_depends_continuation = False
            if line.startswith("Depends:"):
                out_lines.append(f"Depends: {clean_depends}")
                replaced = True
                skipping_depends_continuation = True
            else:
                out_lines.append(line)
        if not replaced:
            out_lines.append(f"Depends: {clean_depends}")
        control_path.write_text("\n".join(out_lines) + "\n", encoding="utf-8")

        staged_out = Path(tmp) / deb_path.name
        repack_cmd = ["dpkg-deb", "--root-owner-group", "-b", str(unpack_dir), str(staged_out)]
        subprocess.run(repack_cmd, check=True, stdout=subprocess.DEVNULL, timeout=180)
        shutil.move(str(staged_out), str(deb_path))


def rpm_capability(soname: str, arch=None) -> str:
    """Soname capability as rpmbuild's dependency generator writes it (e.g. libc.so.6()(64bit))."""
    machine = (arch or platform_machine()).lower()
    return f"{soname}()(64bit)" if machine in RPM_64BIT_ARCHES else soname


def platform_machine() -> str:
    return os.uname().machine if hasattr(os, "uname") else "x86_64"


def rpm_requires_list(arch=None, versions=None) -> list[str]:
    sonames = {RPM_SONAME_BY_PACKAGE[package] for package in HOST_ABI_PACKAGES}
    sonames.update(RPM_SONAME_BY_PACKAGE[package] for package in ADDITIONAL_DEB_DEPENDENCIES
                   if package in RPM_SONAME_BY_PACKAGE)
    requires = [rpm_capability(soname, arch) for soname in sonames]
    suffix = "(64bit)" if (arch or platform_machine()).lower() in RPM_64BIT_ARCHES else ""
    for family, version in (versions or {}).items():
        soname = {"GLIBC": "libc.so.6", "GLIBCXX": "libstdc++.so.6"}[family]
        requires.append(f"{soname}({family}_{version}){suffix}")
    return sorted(requires) + sorted(ADDITIONAL_RPM_PACKAGES)


def rpm_requires_value(arch=None, versions=None) -> str:
    # No spaces, for the same jpackage @argfile reason as deb_depends_value().
    return ",".join(rpm_requires_list(arch, versions))


def _rpm_query(rpm_path: Path, query_format: str) -> str:
    return subprocess.run(
        ["rpm", "-qp", "--nosignature", "--nodigest", "--qf", query_format, str(rpm_path)],
        check=True, capture_output=True, text=True, timeout=60,
    ).stdout


def rpm_package_requires(path) -> set[str]:
    output = subprocess.run(
        ["rpm", "-qp", "--nosignature", "--nodigest", "--requires", str(path)],
        check=True, capture_output=True, text=True, timeout=60,
    ).stdout
    return {line.split()[0] for line in output.splitlines() if line.strip() and not line.startswith("rpmlib(")}


def _spec_value(value: str) -> str:
    if any(ch in value for ch in ("\r", "\n", "\x00")):
        raise ValueError(f"Unsupported control character in RPM spec header value {value!r}")
    return value.replace("%", "%%")


def _spec_multiline(value: str) -> str:
    if "\x00" in value:
        raise ValueError("Unsupported NUL byte in RPM spec multiline section")
    return value.replace("\r\n", "\n").replace("\r", "\n").replace("%", "%%")


def _spec_path(path: str) -> str:
    if any(ch in path for ch in '"\\\r\n\x00*?[]{}'):
        raise ValueError(f"Unsupported character in packaged path {path!r}")
    return '"' + path.replace("%", "%%") + '"'


def build_rpm_spec(header, description, prefixes, provides, requires, scriptlets, files, staging_dir) -> str:
    """Spec that repackages an extracted RPM payload unchanged, with [requires] as its only Requires."""
    lines = [
        "%global __os_install_post %{nil}",
        "%global debug_package %{nil}",
        "%global __jar_repack %{nil}",
        "%global _build_id_links none",
        "%global _missing_build_ids_terminate_build 0",
        "%global _binaries_in_noarch_packages_terminate_build 0",
        f"Name: {_spec_value(header['NAME'])}",
        f"Version: {_spec_value(header['VERSION'])}",
        f"Release: {_spec_value(header['RELEASE'])}",
    ]
    epoch = header.get("EPOCH")
    if epoch:
        if not re.fullmatch(r"\d+", str(epoch)):
            raise ValueError(f"Invalid non-integer RPM Epoch: {epoch!r}")
        lines.append(f"Epoch: {epoch}")
    lines.append(f"Summary: {_spec_value(header.get('SUMMARY') or header['NAME'])}")
    lines.append(f"License: {_spec_value(header.get('LICENSE') or 'Unknown')}")
    for tag, key in (("Vendor", "VENDOR"), ("URL", "URL"), ("Group", "GROUP"), ("Packager", "PACKAGER")):
        if header.get(key):
            lines.append(f"{tag}: {_spec_value(header[key])}")
    lines += [f"Prefix: {_spec_value(prefix)}" for prefix in prefixes]
    lines.append("AutoReqProv: no")
    lines += [f"Provides: {_spec_value(entry)}" for entry in provides]
    lines += [f"Requires: {_spec_value(entry)}" for entry in requires]
    lines += ["", "%description", _spec_multiline(description or header.get("SUMMARY") or header["NAME"]), ""]
    staging_src = f"{staging_dir}/."
    if any(ch in staging_src for ch in ("\r", "\n", "\x00")):
        raise ValueError(f"Unsupported control character in staging directory {staging_src!r}")
    quoted_staging = shlex.quote(staging_src).replace("%", "%%")
    lines += ["%install", 'mkdir -p "%{buildroot}"', f'cp -a -- {quoted_staging} "%{{buildroot}}/"', ""]
    for section, (program, body) in scriptlets.items():
        if section not in {sec for _, sec in RPM_SCRIPTLETS}:
            raise ValueError(f"Unsupported RPM scriptlet section: {section!r}")
        if program not in ALLOWED_RPM_SCRIPTLET_PROGRAMS:
            raise ValueError(f"Unsupported RPM scriptlet program: {program!r}")
        program_arg = "" if program in ("", "/bin/sh") else f" -p {program}"
        lines.append(f"{section}{program_arg}")
        if body:
            lines.append(_spec_multiline(body))
        lines.append("")
    lines.append("%files")
    for mode, user, group, flags, path in files:
        if any(ch in f"{user}{group}" for ch in (",", ")", "\r", "\n", "\x00", "%")):
            raise ValueError(f"Unsupported character in RPM file owner {user!r}:{group!r}")
        mode_text = "-" if stat.S_ISLNK(mode) else f"{stat.S_IMODE(mode):04o}"
        attr = f"%attr({mode_text},{user},{group})"
        prefix = ""
        if flags & RPMFILE_GHOST:
            prefix += "%ghost "
        if flags & RPMFILE_CONFIG:
            prefix += "%config(noreplace) " if flags & RPMFILE_NOREPLACE else "%config "
        if stat.S_ISDIR(mode):
            prefix += "%dir "
        lines.append(f"{prefix}{attr} {_spec_path(path)}")
    return "\n".join(lines) + "\n"


def _none_to_empty(value: str) -> str:
    return "" if value == "(none)" else value


def normalize_rpm_dependencies(rpm_path: Path) -> None:
    """Replace jpackage's builder-specific RPM Requires (package names looked up on the build host) with the
    portable soname capabilities of HOST_ABI_PACKAGES + ADDITIONAL_DEB_DEPENDENCIES; payload, file attributes,
    scriptlets and metadata are carried over unchanged."""
    rpm_path = rpm_path.resolve(strict=True)
    separator = "\x1f"
    raw_header = _rpm_query(rpm_path, separator.join(f"%{{{tag}}}" for tag in RPM_HEADER_TAGS)).split(separator)
    header = {tag: _none_to_empty(value) for tag, value in zip(RPM_HEADER_TAGS, raw_header)}
    description = _none_to_empty(_rpm_query(rpm_path, "%{DESCRIPTION}"))
    prefixes = [line for line in _rpm_query(rpm_path, "[%{PREFIXES}\\n]").splitlines() if line]
    provides = [line for line in _rpm_query(rpm_path, "[%{PROVIDENEVRS}\\n]").splitlines() if line]
    scriptlets = {}
    for tag, section in RPM_SCRIPTLETS:
        body = _none_to_empty(_rpm_query(rpm_path, f"%{{{tag}}}"))
        if body:
            scriptlets[section] = (_none_to_empty(_rpm_query(rpm_path, f"%{{{tag}PROG}}")), body)
    files = []
    for line in _rpm_query(
        rpm_path, "[%{FILEMODES}\\t%{FILEUSERNAME}\\t%{FILEGROUPNAME}\\t%{FILEFLAGS}\\t%{FILENAMES}\\n]",
    ).splitlines():
        if not line:
            continue
        mode, user, group, flags, path = line.split("\t", 4)
        files.append((int(mode), user, group, int(flags), path))
    if not files:
        raise ValueError(f"No files listed in {rpm_path}")
    arch = header["ARCH"] or platform_machine()
    with tempfile.TemporaryDirectory(prefix="dialbird-rpm-norm-") as tmp:
        tmp_path = Path(tmp)
        staging = tmp_path / "payload"
        staging.mkdir()
        with subprocess.Popen(["rpm2cpio", str(rpm_path)], stdout=subprocess.PIPE) as payload:
            subprocess.run(["cpio", "-idm", "--quiet", "--no-absolute-filenames"],
                           stdin=payload.stdout, cwd=staging, check=True, timeout=300)
            payload.stdout.close()
            if payload.wait(timeout=300):
                raise ValueError(f"rpm2cpio failed for {rpm_path}")
        spec_path = tmp_path / "normalized.spec"
        spec_path.write_text(
            build_rpm_spec(header, description, prefixes, provides, rpm_requires_list(arch, required_abi_versions(staging)),
                           scriptlets, files, staging),
            encoding="utf-8",
        )
        out_dir = tmp_path / "out"
        subprocess.run([
            "rpmbuild", "-bb", "--quiet", "--target", arch,
            "--define", f"_topdir {tmp_path / 'top'}",
            "--define", f"_rpmdir {out_dir}",
            "--define", "_rpmfilename normalized.rpm",
            str(spec_path),
        ], check=True, stdout=subprocess.DEVNULL, timeout=600)
        shutil.move(str(out_dir / "normalized.rpm"), str(rpm_path))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    options = parser.add_mutually_exclusive_group(required=True)
    options.add_argument("--collect", type=Path, metavar="LIBMPV")
    options.add_argument("--verify", type=Path, metavar="DIRECTORY")
    options.add_argument("--deb-depends", action="store_true")
    options.add_argument("--normalize-deb", type=Path, metavar="DEB")
    options.add_argument("--rpm-requires", action="store_true")
    options.add_argument("--normalize-rpm", type=Path, metavar="RPM")
    parser.add_argument("--payload", type=Path, help="Include versioned RPM capabilities for this ELF tree")
    parser.add_argument("--bundled-only", action="store_true")
    parser.add_argument("--deb-package", type=Path, metavar="DEB")
    parser.add_argument("--rpm-package", type=Path, metavar="RPM")
    args = parser.parse_args()
    if args.deb_package is not None and args.verify is None:
        parser.error("--deb-package requires --verify")
    if args.rpm_package is not None and args.verify is None:
        parser.error("--rpm-package requires --verify")
    try:
        if args.deb_depends:
            print(deb_depends_value())
        elif args.rpm_requires:
            if args.payload is not None and not args.payload.is_dir():
                raise ValueError(f"Payload directory not found: {args.payload}")
            versions = required_abi_versions(args.payload) if args.payload is not None else {}
            print(rpm_requires_value(versions=versions))
        elif args.normalize_deb is not None:
            normalize_deb_dependencies(args.normalize_deb)
        elif args.normalize_rpm is not None:
            normalize_rpm_dependencies(args.normalize_rpm)
        elif args.collect is not None:
            for path in collect(args.collect, bundled_only=args.bundled_only):
                print(path)
        else:
            declared = deb_package_dependencies(args.deb_package) if args.deb_package is not None else None
            declared_rpm = rpm_package_requires(args.rpm_package) if args.rpm_package is not None else None
            rpm_arch = _rpm_query(args.rpm_package, "%{ARCH}").strip() if args.rpm_package is not None else None
            verify_stage(args.verify, declared, declared_rpm, rpm_arch)
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))


if __name__ == "__main__":
    main()
