"""Build the Android LGPL companion and verify the source offer in every published archive."""
import argparse
import hashlib
import io
import json
from pathlib import Path
import re
import shutil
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
           "scripts/gpl-prohibited-markers.json",
           "scripts/publish-armv7-generation.py", "scripts/armv7-dovi.Cargo.lock",
           "scripts/patches/apply_ffmpeg_jni_swr_reinit.py", "scripts/android_lgpl_sources.py",
           "app/src/main/assets/licenses/ANDROID-NATIVE-INVENTORY.json",
           "app/src/main/assets/licenses/ANDROID-NATIVE-SOURCE-OFFER.txt")


def source_bytes(repo, revision, submodules=None):
    if not repo.startswith("https://") or not re.fullmatch(r"[a-f0-9]{40}", revision):
        raise ValueError("Invalid source pin")
    with tempfile.TemporaryDirectory() as directory:
        def git(*args):
            return subprocess.check_output(["git", "-C", directory, *args], timeout=600)
        git("init", "--bare", "--quiet")
        git("fetch", "--no-tags", "--depth=1", repo + ".git", revision)
        commit = git("rev-parse", "FETCH_HEAD^{commit}").decode("ascii").strip()
        if commit != revision:
            raise ValueError(f"Source revision mismatch for {repo}")
        if submodules:
            gitlinks = {}
            for row in git("ls-tree", "-r", commit).decode("utf-8").splitlines():
                if row.startswith("160000 commit "):
                    metadata, path = row.split("\t", 1)
                    gitlinks[path] = metadata.split()[-1]
            if gitlinks != {path: pin["revision"] for path, pin in submodules.items()}:
                raise ValueError(f"Unexpected submodule revisions for {repo}")
        return git("archive", "--format=zip", commit)


def component_archive(pin):
    submodules = pin.get("submodules", {})
    tree = source_bytes(pin.get("source_mirror", pin["upstream"]), pin["revision"], submodules)
    if not submodules:
        return tree
    # git archive leaves gitlink directories empty. The Android recipe builds
    # libplacebo with --recurse-submodules, so include each pinned checkout.
    merged = io.BytesIO(tree)
    with ZipFile(merged, "a") as out:
        for path, module in submodules.items():
            content = source_bytes(module["upstream"], module["revision"])
            with ZipFile(io.BytesIO(content)) as dependency:
                if dependency.comment.decode("ascii") != module["revision"]:
                    raise ValueError(f"Submodule revision mismatch at {path}")
                for item in dependency.infolist():
                    data = dependency.read(item)
                    item.filename = f"{path}/{item.filename}"
                    out.writestr(item, data)
    return merged.getvalue()


def build(archive):
    with ZipFile(archive, "w", compression=ZIP_DEFLATED) as output:
        output.write(LICENSES / "ANDROID-NATIVE-INVENTORY.json", "inventory.json")
        for script in SCRIPTS:
            output.write(ANDROID / script, script)
        for name, pin in COMPONENTS.items():
            output.writestr(f"sources/{name}.zip", component_archive(pin))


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
            with tempfile.SpooledTemporaryFile(max_size=8 * 1024 * 1024) as spool:
                with source.open(f"sources/{name}.zip") as member:
                    shutil.copyfileobj(member, spool, length=1024 * 1024)
                spool.seek(0)
                with ZipFile(spool) as tree:
                    revision = pin["revision"]
                    if tree.comment.decode("ascii") != revision:
                        raise ValueError(f"Wrong revision for {name}")
                    for path in pin.get("submodules", {}):
                        if not any(f.filename.startswith(path + "/") and f.file_size > 0 for f in tree.infolist()):
                            raise ValueError(f"Missing submodule {path} for {name}")
                    if not any(file.endswith((".c", ".cpp", ".sh", ".py", ".kt")) for file in tree.namelist()):
                        raise ValueError(f"No source files for {name}")
    url = f"{INVENTORY['release_channel_url']}/download/v{version}/{filename}"
    checksum = hashlib.sha256()
    with archive.open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            checksum.update(block)
    digest = checksum.hexdigest()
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
