import{c as F}from"./index-OeJo3frR.js";/**
 * @license lucide-vue-next v0.577.0 - ISC
 *
 * This source code is licensed under the ISC license.
 * See the LICENSE file in the root directory of this source tree.
 */const $=F("arrow-left",[["path",{d:"m12 19-7-7 7-7",key:"1l729n"}],["path",{d:"M19 12H5",key:"x3x0zl"}]]);/**
 * @license lucide-vue-next v0.577.0 - ISC
 *
 * This source code is licensed under the ISC license.
 * See the LICENSE file in the root directory of this source tree.
 */const k=F("info",[["circle",{cx:"12",cy:"12",r:"10",key:"1mglay"}],["path",{d:"M12 16v-4",key:"1dtifu"}],["path",{d:"M12 8h.01",key:"e9boi3"}]]),h=/\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]/g,T=/<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>/g,M=/^\s*\[offset\s*:\s*([+-]?\d+)\s*]\s*$/i;function g(e,c,s){const n=parseInt(e,10),t=parseInt(c,10),o=s?parseInt(s.padEnd(3,"0").slice(0,3),10):0;return n*6e4+t*1e3+o}function w(e){const c=Math.max(0,Math.round(Number(e)||0)),s=Math.floor(c/6e4),n=c%6e4,t=Math.floor(n/1e3),o=n%1e3;return`${String(s).padStart(2,"0")}:${String(t).padStart(2,"0")}.${String(o).padStart(3,"0")}`}function S(e){if(!e)return 0;let c=0;for(const s of String(e).replace(/^\uFEFF/,"").split(/\r?\n/)){const n=M.exec(s);n&&(c=parseInt(n[1],10))}return c}function O(e,c){if(!e)return"";const s=String(e).replace(/^\uFEFF/,"").replace(/\r\n/g,`
`).replace(/\r/g,`
`),n=S(s),t=Math.round(Number(c)||0)-n;if(t===0&&n===0)return s;const o=[];for(const a of s.split(`
`)){if(M.test(a))continue;const f=a.replace(/\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]/g,(d,p,i,u)=>`[${w(g(p,i,u)+t)}]`).replace(/<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>/g,(d,p,i,u)=>`<${w(g(p,i,u)+t)}>`);o.push(f)}return o.join(`
`)}function _(e){if(!e)return[];const c=S(e),s=t=>Math.max(0,t-c),n=[];for(const t of String(e).replace(/^\uFEFF/,"").split(/\r?\n/)){if(M.test(t))continue;const o=[];let a;for(h.lastIndex=0;(a=h.exec(t))!==null;)o.push(s(g(a[1],a[2],a[3])));if(!o.length)continue;const f=t.replace(h,"").trim();if(!f)continue;const d=[...f.matchAll(/<(?:(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?)>/g)],p=r=>s(g(r[1],r[2],r[3])),i=d.map((r,l)=>{const E=p(r),I=r.index+r[0].length,L=l+1<d.length?d[l+1].index:f.length;return{time:E,text:f.slice(I,L)}}),m=i.length>0&&i[i.length-1].text===""?i[i.length-1].time:void 0,x=i.filter(r=>r.text),y=f.replace(T,"");for(const r of o){const l={time:r,text:y};x.length&&(l.words=x),m!==void 0&&m>r&&(l.endMs=m),n.push(l)}}return n.sort((t,o)=>t.time-o.time),n}export{$ as A,k as I,w as f,_ as p,O as s};
