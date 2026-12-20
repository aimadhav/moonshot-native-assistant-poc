"""Offline, no transcript prompt. All times relative to the fixture endpoint."""
import json, re, struct, hashlib, wave, subprocess, sys, random
from pathlib import Path
import numpy as np
from scipy.signal import resample_poly

HEADER=struct.Struct(">qqiii")
def decode(path,row):
    data=path.read_bytes()
    pos=count=0
    chunks=[]; ns=[]; offsets=[]
    while pos<len(data):
        t,s,r,c,n=HEADER.unpack_from(data,pos)
        pos+=HEADER.size
        if (s!=count or n<=0 or n%(2*c) or pos+n>len(data) or
            (ns and (t<ns[-1] or (r,c)!=fmt))):
            raise ValueError("invalid PCM trace")
        fmt=r,c
        ns.append(t); offsets.append(s)
        chunks.append(np.frombuffer(data,dtype="<i2",offset=pos,count=n//2))
        count+=n//(2*c); pos+=n
    if not ns or row['invalid'] or count!=row['samples'] or row['endpointNs']<=0:
        raise ValueError("missing endpoint or incomplete trace")
    pcm=np.concatenate(chunks)
    with wave.open(str(path.with_suffix(".wav")),"wb") as w:
        w.setparams((c,2,r,0,"NONE","NONE"));w.writeframes(pcm.tobytes())
    a=pcm.reshape(-1,c).astype(np.float32).mean(axis=1)
    ns=np.array(ns); offsets=np.array(offsets)
    def stamp(sample):
        i=max(0,np.searchsorted(offsets,sample,side="right")-1)
        return round((ns[i]-row["endpointNs"])/1e6+(sample-offsets[i])*1000/r,2)
    return a,r,stamp,dict(rate=r,channels=c,frames=count,buffers=len(ns),
        maxCallbackGapMs=round(float(np.diff(ns).max(initial=0))/1e6,2),
        sha256=hashlib.sha256(data).hexdigest())

def score(q,words):
    # Match complete spans. Never score a substring of a longer number.
    text=""; owner=[]
    for i,w in enumerate(words):
        tok=re.sub(r"[^a-z0-9]+"," ",w["word"].lower()).strip()
        if tok:
            text+=" "+tok;owner.extend([i]*(len(tok)+1))
    patterns={
      0:[r"5|five"],
      1:[r"drawn?|drew",r"379|three (?:hundred (?:and )?)?seventy nine",
         r"(?:307|three (?:hundred (?:and )?)?(?:oh )?seven) (?:for )?(?:6|six)",
         r"480|four (?:hundred (?:and )?)?eighty"],
      2:[r"(?:22|twenty two) (?:to )?(?:24|twenty four)",r"(?:8|eight) (?:to )?(?:10|ten)"],
      3:[r"jensen huang",r"reinstat(?:ed|ement)|return(?:s|ed)?|restored",r"ceo|chief executive"],
      4:[r"(?:115 8|(?:115|(?:one |a )?hundred (?:and )?fifteen) point (?:8|eight)) billion"],
      6:[r"drawn?|drew"]}
    patterns[5]=patterns[1][1:]
    if q==7:return {"status":"interruption"}
    hits=[re.search(r"\b(?:"+p+r")\b",text) for p in patterns[q]]
    if not all(hits):return {"status":"review"}
    start=min(owner[m.start()] for m in hits)
    end=max(owner[m.end()-1] for m in hits)
    return dict(status="candidate",firstWord=start,lastWord=end,
        meaningfulMs=words[start]["startMs"],sufficientMs=words[end]["endMs"])

def align(path,row,model):
    a,r,stamp,result=decode(path,row)
    size=r//100
    frames=a[:len(a)//size*size].reshape(-1,size)
    nonquiet=np.flatnonzero((np.abs(frames)>=512).sum(axis=1)>=8)
    result.update(code=row["code"],firstAudioMs=None,meaningfulMs=None,sufficientMs=None,words=[])
    if len(nonquiet):
        i=int(nonquiet[0])
        onset=i*size+int(np.flatnonzero(np.abs(frames[i])>=512)[0])
        last=int(nonquiet[-1])
        tail=last*size+int(np.flatnonzero(np.abs(frames[last])>=512)[-1])+1
        result.update(firstAudioMs=stamp(onset),onset=onset,tail=tail,lastAudioMs=stamp(tail-1))
        start=max(0,i*size-r//2)
        stop=min(len(a),(int(nonquiet[-1])+1)*size+r//2)
        x=resample_poly(a[start:stop]/32768,16000,r)
        segments,_=model.transcribe(x,language="en",word_timestamps=True,beam_size=5,
                                    condition_on_previous_text=False,vad_filter=False)
        for seg in segments:
            for w in seg.words:
                lo,hi=[min(stop,start+round(t*r)) for t in (w.start,w.end)]
                lo=max(onset,min(tail,lo));hi=max(lo,min(tail,hi))
                result["words"].append(dict(word=w.word,startSample=lo,endSample=hi,
                    startMs=stamp(lo),endMs=stamp(max(lo,hi-1)),confidence=round(w.probability,3)))
    if len(result["words"])==1:
        result["words"][0].update(startSample=onset,endSample=tail,startMs=stamp(onset),endMs=stamp(tail-1))
    result.update(score(int(row['code'][1]),result["words"]))
    path.with_suffix(".json").write_text(json.dumps(result,indent=2))
    return result

def run(serial,order):
    from faster_whisper import WhisperModel
    model=WhisperModel("base",device="cpu",compute_type="int8",local_files_only=True)
    root=Path(__file__).resolve().parents[1]/".tools"
    adb=[str(root/"platform-tools/adb.exe"),"-s",serial]
    pkg="io.moonshot.realtime.rtpdiagnostic"
    folder=root/"relay-results";folder.mkdir(exist_ok=True)
    assert re.fullmatch(r"[A-E][0-7](,[A-E][0-7]){0,39}",order)
    proc=subprocess.Popen(adb+["shell","am","instrument","-w","-e","order",order,
        pkg+"/io.moonshot.realtime.RelayProbe"],stdout=subprocess.PIPE,text=True,encoding="utf8")
    rows=0
    for line in proc.stdout:
        if not line.startswith("INSTRUMENTATION_STATUS: row="):
            if line.strip(): print(line.strip(),flush=True)
            continue
        row=json.loads(line.split("=",1)[1]); name=row["trace"]
        assert re.fullmatch(r"relay-[a-f0-9-]{36}\.pcmtrace",name)
        path=folder/name
        path.with_suffix(".row.json").write_text(json.dumps(row,indent=2))
        remote="/sdcard/Android/data/"+pkg+"/files/"+name
        subprocess.run(adb+["pull",remote,str(path)],check=True,stdout=subprocess.DEVNULL)
        result=align(path,row,model)
        subprocess.run(adb+["shell","rm",remote],check=True)
        rows+=1
        print(name[:14],row["code"],result["status"],result["firstAudioMs"],
              result["meaningfulMs"],result["sufficientMs"],len(row["search"]),
              "".join(w["word"] for w in result["words"])[:340],flush=True)
    if proc.wait() or rows!=len(order.split(",")): raise RuntimeError("Incomplete block")

if __name__=="__main__":
    run(*sys.argv[1:])
