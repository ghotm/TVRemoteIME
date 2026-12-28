package com.android.tvremoteime.quickjs;

/**
 * QuickJS 插件上下文 bootstrap：定义统一 ctx 工具 API、Promise 调用桥、事件分发、定时器与 console。
 * 不包含任何插件源码；插件入口以 ES Module 方式加载。
 */
public final class QuickJsBootstrap {
    private QuickJsBootstrap() { }

    public static final String JS = """
(function(){
'use strict';
function parseJson(s, def){ try{ var v=JSON.parse(s); return v===undefined?def:v; }catch(e){ return def; } }
function hostCall(method, args){ return globalThis.__tvHostCall(method, JSON.stringify(args||{})); }
function hostSync(method, args){
  try{ var s=globalThis.__tvHostCallSync(method, JSON.stringify(args||{})); return s?parseJson(s,null):null; }catch(e){ return null; }
}
function unwrap(r){ if(r&&typeof r==='object'&&!Array.isArray(r)&&r.__null===true) return null; if(r&&typeof r==='object'&&!Array.isArray(r)&&Object.prototype.hasOwnProperty.call(r,'value')&&Object.keys(r).length===1) return r.value; return r; }
function mkErr(code, msg){ var e=new Error(msg||code||'error'); e.code=code||'error'; return e; }
function errPayload(e){
  return { code:(e&&e.code)?String(e.code):'plugin-error', message:(e&&e.message)?String(e.message):String(e), stack:(e&&e.stack)?String(e.stack):'' };
}
function makeEnv(envJson, mode, method, group, paramsJson){
  var base=parseJson(envJson,'{}')||{};
  var env={};
  function fixed(k,v){ Object.defineProperty(env,k,{value:v,enumerable:true,writable:false}); }
  fixed('mode', mode||'player');
  fixed('method', method||'');
  fixed('group', group||'');
  fixed('params', parseJson(paramsJson,'{}'));
  fixed('plugin', base.plugin||null);
  fixed('channel', base.channel||null);
  function live(){ var l=hostSync('env.get',{}); return l&&typeof l==='object'?l:{}; }
  Object.defineProperty(env,'pageUrl',{get:function(){ var l=live(); return l.pageUrl!==undefined?String(l.pageUrl):String(base.pageUrl||''); },enumerable:true});
  Object.defineProperty(env,'prevUrl',{get:function(){ var l=live(); return l.prevUrl!==undefined?String(l.prevUrl):String(base.prevUrl||''); },enumerable:true});
  Object.defineProperty(env,'host',{get:function(){ var l=live(); return l.host!==undefined?String(l.host):String(base.host||''); },enumerable:true});
  Object.defineProperty(env,'channelKey',{get:function(){ var l=live(); return l.channelKey!==undefined?String(l.channelKey):String(base.channelKey||''); },enumerable:true});
  return env;
}
var videoListeners={play:[],pause:[],ended:[]};
function makeVideoCtl(state){
  var ctl={};
  function apply(s){ if(!s||typeof s!=='object')return; ctl.found=!!s.found; ctl.currentTime=Number(s.currentTime)||0; ctl.duration=Number(s.duration)||0; ctl.paused=!!s.paused; ctl.ended=!!s.ended; }
  apply(state);
  ctl.play=function(){ return hostCall('video.play',{}).then(unwrap).then(function(r){ return !!r; }); };
  ctl.pause=function(){ return hostCall('video.pause',{}).then(unwrap).then(function(r){ return !!r; }); };
  ctl.seek=function(d){ return hostCall('video.seek',{delta:Number(d)||0}).then(unwrap).then(function(r){ return !!r; }); };
  ctl.refresh=function(){ return hostCall('video.get',{}).then(function(s){ apply(s); return ctl; }); };
  ctl.on=function(ev,cb){
    if(typeof cb!=='function')return Promise.resolve(false);
    var key=String(ev||'');
    if(!videoListeners[key]) videoListeners[key]=[];
    if(videoListeners[key].indexOf(cb)<0) videoListeners[key].push(cb);
    return hostCall('video.subscribe',{}).then(function(){ return true; },function(){ return false; });
  };
  return ctl;
}
function makeCtx(env){
  var ctx={ env:env };
  ctx.http={ request:function(url,opts){
    return hostCall('http.request',{url:String(url||''),opts:opts||{}}).then(function(r){
      if(!r||typeof r!=='object') r={ok:false,status:0,body:'',error:'invalid-response'};
      r.text=function(){ return Promise.resolve(r.body===undefined||r.body===null?'':String(r.body)); };
      r.json=function(){ return new Promise(function(res,rej){ try{ res(JSON.parse(String(r.body||''))); }catch(e){ rej(mkErr('invalid-json','响应不是合法 JSON')); } }); };
      return r;
    });
  } };
  ctx.dom={
    query:function(sel){ return hostCall('dom.query',{selector:sel}).then(unwrap); },
    queryAll:function(sel){ return hostCall('dom.queryAll',{selector:sel}).then(unwrap); },
    click:function(target){ return hostCall('dom.click',{target:target}).then(unwrap); },
    text:function(target){ return hostCall('dom.text',{target:target}).then(unwrap); },
    attr:function(target,name){ return hostCall('dom.attr',{target:target,name:name}).then(unwrap); },
    wait:function(sel,timeoutMs){ return hostCall('dom.wait',{selector:sel,timeoutMs:timeoutMs}).then(unwrap); }
  };
  ctx.video=function(){ return hostCall('video.get',{}).then(function(s){ return makeVideoCtl(unwrap(s)); }); };
  ctx.navigate=function(url){ return hostCall('navigate',{url:String(url||'')}).then(unwrap); };
  ctx.episodes={ set:function(list){ return hostCall('episodes.set',{list:list}).then(unwrap); } };
  ctx.qualities={ set:function(list,currentIndex){ return hostCall('qualities.set',{list:list,currentIndex:currentIndex}).then(unwrap); } };
  ctx.storage={
    get:function(key){ return hostCall('storage.get',{key:String(key||'')}).then(unwrap); },
    set:function(key,value){ return hostCall('storage.set',{key:String(key||''),value:value===undefined?null:value}).then(unwrap); }
  };
  ctx.log=function(){ var args=[]; for(var i=0;i<arguments.length;i++){ var a=arguments[i]; if(typeof a==='string')args.push(a); else { try{args.push(JSON.stringify(a));}catch(e){args.push(String(a));} } } return hostCall('log',{message:args.join(' ')}); };
  return ctx;
}
globalThis.__tvHostDeliverEvent=function(json){
  var ev=parseJson(json,{});
  if(!ev||!ev.event)return;
  var list=videoListeners[ev.event]||[];
  var copy=list.slice();
  for(var i=0;i<copy.length;i++){ try{ copy[i](ev.state||{},ev); }catch(e){} }
};
globalThis.__tvInvokeExport=function(exportName, callId, argsJson, envJson, mode, method, group, paramsJson){
  var args=parseJson(argsJson,'[]');
  if(!Array.isArray(args))args=[];
  if(mode==='catalog') args=[parseJson(paramsJson,'{}')];
  var env=makeEnv(envJson, mode, method, group, paramsJson);
  var ctx=makeCtx(env);
  var ns=globalThis.__tvModuleExports;
  var fn=ns?ns[exportName]:undefined;
  if(typeof fn!=='function'){
    globalThis.__tvInvokeSettle(callId,false,JSON.stringify({code:'not-implemented',message:'export not found: '+exportName}));
    return;
  }
  try{
    var ret=fn.apply(undefined,[ctx].concat(args));
    Promise.resolve(ret).then(function(v){
      var payload;
      try{ payload=JSON.stringify(v===undefined?null:v); }catch(e){ payload=JSON.stringify({code:'invalid-result',message:'result not serializable'}); globalThis.__tvInvokeSettle(callId,false,payload); return; }
      globalThis.__tvInvokeSettle(callId,true,payload);
    },function(e){ globalThis.__tvInvokeSettle(callId,false,JSON.stringify(errPayload(e))); });
  }catch(e){
    globalThis.__tvInvokeSettle(callId,false,JSON.stringify(errPayload(e)));
  }
};
globalThis.setTimeout=function(fn,delay){ if(typeof fn!=='function')return 0; return globalThis.__tvTimerSet(Math.max(0,Number(delay)||0),false,fn); };
globalThis.clearTimeout=function(id){ try{ globalThis.__tvTimerClear(id); }catch(e){} };
globalThis.setInterval=function(fn,delay){ if(typeof fn!=='function')return 0; return globalThis.__tvTimerSet(Math.max(10,Number(delay)||10),true,fn); };
globalThis.clearInterval=function(id){ try{ globalThis.__tvTimerClear(id); }catch(e){} };
globalThis.queueMicrotask=globalThis.queueMicrotask||function(fn){ Promise.resolve().then(fn); };
globalThis.console={
  log:function(){ var a=[];for(var i=0;i<arguments.length;i++){var v=arguments[i];try{a.push(typeof v==='string'?v:JSON.stringify(v));}catch(e){a.push(String(v));}} try{globalThis.__tvHostCall('log',JSON.stringify({message:a.join(' ')}));}catch(e){} },
  warn:function(){ globalThis.console.log.apply(globalThis.console,arguments); },
  error:function(){ globalThis.console.log.apply(globalThis.console,arguments); }
};
})();
""";
}
