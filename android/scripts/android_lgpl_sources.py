"""Build the Android LGPL companion and verify the source offer in every published archive."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import subprocess
import tempfile
from zipfile import ZipFile, ZIP_DEFLATED

ANDROID = Path(__file__).resolve().parents[1]
LICENSES = ANDROID / "app/src/main/assets/licenses"
INVENTORY = json.loads((LICENSES / "ANDROID-NATIVE-INVENTORY.json").read_text(encoding="utf-8"))
OFFER = "ANDROID-NATIVE-SOURCE-OFFER.txt"
RECIPE = INVENTORY["aar_artifact"]
COMPONENTS = {**INVENTORY["lgpl_components"], "libmpv-android-lgpl": {
    "upstream": RECIPE["recipe_repo"], "revision": RECIPE["recipe_commit"],
}}
SCRIPTS = ("scripts/rebuild-armv7-runtime.sh", "scripts/build-media3-ffmpeg-lgpl.ps1",
           "scripts/patches/apply_ffmpeg_jni_swr_reinit.py", "scripts/android_lgpl_sources.py")


def source_bytes(repo, revision):
    if not repo.startswith("https://") or not re.fullmatch(r"[a-zA-Z0-9.]+", revision):
        raise ValueError("Invalid source pin")
    with tempfile.TemporaryDirectory() as directory:
        def git(*args):
            return subprocess.check_output(["git", "-C", directory, *args], timeout=600)
        git("init", "--bare", "--quiet")
        git("fetch", "--no-tags", "--depth=1", repo + ".git", revision)
        commit = git("rev-parse", "FETCH_HEAD^{commit}").decode("ascii").strip()
        if len(revision) == 40 and commit != revision:
            raise ValueError(f"Source revision mismatch for {repo}")
        return git("archive", "--format=zip", commit)


def build(archive):
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as output:
        output.write(LICENSES / "ANDROID-NATIVE-INVENTORY.json", "inventory.json")
        for script in SCRIPTS:
            output.write(ANDROID / script, script)
        for name, pin in COMPONENTS.items():
            output.writestr(f"sources/{name}.zip", source_bytes(pin["upstream"], pin["revision"]))


def offer(archive, version):
    filename = INVENTORY["companion_source_archive_pattern"].format(version=version)
    if archive.name != filename:
        raise ValueError(f"Expected {filename}")
    with ZipFile(archive) as source:
        if json.loads(source.read("inventory.json")) != INVENTORY:
            raise ValueError("Wrong native inventory")
        for script in SCRIPTS:
            if source.read(script) != (ANDROID / script).read_bytes():
                raise ValueError(f"Build script differs: {script}")
        for name, pin in COMPONENTS.items():
            with ZipFile(io.BytesIO(source.read(f"sources/{name}.zip"))) as tree:
                revision = pin["revision"]
                if len(revision) == 40 and tree.comment.decode("ascii") != revision:
                    raise ValueError(f"Wrong revision for {name}")
                if not any(file.endswith((".c", ".cpp", ".sh", ".py", ".kt")) for file in tree.namelist()):
                    raise ValueError(f"No source files for {name}")
    url = f"{INVENTORY['release_channel_url']}/download/v{version}/{filename}"
    digest = hashlib.sha256(archive.read_bytes()).hexdigest()
    return ((LICENSES / OFFER).read_text(encoding="utf-8").rstrip()
            + f"\n\nCorresponding source for this build\n{url}\nSHA-256 {digest}\n").encode("utf-8")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--build", type=Path, help="Generated release asset directory")
    parser.add_argument("archive", type=Path)
    parser.add_argument("packages", type=Path, nargs="*")
    args = parser.parse_args()
    properties = (ANDROID / "gradle.properties").read_text(encoding="utf-8")
    version = re.search(r"^dialbirdVersionName=(\S+)$", properties, re.MULTILINE)[1]
    if args.build:
        args.archive.parent.mkdir(parents=True, exist_ok=True)
        build(args.archive)
        output = args.build / "licenses" / OFFER
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_bytes(offer(args.archive, version))
    else:
        if not args.packages:
            parser.error("Supply staged Android packages to verify")
        expected = offer(args.archive, version)
        for path in args.packages:
            prefix = "base/" if path.suffix == ".aab" else ""
            with ZipFile(path) as package:
                if expected != package.read(f"{prefix}assets/licenses/{OFFER}"):
                    raise ValueError(f"Missing or incorrect corresponding source URL or checksum in {path.name}")


if __name__ == "__main__":
    main()
