"""Install the verified ARMv7 library set with one Linux directory rename."""
import argparse
import ctypes
import os
from pathlib import Path
import shutil
import tempfile


def rename_directory(source, destination, exchange):
    # Linux renameat2 supports swapping two existing nonempty directories on the same filesystem.
    libc = ctypes.CDLL(None, use_errno=True)
    try:
        renameat2 = libc.renameat2
    except AttributeError as exc:
        raise OSError("Atomic ARMv7 publication requires Linux renameat2") from exc
    renameat2.argtypes = [ctypes.c_int, ctypes.c_char_p, ctypes.c_int, ctypes.c_char_p, ctypes.c_uint]
    renameat2.restype = ctypes.c_int
    at_fdcwd = -100
    flags = 2 if exchange else 1  # RENAME_EXCHANGE or RENAME_NOREPLACE
    if renameat2(at_fdcwd, os.fsencode(source), at_fdcwd, os.fsencode(destination), flags) != 0:
        errno = ctypes.get_errno()
        raise OSError(errno, f"Atomic ARMv7 publication failed: {os.strerror(errno)}", destination)


def publish_generation(source, destination, libraries):
    if any(Path(name).name != name or not (source / name).is_file() for name in libraries):
        raise ValueError("All verified ARMv7 libraries must exist before publication")
    destination.parent.mkdir(parents=True, exist_ok=True)
    had_previous = destination.is_dir()
    with tempfile.TemporaryDirectory(prefix=".armv7-generation-", dir=destination.parent) as temp:
        staged = Path(temp) / destination.name
        if had_previous:
            shutil.copytree(destination, staged, symlinks=True)
        else:
            staged.mkdir(mode=0o755)
        for name in libraries:
            staged_file = staged / name
            staged_file.unlink(missing_ok=True)
            shutil.copyfile(source / name, staged_file)
            staged_file.chmod(0o644)
        rename_directory(staged, destination, exchange=had_previous)


def check_directory_exchange(destination):
    destination.parent.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".armv7-exchange-check-", dir=destination.parent) as temp:
        left = Path(temp) / "left"
        right = Path(temp) / "right"
        left.mkdir()
        right.mkdir()
        try:
            rename_directory(left, right, exchange=True)
        except OSError as error:
            raise OSError(f"ARMv7 publication requires atomic directory exchange at {destination.parent}. "
                          "Use a native Linux filesystem for this checkout or output directory.") from error


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    modes = parser.add_subparsers(dest="mode", required=True)
    check = modes.add_parser("check")
    check.add_argument("destination", type=Path)
    publish = modes.add_parser("publish")
    publish.add_argument("source", type=Path)
    publish.add_argument("destination", type=Path)
    publish.add_argument("libraries", nargs="+")
    args = parser.parse_args()
    try:
        if args.mode == "check":
            check_directory_exchange(args.destination)
        else:
            publish_generation(args.source, args.destination, args.libraries)
    except (ValueError, OSError) as error:
        parser.exit(1, f"{error}\n")


if __name__ == "__main__":
    main()
