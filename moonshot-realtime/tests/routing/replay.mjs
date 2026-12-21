import fs from 'node:fs';
import path from 'node:path';
import os from 'node:os';
import assert from 'node:assert/strict';
import {fileURLToPath} from 'node:url';
import {execFileSync} from 'node:child_process';
const dir=path.dirname(fileURLToPath(import.meta.url));
const src=path.join(dir,'../../app/src/main/java/io/moonshot/realtime');
const tmp=fs.mkdtempSync(path.join(os.tmpdir(),'moonshot-replay-'));
try{
const java=['LiveRelay','LookupIntent','SleepCommand'].map(f=>fs.readFileSync(path.join(src,f+'.java'),'utf8'));
// Keep the production timer unchanged. Only the simulator takes a JVM override.
java[1]=java[1].replace('HOLD_MS=480','HOLD_MS=Integer.getInteger("hold",480)');
for(const [j,cls] of ['LiveRelay','LookupIntent','SleepCommand'].entries())
    fs.writeFileSync(path.join(tmp,cls+'.java'),java[j].replace(/System\.nanoTime\(\)/g,'(android.os.Handler.now*1000000L)'));
execFileSync('javac',['-encoding','UTF-8','-d',tmp,...[dir,tmp].flatMap(d=>fs.readdirSync(d).filter(x=>x.endsWith('.java')).map(x=>path.join(d,x)))],{stdio:'inherit'});
function replay(events,hold=480){
    const input=events.map(([t,e,text])=>[t,e,Buffer.from(text).toString('base64')].join('\t')).join('\n');
    const output=execFileSync('java',['-Dhold='+hold,'-cp',tmp,'io.moonshot.realtime.Replay'],{input,encoding:'utf8'});
    return output.trim().split(/\r?\n/).filter(Boolean).map(s=>{
        const [time,type,b]=s.split('\t');
        return {time:+time,type,text:Buffer.from(b||'','base64').toString()};
    });
}
const file=process.argv[2]||path.join(dir,'../../.tools/private-review/2026-12-20-1955/requests.jsonl');
const rows=fs.readFileSync(file,'utf8').trim().split(/\r?\n/).map(JSON.parse).filter(r=>!process.env.SINCE||r.utc>=process.env.SINCE).sort((a,b)=>a.ns-b.ns);
const voice=rows.find(r=>r.event==='rpc_flushed'&&r.data.method==='thread/realtime/start').data.thread;
const ms=r=>Math.floor(r.ns/1e6);
const events=[];
const questions=[],handoffs=[],begins=[];
for(const r of rows){
    const {event:e,data:d}=r;
    const push=(kind,text)=>events.push([ms(r),kind,text]);
    if(e==='webrtc'){
        if(d.type==='input_transcript.added')push('rtc',d.text);
        if(d.type==='turn.done'&&d.role==='user'){push('final',d.transcript);questions.push(r);}
        if(d.type==='delegation.created'){push('handoff',d.text);handoffs.push(r);}
    }
    if(d.role==='user'&&e==='thread/realtime/transcript/delta')push('rpc',d.text);
    if(d.role==='user'&&e==='thread/realtime/transcript/done')push('finalrpc',d.text);
    if(d.thread===voice&&e==='turn/started'){push('begin',d.turn);begins.push(r);}
    if(d.thread===voice&&e==='turn/completed')push('end',d.turn);
}
const isRequest=o=>['settled','speculative','revised'].includes(o.type);
if(process.env.SWEEP){
    const matrix=[0,50,100,200,480].map(hold=>{
        const out=replay(events,hold);
        return {hold,requests:out.filter(isRequest),revisions:out.filter(o=>o.type==='revised').length,
            cancels:out.filter(o=>o.type==='interrupt'&&o.text!=='voice').length,
            schedules:out.filter(o=>o.type==='schedule')};
    });
    console.table(matrix.map(x=>({hold:x.hold,requests:x.requests.length,revisions:x.revisions,cancels:x.cancels,first:x.requests[0]?.time})));
    fs.writeFileSync(path.join(path.dirname(file),'sweep-'+process.env.SWEEP+'.json'),JSON.stringify(matrix,null,2),{flag:'wx'});
}else{
const output=replay(events);
const summary=questions.map((r,j)=>{
    const start=j?ms(questions[j-1])+350:0;
    const hand=handoffs.find(x=>Math.abs(ms(x)-ms(r))<2000);
    const begin=begins.find(x=>x.ns>=hand?.ns&&ms(x)<ms(r)+3000);
    const end=ms(r)+350;
    const relevant=o=>o.time>start&&o.time<=end;
    const old=rows.filter(x=>x.event==='worker_dispatch'&&relevant({time:ms(x)}));
    const proposed=output.filter(o=>isRequest(o)&&relevant(o));
    return {question:r.data.transcript,old:old.map(x=>x.data.text),proposed,
        leadToHandoff:proposed.length&&hand?ms(hand)-proposed[0].time:null,
        leadToAutomatic:proposed.length&&begin?ms(begin)-proposed[0].time:null};
});
const expected=[1,1,1,1,0,1,0,0,1,0,0];
assert.deepEqual(summary.map(x=>x.proposed.length),expected);
assert.equal(output.filter(x=>x.type==='revised').length,0);
assert.equal(output.filter(x=>x.type==='interrupt'&&x.text==='voice').length,6);
assert.match(summary[1].proposed[0].text,/india vs sri lanka/i);
assert.match(summary[2].proposed[0].text,/NVIDIA in December/);
assert.match(summary[3].proposed[0].text,/nvidia news december/i);
assert.match(summary[8].proposed[0].text,/Google in December/);
for(const [j,x] of summary.entries()){
    const r=questions[j], marker=rows.find(z=>z.event==='relay'&&/FALLBACK|ESTIMATE/.test(z.data.event)&&Math.abs(ms(z)-ms(r))<3000);
    const endNs=marker?.data.event.match(/(?:endpointNs|nsEnd)=(\d+)/);
    if(x.proposed.length&&endNs){
        const end=Number(endNs[1])/1e6;
        const dispatch=x.proposed[0].time;
        const schedules=output.filter(o=>o.type==='schedule'&&o.time<=dispatch&&o.time>dispatch-4000);
        const delta=ms=>Math.round((ms-end)*10)/10;
        const scheduled=schedules.at(-1);
        const source=scheduled?.text.includes('source=rtc')?'rtc':'rpc';
        const partials=events.filter(([ts,k])=>k===source&&ts<=scheduled?.time&&ts>=scheduled.time-1);
        const original=rows.filter(z=>z.event==='rpc_flushed'&&z.data.method==='turn/start'&&Math.abs(ms(z)-ms(r))<6500);
        x.dispatchAfterEnergyMs=Math.round(dispatch-end);
        x.timelineMsFromEnergy={
            scheduleAttempts:schedules.map(o=>delta(o.time)),
            decisiveFragment:partials.at(-1)?.[2],fragmentArrival:partials.length?delta(partials.at(-1)[0]):null,
            semanticReady:scheduled?delta(scheduled.time):null,
            scheduled:scheduled?delta(scheduled.time):null,
            simulatedHold:scheduled?dispatch-scheduled.time:null,
            simulatedRequest:delta(dispatch),simulatedRpcFlush:null,
            observedOldAppRpcFlushes:original.map(z=>({rpc:z.data.rpc,ms:delta(z.ns/1e6)}))
        };
    }
    x.firstUsefulSentenceOnsetMs=null;
}
const at=100000;
function test(name,events,want,answers=[]){
    const out=replay(events.map(([dt,k,t])=>[at+dt,k,t]));
    assert.deepEqual(out.filter(isRequest).map(x=>x.type),want,name);
    assert.deepEqual(out.filter(x=>x.type==='append').map(x=>x.text),answers,name);
    console.log('PASS',name);
}
const news="Latest news about Microsoft in December";
const score="What is the score of India versus Sri Lanka ODI series";
for(const [tail,restart] of [[' results right now',false],[' in 2023',true],[' yesterday',true]]){
    test('score'+tail,[[0,'rtc',score],[900,'final',score+tail]],restart?['speculative','revised']:['speculative']);
}
test('corrected opponent',[[0,'rtc',score],[900,'final',score.replace('Sri Lanka','Australia')]],['speculative','revised']);
test('changed format',[[0,'rtc',score],[900,'final',score.replace('ODI','T20')]],['speculative','revised']);
test("long unchanged tail",[[0,'rtc',news],[600,'rtc',' please tell me all about it in a very simple way'],[950,'final',news+' please tell me all about it in a very simple way'],[1100,'result','1']],['speculative'],['Result 1.']);
test("material change, stale result discarded",[[0,'rtc',news],[650,'rtc',' actually latest news about Tesla in May'],[800,'final',news+' actually latest news about Tesla in May'],[950,'result','1'],[1000,'result','2']],['speculative','revised'],['Result 2.']);
test("period changes",[[0,'rtc',news],[800,'final','Latest news about Microsoft in November']],['speculative','revised']);
test("missing entities",[[0,'rtc','Give me the latest news about'],[800,'final','Give me the latest news about'],[1400,'rtc','What is the latest model in speech AI that was'],[2500,'final','What is the latest model in speech AI that was']],[]);
test("no duplicate delivery",[[0,'rtc',news],[10,'rpc',news],[950,'final',news],[1010,'finalrpc',news],[1100,'result','1'],[1250,'result','1']],['speculative'],['Result 1.']);
test("speech stop",[[0,'rtc',news],[750,'final','Go to sleep'],[900,'result','1']],['speculative']);
test("answer available, repeat and recheck",[[0,'rtc',news],[800,'final',news],[850,'result','1'],[5000,'rtc',news],[5800,'final',news],[9000,'rtc','Please repeat '+news],[9800,'final','Please repeat '+news],[12000,'rtc','Recheck '+news],[13000,'final','Recheck '+news]],['speculative','speculative'],['Result 1.']);
test("unrelated direct question clears context",[[0,'final','India vs Australia ODI results'],[2000,'final','What is two plus three?'],[4500,'final','What about the remaining matches?']],['settled']);
test("no traffic on cancelled scheduled search",[[0,'rtc',news],[200,'rtc',' actually cancel that'],[850,'final','cancel search']],[]);
test("new scope",[[0,'rtc',news],[800,'final',news+' about export controls']],['speculative','revised']);
test("incomplete or ambiguous commands",[[0,'final','Do not search the news about Microsoft'],[1800,'final','What is the score?'],[4200,'final','Okay, great. Go to sleep now']],[]);
test("worker ready before speech ends",[[0,'rtc',news],[520,'result','1'],[900,'final',news]],['speculative'],['Result 1.']);
fs.writeFileSync(path.join(path.dirname(file),'routing-replay.json'),JSON.stringify({kind:'offline simulation; original handoff times; no live searches or measured speech latency',summary},null,2));
console.table(summary.map((x,i)=>({turn:i+1,old:x.old.length,local:x.proposed.length,lead:x.leadToHandoff,afterEnergy:x.dispatchAfterEnergyMs})));
}
}finally{fs.rmSync(tmp,{recursive:true,force:true})}
