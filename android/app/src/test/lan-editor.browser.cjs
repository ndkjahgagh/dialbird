// Run explicitly with CHROME_BIN pointing to a Chromium executable. Uses only local synthetic data.
const {test} = require('node:test');
const assert = require('node:assert/strict');
const fs = require('node:fs');
const path = require('node:path');
const os = require('node:os');
const {pathToFileURL} = require('node:url');
const {spawnSync} = require('node:child_process');

async function probe() {
  const checks = [];
  function check(ok, name) { if (!ok) checks.push(name); }
  try {
    const rtl = document.documentElement.dir === 'rtl';
    const phone = matchMedia('(max-width:760px)').matches;
    check(innerWidth === window.testWidth, 'viewport width ' + innerWidth);
    const one = selector => document.querySelector(selector);
    const all = selector => Array.from(document.querySelectorAll(selector));
    check(['#prevPg','#nextPg','#dupPrev','#dupNext'].every(id => one(id).disabled), 'initial pagination');
    CAT.groups = ['One','Two'].map((groupKey, sortOrder) => ({groupKey, sortOrder, hidden:false, channelCount:1}));
    renderGroups();
    const group = key => one('#grpBody tr[data-gk="' + key + '"]');
    group('One').querySelector('.rn').value = 'Committed';
    group('Two').querySelector('.rn').value = '<draft>&';
    group('Two').querySelector('.gvis').checked = false;
    CAT.groups.reverse();
    renderGroups('One');
    check(group('One').querySelector('.rn').value === '', 'saved group cleared');
    check(group('Two').querySelector('.rn').value === '<draft>&' &&
      !group('Two').querySelector('.gvis').checked, 'unsaved sibling survived reorder');
    const submit = new KeyboardEvent('keydown', {key:'Enter', bubbles:true, cancelable:true});
    let loaded = 0, added = 0;
    const originalLoad = window.loadCatalog, originalAdd = window.epgAdd;
    window.loadCatalog = () => { loaded++; };
    window.epgAdd = () => { added++; };
    one('#pin').dispatchEvent(submit);
    one('#epgUrl').dispatchEvent(new KeyboardEvent('keydown', {key:'Enter', bubbles:true, cancelable:true}));
    window.loadCatalog = originalLoad;
    window.epgAdd = originalAdd;
    check(loaded === 1 && added === 1, 'PIN and XMLTV Enter submissions');
    CAT.channels = Array.from({length: 42}, (_, i) => ({
      channelId: String(i), title: (rtl ? 'القناة الرياضية ' : 'Sports channel ') + i,
      sourceName: 'Local', rawGroup: 'Sample', hidden: false
    }));
    fillFilters();
    renderChannels();
    one('#chBody .ct').value = 'Evening News';
    one('#chBody .fav').checked = true;
    one('#nextPg').click();
    check(chPage === 1, 'reached the next channel page');
    one('#prevPg').click();
    check(one('#chBody .ct').value === 'Evening News', 'paging keeps unsaved titles');
    one('#chSearch').value = CAT.channels[0].title;
    one('#chSearch').dispatchEvent(new Event('input'));
    check(one('#chBody .ct').value === 'Evening News' && one('#chBody .fav').checked, 'search preserves edits');
    one('#chSearch').value = '';
    renderChannels();
    const originalApi = window.api;
    let finishSave;
    window.api = () => new Promise(resolve => { finishSave = resolve; });
    const saving = saveChannelRow(one('#chBody tr button'));
    // Editing back to the old value still counts as a new change after Save.
    one('#chBody .ct').value = '';
    one('#chBody .fav').checked = false;
    one('#nextPg').click();
    finishSave({});
    await saving;
    window.api = originalApi;
    one('#prevPg').click();
    check(CAT.channels[0].favorite && CAT.channels[0].customTitle === 'Evening News', 'submitted values committed');
    check(!one('#chBody .fav').checked && one('#chBody .ct').value === '', 'reverted fields survive an in-flight save');
    const first = one('#tab-ch');
    first.focus();
    const fire = key => document.activeElement.dispatchEvent(new KeyboardEvent('keydown', {key, bubbles: true}));
    fire(rtl ? 'ArrowLeft' : 'ArrowRight');
    check(document.activeElement.id === 'tab-grp' && !one('#pane-grp').hidden, 'logical next');
    fire('End');
    check(document.activeElement.id === 'tab-undo', 'last tab');
    fire('Home');
    check(document.activeElement === first && !one('#pane-ch').hidden, 'return to channels');
    check(all('[role=tab][aria-selected=true]').length === 1, 'selected tab');
    check(all('[role=tab][tabindex="0"]').length === 1, 'tab stops');
    check(document.documentElement.scrollWidth <= innerWidth, 'document overflow');
    for (const field of all('input,select,button,.btn')) {
      const rect = field.getBoundingClientRect();
      if (rect.width === 0 || rect.height === 0) continue;
      const name = field.id || field.className;
      if (phone) {
        check(rect.width >= 44 && rect.height >= 44, name + ' target');
        if (field.matches('input,select')) check(parseFloat(getComputedStyle(field).fontSize) >= 16, name + ' zoom');
      }
      if (field.matches('input,select')) {
        check(field.labels.length > 0 || field.getAttribute('aria-label') || field.getAttribute('aria-labelledby'), name + ' label');
      }
    }
    const scroller = one('#pane-ch .ov');
    const channel = one('#chBody td');
    const original = channel.getBoundingClientRect().left;
    scroller.scrollLeft = rtl ? -360 : 360;
    if (phone) {
      check(Math.abs(scroller.scrollLeft) > 1, 'table must pan');
      check(Math.abs(channel.getBoundingClientRect().left - original) < 1, 'sticky first column');
    }
    const backup = one('#chBody .bk');
    backup.focus();
    const select = backup.getBoundingClientRect();
    const cell = backup.closest('td').getBoundingClientRect();
    check(select.width >= 150 && select.left >= cell.left && select.right <= cell.right, 'backup fits cell');
    check(document.activeElement === backup, 'backup receives keyboard focus');
    check(backup.options.length >= 5, 'backup choices ' + backup.options.length +
      ' document focus ' + document.hasFocus() + ' hydrated ' + backup.dataset.hydrated);
    scroller.scrollLeft = 0;
    window.scrollTo(0, 0);
  } catch (error) { checks.push(error.message); }
  window.parent.document.body.setAttribute('data-checks', checks.length ? checks.join(' | ') : 'pass');
}

const editor = fs.readFileSync(path.join(__dirname, '../main/assets/lan_editor.html'), 'utf8');
for (const width of [320, 390, 1280]) for (const lang of ['en', 'ar']) {
  test('LAN channel table and keyboard at ' + width + 'px in ' + lang, () => {
    const bin = process.env.CHROME_BIN;
    assert.ok(bin, 'Set CHROME_BIN to an installed Chromium executable.');
    const dir = fs.mkdtempSync(path.join(os.tmpdir(), 'dialbird-editor-'));
    try {
      const fixture = path.join(dir, 'editor.html');
      const html = editor.replace('<script>', '<script>window.testWidth=' + width + '; window.__DIALBIRD_LANG__="' + lang + '";')
        .replace('</body>', '<script>window.addEventListener("load", ' + probe.toString() + ')</script></body>');
      // Desktop Chrome clamps narrow top-level windows and subtracts native
      // window borders. Exercise the exact CSS viewport in a same-origin frame.
      const page = html.replaceAll('&', '&amp;').replaceAll('"', '&quot;');
      fs.writeFileSync(fixture, '<!doctype html><body><iframe width="' + width +
        '" height="900" srcdoc="' + page + '"></iframe></body>');
      const args = [
        '--headless', '--disable-gpu', '--no-first-run', '--disable-background-networking',
        '--disable-sync', '--disable-extensions', '--disable-component-update', '--no-default-browser-check',
        '--user-data-dir=' + path.join(dir, 'profile'), '--window-size=1440,1024',
        '--force-device-scale-factor=1', '--disable-backgrounding-occluded-windows',
        '--virtual-time-budget=1500', '--dump-dom', pathToFileURL(fixture).href
      ];
      const result = spawnSync(bin, args, {encoding:'utf8', timeout:30000, maxBuffer:4096*1024});
      if (result.error) throw result.error;
      assert.equal(result.status, 0, result.stderr.substring(0, 256));
      assert.equal(result.stdout.match(/<body[^>]*data-checks="([^"]+)"/)?.[1], 'pass');
    } finally {
      fs.rmSync(dir, {recursive:true, force:true, maxRetries:5});
    }
  });
}
