"""Build the offline review page fragment from existing evidence. No model calls."""
import csv, json, wave, hashlib, html, re
from pathlib import Path
from struct import Struct
from collections import Counter
from statistics import median

base=Path(__file__).resolve().parents[1]
folder=base/'evidence/relay'
raw=folder/'raw'
inputs=folder/'input'
esc=html.escape
questions=re.findall("^'([^']+)'", (base/'tests/New-RelayFixtures.ps1').read_text(), re.M)
assert len(questions)==9
for i in range(9):
    pcm=(inputs/f'{i}.pcm').read_bytes()
    with wave.open(str(inputs/f'{i}.wav'),'wb') as out:
        out.setparams((1,2,48000,0,'NONE','NONE'))
        out.writeframes(pcm)
rows=list(csv.DictReader((folder/'trials.csv').open(encoding='utf8')))
assert Counter(x["phase"] for x in rows)==dict(pilot=4,comparison=25,control=6)
titles=['Two plus three','Perth • all scores','Delhi forecast','AP • board decision','NVIDIA revenue','Hindi-English cricket','Correction to Perth','Sleep interruption']
labels={'pilot':'Calibration','comparison':'Main comparison','control':'Additional controls'}
names=dict(A='FastSearch',B='Output relay',C='Speculative input',D='Both relays',E='Both + smaller worker')
keys=['audio','sentence','fact','complete']
def sec(n):return f'{float(n)/1000:.2f}' if n else '—'
cards=[];tables=[];md=[];counts=Counter()
header=Struct('>qqiii')
for x in rows:
    tag=x['id'];phase=x['phase'];code=x['code'];q=int(code[1])
    counts[phase]+=1
    n=counts[phase]
    prefix={'pilot':'P','comparison':'M','control':'C'}[phase]+f'{n:02}'
    if n==1:
        if tables:tables.append('</tbody></table></div>')
        tables.append(f'<h4>{labels[phase]}</h4><div class="scroll"><table><thead><tr><th>Play</th><th>Trial</th><th>Audio</th><th>Sentence</th><th>Fact</th><th>Full</th><th>Review</th></tr></thead><tbody>')
        md.extend(['',f'**{labels[phase]}**','','| Trial | Question | Audio | Sentence | Fact | Full | Review |','|---|---|---:|---:|---:|---:|---|'])
    file,=raw.glob(f'relay-{tag}*.row.json')
    stem=file.name[:-9]
    r=json.loads(file.read_text()); w=json.loads((raw/(stem+'.json')).read_text())
    assert r['code']==code and r['trace']==stem+'.pcmtrace'
    assert x['status']!='review'
    trace=(raw/r['trace']).read_bytes()
    assert hashlib.sha256(trace).hexdigest()==x['hash']==w['sha256']
    chunks=[];t=0;pos=0;first=None
    while pos<len(trace):
        ns,s,rate,channels,size=header.unpack_from(trace,pos);pos+=header.size
        assert rate==48000 and channels==1 and s==t
        chunks.append(trace[pos:pos+size]);pos+=size;t+=size//2
    pcm=b''.join(chunks)
    with wave.open(str(raw/(stem+'.wav')),'rb') as wav:
        assert wav.getframerate()==48000 and wav.readframes(t)==pcm
    if x['audio']:
        for i in range(0,len(pcm)-959,960):
            loud=[k for k,v in enumerate(memoryview(pcm)[i:i+960].cast('h')) if abs(v)>=512]
            if len(loud)>=8:first=i//2+loud[0];break
    verdict=x['status']
    if code[1]=='7':verdict='No speech. Stop event unconfirmed.'
    if tag=='13ba8c4b':verdict='No final transcript. Cancelled.'
    if tag=='954029ef':verdict='Consensus reached. No verified line.'
    if tag=='2991ab22':verdict='Worker cited alternate IMD URL. Silent.'
    timings=[sec(x[k]) for k in keys]
    tables.append(f'<tr><td><a href="#t{tag}">{prefix}</a></td><td>{code} · {titles[q]}</td>'+''.join(f'<td>{v}</td>' for v in timings)+f'<td>{esc(verdict)}</td></tr>')
    md.append(f'| [{prefix} · {code}](Session.html#t{tag}) | {titles[q]} | '+" | ".join(timings)+f' | {verdict} |')
    u='../relay/raw/'+stem
    def link(ext,title):return f'<a href="{u}.{ext}">{title}</a>'
    controls=[]
    for key,label,sample in zip(keys,['First sound','Useful sentence','First fact','Full answer'],[first,x['sentenceSample'],x['factSample'],x['completeSample']]):
        if sample is None or sample=='':continue
        assert 0<=int(sample)<t
        controls.append(f'<button data-at="{int(sample)/48000:.6f}">{label} · {sec(x[key])} s</button>')
    ins=[q,8] if q==7 else [q]
    inhtml=''.join(f'<p>{esc(questions[i])} <a href="../relay/input/{i}.pcm">Input PCM {i}</a></p><audio controls preload="none" src="../relay/input/{i}.wav"></audio>' for i in ins)
    def relative(value):return f'{(value-r["endpointNs"]/1e6)/1000:+.3f} s'
    spoken=' '.join(a['text'].strip() for a in r['spoken'])
    worker=r.get('workerLine') or 'No separate final worker line was retained.'
    approved=[relative(r[k]) for k in ('verified1','verified2') if k in r]
    gate='Automatic path, no local verifier.' if code[0]=='A' else ('No lookup required.' if q==0 else
         ('Accepted at '+', '.join(approved) if approved else 'No accepted line recorded.'))
    if 'inject' in r:gate+=' Speech request at '+relative(r['inject'])+'.'
    if 'unexpectedAutomatic' in r:gate+=' I requested a stop for an unexpected automatic turn.'
    events=[(r[k],k) for k in ['audioStart','connected','rtcPartial','rpcPartial','actionable','spec','regular','workerStart','delegation','final','consensus','delta','message','verified1','verified2','inject','ack','context','speakable','end','interrupt','sleep'] if r.get(k,0)>0]
    for a in r['search']:
        for k in ('start','end'):
            if a[k]>0:events.append((a[k],f'Search {k} · revision {a["revision"]}'))
    events.append((r["endpointNs"]/1e6,'Question ends'))
    timeline=''.join(f'<li>{relative(ms)} · {key}</li>' for ms,key in sorted(events))
    transcript=' '.join(f'<button class="word" data-at="{a["startSample"]/48000:.6f}">{esc(a["word"].strip())}</button>' for a in w['words']) or 'No words detected.'
    decision={'id':tag,'trial':prefix,'code':code,'verifier':gate,'review':verdict,
              'verifierAcceptedMsFromEndpoint':approved,'workerFinalAsLogged':r.get('workerLine'),
              'voiceTranscriptAsLogged':r['spoken'],'metricsMs':{k:float(x[k]) if x[k] else None for k in keys},
              'outputSamples':dict(zip(keys,[first]+[int(x[k+'Sample']) if x[k+'Sample'] else None for k in keys[1:]])),
              'inputFiles':[f'input/{j}.pcm' for j in ins],'trialLog':'raw/'+file.name}
    (folder/'decisions').mkdir(exist_ok=True)
    (folder/'decisions'/f'{tag}.json').write_text(json.dumps(decision,indent=2,ensure_ascii=False),encoding='utf8')
    cards.append(f"""<details class="trial" id="t{tag}"><summary>{prefix} · {code} · {names[code[0]]} · {titles[q]} — {timings[1]} s</summary>
    <p><b>{esc(verdict)}</b></p>
    <audio class="output" controls preload="none" src="{u}.wav"></audio>
    <div class="jump">{''.join(controls)}</div><p><output aria-live="polite"></output></p>
    <p><b>Offline Whisper</b> · Select a word to hear it in context.</p><div>{transcript}</div>
    <p><b>Voice transcript as logged</b> · {esc(spoken) or 'No completed transcript saved.'}</p>
    <p><b>Worker answer as logged</b> · {esc(worker)}</p>
    <p><b>Verification</b> · {esc(gate)} {len(r['search'])} completed search items, {r['requests']} worker starts and {r['cancels']} cancellation requests.</p>
    <details><summary>Play original input and inspect the event timeline</summary>{inhtml}<ol>{timeline}</ol></details>
    <p class="links">{link('wav','Output WAV')} · {link('pcmtrace','Timestamped PCM')} · {link('json','Word alignment')} · {link('row.json','Worker, voice and timing log')} · <a href="../relay/decisions/{tag}.json">Decision</a> · <a href="#audio-review">Back to index</a></p></details>""")
tables.append('</tbody></table></div>')
ui="""<section id="audio-review"><style>
#audio-review audio{width:100%}#audio-review .trial{background:#fff;border:1px solid #c6d3da;margin:.6rem 0;border-radius:.5em;scroll-margin-top:1rem}
#audio-review .trial[open]{border-left:5px solid #007c78}#audio-review button{font:inherit;font-size:.9rem;border:1px solid #007c78;padding:.4em .6em;border-radius:.4em;background:white;color:#005b59;cursor:pointer;margin:.15em}
#audio-review button:hover,#audio-review button:focus-visible{color:white;background:#006f71}
#audio-review .word{border:none;border-bottom:1px dotted;padding:.12em}#audio-review td:nth-child(4){font-weight:bold;color:#006f71}
#audio-review ol{font-size:.85rem;columns:2;list-style:none;padding:0}#audio-review p{overflow-wrap:anywhere}
#audio-review td:nth-child(2){min-width:10rem}#audio-review td:last-child{min-width:14rem}
@media(max-width:600px){#audio-review ol{columns:1}}
</style>
<h3>26. I made the recordings easy to check</h3>
<p>Select a trial ID to open its recording. Each button plays from 0.6 seconds before the marked word. The label shows seconds from the end of the question. The player's own clock starts at the first decoded buffer, so it includes setup silence. The two clocks differ. A dash means I could not establish that milestone.</p>
<p>For a quick comparison, listen to <a href="#t6ab7fd71">M03 · FastSearch</a> and <a href="#t66771765">M13 · both relays</a>. In <a href="#t37292b34">M19</a> listen for the missing last score. In <a href="#t3f8a2c7a">C05</a> the actual answer is in Hindi. The English recognition is unreliable.</p>
"""
js="""<script>
(()=>{
const root=document.getElementById('audio-review');
function show(){
 const trial=document.getElementById(location.hash.slice(1));
 if(trial?.classList.contains('trial')){trial.open=true;trial.scrollIntoView({block:'start'});}
}
addEventListener('hashchange',show);show();
root.addEventListener('play',e=>{for(const a of root.querySelectorAll('audio'))if(a!==e.target)a.pause()},true);
root.addEventListener('click',e=>{
 const b=e.target.closest('button[data-at]');if(!b)return;
 const trial=b.closest('.trial'),a=trial.querySelector('audio.output'),out=trial.querySelector('output');
 const t=Number(b.dataset.at);
 const seek=()=>{a.currentTime=Math.max(0,t-.6);out.textContent='Marker at '+t.toFixed(3)+' s on the recording clock. Playback starts just before it.';a.play().catch(()=>out.textContent='Press Play on the response player.');};
 if(a.readyState>=1)seek();else{a.addEventListener('loadedmetadata',seek,{once:true});a.load();}
});
})();
</script></section>"""
(folder/'review.html.inc').write_text(ui+''.join(tables+cards)+js,encoding='utf8')
(folder/'tables.md').write_text('\n'.join(md)+'\n',encoding='utf8')
print('Verified',counts,'PCM and WAV pairs')
