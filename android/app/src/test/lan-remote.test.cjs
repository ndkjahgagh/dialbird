// Run with node --test android/app/src/test/lan-remote.test.cjs
const fs = require('node:fs');
const path = require('node:path');
const vm = require('node:vm');
const test = require('node:test');
const assert = require('node:assert/strict');

function remote() {
  const page = fs.readFileSync(path.join(__dirname,'../main/assets/lan_remote.html'),'utf8');
  const ids = {};
  const el = id => ids[id] ||= {
    dataset:{}, setAttribute(){}, replaceChildren(){this.value='';},
    add(option){if(option.selected)this.value=option.value;}
  };
  const env = {
    document:{documentElement:{},getElementById:el,querySelectorAll:()=>[],addEventListener(){}},
    navigator:{language:'en'}, Option:function(label,value,_,selected){Object.assign(this,{value,selected});},
    setTimeout(){},clearTimeout(){}
  };
  vm.runInNewContext(page.split('<script>')[1].split('</script>')[0],env);
  const info = selected => ({ok:true,version:'v1',catalog:'c',audio:[0,1].map(index=>({index,label:'Track',selected:index===selected}))});
  vm.runInNewContext("session='test';info="+JSON.stringify(info(0))+";render()",env);
  const calls = [];
  let done;
  const poll = new Promise(resolve=>done=resolve);
  const reply = body=>({status:200,ok:true,json:async()=>body});
  env.post=async(_,headers,body)=>{
    const cmd=JSON.parse(body);
    calls.push(cmd);
    return cmd.op==='state'?poll:reply(info(cmd.index));
  };
  return {env,el,calls,finish:body=>done(reply(body)),info,reply};
}

test('a pending audio selection is sent once after a poll and displays confirmed state',async()=>{
  const {env,el,calls,finish,info}=remote();
  const poll=env.send('state');
  el('audio').value='1';el('audio').onchange();
  assert.equal(el('audio').value,'0');
  finish(info(0));await poll;
  assert.deepEqual(calls,[{op:'state'},{op:'audio',version:'v1',index:1}]);
  assert.equal(el('audio').value,'1');
});
test('a new session, catalog or player version cancels a queued action',async()=>{
  for(const change of [{version:'v2'},{catalog:'other'},null]){
    const {env,el,calls,finish,info}=remote();
    const poll=env.send('state');
    el('audio').value='1';el('audio').onchange();
    if(!change)env.reset();
    finish({...info(0),...change});await poll;
    assert.equal(calls.length,1);
    assert.equal(el('audio').value,change?'0':'');
  }
});
test('denied commands do not leave a false selection or retry',async()=>{
  const {env,el,reply}=remote();
  let calls=0;
  env.post=async()=>{calls++;return reply({ok:false,error:'unavailable'});};
  el('audio').value='1';el('audio').onchange();
  await new Promise(resolve=>setImmediate(resolve));
  assert.equal(el('audio').value,'0');
  assert.equal(calls,1);
});
