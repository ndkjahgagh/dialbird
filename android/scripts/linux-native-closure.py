"""Resolve Linux desktop dependencies and verify the packaged loader closure."""
import argparse
from collections import deque
import os
from pathlib import Path
import re
import shutil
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
ADDITIONAL_DEB_DEPENDENCIES = ("ca-certificates", "libxtst6", "xdg-utils")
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


def verify_stage(directory, declared_packages=None):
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


def deb_package_dependencies(path):
    dependencies = subprocess.check_output(["dpkg-deb", "-f", str(path), "Depends"], text=True, timeout=15)
    return {match[1] for entry in dependencies.split(",")
            if "|" not in entry and (match := re.match(r"\s*([a-z0-9][a-z0-9+.-]+)", entry))}


def deb_depends_value() -> str:
    # No spaces: Compose Multiplatform writes freeArgs unquoted into jpackage @argfiles,
    # where whitespace splits tokens and breaks --linux-package-deps.
    return ",".join(sorted([*HOST_ABI_PACKAGES, *ADDITIONAL_DEB_DEPENDENCIES]))


def normalize_deb_dependencies(deb_path: Path) -> None:
    """Replace jpackage's builder-specific transitive ldd Depends (e.g. libflac8/libpcre3)
    with the portable HOST_ABI_PACKAGES + ADDITIONAL_DEB_DEPENDENCIES set."""
    deb_path = deb_path.resolve(strict=True)
    clean_depends = ", ".join(sorted([*HOST_ABI_PACKAGES, *ADDITIONAL_DEB_DEPENDENCIES]))
    with tempfile.TemporaryDirectory(prefix="dialbird-deb-norm-") as tmp:
        unpack_dir = Path(tmp) / "pkg"
        subprocess.run(["dpkg-deb", "-R", str(deb_path), str(unpack_dir)], check=True, timeout=120)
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


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    options = parser.add_mutually_exclusive_group(required=True)
    options.add_argument("--collect", type=Path, metavar="LIBMPV")
    options.add_argument("--verify", type=Path, metavar="DIRECTORY")
    options.add_argument("--deb-depends", action="store_true")
    options.add_argument("--normalize-deb", type=Path, metavar="DEB")
    parser.add_argument("--bundled-only", action="store_true")
    parser.add_argument("--deb-package", type=Path, metavar="DEB")
    args = parser.parse_args()
    if args.deb_package is not None and args.verify is None:
        parser.error("--deb-package requires --verify")
    try:
        if args.deb_depends:
            print(deb_depends_value())
        elif args.normalize_deb is not None:
            normalize_deb_dependencies(args.normalize_deb)
        elif args.collect is not None:
            for path in collect(args.collect, bundled_only=args.bundled_only):
                print(path)
        else:
            declared = deb_package_dependencies(args.deb_package) if args.deb_package is not None else None
            verify_stage(args.verify, declared)
    except (ValueError, OSError, subprocess.SubprocessError) as exc:
        sys.exit(str(exc))


if __name__ == "__main__":
    main()
