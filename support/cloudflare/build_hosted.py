"""Build a self-contained worker/index.js for the managed Dialbird Site."""
import json
from base64 import b64encode
from pathlib import Path

SOURCE = Path(__file__).resolve().parent
OUTPUT = SOURCE / ".wrangler/hosted"
TYPES = {
    "index.html": "text/html",
    "site.css": "text/css",
    "privacy.html": "text/html",
    "guide.png": "image/png",
    "bird.svg": "image/svg+xml",
}


def read(name):
    return (SOURCE / name).read_text(encoding="utf8")


def build():
    assets = {}
    for name, mime in TYPES.items():
        path = SOURCE / "public" / name
        data = b64encode(path.read_bytes()).decode() if mime == "image/png" else read(path)
        assets["/" + name] = [mime, data]
    headers = dict(
        line.strip().split(": ", 1) for line in read("public/_headers").splitlines()
        if line.startswith("  ") and ": " in line
    )
    worker = read("worker.mjs")
    if worker.count("export default {") != 1:
        raise ValueError("Expected a single default export for the request handler")
    worker = worker.replace("export default {", "const handler = {", 1)
    script = (
        "const files = " + json.dumps(assets, indent=2, ensure_ascii=False) + ";\n"
        "const staticHeaders = " + json.dumps(headers, indent=2) + ";\n"
        + worker + "\n" + read("sites_adapter.mjs")
    )
    OUTPUT.mkdir(parents=True, exist_ok=True)
    (OUTPUT / "index.js").write_bytes(script.encode())


if __name__ == "__main__":
    build()
