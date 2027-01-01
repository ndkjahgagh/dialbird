// Run with node --test android/app/src/test/lan-editor.test.cjs
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const assert = require('node:assert/strict');

function editor() {
  const page = fs.readFileSync(path.join(__dirname, '../main/assets/lan_editor.html'), 'utf8');
  const els = Object.create(null);
  const document = {
    documentElement: {},
    getElementById: id => els[id] ||= { value: '', dataset: {}, checked: false },
    querySelectorAll: () => [],
    createDocumentFragment: () => ({ options: [], appendChild(o) { this.options.push(o); } }),
    createElement: () => ({})
  };
  const env = {document, window: {}};
  vm.runInNewContext(page.split('<script>')[1].split('</script>')[0], env);
  env.CAT.channels = Array.from({length: 420}, (_,i) => ({
    channelId: String(i), title: 'Channel ' + i, canonicalKey: 'dup', hidden: true
  }));
  return env;
}

test('bulk show uses only the rendered IDs, even if filtering changed', async () => {
  const env = editor();
  env.document.querySelectorAll = () => [{dataset:{id:'7'}},{dataset:{id:'8'}}];
  env.CAT.channels[7].hidden = false;
  const saved = [];
  env.api = async (_, __, body) => saved.push(...body.patches);
  await env.bulkHide(false);
  assert.deepEqual(saved.map(p => p.channelId), ['8']);
});

test('later duplicates and backup choices are reachable with a bounded select', () => {
  const env = editor();
  env.dupPage = 2;
  env.renderDups();
  assert.match(env.document.getElementById('dupBody').innerHTML, /Channel 419/);
  const sel = {
    dataset: {page:'2'}, value:'1', closest: () => ({dataset:{id:'0'}}),
    parentNode:{querySelector: () => ({})}, appendChild(frag){this.options = frag.options;}
  };
  env.hydrateBackupSelect(sel);
  assert.ok(sel.options.some(o => o.value === '419'));
  assert.ok(sel.options.some(o => o.value === '1' && o.selected));
  assert.ok(sel.options.length <= 202);
});

test('normalized group movement updates only the two swapped rows', async () => {
  const env = editor();
  env.CAT.groups = Array.from({length:2500}, (_,i) => ({groupKey:String(i),sortOrder:i}));
  const saved = [];
  env.api = async (_, __, body) => saved.push(...body.patches);
  await env.moveGrp({closest:()=>({dataset:{gk:'100'}})}, 1);
  assert.deepEqual(saved.map(p => p.groupKey), ['101','100']);
  assert.equal(env.CAT.groups[101].groupKey,'100');
});

function extractJsFunction(source, signature) {
  const start = source.indexOf(signature);
  assert.notEqual(start, -1, `Could not find ${signature}`);
  const openBrace = source.indexOf('{', start);
  assert.notEqual(openBrace, -1, `Could not find opening brace for ${signature}`);
  let depth = 0;
  let quote = null;
  for (let i = openBrace; i < source.length; i++) {
    const ch = source[i];
    if (quote) {
      if (ch === '\\') { i++; continue; }
      if (ch === quote) quote = null;
      continue;
    }
    if (ch === '"' || ch === "'" || ch === '`') {
      quote = ch;
    } else if (ch === '{') {
      depth++;
    } else if (ch === '}') {
      depth--;
      if (depth === 0) return source.slice(start, i + 1);
    }
  }
  assert.fail(`Unclosed function body for ${signature}`);
}

test('phone setup normalizes translated PIN digits before submitting', () => {
  const code = fs.readFileSync(path.join(__dirname,
    '../../../core-data/src/jvmAndAndroidMain/kotlin/com/dialbird/app/data/config/LanSetupPageRenderer.kt'), 'utf8');
  const helper = extractJsFunction(code, 'function setupPin()')
    .replace(/\$\{jsonEscape\(.*\)\}/, '"Invalid PIN"');
  const input = {setCustomValidity(){}, reportValidity(){}, focus(){}};
  const env = {document: {getElementById: () => input}};
  vm.runInNewContext(helper, env);
  for(const value of ['१२३४५६','١٢٣٤٥٦','۱۲۳۴۵۶','123456']) {
    input.value = value;
    assert.equal(env.setupPin(), '123456');
  }
  input.value = '123A56';
  assert.equal(env.setupPin(), '');
});

test('All, Ungrouped and sentinel-like provider names remain distinct after refresh', () => {
  const env = editor();
  const names = ['', 'g:', '__ungrouped__', 'g:News', 'News', '__proto__'];
  env.CAT.channels = names.map((name, i) => ({channelId:String(i), rawGroup:name}));
  env.fillFilters();
  const groups = env.document.getElementById('chGrp');
  const options = Array.from(groups.innerHTML.matchAll(/value="([^"]*)"/g), m => m[1]);
  assert.equal(new Set(options).size, names.length + 1);
  assert.equal(env.filteredChannels().length, names.length);
  const seen = new Set();
  for (const value of options.slice(1)) {
    groups.value = value;
    env.fillFilters();
    assert.equal(groups.value, value);
    const result = env.filteredChannels();
    assert.equal(result.length, 1);
    seen.add(result[0].rawGroup);
  }
  assert.deepEqual(seen, new Set(names));
});

test('cancelled HTTP 200 probes discard stale results without hiding auth failures', async () => {
  const env = editor();
  env.document.querySelectorAll = () => [{value:'7'}];
  env.PROBE['7'] = {ok:true,channelId:'7'};
  env.fetch = async () => ({ok:true,status:200,text:async ()=>'{"ok":false,"results":[]}'});
  await env.probeSelected();
  assert.equal(env.document.getElementById('probeSummary').textContent, env.T.probeCancelled);
  assert.equal(env.PROBE['7'], undefined);
  assert.doesNotMatch(env.document.getElementById('statusMsg').textContent || '', /HTTP 200/);
  env.fetch = async () => ({ok:false,status:403,text:async ()=>'{"error":"Restricted"}'});
  await env.probeSelected();
  assert.equal(env.document.getElementById('statusMsg').textContent, 'Restricted');
});

test('pending cancellation blocks retries and ignores a completed probe arriving out of order', async () => {
  const env = editor();
  env.document.querySelectorAll = () => [{value:'7'}];
  let finish, cancel;
  env.api = path => new Promise(resolve => {
    if(path.endsWith('/cancel')) cancel = resolve;
    else finish = resolve;
  });
  const running = env.probeSelected();
  const stopping = env.cancelProbe();
  finish({ok:true,results:[{channelId:'7',ok:true}]});
  await Promise.resolve();
  assert.equal(env.busy, true);
  cancel({ok:true});
  await Promise.all([running, stopping]);
  assert.equal(env.PROBE['7'], undefined);
  assert.equal(env.document.getElementById('probeSummary').textContent, env.T.probeCancelled);
  assert.equal(env.busy, false);
});

test('undo restores the original tied order and group counts after merge', async () => {
  const env = editor();
  env.api = async () => ({ok:true});
  env.CAT.channels = ['Z','A','A'].map((rawGroup,i)=>({channelId:String(i),rawGroup}));
  env.CAT.groups = [{groupKey:'Z',channelCount:1,sortOrder:0,hidden:true},
    {groupKey:'A',channelCount:2,sortOrder:0,hidden:false}];
  const original = JSON.stringify(env.CAT.groups);
  const tr = {dataset:{gk:'Z'},querySelector:()=>({checked:true,value:'A'})};
  const btn = {closest:()=>tr};
  await env.moveGrp(btn,1);
  assert.equal(env.CAT.groups[0].groupKey, 'A');
  await env.undoLast();
  assert.deepEqual(Array.from(env.CAT.groups,g=>g.groupKey), ['Z','A']);
  await env.saveGroupRow(btn);
  assert.equal(env.CAT.groups[0].channelCount,3);
  await env.undoLast();
  assert.deepEqual(JSON.parse(JSON.stringify(env.CAT.groups)),JSON.parse(original));
  assert.equal(env.document.getElementById('undoCnt').textContent,'0');
});

test('reload clears page and probe state and preserves distinct Unicode duplicate keys', async () => {
  const env = editor();
  env.PROBE['1'] = {ok:true};
  env.chPage = 2;
  env.dupPage = 1;
  env.api = async () => env.CAT;
  await env.loadCatalog();
  assert.equal(env.chPage,0);
  assert.equal(env.dupPage,0);
  assert.equal(env.PROBE['1'], undefined);
  assert.equal(env.document.getElementById('probeSummary').textContent,env.T.probeHint);
  env.CAT.channels = ['北京-台','北京 台','أخبار','أخبار','कला','काला','東京1','大阪1'].map(title=>({title}));
  assert.deepEqual(Array.from(env.dupClusters(),x=>x.k), ['北京台','北京台','أخبار','أخبار']);
});

test('Arabic tabs use roving focus, mirrored horizontal keys and translated field names', () => {
  const env = editor(), doc = env.document;
  const tabs = ['ch','grp','epg'].map(tab=>({
    dataset:{tab}, classList:{toggle(){}},setAttribute(k,v){this[k]=v;},focus(){doc.focused=this;}
  }));
  const panes = tabs.map(tab=>({id:'pane-'+tab.dataset.tab,classList:{toggle(){}}}));
  const input = {dataset:{i18nLabel:'pinPlaceholder'},setAttribute(k,v){this[k]=v;}};
  doc.querySelectorAll = key => ({'.tab':tabs,'.pane':panes,'[data-i18n-label]':[input]})[key]||[];
  env.LANG = 'ar';
  env.T.pinPlaceholder='رمز PIN من 6 أرقام';
  env.applyI18n();
  assert.equal(doc.documentElement.lang,'ar');
  assert.equal(doc.documentElement.dir,'rtl');
  assert.equal(input['aria-label'],env.T.pinPlaceholder);
  env.tabKey({key:'ArrowLeft',target:tabs[0],preventDefault(){}});
  assert.equal(doc.focused,tabs[1]);
  assert.equal(tabs[1]['aria-selected'],'true');
  assert.deepEqual(tabs.map(t=>t.tabIndex),[-1,0,-1]);
  assert.deepEqual(panes.map(p=>p.hidden),[true,false,true]);
  env.tabKey({key:'End',target:tabs[1],preventDefault(){}});
  assert.equal(doc.focused,tabs[2]);
  env.tabKey({key:'Home',target:tabs[2],preventDefault(){}});
  assert.equal(doc.focused,tabs[0]);
});

test('row actions expose escaped EPG and duplicate channel names', () => {
  const env = editor();
  env.CAT.extraEpgs = [{name:'A "feed"',id:'1',enabled:true}];
  env.CAT.channels[0].title = 'A & B';
  env.renderEpg();
  env.renderDups();
  env.renderChannels();
  assert.match(env.document.getElementById('epgBody').innerHTML,/aria-label="Remove · A &quot;feed&quot;"/);
  assert.match(env.document.getElementById('dupBody').innerHTML,/aria-label="Unhide · A &amp; B/);
  assert.match(env.document.getElementById('chBody').innerHTML,/aria-label="Next · Backup · A &amp; B/);
});

test('failed cancellation keeps valid results and reports the server error', async () => {
  const env = editor();
  env.document.querySelectorAll = () => [{value:'7'}];
  let finish;
  env.api = path => path.endsWith('/cancel') ? Promise.reject(new Error('Restricted'))
    : new Promise(resolve => { finish = resolve; });
  const running = env.probeSelected();
  await env.cancelProbe();
  finish({ok:true,results:[{channelId:'7',ok:true}]});
  await running;
  assert.equal(env.document.getElementById('statusMsg').textContent,'Restricted');
  assert.equal(env.PROBE['7']?.ok,true);
  assert.equal(env.document.getElementById('cancelBtn').disabled,true);
  assert.equal(env.busy,false);
});

test('an interrupted multi-batch undo resumes without replaying committed rows', async () => {
  const env = editor();
  env.CAT.channels.forEach(c=>{c.customGroup='Merged';});
  env.CAT.groups = [{groupKey:'Merged',channelCount:420,sortOrder:1}];
  const patches=env.CAT.channels.map(c=>({channelId:c.channelId,customGroup:'Original'}));
  env.pushUndo('Group',patches,[{groupKey:'Original',hidden:true,sortOrder:1}]);
  const posted = [];
  env.api = async (path,method,body) => {
    if (path.endsWith('/catalog')) return env.CAT;
    if (path.endsWith('/channels')) {
      posted.push(body.patches.length);
      if (posted.length === 2) throw new Error('Disconnected');
    }
    return {ok:true};
  };
  await env.undoLast();
  assert.equal(env.UNDO[0].channelPatches.length,170);
  assert.equal(env.document.getElementById('statusMsg').textContent,'Disconnected');
  await env.undoLast();
  assert.deepEqual(posted,[250,170,170]);
  assert.equal(env.UNDO.length,0);
  assert.equal(env.CAT.groups[0].channelCount,420);
  assert.equal(env.CAT.groups[0].groupKey,'Original');
});

test('reserved group captions and blank fields cannot shadow real provider groups', () => {
  const env = editor();
  env.CAT.channels = [{rawGroup:env.T.allGroups},{rawGroup:env.T.ungrouped},{rawGroup:''},
    {customGroup:' ',bucket:'  ',rawGroup:'Other'}];
  env.fillFilters();
  const groups = env.document.getElementById('chGrp');
  const labels = Array.from(groups.innerHTML.matchAll(/>([^<]+)<\/option>/g),m=>m[1]);
  assert.equal(new Set(labels).size,5);
  assert.ok(labels.includes('Other'));
});

test('removing an XMLTV feed requires consent and identifies the selected source', async () => {
  const env = editor();
  env.CAT.extraEpgs = [{id:'1',name:'Morning guide'}];
  const calls = [];
  env.window.confirm = question => { assert.match(question, /Morning guide/); return false; };
  env.api = async (path, method, body) => { calls.push([path, body]); return {}; };
  await env.epgAction('remove', '1');
  assert.equal(calls.length, 0);
  env.window.confirm = () => true;
  await env.epgAction('remove', '1');
  assert.equal(calls[0][1].id, '1');
  assert.equal(calls[0][1].action, 'remove');
  assert.equal(calls.length, 2);
});

test('declining a language reload preserves probe and undo state and resets the chooser', () => {
  const env = editor();
  env.window.location = {href:'untouched'};
  env.PROBE.x = {ok:true};
  env.UNDO.push({label:'Keep me'});
  env.document.getElementById('langSel').value = 'ar';
  env.window.confirm = () => false;
  env.switchLanguage('ar');
  assert.equal(env.document.getElementById('langSel').value, env.LANG);
  assert.equal(env.window.location.href, 'untouched');
  assert.equal(env.UNDO.length, 1);
  assert.equal(env.PROBE.x.ok, true);
});

test('during a pending probe only cancellation and navigation remain available', async () => {
  const env = editor();
  const action = {disabled:false, dataset:{}}, cancel = env.document.getElementById('cancelBtn');
  env.document.querySelectorAll = key => key === '.dpk:checked' ? [{value:'7'}] : [action];
  let finish;
  env.api = () => new Promise(resolve => { finish = resolve; });
  const probe = env.probeSelected();
  assert.equal(action.disabled, true);
  assert.equal(cancel.disabled, false);
  finish({ok:true,results:[]});
  await probe;
  assert.equal(action.disabled, false);
  assert.equal(cancel.disabled, true);
});

test('Enter submits only a completed keystroke, excluding composition and repeats', () => {
  const env = editor();
  let calls = 0;
  const ev = {key:'Enter',preventDefault(){}};
  for (const extra of [{isComposing:true},{repeat:true},{key:'x'},{}]) {
    env.submitOnEnter({...ev,...extra}, () => calls++);
  }
  assert.equal(calls, 1);
});

test('D37: multi-chunk group reorder records per-key previous sortOrders and restores on partial failure', async () => {
  const env = editor();
  // Create 2600 groups with reversed initial sortOrders so moving index 0 -> 1 produces 2600 patches (> 2500 chunk size).
  env.CAT.groups = Array.from({length: 2600}, (_, i) => ({
    groupKey: 'g' + i,
    sortOrder: 3000 - i,
    channelCount: 1,
    hidden: false,
  }));
  const committedBatches = [];
  env.api = async (p, method, body) => {
    if (p.endsWith('/catalog')) return env.CAT;
    if (p.endsWith('/groups')) {
      committedBatches.push(body.patches);
      if (committedBatches.length === 2) throw new Error('Chunk 2 failed');
      return {ok: true};
    }
    return {ok: true};
  };
  await env.moveGrp({closest: () => ({dataset: {gk: 'g0'}})}, 1);
  assert.equal(committedBatches.length, 2);
  assert.equal(committedBatches[0].length, 2500);
  assert.equal(env.UNDO.length, 1);
  assert.equal(env.UNDO[0].groupPatches.length, 2500);
  // First patch is g1 (new index 0, old sortOrder 2999), second is g0 (new index 1, old sortOrder 3000).
  const byKey = Object.fromEntries(env.UNDO[0].groupPatches.map(p => [p.groupKey, p.sortOrder]));
  assert.equal(byKey.g1, 2999);
  assert.equal(byKey.g0, 3000);
});

test('D37: applyI18n consumes one-shot session PIN and api clears stored PIN on 401/403', async () => {
  const page = fs.readFileSync(path.join(__dirname, '../main/assets/lan_editor.html'), 'utf8');
  const els = Object.create(null);
  const store = new Map([['dialbird_editor_pin', '654321']]);
  const sessionStorage = {
    getItem: k => store.has(k) ? store.get(k) : null,
    setItem: (k, v) => store.set(k, String(v)),
    removeItem: k => store.delete(k),
  };
  const document = {
    documentElement: {},
    getElementById: id => els[id] ||= { value: '', dataset: {}, checked: false },
    querySelectorAll: () => [],
    createDocumentFragment: () => ({ options: [], appendChild(o) { this.options.push(o); } }),
    createElement: () => ({}),
  };
  const env = {document, window: {}, sessionStorage};
  vm.runInNewContext(page.split('<script>')[1].split('</script>')[0], env);
  assert.equal(document.getElementById('pin').value, '654321');
  assert.equal(sessionStorage.getItem('dialbird_editor_pin'), null);

  sessionStorage.setItem('dialbird_editor_pin', '999999');
  env.fetch = async () => ({ok: false, status: 401, text: async () => '{"error":"Unauthorized"}'});
  await assert.rejects(() => env.api('/api/editor/catalog'), /Unauthorized/);
  assert.equal(sessionStorage.getItem('dialbird_editor_pin'), null);
});

test('D37: undoLast drains only the active entry and preserves remaining stacked undo entries', async () => {
  const env = editor();
  env.api = async () => ({ok: true});
  env.pushUndo('Older edit', [{channelId: '1', hidden: false}], []);
  env.pushUndo('Newer edit', [{channelId: '0', hidden: false}], []);
  assert.equal(env.UNDO.length, 2);
  await env.undoLast();
  assert.equal(env.UNDO.length, 1);
  assert.equal(env.UNDO[0].label, 'Older edit');
  assert.equal(env.CAT.channels[0].hidden, false);
});

test('backup lookups index each catalog once, including on replacement',()=>{
  const env=editor();
  let reads=0;
  env.CAT.channels=Array.from({length:20000},(_,i)=>({
    get channelId(){reads++;return String(i);},title:'Channel '+i
  }));
  for(let i=19960;i<20000;i++)assert.match(env.backupOptions(String(i)),/Channel/);
  assert.equal(reads,20000);
  env.CAT.channels=[{channelId:'19999',title:'New'}];
  assert.match(env.backupOptions('19999'),/New/);
});
test('primary changes retain a server undo receipt, title edits omit it',async()=>{
  for(const next of ['', 'B', 'A']){
    const env=editor();
    const item=env.CAT.channels[0];
    item.backupChannelId='A';
    const tr={dataset:{id:'0'},querySelector:s=>({value:s==='.bk'?next:s==='.ct'?'New title':'',checked:false})};
    const patches=[];
    env.api=async(_,__,body)=>{
      patches.push(body.patches[0]);
      return next==='A'?{}:{backupUndo:{token:'receipt',previous:'A',expected:next}};
    };
    await env.saveChannelRow({closest:()=>tr});
    assert.equal(item.backupChannelId,next);
    await env.undoLast();
    assert.equal(patches.length,2);
    if(next==='A'){
      for(const p of patches)assert.equal(p.backupChannelId,undefined);
    }else{
      assert.deepEqual(patches[1].backupUndo,{token:'receipt',previous:'A',expected:next});
      assert.equal(item.backupChannelId,'A');
    }
  }
});
