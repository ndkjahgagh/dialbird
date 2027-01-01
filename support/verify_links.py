"""Check shared and Apple service links, including any supplied APK, AAB or JVM JAR."""
import base64
import json
from pathlib import Path
import sys
import xml.etree.ElementTree as ET
import zipfile

ROOT = Path(__file__).resolve().parents[1]
ORIGIN = "https://dialbird.pages.dev"
EXPECTED = {
    "privacy_policy_url": ORIGIN + "/privacy",
    "feedback_endpoint_url": ORIGIN + "/api/feedback",
}


def check(values, label):
    for key, value in EXPECTED.items():
        if values.get(key) != value:
            raise ValueError(f"{label} has an incorrect or missing {key}")
    print(f"{label} has both service URLs")


def verify_sources():
    res = ROOT / "android/shared-ui/src/commonMain/composeResources"
    values = {}
    for xml in res.glob("values*/strings.xml"):
        for el in ET.parse(xml).iter("string"):
            name = el.get("name")
            if name not in EXPECTED:
                continue
            if name in values or xml.parent.name != "values" or el.get("translatable") != "false":
                raise ValueError(f"Unexpected locale override or duplicate for {name} in {xml}")
            values[name] = el.text
    check(values, "Android and desktop source")
    apple = ROOT / "apple/Dialbird/Resources/Localizable.xcstrings"
    data = json.loads(apple.read_text(encoding="utf8"))
    localizations = data["strings"]["privacy_policy_url"]["localizations"]
    if "en" not in localizations or any(
        v["stringUnit"]["value"] != values["privacy_policy_url"] for v in localizations.values()
    ):
        raise ValueError("Apple privacy link differs from the shared app")
    print("Apple privacy URL matches")


def verify_package(package):
    found = {}
    with zipfile.ZipFile(package) as archive:
        for name in archive.namelist():
            if not name.endswith(".cvr"):
                continue
            for row in archive.read(name).splitlines():
                fields = row.split(b"|")
                if len(fields) != 3 or fields[0] != b"string":
                    continue
                key = fields[1].decode()
                if key not in EXPECTED:
                    continue
                value = base64.b64decode(fields[2], validate=True).decode()
                if found.setdefault(key, value) != value:
                    raise ValueError(f"Conflicting {key} entries in {package}")
    check(found, Path(package).name)


if __name__ == "__main__":
    verify_sources()
    for path in sys.argv[1:]:
        verify_package(path)
