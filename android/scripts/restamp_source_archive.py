"""Stream a reviewed desktop source companion, replacing only its small release metadata."""
from contextlib import contextmanager
import json
import re
import shutil
from pathlib import Path
from tempfile import TemporaryDirectory
from zipfile import ZIP_DEFLATED, ZipFile, ZipInfo

from release_common import sha256_bytes


@contextmanager
def restamp_sources(src, dst, version, platform, notices_path, validate=None):
    dst.parent.mkdir(parents=True, exist_ok=True)
    # Never truncate a baseline when input and output are the same path.
    with TemporaryDirectory(dir=dst.parent) as tmp:
        staged = Path(tmp) / dst.name
        with ZipFile(src) as source:
            entries = {i.filename.replace("\\", "/"): i for i in source.infolist()}
            if len(entries) != len(source.infolist()):
                raise ValueError("Duplicate normalized source archive entries")
            manifest = json.loads(source.read(entries["MANIFEST.json"]))
            manifest["app_version"] = version
            metadata = {}
            instructions = {"BUILD-AND-REPLACEMENT-INSTRUCTIONS.txt", "BUILD-INSTRUCTIONS.txt"}
            notices = {"licenses/THIRD-PARTY-NOTICES.txt"}
            for key, paths in (("instructions", instructions), ("notices", notices)):
                item = manifest.get(key)
                if isinstance(item, dict) and item.get("path"):
                    paths.add(item["path"].replace("\\", "/"))
            for name in instructions.intersection(entries):
                text = source.read(entries[name]).decode("utf-8")
                text = re.sub(r"Dialbird Desktop \d+\.\d+\.\d+", f"Dialbird Desktop {version}", text)
                text = re.sub(rf"DialbirdDesktop-\d+\.\d+\.\d+-{platform}-x86_64",
                              f"DialbirdDesktop-{version}-{platform}-x86_64", text)
                metadata[name] = text.encode("utf-8")
            if notices_path is not None:
                for name in notices.intersection(entries):
                    metadata[name] = notices_path.read_bytes()
            yield manifest, metadata

            for key, default in (("instructions", "BUILD-AND-REPLACEMENT-INSTRUCTIONS.txt"),
                                 ("notices", "licenses/THIRD-PARTY-NOTICES.txt")):
                item = manifest.get(key)
                if isinstance(item, dict):
                    name = item.get("path", default).replace("\\", "/")
                    if name in metadata:
                        item["sha256"] = sha256_bytes(metadata[name])
            metadata["MANIFEST.json"] = (json.dumps(manifest, indent=2) + "\n").encode("utf-8")
            with ZipFile(staged, "w", compression=ZIP_DEFLATED) as target:
                for name, original in entries.items():
                    entry = ZipInfo(name, original.date_time)
                    entry.compress_type = ZIP_DEFLATED
                    entry.external_attr = original.external_attr
                    if name in metadata:
                        target.writestr(entry, metadata[name])
                    else:
                        entry.file_size = original.file_size
                        with source.open(original) as incoming, target.open(entry, "w") as outgoing:
                            shutil.copyfileobj(incoming, outgoing, length=1024 * 1024)
                for name, data in metadata.items():
                    if name not in entries:
                        entry = ZipInfo(name, entries["MANIFEST.json"].date_time)
                        entry.compress_type = ZIP_DEFLATED
                        entry.external_attr = 0o644 << 16
                        target.writestr(entry, data)
        if validate:
            validate(staged)
        staged.replace(dst)
