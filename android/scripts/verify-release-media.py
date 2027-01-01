"""Verify the native media and localization contents of Dialbird release archives."""
import argparse
from pathlib import Path
import sys
import zipfile

sys.path.insert(0, str(Path(__file__).resolve().parent))  # Also invoked through runpy by release checks.
from release_media import verify_archive  # noqa: E402


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--allow-custom-seed", action="store_true")
    parser.add_argument("packages", type=Path, nargs="+")
    args = parser.parse_args()
    for package in args.packages:
        with zipfile.ZipFile(package) as archive:
            verify_archive(archive, package, allow_custom_seed=args.allow_custom_seed)
            if package.suffix.lower() == ".zip":
                sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "windows/scripts"))
                from verify_windows_lgpl_release import verify_local
                verify_local(msix_path=package, skip_dll=True, archive=archive, media_already_verified=True)
    return 0


if __name__ == "__main__":
    try:
        sys.exit(main())
    except (OSError, ValueError, zipfile.BadZipFile) as exc:
        sys.exit(str(exc))
