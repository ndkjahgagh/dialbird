"""Refresh public assets from the Android resources. Run after app policy updates."""
from html import escape
from pathlib import Path
from shutil import copyfile
import xml.etree.ElementTree as ET


HERE = Path(__file__).resolve().parent
PUBLIC = HERE / "public"
ROOT = HERE.parents[1]
RES = ROOT / "android/shared-ui/src/commonMain/composeResources/values/strings.xml"
ICON = ROOT / "android/app/src/main/res/drawable/ic_launcher_foreground.xml"


def logo():
    # Use the original Android icon geometry without the adaptive icon safe margin.
    ns = "{http://schemas.android.com/apk/res/android}"
    parts = ['<svg xmlns="http://www.w3.org/2000/svg" viewBox="0 0 112 112" fill="#61deef">']
    for path in ET.parse(ICON).iter("path"):
        d = escape(path.attrib[ns + "pathData"])
        width = path.get(ns + "strokeWidth")
        if width:
            parts.append(f'  <path d="{d}" fill="none" stroke="#61deef" stroke-width="{width}" '
                         'stroke-linecap="round" stroke-linejoin="round"/>')
        else:
            parts.append(f'  <path d="{d}" fill-rule="evenodd"/>')
    return "\n".join(parts + ["</svg>", ""])


def privacy():
    fields = {node.get("name"): node.text for node in ET.parse(RES).iter("string")}

    def text(key):
        return escape(fields["settings_privacy_" + key])

    sections = []
    for i, paragraphs in enumerate(((1,), (2,), (3,), (4, 5), (6,)), 1):
        sections.append('    <section id="contact">' if i == 5 else '    <section>')
        sections.append(f'      <h2>{text(f"h{i}")}</h2>')
        for n in paragraphs:
            sections.append(f'      <p>{text(f"b{n}")}</p>')
        if i < 5:
            sections.append('    </section>')
    body = "\n".join(sections)
    return f"""<!doctype html>
<html lang="en">
<head>
  <meta charset="utf-8">
  <meta name="viewport" content="width=device-width, initial-scale=1">
  <meta name="theme-color" content="#080f17">
  <title>{text('title')}</title>
  <meta name="description" content="How Dialbird handles your data, how to remove it and how to contact Dialbird with a privacy inquiry.">
  <link rel="icon" href="/bird.svg" type="image/svg+xml">
  <link rel="stylesheet" href="/site.css">
</head>
<body>
  <a class="skip" href="#content">Skip to content</a>
  <header class="wrap">
    <a class="brand" href="/"><img src="/bird.svg" width="38" height="38" alt="">Dialbird</a>
    <nav aria-label="Main">
      <a href="/">Home</a>
      <a href="#contact">Contact</a>
    </nav>
  </header>
  <main class="policy wrap" id="content">
    <h1>{text('title')}</h1>
    <p>Updated December 26, 2026</p>
    <p><a href="#contact">Ask a privacy question or request deletion</a></p>
    <section>
      <h2>Family library on Android</h2>
      <p>In the Google Play build of Dialbird 3.9.1 starting with version code 392, you can open the Family library, try the sample or read this policy without giving an age or signing in. A child or anyone who skips the age check can use the offline library. Provider sign-in, network playback, Cast, voice search and support forms are outside that library.</p>
      <p>{escape(fields["family_support_offline"])}</p>
      <p>Adults choose suitable videos and keep the family PIN private. The PIN protects access to the standard player and library management once configured. The library makes no requests to our support service. An adult’s previously scheduled recordings, downloads or connected services may continue independently. Older installations may have different controls.</p>
      <p>Parents and guardians can use the form below to ask about a child’s data or request its deletion. Do not include a child’s name, date of birth, or credentials.</p>
    </section>
{body}
      <p>Cloudflare hosts this site and processes submissions. We use Cloudflare D1 to store inquiries and feedback privately. To limit spam, we use a temporary identifier derived from your IP address that changes each hour. We do not save your IP address in the support database.</p>
      <p>FormSubmit sends the publisher an email alert with the type of request and a random case reference. The alert excludes your message, reply address and diagnostics.</p>
      <h3>Request deletion</h3>
      <p>An adult can enter a reply address below, choose a message such as “Please delete my case” and include the case reference. We use these details to locate and verify the request. Support cases stay in the private inbox until removed. Deleting a case removes its message, any attached diagnostics and any reply address from that inbox. Copies on your device and records held separately by your own providers must be removed separately.</p>
      <form action="/privacy" method="post">
        <div hidden><label>Company <input name="company" autocomplete="off" tabindex="-1"></label></div>
        <label for="email">Reply email</label>
        <input name="email" id="email" type="email" maxlength="254" autocomplete="email" required>
        <label for="message">Question or deletion request</label>
        <p class="hint" id="guidance">Include your case reference if you have one. Maximum 2,000 characters.</p>
        <textarea id="message" name="message" rows="6" maxlength="2000" aria-describedby="guidance" required></textarea>
        <button class="button" type="submit">Send inquiry</button>
      </form>
    </section>
  </main>
  <footer class="wrap">
    <span>Dialbird</span>
    <nav aria-label="Footer"><a href="/">Home</a><a href="#content">Back to top ↑</a></nav>
  </footer>
</body>
</html>
"""


if __name__ == "__main__":
    PUBLIC.mkdir(exist_ok=True)
    (PUBLIC / "bird.svg").write_bytes(logo().encode())
    (PUBLIC / "privacy.html").write_bytes(privacy().encode())
    copyfile(ROOT / "docs/screenshots/tv-guide.png", PUBLIC / "guide.png")
