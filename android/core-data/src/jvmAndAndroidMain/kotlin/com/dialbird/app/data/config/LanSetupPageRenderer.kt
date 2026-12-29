package com.dialbird.app.data.config

/**
 * Renders the self-contained phone/browser setup page served by [LanOnboardingServer] on `GET /`.
 * Uses [LanHttpFrameParser.htmlEscape] for HTML markup and [LanHttpFrameParser.jsonEscape]
 * (escaping `<`, `>`, `&`, `\u2028`, `\u2029`) for inline `<script>` string literals.
 */
internal object LanSetupPageRenderer {
    fun render(
        langTag: String,
        editorAvailable: Boolean,
        includeJellyfin: Boolean,
        includeSmb: Boolean,
    ): String {
        val lang = LanOnboardingDefaults.normalizeLanguageTag(langTag) ?: "en"
        val dir = if (lang == "ar") "rtl" else "ltr"
        val s = LanOnboardingI18n.stringsFor(lang)
        val htmlEscape = LanHttpFrameParser::htmlEscape
        val jsonEscape = LanHttpFrameParser::jsonEscape
        val langOptions = LanOnboardingDefaults.SUPPORTED_LANGUAGES.joinToString("\n") { (code, endonym) ->
            val selected = if (code == lang) " selected" else ""
            """      <option value="$code"$selected>${htmlEscape(endonym)}</option>"""
        }
        return """<!doctype html>
<html lang="$lang" dir="$dir">
<head>
<meta charset="utf-8" />
<meta name="viewport" content="width=device-width,initial-scale=1,viewport-fit=cover" />
<title>${htmlEscape(s.pageTitle)}</title>
<style>
  :root { color-scheme: dark; }
  body { font-family: system-ui, -apple-system, sans-serif; background:#000000; color:#ECE9E0; margin:0; padding:18px; padding-bottom: calc(24px + env(safe-area-inset-bottom)); }
  .wrap { max-width:560px; margin:0 auto; }
  .topbar { display:flex; align-items:center; justify-content:space-between; gap:12px; margin-bottom:6px; }
  .topbar select { width:auto; padding:6px 10px; font-size:13px; }
  h1 { font-size:22px; margin:0; color:#4ADE80; }
  p.sub { color:#A5B2AA; font-size:13px; margin:0 0 18px; }
  .card { background:#0D1110; border:1px solid #626E69; border-radius:12px; padding:16px; margin-bottom:16px; }
  label { display:block; font-size:12px; color:#A5B2AA; margin:10px 0 4px; font-weight:600; }
  input, select, textarea { width:100%; box-sizing:border-box; padding:10px; border-radius:8px; border:1px solid #626E69; background:#070908; color:#ECE9E0; font-size:16px; }
  input:focus-visible, select:focus-visible, textarea:focus-visible, button:focus-visible { outline: 2px solid #E07A47; outline-offset: 2px; }
  button { margin-top:14px; width:100%; padding:12px; border-radius:8px; border:none; background:#2E946B; color:#0A110E; font-weight:800; font-size:15px; cursor:pointer; }
  button.sec { background:#16201C; color:#ECE9E0; border:1px solid #626E69; }
  button:disabled { opacity:0.55; cursor:wait; }
  .pw-wrap { display:flex; gap:6px; align-items:stretch; }
  .pw-wrap input { flex:1 1 auto; min-width:0; }
  .pw-toggle { margin-top:0; width:auto; flex:0 0 auto; padding:0 12px; min-height:44px; font-size:12px; font-weight:700; background:#16201C; color:#ECE9E0; border:1px solid #626E69; }
  .chip-row { display:flex; gap:6px; flex-wrap:wrap; margin-top:8px; }
  .chip { margin-top:0; width:auto; padding:8px 12px; min-height:40px; font-size:13px; font-weight:700; background:#16201C; color:#ECE9E0; border:1px solid #626E69; border-radius:8px; }
  .chip.clear { color:#F87171; border-color:#F87171; }
  .row { display:flex; gap:10px; flex-wrap:wrap; } .row > div { flex:1 1 200px; min-width:0; }
  .status-msg { margin-top:12px; padding:10px; border-radius:8px; display:none; font-size:13px; font-weight:600; }
  .ok { background:rgba(74,222,128,0.16); border:1px solid #4ADE80; color:#4ADE80; }
  .err { background:rgba(248,113,113,0.16); border:1px solid #F87171; color:#F87171; }
</style>
</head>
<body>
<div class="wrap">
  <div class="topbar">
    <h1>${htmlEscape(s.heading)}</h1>
    <select id="langSel" aria-label="${htmlEscape(s.langLabel)}" onchange="switchLanguage(this.value)">
$langOptions
    </select>
  </div>
  <p class="sub">${htmlEscape(s.subtitle)}${if (editorAvailable) """ · <a href="/editor?lang=${htmlEscape(lang)}" style="color:#4ADE80;font-weight:700">${htmlEscape(s.openEditorLink)}</a>""" else ""}</p>
  <form id="sourceForm" class="card" onsubmit="event.preventDefault();saveSource()">
    <label for="pin">${htmlEscape(s.pinLabel)}</label>
    <input id="pin" dir="ltr" inputmode="numeric" maxlength="6" autocomplete="one-time-code" placeholder="${htmlEscape(s.pinPlaceholder)}" />
    <label for="preset">${htmlEscape(s.sourceTypeLabel)}</label>
    <select id="preset" onchange="toggleFields()">
      <option value="xtream">${htmlEscape(s.optXtream)}</option>
      <option value="stalker">${htmlEscape(s.optStalker)}</option>
      <option value="m3u">${htmlEscape(s.optM3u)}</option>
      <option value="hdhomerun">${htmlEscape(s.optHdhr)}</option>
      <option value="dispatcharr">${htmlEscape(s.optDispatcharr)}</option>
    </select>
    <label for="name">${htmlEscape(s.sourceNameLabel)}</label>
    <input id="name" placeholder="${htmlEscape(s.sourceNamePlaceholder)}" />
    <div id="xtreamFields">
      <label for="xBase">${htmlEscape(s.xtreamUrlLabel)}</label>
      <input id="xBase" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://provider.example" />
      <label for="xBackup">${htmlEscape(s.xtreamBackupLabel)}</label>
      <input id="xBackup" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.xtreamBackupPlaceholder)}" />
      <div class="row">
        <div><label for="xUser">${htmlEscape(s.usernameLabel)}</label><input id="xUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
        <div>
          <label for="xPass">${htmlEscape(s.passwordLabel)}</label>
          <div class="pw-wrap">
            <input id="xPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('xPass',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
      <label for="xEpg">${htmlEscape(s.xtreamEpgLabel)}</label>
      <input id="xEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.xtreamEpgPlaceholder)}" />
    </div>
    <div id="portalFields" style="display:none">
      <label for="portalUrl">${htmlEscape(s.portalUrlLabel)}</label><input id="portalUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://provider.example/stalker_portal/c/" />
      <label for="portalMac">${htmlEscape(s.portalMacLabel)}</label><input id="portalMac" dir="ltr" maxlength="17" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="00:1A:79:00:00:00" />
      <label for="portalUser">${htmlEscape(s.portalUserLabel)}</label><input id="portalUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" />
      <label for="portalPass">${htmlEscape(s.portalPassLabel)}</label>
      <div class="pw-wrap">
        <input id="portalPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
        <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('portalPass',this)">${htmlEscape(s.showPassLabel)}</button>
      </div>
      <label for="portalEpg">${htmlEscape(s.portalEpgLabel)}</label><input id="portalEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.portalEpgPlaceholder)}" />
    </div>
    <div id="m3uFields" style="display:none">
      <label for="playlistUrl">${htmlEscape(s.playlistUrlLabel)}</label>
      <input id="playlistUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/playlist.m3u" />
      <label for="epgUrl">${htmlEscape(s.epgUrlLabel)}</label>
      <input id="epgUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/epg.xml.gz" />
      <div class="row">
        <div><label for="hdrName">${htmlEscape(s.authHeaderLabel)}</label><input id="hdrName" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="X-Api-Key" /></div>
        <div>
          <label for="hdrVal">${htmlEscape(s.authHeaderValueLabel)}</label>
          <div class="pw-wrap">
            <input id="hdrVal" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.authHeaderValuePlaceholder)}" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('hdrVal',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
    </div>
    <div id="hdhrFields" style="display:none">
      <label for="hdhrHost">${htmlEscape(s.hdhrHostLabel)}</label>
      <input id="hdhrHost" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="192.168.1.42" />
      <label for="hdhrEpg">${htmlEscape(s.epgUrlLabel)}</label>
      <input id="hdhrEpg" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="https://example.com/epg.xml.gz" />
    </div>
    <div id="dispatcharrFields" style="display:none">
      <label for="dspUrl">${htmlEscape(s.dispatcharrUrlLabel)}</label>
      <input id="dspUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="http://192.168.1.50:9191" />
      <label for="dspProfile">${htmlEscape(s.dispatcharrProfileLabel)}</label>
      <input id="dspProfile" dir="ltr" maxlength="128" autocapitalize="none" autocorrect="off" spellcheck="false" />
      <div class="row">
        <div><label for="dspUser">${htmlEscape(s.dispatcharrUserLabel)}</label><input id="dspUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
        <div>
          <label for="dspPass">${htmlEscape(s.dispatcharrPassLabel)}</label>
          <div class="pw-wrap">
            <input id="dspPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
            <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('dspPass',this)">${htmlEscape(s.showPassLabel)}</button>
          </div>
        </div>
      </div>
      <label for="dspAuto"><input id="dspAuto" type="checkbox" checked onchange="toggleFields()" aria-describedby="dspStreamsHint" style="width:auto;margin-inline-end:6px" />${htmlEscape(s.dispatcharrAutoStreamsLabel)}</label>
      <p class="sub" id="dspStreamsHint">${htmlEscape(s.dispatcharrStreamsHint)}</p>
    </div>
    <div class="row">
      <div id="modeWrap">
        <label for="mode">${htmlEscape(s.mappingModeLabel)}</label>
        <select id="mode" onchange="toggleModeFields()">
          <option value="RAW_PROVIDER_SMART_FILTER">${htmlEscape(s.modeSmart)}</option>
          <option value="CURATED_PASSTHROUGH">${htmlEscape(s.modePassthrough)}</option>
        </select>
      </div>
      <div id="maxConnWrap">
        <label for="maxConn">${htmlEscape(s.maxConnLabel)}</label>
        <input id="maxConn" dir="ltr" type="number" min="1" max="5" value="1" />
      </div>
    </div>
    <label for="expiryDate">${htmlEscape(s.expiryDateLabel)}</label>
    <input id="expiryDate" type="date" dir="ltr" min="2000-01-01" max="2100-12-31" />
    <div class="chip-row">
      <button type="button" class="chip" onclick="setExpiryPreset(30,0)">${htmlEscape(s.preset30d)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(90,0)">${htmlEscape(s.preset90d)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(0,6)">${htmlEscape(s.preset6m)}</button>
      <button type="button" class="chip" onclick="setExpiryPreset(0,12)">${htmlEscape(s.preset1y)}</button>
      <button type="button" class="chip clear" onclick="clearExpiry()">${htmlEscape(s.clearLabel)}</button>
    </div>
    <label id="unmatchedWrap" for="unmatched"><input id="unmatched" type="checkbox" style="width:auto;margin-inline-end:6px" />${htmlEscape(s.includeUnmatchedLabel)}</label>
    <label id="replayWrap" for="replays"><input id="replays" type="checkbox" checked style="width:auto;margin-inline-end:6px" />${htmlEscape(s.includeReplaysLabel)}</label>
    <button id="saveBtn" type="submit">${htmlEscape(s.saveBtnLabel)}</button>
    <div id="msg" class="status-msg" role="status" aria-live="polite"></div>
  </form>${if (includeJellyfin) { val jf = LanOnboardingI18n.jellyfinStringsFor(lang); """
  <form id="jellyfinForm" class="card" onsubmit="event.preventDefault();saveJellyfin()">
    <label for="jfUrl">${htmlEscape(jf.urlLabel)}</label>
    <input id="jfUrl" type="url" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="http://192.168.1.50:8096" />
    <div class="row">
      <div><label for="jfUser">${htmlEscape(s.usernameLabel)}</label><input id="jfUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div>
        <label for="jfPass">${htmlEscape(s.passwordLabel)}</label>
        <div class="pw-wrap">
          <input id="jfPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
          <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('jfPass',this)">${htmlEscape(s.showPassLabel)}</button>
        </div>
      </div>
    </div>
    <button id="jfSaveBtn" class="sec" type="submit">${htmlEscape(jf.saveBtnLabel)}</button>
    <div id="jfMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>""" } else ""}${if (includeSmb) { val smb = LanOnboardingI18n.smbStringsFor(lang); """
  <form id="smbForm" class="card" onsubmit="event.preventDefault();saveSmb()">
    <label for="smbHost">${htmlEscape(smb.hostLabel)}</label>
    <input id="smbHost" required pattern=".*\S.*" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="192.168.1.50" />
    <div class="row">
      <div><label for="smbShare">${htmlEscape(smb.shareLabel)}</label><input id="smbShare" required pattern=".*\S.*" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="recordings" /></div>
      <div><label for="smbSubdir">${htmlEscape(smb.subdirLabel)}</label><input id="smbSubdir" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" value="Dialbird" /></div>
    </div>
    <div class="row">
      <div><label for="smbUser">${htmlEscape(s.usernameLabel)}</label><input id="smbUser" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div>
        <label for="smbPass">${htmlEscape(s.passwordLabel)}</label>
        <div class="pw-wrap">
          <input id="smbPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" />
          <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('smbPass',this)">${htmlEscape(s.showPassLabel)}</button>
        </div>
      </div>
    </div>
    <div class="row">
      <div><label for="smbDomain">${htmlEscape(smb.domainLabel)}</label><input id="smbDomain" dir="ltr" autocapitalize="none" autocorrect="off" spellcheck="false" /></div>
      <div style="display:flex;align-items:flex-end"><label for="smbFall" style="margin:0"><input id="smbFall" type="checkbox" style="width:auto;margin-inline-end:6px" />${htmlEscape(smb.allowFallbackLabel)}</label></div>
    </div>
    <button id="smbSaveBtn" class="sec" type="submit">${htmlEscape(smb.saveBtnLabel)}</button>
    <div id="smbMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>""" } else ""}
  <form id="restoreForm" class="card" onsubmit="event.preventDefault();restoreBackup()">
    <label for="bakFile">${htmlEscape(s.restoreLabel)}</label>
    <input id="bakFile" type="file" accept=".json,application/json" />
    <label for="bakPass">${htmlEscape(s.backupPassphraseLabel)}</label>
    <div class="pw-wrap">
      <input id="bakPass" dir="ltr" type="password" autocapitalize="none" autocorrect="off" spellcheck="false" placeholder="${htmlEscape(s.passwordLabel)}" />
      <button type="button" class="pw-toggle" aria-pressed="false" onclick="toggleSecret('bakPass',this)">${htmlEscape(s.showPassLabel)}</button>
    </div>
    <button id="restoreBtn" class="sec" type="submit">${htmlEscape(s.restoreBtnLabel)}</button>
    <div id="restoreMsg" class="status-msg" role="status" aria-live="polite"></div>
  </form>
</div>
<script>
var LANG = ${jsonEscape(lang)};
var DRAFT_KEY = 'dialbird_setup_draft_v1';
var T = {
  done: ${jsonEscape(s.jsDone)},
  saving: ${jsonEscape(s.jsSaving)},
  restoring: ${jsonEscape(s.jsRestoring)},
  saveBtn: ${jsonEscape(s.saveBtnLabel)},
  restoreBtn: ${jsonEscape(s.restoreBtnLabel)},
  showPass: ${jsonEscape(s.showPassLabel)},
  hidePass: ${jsonEscape(s.hidePassLabel)},
  reqFail: ${jsonEscape(s.jsRequestFailed)},
  selectFile: ${jsonEscape(s.jsSelectBackupFirst)},
  tooLarge: ${jsonEscape(s.jsBackupTooLarge)},
  invalidShape: ${jsonEscape(s.jsInvalidBackupShape)},
  confirmRestore: ${jsonEscape(s.jsConfirmRestore)},
  restored: ${jsonEscape(s.jsRestored)},
  restoreFail: ${jsonEscape(s.jsRestoreFailed)}
};
var DRAFT_IDS = ['preset','name','xBase','xBackup','xUser','xEpg','portalUrl','portalMac','portalUser','portalEpg','playlistUrl','epgUrl','hdrName','hdhrHost','hdhrEpg','dspUrl','dspProfile','dspUser','mode','maxConn','expiryDate','jfUrl','jfUser','smbHost','smbShare','smbSubdir','smbUser','smbDomain'];
function switchLanguage(nextLang) {
  try {
    var smbFallEl = document.getElementById('smbFall');
    var snap = { checks: { unmatched: document.getElementById('unmatched').checked, replays: document.getElementById('replays').checked, dspAuto: document.getElementById('dspAuto').checked, smbFall: smbFallEl ? smbFallEl.checked : false } };
    for (var i = 0; i < DRAFT_IDS.length; i++) {
      var el = document.getElementById(DRAFT_IDS[i]);
      if (el && el.type !== 'password') snap[DRAFT_IDS[i]] = el.value;
    }
    sessionStorage.setItem(DRAFT_KEY, JSON.stringify(snap));
  } catch (e) {}
  location.search = '?lang=' + encodeURIComponent(nextLang);
}
function restoreDraftOnce() {
  try {
    var raw = sessionStorage.getItem(DRAFT_KEY);
    if (!raw) return;
    sessionStorage.removeItem(DRAFT_KEY);
    var snap = JSON.parse(raw);
    for (var i = 0; i < DRAFT_IDS.length; i++) {
      var id = DRAFT_IDS[i];
      var el = document.getElementById(id);
      if (el && typeof snap[id] === 'string') el.value = snap[id];
    }
    if (snap.checks) {
      if (typeof snap.checks.unmatched === 'boolean') document.getElementById('unmatched').checked = snap.checks.unmatched;
      if (typeof snap.checks.replays === 'boolean') document.getElementById('replays').checked = snap.checks.replays;
      if (typeof snap.checks.dspAuto === 'boolean') document.getElementById('dspAuto').checked = snap.checks.dspAuto;
      var smbFallEl = document.getElementById('smbFall');
      if (smbFallEl && typeof snap.checks.smbFall === 'boolean') smbFallEl.checked = snap.checks.smbFall;
    }
  } catch (e) {}
}
function toggleSecret(id, btn) {
  var el = document.getElementById(id);
  if (!el) return;
  var showing = el.type === 'text';
  el.type = showing ? 'password' : 'text';
  btn.textContent = showing ? T.showPass : T.hidePass;
  btn.setAttribute('aria-pressed', showing ? 'false' : 'true');
}
function setExpiryPreset(days, months) {
  var d = new Date();
  d.setHours(12, 0, 0, 0);
  if (months) {
    var startDay = d.getDate();
    d.setDate(1);
    d.setMonth(d.getMonth() + months);
    d.setDate(Math.min(startDay, new Date(d.getFullYear(), d.getMonth() + 1, 0).getDate()));
  }
  if (days) d.setDate(d.getDate() + days);
  var y = Math.min(2100, Math.max(2000, d.getFullYear()));
  var m = String(d.getMonth() + 1).padStart(2, '0');
  var day = String(d.getDate()).padStart(2, '0');
  document.getElementById('expiryDate').value = y + '-' + m + '-' + day;
}
function clearExpiry() {
  document.getElementById('expiryDate').value = '';
}
function toggleModeFields() {
  var m = document.getElementById('mode').value;
  var dsp = document.getElementById('preset').value === 'dispatcharr';
  document.getElementById('unmatchedWrap').style.display = (dsp || m === 'CURATED_PASSTHROUGH') ? 'none' : 'block';
}
function toggleFields() {
  var p = document.getElementById('preset').value;
  var dsp = (p==='dispatcharr');
  document.getElementById('xtreamFields').style.display = (p==='xtream')?'block':'none';
  document.getElementById('portalFields').style.display = (p==='stalker')?'block':'none';
  document.getElementById('m3uFields').style.display = (p==='m3u')?'block':'none';
  document.getElementById('hdhrFields').style.display = (p==='hdhomerun')?'block':'none';
  document.getElementById('dispatcharrFields').style.display = dsp?'block':'none';
  ['xtreamFields','portalFields','m3uFields','hdhrFields','dispatcharrFields'].forEach(function(id) {
    var group = document.getElementById(id);
    group.querySelectorAll('input,select,textarea').forEach(function(input) {
      input.disabled = group.style.display === 'none';
    });
  });
  document.getElementById('replayWrap').style.display = (p==='hdhomerun' || dsp)?'none':'block';
  document.getElementById('modeWrap').style.display = dsp?'none':'block';
  var serverManaged = dsp && document.getElementById('dspAuto').checked;
  document.getElementById('maxConn').disabled = serverManaged;
  document.getElementById('maxConnWrap').style.display = serverManaged ? 'none' : 'block';
  toggleModeFields();
}
function showBanner(id, ok, text) {
  var el = document.getElementById(id);
  el.style.display = 'block';
  el.className = 'status-msg ' + (ok ? 'ok' : 'err');
  el.textContent = text;
  if (el.scrollIntoView) el.scrollIntoView({ behavior: 'smooth', block: 'nearest' });
}
function showMsg(ok, text) { showBanner('msg', ok, text); }
function showJfMsg(ok, text) { showBanner('jfMsg', ok, text); }
function showSmbMsg(ok, text) { showBanner('smbMsg', ok, text); }
function showRestoreMsg(ok, text) { showBanner('restoreMsg', ok, text); }
function setupPin() {
  var input = document.getElementById('pin');
  var digits = input.value.trim().replace(/[\u0660-\u0669\u06f0-\u06f9\u0966-\u096f\uff10-\uff19]/g,function(c){
    var n = c.charCodeAt(0);
    return String(n - (n >= 0xff10 ? 0xff10 : n >= 0x966 ? 0x966 : n >= 0x6f0 ? 0x6f0 : 0x660));
  });
  if (!/^[0-9]{6}$/.test(digits)) {
    input.setCustomValidity(${jsonEscape(s.errPinInvalid + " (" + s.pinPlaceholder + ")")});
    input.reportValidity();
    input.setCustomValidity('');
    input.focus();
    return '';
  }
  return digits;
}
async function saveSmb() {
  var btn = document.getElementById('smbSaveBtn');
  if (!btn || btn.disabled) return;
  var pin = setupPin(); if (!pin) return;
  var payload = {
    enabled: true,
    host: document.getElementById('smbHost').value.trim(),
    share: document.getElementById('smbShare').value.trim(),
    subdir: document.getElementById('smbSubdir').value.trim() || 'Dialbird',
    username: document.getElementById('smbUser').value.trim(),
    password: document.getElementById('smbPass').value,
    domain: document.getElementById('smbDomain').value.trim(),
    allowUnencryptedSmb2Fallback: document.getElementById('smbFall').checked
  };
  var orig = btn.textContent;
  btn.disabled = true;
  btn.textContent = T.saving;
  try {
    var r = await fetch('/api/smb?lang=' + encodeURIComponent(LANG), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Setup-Pin': pin, 'X-Setup-Lang': LANG },
      body: JSON.stringify(payload)
    });
    var d = await r.json();
    showSmbMsg(!!d.ok, d.message || d.error || T.done);
  } catch (e) { showSmbMsg(false, T.reqFail + e); }
  finally { btn.disabled = false; btn.textContent = orig; }
}
async function saveJellyfin() {
  var btn = document.getElementById('jfSaveBtn');
  if (!btn || btn.disabled) return;
  var pin = setupPin(); if (!pin) return;
  var payload = {
    serverUrl: document.getElementById('jfUrl').value.trim(),
    username: document.getElementById('jfUser').value.trim(),
    password: document.getElementById('jfPass').value
  };
  var origLabel = btn.textContent;
  btn.disabled = true;
  btn.textContent = T.saving;
  try {
    var r = await fetch('/api/jellyfin?lang=' + encodeURIComponent(LANG), {
      method: 'POST',
      headers: { 'Content-Type': 'application/json', 'X-Setup-Pin': pin, 'X-Setup-Lang': LANG },
      body: JSON.stringify(payload)
    });
    var d = await r.json();
    showJfMsg(!!d.ok, d.message || d.error || T.done);
  } catch (e) { showJfMsg(false, T.reqFail + e); }
  finally { btn.disabled = false; btn.textContent = origLabel; }
}
async function saveSource() {
  var btn = document.getElementById('saveBtn');
  if (btn.disabled) return;
  var p=document.getElementById('preset').value;
  var pin=setupPin(); if(!pin)return;
  var payload={
    name:document.getElementById('name').value.trim(),
    preset:p,
    playlistUrl:p==='m3u'?document.getElementById('playlistUrl').value.trim():'',
    portalUrl:p==='stalker'?document.getElementById('portalUrl').value.trim():'',
    portalMac:p==='stalker'?document.getElementById('portalMac').value.trim():'',
    portalUser:p==='stalker'?document.getElementById('portalUser').value.trim():'',
    portalPassword:p==='stalker'?document.getElementById('portalPass').value:'',
    hdhomerunHost:p==='hdhomerun'?document.getElementById('hdhrHost').value.trim():'',
    epgUrl:p==='dispatcharr'?'':document.getElementById(p==='stalker'?'portalEpg':p==='xtream'?'xEpg':p==='hdhomerun'?'hdhrEpg':'epgUrl').value.trim(),
    exportHeaderName:p==='m3u'?document.getElementById('hdrName').value.trim():'',
    exportHeaderValue:p==='m3u'?document.getElementById('hdrVal').value.trim():'',
    xtreamBaseUrl:p==='xtream'?document.getElementById('xBase').value.trim():'',
    xtreamBackupBaseUrl:p==='xtream'?document.getElementById('xBackup').value.trim():'',
    xtreamUsername:p==='xtream'?document.getElementById('xUser').value.trim():p==='dispatcharr'?document.getElementById('dspUser').value.trim():'',
    xtreamPassword:p==='xtream'?document.getElementById('xPass').value:p==='dispatcharr'?document.getElementById('dspPass').value:'',
    dispatcharrUrl:p==='dispatcharr'?document.getElementById('dspUrl').value.trim():'',
    dispatcharrProfile:p==='dispatcharr'?document.getElementById('dspProfile').value.trim():'',
    autoConnections:p==='dispatcharr' && document.getElementById('dspAuto').checked,
    classificationMode:p==='dispatcharr'?'CURATED_PASSTHROUGH':document.getElementById('mode').value,
    maxConnections:parseInt(document.getElementById('maxConn').value,10)||1,
    includeUnmatchedGroups:p==='dispatcharr' || document.getElementById('unmatched').checked,
    includeSportsReplayVod:p!=='hdhomerun' && p!=='dispatcharr' && document.getElementById('replays').checked,
    manualExpiryDate:document.getElementById('expiryDate').value.trim()
  };
  btn.disabled = true;
  btn.textContent = T.saving;
  try{
    var r=await fetch('/api/source?lang='+encodeURIComponent(LANG),{method:'POST',headers:{'Content-Type':'application/json','X-Setup-Pin':pin,'X-Setup-Lang':LANG},body:JSON.stringify(payload)});
    var d=await r.json();
    showMsg(!!d.ok, d.message||d.error||T.done);
  }catch(e){showMsg(false,T.reqFail+e);}
  finally{btn.disabled = false; btn.textContent = T.saveBtn;}
}
async function restoreBackup(){
  var btn = document.getElementById('restoreBtn');
  if (btn.disabled) return;
  var f=document.getElementById('bakFile').files[0];
  if(!f){showRestoreMsg(false,T.selectFile);return;}
  var pin=setupPin(); if(!pin)return;
  if (f.size > 2097152) { showRestoreMsg(false, T.tooLarge); return; }
  btn.disabled = true;
  btn.textContent = T.restoring;
  try{
    var text = await f.text();
    var backup = JSON.parse(text);
    var isEncrypted = !!(backup && backup.format === 'dialbird-encrypted-backup' && typeof backup.envelopeVersion === 'number' && typeof backup.ciphertextB64 === 'string');
    if (!isEncrypted && (!Array.isArray(backup.sources) || !Array.isArray(backup.favoriteChannelIds) || !backup.settings)) {
      showRestoreMsg(false, T.invalidShape);
      return;
    }
    var summary = isEncrypted
      ? T.confirmRestore.replace('{sources}', '?').replace('{favorites}', '?')
      : T.confirmRestore
          .replace('{sources}', String(backup.sources.length))
          .replace('{favorites}', String(backup.favoriteChannelIds.length));
    if (!window.confirm(summary)) return;
    function utf8ToBase64(str){
      var bytes = new TextEncoder().encode(str);
      var bin = '';
      for (var i = 0; i < bytes.length; i++) bin += String.fromCharCode(bytes[i]);
      return btoa(bin);
    }
    var bakPass = document.getElementById('bakPass').value;
    var hdrs = {'Content-Type':'application/json','X-Setup-Pin':pin,'X-Setup-Lang':LANG};
    if (bakPass) hdrs['X-Backup-Passphrase-B64'] = utf8ToBase64(bakPass);
    var r=await fetch('/api/restore?lang='+encodeURIComponent(LANG),{method:'POST',headers:hdrs,body:text});
    var d=await r.json();
    showRestoreMsg(!!d.ok, d.message||d.error||T.restored);
  }catch(e){showRestoreMsg(false,T.restoreFail+e);}
  finally{btn.disabled = false; btn.textContent = T.restoreBtn;}
}
restoreDraftOnce();
toggleFields();
</script>
</body>
</html>"""
    }
}
