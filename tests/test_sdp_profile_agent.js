'use strict';
const assert = require('node:assert/strict');
const {test} = require('node:test');
const {SDP_PROFILE: P, Experiment, isTarget, eligible, installAgent} = require('../scripts/probe-sdp-profile-agent.js');
const uuidWords = [P.uuid.slice(0,16), P.uuid.slice(16)].map(x => '0x'+x.match(/../g).reverse().join(''));
const attrs = () => new Set([1,4,5,256]);
const handles = () => new Set([65550]);
function harness({arch='arm64', badBytes=false, mode='apply', badPath=false, nativeOk=true, throwNative=false}={}) {
  const hooks=new Map(), events=[], timers=new Map(); let calls=0, timerId=0;
  const entries=Object.fromEntries(Object.entries(P.functions).map(([k,v])=>[k,v[0]]));
  const pointer = n => ({toUInt32:()=>n>>>0, toInt32:()=>n|0, toString:()=>typeof n==='string'?n:'0x'+n.toString(16), isNull:()=>n===0});
  const e={
    Process:{arch,pointerSize:8,getModuleByName:()=>({path:badPath?'/other/libbluetooth_jni.so':P.path,
      base:{add:offset=>({offset,readByteArray:()=>Uint8Array.from(Buffer.from(badBytes?'00'.repeat(16):P.functions[Object.keys(entries).find(k=>entries[k]===offset)][1],'hex')).buffer})}}),findRangeByAddress:()=>({protection:'r-x'})},
    Interceptor:{attach:(address,callbacks)=>{hooks.set(address.offset,callbacks);return {detach:()=>hooks.delete(address.offset)};}},
    NativeFunction:function(){return ()=>{calls++;if(throwNative)throw new Error('NATIVE_FAULT');return nativeOk;};},
    send:event=>events.push(event),setTimeout:(fn,ms)=>{timers.set(++timerId,{fn,ms});return timerId;},clearTimeout:id=>timers.delete(id)
  };
  const api=installAgent(e);
  function begin({name=P.service,words=uuidWords,channel=23,thread=17}={}) {
    const ctx={threadId:thread};
    const bytes=Buffer.from(name+'\0');
    const namePtr={isNull:()=>false,readByteArray:n=>Uint8Array.from(bytes.subarray(0,n)).buffer};
    hooks.get(entries.create).onEnter.call(ctx,[namePtr,pointer(words[0]),pointer(words[1]),pointer(channel)]);
    return ctx;
  }
  function attribute(id,handle=65550,thread=17) {hooks.get(entries.attribute).onEnter.call({threadId:thread},[pointer(handle),pointer(id)]);}
  function end(ctx,handle=65550) {hooks.get(entries.create).onLeave.call(ctx,pointer(handle));}
  function remove(handle=65550,ok=true) {const ctx={};const cb=hooks.get(entries.delete);cb.onEnter.call(ctx,[pointer(handle)]);cb.onLeave.call(ctx,pointer(ok?1:0));}
  function fire(ms) {for(const [id,t] of [...timers])if(t.ms===ms){timers.delete(id);t.fn();}}
  return {api,hooks,events,begin,attribute,end,remove,fire,calls:()=>calls,init:()=>api.initialize({mode,verifiedSha256:P.sha256})};
}
test('accepts only exact UUID, name and legal channel',()=>{
  assert.equal(isTarget(P.service,...uuidWords,23),true);
  for(const [name,words,ch] of [['Other',uuidWords,23],[P.service,['0','0'],23],[P.service,uuidWords,0],[P.service,uuidWords,31]])assert.equal(isTarget(name,...words,ch),false);
});
test('rejects extra profile or unknown attributes and mixed handles',()=>{
  for(const id of [9,0x200])assert.equal(eligible(65550,new Set([...attrs(),id]),handles()),false);
  assert.equal(eligible(65550,attrs(),new Set([65550,65551])),false);
  assert.equal(eligible(0xffffffff,attrs(),handles()),false);
  assert.equal(eligible(65550,new Set([1,4,5]),handles()),false);
});
for(const opt of [{arch:'x64'},{badBytes:true},{badPath:true}])test('rejects incompatible native module '+JSON.stringify(opt),()=>{
 const h=harness(opt);assert.throws(()=>h.init());assert.equal(h.hooks.size,0);assert.equal(h.calls(),0);
});
test('requires verified firmware identity before attaching',()=>{
 const h=harness();assert.throws(()=>h.api.initialize({mode:'apply',verifiedSha256:'bad'}));assert.equal(h.hooks.size,0);
});
test('observe mode never calls native mutation',()=>{
 const h=harness({mode:'observe'});h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 assert.equal(h.calls(),0);assert.equal(h.api.status().consumed,true);assert.equal(h.api.status().cleanup_pending,false);
});
test('apply once on matching record and wait for actual successful deletion',()=>{
 const h=harness();h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 assert.equal(h.calls(),1);assert.equal(h.api.stop().detached,false);assert.equal(h.hooks.size,3);
 h.remove(65551,true);assert.equal(h.api.status().record_deleted,false);
 h.remove(65550,false);assert.equal(h.api.status().record_deleted,false);
 h.remove(65550,true);h.fire(0);assert.equal(h.hooks.size,0);assert.equal(h.api.status().cleanup_pending,false);
});
test('second matching creation cannot mutate again',()=>{
 const h=harness();h.init();let c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 c=h.begin();h.end(c);assert.equal(h.calls(),1);
});
test('failed native addition still requires natural record deletion',()=>{
 const h=harness({nativeOk:false});h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 assert.equal(h.calls(),1);assert.equal(h.api.status().cleanup_pending,true);
 assert.ok(h.events.some(x=>x.event==='PROFILE_ADD_FAILED'));
});
test('native exception during addition preserves cleanup_pending and emits error event',()=>{
 const h=harness({throwNative:true});h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 assert.equal(h.calls(),1);assert.equal(h.api.status().cleanup_pending,true);
 assert.ok(h.events.some(x=>x.event==='PROFILE_ADD_EXCEPTION'));
});
test('events include monotonic sequence, runId, and timestamp metadata',()=>{
 const h=harness();h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);
 assert.ok(h.events.length >= 4);
 for(let i=0; i<h.events.length; i++){
   assert.equal(h.events[i].seq, i+1);
   assert.ok(typeof h.events[i].run_id === 'string' && h.events[i].run_id.length > 0);
   assert.ok(typeof h.events[i].source_time_ms === 'number');
 }
});
test('concurrent thread cannot claim candidate while another thread is active candidate',()=>{
 const h=harness();h.init();
 const c1=h.begin({thread:10});
 const c2=h.begin({thread:20});
 assert.equal(c1.target, true);
 assert.equal(c2.target, false);
 for(const id of attrs())h.attribute(id,65550,10);
 h.end(c1);
 assert.equal(h.calls(),1);
});
for(const opts of [{name:'Unrelated'},{words:['0x0','0x0']},{channel:0}])test('ignores unrelated service '+JSON.stringify(opts),()=>{
 const h=harness();h.init();const c=h.begin(opts);for(const id of attrs())h.attribute(id);h.end(c);assert.equal(h.calls(),0);assert.equal(h.api.status().consumed,false);
});
test('ignores unrelated thread activity',()=>{
 const h=harness();h.init();const c=h.begin();for(const id of attrs())h.attribute(id,65550,18);h.end(c);assert.equal(h.calls(),0);
});
test('existing profile disables experiment without rewriting',()=>{
 const h=harness();h.init();const c=h.begin();for(const id of [...attrs(),9])h.attribute(id);h.end(c);assert.equal(h.calls(),0);assert.equal(h.hooks.size,0);
});
test('unarmed timeout detaches all hooks without touching any record',()=>{
 const h=harness();h.init();h.fire(60000);assert.equal(h.hooks.size,0);assert.equal(h.calls(),0);
});
test('timeout after mutation does not falsely report cleanup or delete record itself',()=>{
 const h=harness();h.init();const c=h.begin();for(const id of attrs())h.attribute(id);h.end(c);h.fire(60000);
 assert.equal(h.api.status().cleanup_pending,true);assert.equal(h.hooks.size,3);assert.equal(h.calls(),1);
});
test('invalid mode is rejected',()=>{assert.throws(()=>new Experiment('anything'));});
