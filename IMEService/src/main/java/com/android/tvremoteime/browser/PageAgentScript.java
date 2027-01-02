package com.android.tvremoteime.browser;

/** 注入 BrowserActivity WebView 主世界的可信 Page Agent（不含任何插件代码）。 */
public final class PageAgentScript {
    private PageAgentScript() { }

    public static final String JS = """
(function(){
'use strict';
if(window.__tvPageAgentVersion===2){try{if(window.__tvNativePage&&window.__tvNativePage.event)window.__tvNativePage.event(JSON.stringify({event:'pageReady'}));}catch(e){}return;}
window.__tvPageAgentVersion=2;
var CFG=window.__tvPageConfig||{};
var MANUAL_PAUSE=false,lastEndedAt=0;
var handles={},handleSeq=0,waitActive=0,videoOverride=null,lastErr='',lastErrAt=0,lastVp=-1;
var SEL_BAD={34:1,39:1,92:1,60:1,62:1,13:1,10:1};
function visible(el){try{var r=el.getBoundingClientRect();var s=getComputedStyle(el);return r.width>0&&r.height>0&&s.display!=='none'&&s.visibility!=='hidden';}catch(e){return false;}}
function collectVideos(root,out){try{var vs=root.querySelectorAll('video');for(var i=0;i<vs.length;i++)out.push(vs[i]);}catch(e){}try{var els=root.querySelectorAll('*');for(var j=0;j<els.length;j++){var sr=els[j].shadowRoot;if(sr)collectVideos(sr,out);}}catch(e2){}}
function findVideo(){
  try{
    if(videoOverride){
      var ov=null;
      if(typeof videoOverride==='string'){if(validSelector(videoOverride))ov=document.querySelector(videoOverride);}
      else {var tr=targetOf(videoOverride);if(tr&&tr.el)ov=tr.el;}
      if(ov){try{if(ov.tagName!=='VIDEO'&&ov.querySelector)ov=ov.querySelector('video');}catch(e){}}
      if(ov&&visible(ov))return ov;
    }
  }catch(e){}
  var vs=[];collectVideos(document,vs);var best=null,area=0;
  for(var i=0;i<vs.length;i++){if(!visible(vs[i]))continue;try{var r=vs[i].getBoundingClientRect();var a=r.width*r.height;if(a>area){area=a;best=vs[i];}}catch(e){}}
  if(!best){for(var j=0;j<vs.length;j++){try{var r2=vs[j].getBoundingClientRect();var a2=r2.width*r2.height;if(a2>area){area=a2;best=vs[j];}}catch(e){}}}
  return best;
}
function validSelector(s){if(typeof s!=='string'||!s||s.length>256)return false;for(var i=0;i<s.length;i++){if(SEL_BAD[s.charCodeAt(i)])return false;}return true;}
function isHandle(v){return !!v&&typeof v==='object'&&typeof v.__handle==='string';}
function storeHandle(el,sel,idx){var id='h'+(++handleSeq);handles[id]={el:el,selector:sel,index:idx||0};return {__handle:id};}
function resolveHandle(h){var r=handles[h.__handle];if(!r)return {err:'invalid-handle'};var el=r.el;var ok=false;try{ok=!!el&&(el.isConnected!==undefined?el.isConnected:document.contains(el));}catch(e){}if(!ok){try{var els=document.querySelectorAll(r.selector);var cand=(r.index||0)<els.length?els[r.index||0]:null;if(cand){r.el=cand;return {el:cand};}}catch(e){}return {err:'stale-handle'};}return {el:el};}
function targetOf(a){if(isHandle(a))return resolveHandle(a);if(!validSelector(a))return {err:'invalid-selector'};var el=null;try{el=document.querySelector(a);}catch(e){return {err:'invalid-selector'};}if(!el)return {err:'not-found'};return {el:el};}
function videoState(v){if(!v)return {found:false,currentTime:0,duration:0,paused:true,ended:false};return {found:true,currentTime:isFinite(v.currentTime)?v.currentTime:0,duration:isFinite(v.duration)?v.duration:0,paused:!!v.paused,ended:!!v.ended};}
function nativeEvent(obj){try{if(window.__tvNativePage&&window.__tvNativePage.event)window.__tvNativePage.event(JSON.stringify(obj));}catch(e){}}
function reportVideo(name,v){nativeEvent({event:'videoEvent',name:name,state:videoState(v)});}
function attach(v){if(!v||v.__tvEvHooked)return;v.__tvEvHooked=true;var names=['play','pause','ended'];for(var i=0;i<names.length;i++){(function(n){try{v.addEventListener(n,function(){if(n==='pause'&&!v.ended&&!MANUAL_PAUSE){setTimeout(function(){try{if(v.paused&&!v.ended&&!MANUAL_PAUSE)v.play();}catch(e){}},300);}reportVideo(n,v);},false);}catch(e){}})(names[i]);}}
function defaultPlay(){var v=findVideo();if(!v)return false;try{MANUAL_PAUSE=false;var p=v.play();if(p&&p.catch)p.catch(function(){});return true;}catch(e){return false;}}
function defaultPause(){var v=findVideo();if(!v)return false;try{MANUAL_PAUSE=true;v.pause();return true;}catch(e){return false;}}
function defaultToggle(){var v=findVideo();if(!v)return false;try{return v.paused?defaultPlay():defaultPause();}catch(e){return false;}}
var BG_RESUME=false;
function onBackground(){try{var v=findVideo();if(v&&!v.paused&&!v.ended){BG_RESUME=true;MANUAL_PAUSE=true;v.pause();return true;}}catch(e){}return false;}
function onForeground(){try{if(BG_RESUME){BG_RESUME=false;MANUAL_PAUSE=false;var v=findVideo();if(v&&v.paused&&!v.ended){var p=v.play();if(p&&p.catch)p.catch(function(){});}return true;}}catch(e){}return false;}
function defaultSeek(d){var v=findVideo();if(!v)return false;try{var n=Number(d);if(!isFinite(n))return false;var t=(isFinite(v.currentTime)?v.currentTime:0)+n;if(t<0)t=0;if(isFinite(v.duration)&&v.duration>0&&t>v.duration)t=v.duration;v.currentTime=t;return true;}catch(e){return false;}}
function clickPlayBtn(){try{var sel='.bpx-player-ctrl-play,.txp_btn_play,.kui-play-icon-0,.vjs-big-play-button,.vjs-play-control,.txp-btn-play,.prism-play-btn,[aria-label=播放],[aria-label=暂停],[title=播放],[title=暂停]';var els=document.querySelectorAll(sel);for(var i=0;i<els.length;i++){var el=els[i];if(!visible(el))continue;var h=((el.className||'')+' '+(el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||''));if(/fullscreen|全屏|next|下一|prev|上一/i.test(h))continue;el.click();return true;}}catch(e){}return false;}
function clickNextByText(){try{var sel='button,a,[role=button],div,span,li';var re1=/下一集|下集|next\\s*episode/i;var re2=/下一期|下一回|下一集|下集/i;var re3=/^\\s*next\\s*$/i;var bad=/下一页|next\\s*page/i;var els=document.querySelectorAll(sel);for(var i=0;i<els.length;i++){var el=els[i];var t=(el.innerText||el.textContent||'').trim();if(!t||t.length>20)continue;if(bad.test(t))continue;if(re1.test(t)||re2.test(t)||re3.test(t)){if(visible(el)&&!el.disabled){el.click();return true;}}}}catch(e){}return false;}
function clickPrevByText(){try{var sel='button,a,[role=button]';var re=/^(上一集|上集|前一集|上一话|上一期|上一回|previous)\\s*$/i;var els=document.querySelectorAll(sel);for(var j=els.length-1;j>=0;j--){var el=els[j];var t=((el.innerText||el.textContent||'')+'').trim();if(!t||t.length>20)continue;if(re.test(t)&&visible(el)&&!el.disabled){el.click();return true;}}}catch(e){}return false;}
function defaultNext(){if(CFG.autoNextSelector){try{var e=document.querySelector(CFG.autoNextSelector);if(e&&visible(e)){e.click();return true;}}catch(x){}}return clickNextByText();}
function defaultPrev(){return clickPrevByText();}
function defaultFullscreen(){try{if(window.__tvFullscreen){if(window.__tvFullscreen.request)window.__tvFullscreen.request();else window.__tvFullscreen.try();return true;}}catch(e){}return false;}
var lastPopupKey='',lastPopupAt=0;
function popupRect(el){try{return el.getBoundingClientRect();}catch(e){return {width:0,height:0,left:0,top:0};}}
function findCloseButton(root){
  try{
    var els=root.querySelectorAll('button,a,[role=button],[class*=close],[id*=close],[aria-label*=关闭],[title*=关闭],span,div');
    for(var i=0;i<els.length;i++){
      var el=els[i]; if(!visible(el))continue;
      var r=el.getBoundingClientRect(); if(r.width>120&&r.height>80)continue;
      var t=((el.innerText||el.textContent||'')+'').trim(); if(t.length>12)continue;
      if(/登录|注册|确定|支付|购买|立即|开通/.test(t))continue;
      var h=((el.getAttribute('aria-label')||'')+' '+(el.getAttribute('title')||'')+' '+(el.className||'')+' '+(el.id||''));
      var closeText=/^(×|✕|x|X|关闭|取消|稍后再说|跳过|我知道了|知道了|以后再说)$/.test(t);
      if(closeText||/关闭|close/i.test(h))return el;
    }
  }catch(e){}
  return null;
}
function findPopup(){
  try{
    var vw=window.innerWidth||document.documentElement.clientWidth||1920;
    var vh=window.innerHeight||document.documentElement.clientHeight||1080;
    var sels=['[role=dialog]','[aria-modal=true]','.modal','.dialog','.popup','.overlay','.mask','.bili-mini-login','.bili-mini-mask','[class*=modal]','[class*=dialog]','[class*=popup]','[class*=login]','[class*=mask]'];
    var seen=[]; var best=null,bestScore=0;
    for(var i=0;i<sels.length;i++){
      var els=document.querySelectorAll(sels[i]);
      for(var j=0;j<els.length;j++){
        var el=els[j]; if(seen.indexOf(el)>=0)continue; seen.push(el);
        if(!visible(el))continue; if(el===document.body||el===document.documentElement)continue;
        try{if(el.querySelector&&el.querySelector('video'))continue;}catch(e){}
        var r=popupRect(el); var area=r.width*r.height; if(r.width<180||r.height<90)continue;
        var ratio=area/(vw*vh); if(ratio<0.05)continue;
        var cs=getComputedStyle(el); var pos=cs.position||''; var z=parseInt(cs.zIndex,10)||0;
        var hint=((el.className||'')+' '+(el.id||'')+' '+(el.getAttribute('role')||'')+' '+(el.getAttribute('aria-modal')||''));
        if(!/modal|dialog|popup|mask|overlay|login|登录/i.test(hint)&&pos!=='fixed'&&pos!=='absolute'&&z<100)continue;
        var score=ratio+(/modal|dialog|popup|login|登录/i.test(hint)?0.4:0)+(pos==='fixed'?0.2:0);
        if(score>bestScore){bestScore=score;best=el;}
      }
    }
    if(!best)return null;
    var close=findCloseButton(best);
    var txt=((best.innerText||best.textContent||'')+'').replace(/\s+/g,' ').trim().slice(0,120);
    var key=(best.id||'')+'|'+(best.className||'')+'|'+txt.slice(0,48);
    return {el:best,close:close,info:{found:true,key:key,text:txt,closeFound:!!close,type:/登录|login/i.test(txt)?'login':(/会员|vip|开通/i.test(txt)?'vip':'popup')}};
  }catch(e){return null;}
}
function detectPopup(){var p=findPopup();return p?p.info:{found:false};}
function reportPopup(){
  try{
    var p=findPopup(); if(!p)return;
    var now=Date.now(); if(p.info.key===lastPopupKey&&now-lastPopupAt<4000)return;
    lastPopupKey=p.info.key;lastPopupAt=now;
    nativeEvent({event:'popup',popup:p.info});
  }catch(e){}
}
function genericClosePopup(){try{var p=findPopup();if(!p||!p.close)return false;p.close.click();return true;}catch(e){return false;}}
function closePopupSelectors(selectors){
  try{
    if(!Array.isArray(selectors))return false;
    for(var i=0;i<selectors.length;i++){
      var sel=String(selectors[i]||''); if(!validSelector(sel))continue;
      var el=document.querySelector(sel); if(el&&visible(el)){el.click();return true;}
    }
  }catch(e){}
  return false;
}
function defaultOk(){try{if(clickPlayBtn()){setTimeout(function(){try{var v=findVideo();if(v)MANUAL_PAUSE=v.paused;}catch(e){}},400);return true;}}catch(e){}return defaultToggle();}
function playAll(){try{var vs=document.querySelectorAll('video');for(var i=0;i<vs.length;i++){(function(v){if(v.__tvHooked)return;v.__tvHooked=true;try{var p=v.play();if(p&&p.catch)p.catch(function(){});}catch(e){}try{v.addEventListener('canplay',function(){try{if(!MANUAL_PAUSE)v.play();}catch(e){}});}catch(e){}try{v.addEventListener('ended',function(){if(!CFG.autoNext)return;var now=Date.now();if(now-lastEndedAt<5000)return;lastEndedAt=now;nativeEvent({event:'ended'});},false);}catch(e){}attach(v);})(vs[i]);}}catch(e){}}
function handleDom(op,args){
  if(op==='query'||op==='queryAll'){var sel=args.selector;if(!validSelector(sel))return {err:'invalid-selector'};try{if(op==='query'){var el=document.querySelector(sel);return {val:el?storeHandle(el,sel,0):null};}var els=document.querySelectorAll(sel);var out=[];for(var i=0;i<els.length;i++)out.push(storeHandle(els[i],sel,i));return {val:out};}catch(e){return {err:'invalid-selector'};}}
  if(op==='click'){var t=targetOf(args.target);if(t.err)return t;try{t.el.click();return {val:true};}catch(e){return {err:'click-failed'};}}
  if(op==='text'){var t2=targetOf(args.target);if(t2.err)return t2;var txt='';try{txt=String(t2.el.textContent==null?'':t2.el.textContent);}catch(e){}return {val:txt};}
  if(op==='attr'){var name=String(args.name||'');if(!name||name.length>64)return {err:'invalid-attr'};var t3=targetOf(args.target);if(t3.err)return t3;var val=null;try{val=t3.el.getAttribute(name);}catch(e){}return {val:val===null?null:String(val)};}
  if(op==='wait'){var selw=String(args.selector||'');if(!validSelector(selw))return {err:'invalid-selector'};var tmo=Number(args.timeoutMs)||10000;if(tmo>30000)tmo=30000;if(waitActive>=4)return {err:'too-many-waits'};waitActive++;return new Promise(function(resolve){var started=Date.now();var timer=setInterval(function(){var el=null;try{el=document.querySelector(selw);}catch(e){}if(el){clearInterval(timer);waitActive=Math.max(0,waitActive-1);resolve({val:storeHandle(el,selw,0)});return;}if(Date.now()-started>=tmo){clearInterval(timer);waitActive=Math.max(0,waitActive-1);resolve({val:null});}},250);});}
  return {err:'unknown-op'};
}
function iqiyiReactProps(el){try{var ks=Object.keys(el);for(var i=0;i<ks.length;i++){if(ks[i].indexOf('__reactProps')===0)return el[ks[i]];}}catch(e){}return null;}
function iqiyiCompatScreen(){try{return document.querySelector('[data-xplayer-control-key=bitstream]')!==null;}catch(e){return false;}}
function iqiyiQualityItems(){
  try{
    var its=document.querySelectorAll('[class*=bitstreamItem_bsItem]');
    var out=[];
    for(var i=0;i<its.length;i++){
      var it=its[i];
      var r=it.getBoundingClientRect();
      var t=(it.textContent||'').replace(/\s+/g,' ').trim().slice(0,32);
      if(!t)continue;
      var name=t.replace(/VIP$/,'').replace(/SDR$/,'').trim().slice(0,24)||t.slice(0,24);
      out.push({el:it,name:name,text:t,top:r.top,bottom:r.bottom});
    }
    return out;
  }catch(e){return [];}
}
function iqiyiPanelOpen(){
  var items=iqiyiQualityItems();
  for(var i=0;i<items.length;i++){if(items[i].bottom>0&&items[i].top<window.innerHeight)return true;}
  return false;
}
function iqiyiClick(el){
  try{
    var pp=iqiyiReactProps(el);
    if(pp){
      var ev={currentTarget:el,target:el,nativeEvent:{clientX:0,clientY:0,preventDefault:function(){},stopPropagation:function(){}},preventDefault:function(){},stopPropagation:function(){}};
      // 爱奇艺按钮需要先 hover（onMouseEnter）激活浮层状态，直接 onClick 不生效
      if(typeof pp.onMouseEnter==='function'){try{pp.onMouseEnter(ev);}catch(e){}}
      if(typeof pp.onClick==='function'){pp.onClick(ev);return true;}
    }
  }catch(e){}
  try{el.click();return true;}catch(e){}
  return false;
}
function iqiyiControl(){
  return document.querySelector('[data-xplayer-control-key=bitstream] .playerButtons_resBtn__hlPR-')
    || document.querySelector('[data-xplayer-control-key=bitstream] [data-ai-entity]');
}
function playerQualityList(){
  try{
    var pl=window.player;
    if(!pl||typeof pl.changeQuality!=='function')return null;
    var raw=window.__PLAYER_PLAYURL_RAW__;
    var res=raw&&raw.result?raw.result:raw;
    var fmts=res&&res.support_formats;
    if(!fmts||!fmts.length)return null;
    var cur=0;
    try{cur=Number(pl.store&&pl.store.state&&pl.store.state.video&&pl.store.state.video.quality)||0;}catch(e){}
    var out=[],curIdx=-1;
    for(var i=0;i<fmts.length;i++){
      var f=fmts[i]||{};
      var qn=Number(f.quality)||0;
      var name=String(f.display_desc||f.new_description||f.description||('Q'+qn)).replace(/\s+/g,' ').trim().slice(0,64);
      if(!qn||!name)continue;
      out.push({name:name,qn:qn});
      if(qn===cur)curIdx=out.length-1;
    }
    if(!out.length)return null;
    if(curIdx<0)curIdx=0;
    return {items:out,currentIndex:curIdx};
  }catch(e){return null;}
}
function iqiyiOptionName(text){
  var t=String(text||'').replace(/\s+/g,' ').trim();
  t=t.replace(/\s*(VIP|SDR|HDR|杜比)$/,'').replace(/\s*(VIP|SDR|HDR|杜比)/g,'').trim();
  return t.slice(0,24)||t;
}
function iqiyiBuildResult(){
  try{
    var ctl=iqiyiControl();
    var items=iqiyiQualityItems();
    var curName=ctl?(ctl.textContent||'').trim():'';
    if(!items.length)return null;
    var out=[];
    for(var i=0;i<items.length;i++){
      var t=items[i].text||'';
      var nm=iqiyiOptionName(t);
      if(!nm)continue;
      var val=0;
      var m=t.match(/([0-9]{3,4})P/);
      if(m)val=parseInt(m[1],10)||0;
      out.push({name:nm,qn:val,text:t});
    }
    if(!out.length)return null;
    var cur=0,nc=(curName||'').replace(/\s+/g,''),found=false;
    for(var a=0;a<out.length;a++){if(out[a].name.replace(/\s+/g,'')===nc){cur=a;found=true;break;}}
    if(!found&&nc){
      for(var b=0;b<out.length;b++){var tt=(out[b].text||'').replace(/\s+/g,'');if(tt.indexOf(nc)>=0){cur=b;break;}}
    }
    var finalOut=out.map(function(o){return {name:o.name,qn:o.qn};});
    return {items:finalOut,currentIndex:cur};
  }catch(e){return null;}
}
function iqiyiEnsurePanel(cb,attempt){
  attempt=attempt||0;
  try{
    var r=iqiyiBuildResult();
    if(r){cb(r);return;}
    var ctl=iqiyiControl();
    if(!ctl){cb(null);return;}
    if(attempt===0||attempt===2||attempt===4){iqiyiClick(ctl);}
    if(attempt>=6){cb(null);return;}
    setTimeout(function(){iqiyiEnsurePanel(cb,attempt+1);},250);
  }catch(e){cb(null);}
}
function iqiyiSetQualityAsync(qn,cb){
  try{
    var items=iqiyiQualityItems();
    if(!items.length){
      var ctl=iqiyiControl();
      if(!ctl){cb({err:'no-iqiyi-control'});return;}
      iqiyiClick(ctl);
      setTimeout(function(){
        var its=iqiyiQualityItems();
        doIqiyiPick(its,qn,cb);
      },600);
      return;
    }
    doIqiyiPick(items,qn,cb);
  }catch(e){cb({err:'quality-failed'});}
}
function doIqiyiPick(items,qn,cb){
  try{
    var idx=-1;
    if(typeof qn==='string'&&isNaN(Number(qn))){
      for(var j=0;j<items.length;j++){if(iqiyiOptionName(items[j].text)===qn||items[j].text===qn){idx=j;break;}}
    }else{
      var n=Number(qn)||0;
      if(n>=100){
        for(var k=0;k<items.length;k++){if((items[k].text||'').indexOf(n+'P')>=0){idx=k;break;}}
      }
      if(idx<0&&n>=0&&n<items.length)idx=n;
    }
    if(idx<0||idx>=items.length){cb({err:'invalid-qn'});return;}
    iqiyiClick(items[idx].el);
    cb({val:true});
  }catch(e){cb({err:'quality-failed'});}
}
function handlePlayerAsync(op,args,callId){
  if(op==='qualities'){
    var r=playerQualityList();
    if(r){finish(callId,{val:r});return true;}
    if(iqiyiCompatScreen()){
      iqiyiEnsurePanel(function(res){
        if(res)finish(callId,{val:res});
        else finish(callId,{err:'no-player-quality'});
      });
      return true;
    }
    return false;
  }
  if(op==='setQuality'){
    var pl=window.player;
    if(pl&&typeof pl.changeQuality==='function')return false;
    if(iqiyiCompatScreen()){
      iqiyiSetQualityAsync(args.qn,function(res){finish(callId,res);});
      return true;
    }
    return false;
  }
  return false;
}
function handlePlayer(op,args){
  if(op==='qualities'){
    var r=playerQualityList();
    return r?{val:r}:{err:'no-player-quality'};
  }
  if(op==='setQuality'){
    try{
      var pl=window.player;
      if(!pl||typeof pl.changeQuality!=='function')return {err:'no-player-quality'};
      var qn=Number(args.qn)||0;
      if(!qn)return {err:'invalid-qn'};
      var p=pl.changeQuality(qn);
      if(p&&p.catch)p.catch(function(){});
      return {val:true};
    }catch(e){return {err:'quality-failed'};}
  }
  if(op==='qualityState'){
    try{
      var pl2=window.player;
      var cur2=pl2&&pl2.store&&pl2.store.state&&pl2.store.state.video?Number(pl2.store.state.video.quality)||0:0;
      return {val:{currentQn:cur2}};
    }catch(e){return {val:{currentQn:0}};}
  }
  return {err:'unknown-op'};
}
function handleVideo(op,args){
  if(op==='get'){var v=findVideo();attach(v);return {val:videoState(v)};}
  if(op==='play')return {val:defaultPlay()};
  if(op==='pause')return {val:defaultPause()};
  if(op==='seek')return {val:defaultSeek(args.delta)};
  if(op==='subscribe'){attach(findVideo());return {val:true};}
  if(op==='fullscreen')return {val:defaultFullscreen()};
  return {err:'unknown-op'};
}
function finish(callId,r){
  try{
    if(r&&r.err){window.__tvNativePage.result(callId,false,JSON.stringify({code:r.err,message:r.err}));return;}
    var val=r&&Object.prototype.hasOwnProperty.call(r,'val')?r.val:r;
    window.__tvNativePage.result(callId,true,JSON.stringify(val===undefined?null:val));
  }catch(e){try{window.__tvNativePage.result(callId,false,JSON.stringify({code:'page-error',message:String(e)}));}catch(x){}}
}
function nativeTap(x,y){
  try{if(!window.__tvNativePage||!window.__tvNativePage.tapAt)return false;
    return !!window.__tvNativePage.tapAt(Math.round(x),Math.round(y));
  }catch(e){return false;}
}
function handleInputTarget(args){
  var tries=[];
  if(args&&typeof args.selector==='string'&&args.selector)tries.push(args.selector);
  tries.push('.x-video-play-ico');
  tries.push('video');
  for(var i=0;i<tries.length;i++){
    var el=null;
    try{el=document.querySelector(tries[i]);}catch(e){}
    if(!el)continue;
    var r=el.getBoundingClientRect();
    var cx=r.left+r.width/2,cy=r.top+r.height/2;
    if(r.width>0&&r.height>0&&cx>=0&&cy>=0&&cx<=window.innerWidth&&cy<=window.innerHeight)return {x:cx,y:cy};
  }
  var v=findVideo();
  if(v){var vr=v.getBoundingClientRect();if(vr.width>0&&vr.height>0)return {x:vr.left+vr.width/2,y:vr.top+vr.height/2};}
  return {x:NaN,y:NaN};
}
window.__tvPageAgent={
  setVideo:function(v){try{videoOverride=(v===undefined?null:v);}catch(e){videoOverride=null;}},
  getVideoState:function(){try{return JSON.stringify(videoState(findVideo()));}catch(e){return '';}},
  currentVideo:function(){try{return findVideo()||null;}catch(e){return null;}},
  openEpisode:function(ep){try{return !!(window.__tvNativePage&&window.__tvNativePage.openEpisode&&window.__tvNativePage.openEpisode(ep||{}));}catch(e){return false;}},
  openQuality:function(q){try{return !!(window.__tvNativePage&&window.__tvNativePage.openQuality&&window.__tvNativePage.openQuality(q||{}));}catch(e){return false;}},
  onBackground:function(){try{return onBackground();}catch(e){return false;}},
  onForeground:function(){try{return onForeground();}catch(e){return false;}},
  call:function(callId,op,argsJson){
    var args={};try{args=JSON.parse(argsJson||'{}')||{};}catch(e){}
    op=String(op||'');
    try{
      if(op==='dom.query'||op==='dom.queryAll'||op==='dom.click'||op==='dom.text'||op==='dom.attr'||op==='dom.wait'){var r=handleDom(op.substring(4),args);if(r&&r.then)r.then(function(x){finish(callId,x);});else finish(callId,r);return;}
      if(op==='video.get'||op==='video.play'||op==='video.pause'||op==='video.seek'||op==='video.subscribe'||op==='video.fullscreen'){finish(callId,handleVideo(op.substring(6),args));return;}
      if(op==='player.qualities'||op==='player.setQuality'||op==='player.qualityState'){var psub=op.substring(7);if(!handlePlayerAsync(psub,args,callId)){finish(callId,handlePlayer(psub,args));}return;}
      if(op==='debug.eval'){
        try{
          var src=String(args.js||'');
          if(src.length>4000){finish(callId,{err:'too-long'});return;}
          var fn=window.Function('window','document','location',src);
          var out=fn(window,document,location);
          var json='';try{json=JSON.stringify(out);}catch(e){json=String(out);}
          if(json===undefined)json='null';
          finish(callId,{val:{result:json==null?'null':json,type:typeof out}});
        }catch(e){finish(callId,{err:'eval-error',message:String(e&&e.message||e)});}
        return;
      }
      if(op==='input.tap'){
        try{
          var tx=Number(args.x),ty=Number(args.y);
          if(!isFinite(tx)||!isFinite(ty)){
            var t=handleInputTarget(args);
            tx=t.x;ty=t.y;
          }
          if(!isFinite(tx)||!isFinite(ty)){finish(callId,{err:'no-tap-target'});return;}
          finish(callId,{val:nativeTap(tx,ty)});
        }catch(e){finish(callId,{err:'tap-failed'});}
        return;
      }
      if(op==='popup.detect'){finish(callId,{val:detectPopup()});return;}
      if(op==='popup.genericClose'){finish(callId,{val:genericClosePopup()});return;}
      if(op==='popup.closeSelectors'){finish(callId,{val:closePopupSelectors(args.selectors)});return;}
      if(op==='default.ok'){finish(callId,{val:defaultOk()});return;}
      if(op==='default.play'){finish(callId,{val:defaultPlay()});return;}
      if(op==='default.pause'){finish(callId,{val:defaultPause()});return;}
      if(op==='default.togglePlay'){finish(callId,{val:defaultToggle()});return;}
      if(op==='default.seek'){finish(callId,{val:defaultSeek(args.delta)});return;}
      if(op==='default.next'){finish(callId,{val:defaultNext()});return;}
      if(op==='default.prev'){finish(callId,{val:defaultPrev()});return;}
      if(op==='default.fullscreen'){finish(callId,{val:defaultFullscreen()});return;}
      finish(callId,{err:'unknown-op'});
    }catch(e){finish(callId,{err:'page-error'});}
  }
};
(function(){
  function reportRoute(){
    try{var u=location.href;if(u===window.__tvLastRoute)return;var prev=window.__tvLastRoute||'';window.__tvLastRoute=u;nativeEvent({event:'routeChange',url:u,prevUrl:prev});}catch(e){}
  }
  window.__tvLastRoute=location.href;
  try{var _ps=history.pushState;history.pushState=function(){var r=_ps.apply(history,arguments);setTimeout(reportRoute,0);return r;};}catch(e){}
  try{var _rs=history.replaceState;history.replaceState=function(){var r=_rs.apply(history,arguments);setTimeout(reportRoute,0);return r;};}catch(e){}
  window.addEventListener('popstate',function(){setTimeout(reportRoute,0);});
  window.addEventListener('hashchange',function(){setTimeout(reportRoute,0);});
})();
function reportVideoPresence(){try{var v=findVideo();var st=v?1:0;if(st!==lastVp){lastVp=st;nativeEvent({event:'videoPresence',found:st===1});}}catch(e){}}
function reportPageError(kind,msg,src,line){
  try{
    var m=String(msg==null?'':msg).slice(0,200);
    var now=Date.now();
    if(m&&m===lastErr&&now-lastErrAt<5000)return;
    lastErr=m;lastErrAt=now;
    nativeEvent({event:'pageError',kind:kind,message:m,source:String(src==null?'':src).slice(0,120),line:line||0});
  }catch(e){}
}
window.addEventListener('error',function(ev){reportPageError('error',ev&&ev.message,ev&&ev.filename,ev&&ev.lineno);},true);
window.addEventListener('unhandledrejection',function(ev){var r=ev&&ev.reason;reportPageError('unhandledrejection',r&&r.message?r.message:String(r),'',0);});
function autoFullscreen(){try{if(!window.__tvFullscreen)return;var v=findVideo();if(!v)return;if(!(v.readyState>=2)||v.paused)return;if(window.__tvFullscreen.isFull&&window.__tvFullscreen.isFull())return;if(window.__tvFullscreen.autoRequest)window.__tvFullscreen.autoRequest();}catch(e){}}
setInterval(function(){playAll();reportPopup();reportVideoPresence();autoFullscreen();},1500);
playAll();
setTimeout(reportPopup,1200);
nativeEvent({event:'pageReady'});
})();
""";
}
