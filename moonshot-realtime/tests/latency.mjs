import fs from 'node:fs';
import path from 'node:path';
const dir = process.argv[2] || '.tools/latency';
const output = process.argv[3] || 'evidence/latency';
fs.mkdirSync(output,{recursive:true});
const numbers=x=>x.filter(Number.isFinite).sort((a,b)=>a-b);
function median(x){let a=numbers(x),n=a.length;return n?(a[Math.floor(n/2)]+a[Math.floor((n-1)/2)])/2:null;}
function delta(a,b){return Number.isFinite(a)&&Number.isFinite(b)?a-b:null;}
function csv(name,rows){
 if(!rows.length)return;
 const keys=[...new Set(rows.flatMap(Object.keys))];
 fs.writeFileSync(path.join(output,name+'.csv'),[keys.join(','),...rows.map(r=>keys.map(k=>JSON.stringify(r[k]??'')).join(','))].join('\n')+'\n');
}
const all=[],summary=[],records=[];
for(const file of fs.readdirSync(dir).filter(f=>f.endsWith('.txt')).sort()){
 const name=file.slice(0,-4);
 const data=fs.readFileSync(path.join(dir,file),'utf8').split(/\r?\n/);
 if(!data.includes('INSTRUMENTATION_CODE: 0')){console.log(name,'pending or incomplete');continue;}
 let boot,used;
 const rows=[];
 for (const line of data){
  const match=line.match(/^INSTRUMENTATION_STATUS: (\w+)=(.*)$/);
  if(!match)continue;
  const [,key,value]=match;
  if(key==='bootMs')boot=Number(value);
  if(key==='primary')used=Number(value);
  if(!['row','control','audio','delegated'].includes(key))continue;
  const r=JSON.parse(value);
  records.push({name,key,boot,used,...r});
  if(key!=='row')continue;
  const tr=r.trace.map(l=>[Number(l.split(' ')[0]),l.slice(l.indexOf(' ')+1)]);
  const at=key=>tr.find(e=>e[1]===key)?.[0];
  const writes=tr.filter(e=>e[1].startsWith('writeMs=')).map(e=>Number(e[1].split('=')[1]));
  const actual=tr.filter(e=>e[1].startsWith('ws warm=false'));
  const warm=at('startup_prewarm close');
  const reqs=tr.filter(e=>e[1]==='responses_websocket.stream_request new');
  const first=reqs[at('startup_prewarm new')!=null?1:0]?.[0];
  const last=r.search.at(-1)?.end;
  const row={name,trial:rows.length+1,q:r.q,used,boot,thread:r.threadMs,delay:r.delay,ack:r.ack,
    wsConnect:delta(at('responses_websocket.connect close'),at('responses_websocket.connect new')),
    prewarm:delta(warm,at('startup_prewarm new')),warmAfterSend:delta(warm,r.sent),
    request:delta(first,r.sent),writes:writes.join('|'),reused:actual.filter(e=>e[1].endsWith('=true')).length,requests:actual.length,
    firstSearch:r.search[0]?.start,searches:r.search.length,individual:r.search.map(s=>s.end-s.start).join('|'),
    searchMs:r.search.reduce((t,s)=>t+s.end-s.start,0),firstDelta:r.firstDelta,
    afterLast:delta(r.postSearchDelta,last)>=0?delta(r.postSearchDelta,last):null,
    message:r.message,end:r.end,input:r.tokens?.inputTokens,cached:r.tokens?.cachedInputTokens,output:r.tokens?.outputTokens};
  rows.push(row);all.push(row);
 }
 if(!rows.length)continue;
 const result={name,n:rows.length};
 for(const k of ['boot','thread','wsConnect','prewarm','warmAfterSend','ack','request','firstSearch','searchMs','afterLast','firstDelta','message','end','input','cached','output'])result[k]=median(rows.map(r=>r[k]));
 for(const k of ['searches','reused','requests'])result[k]=rows.reduce((s,r)=>s+r[k],0);
 if(rows.length>=20)result.p95=numbers(rows.map(r=>r.end))[Math.ceil(rows.length*.95)-1];
 summary.push(result);
}
const extended=all.filter(r=>['warm','warm6a','warm6b','warm6c'].includes(r.name));
if(extended.length===20){
 const pooled={name:'warm6-pooled',n:20};
 for(const k of ['thread','wsConnect','prewarm','warmAfterSend','ack','request','firstSearch','searchMs','afterLast','firstDelta','message','end','input','cached','output'])pooled[k]=median(extended.map(r=>r[k]));
 for(const k of ['searches','reused','requests'])pooled[k]=extended.reduce((s,r)=>s+r[k],0);
 pooled.p95=numbers(extended.map(r=>r.end))[18];
 summary.push(pooled);
}
csv('trials',all);csv('medians',summary);
fs.writeFileSync(path.join(output,'measurements.json'),JSON.stringify(records,null,2)+'\n');
console.table(summary.map(({name,n,end,firstDelta,firstSearch,request,wsConnect,searches,reused,requests})=>({name,n,end,firstDelta,firstSearch,request,wsConnect,searches,reused,requests})));
