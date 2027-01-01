"""Generate a self-contained Pages deployment with an explicit D1 binding."""
from pathlib import Path
import argparse
import json
import uuid

from build_hosted import build, OUTPUT

HERE = Path(__file__).resolve().parent
PAGES = HERE / ".wrangler/pages"


def configure(database_id):
    database_id = str(uuid.UUID(database_id))
    build()
    assets = PAGES / "dist"
    assets.mkdir(parents=True, exist_ok=True)
    (assets / "_worker.js").write_bytes((OUTPUT / "index.js").read_bytes())
    # Avoid the implicit Pages SPA fallback, including for unknown case routes.
    (assets / "404.html").write_text("<!doctype html><title>Not found</title>Not found", encoding="utf8")
    config = {
        "name": "dialbird",
        "compatibility_date": "2026-05-01",
        "pages_build_output_dir": "./dist",
        "d1_databases": [
            {"binding": "DB", "database_name": "dialbird-support", "database_id": database_id}
        ],
    }
    (PAGES / "wrangler.jsonc").write_text(json.dumps(config, indent=2) + "\n", encoding="utf8")


if __name__ == "__main__":
    cli = argparse.ArgumentParser()
    cli.add_argument("database_id")
    configure(cli.parse_args().database_id)
