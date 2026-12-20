"""Offline semantic review of fixed test questions. Never writes the raw ASR files."""
from pathlib import Path
import csv, json, statistics, math
import numpy as np
from relay_audio import decode

root=Path(__file__).resolve().parents[1]
out=root/"evidence/relay"
data=out/"raw"
out.mkdir(parents=True,exist_ok=True)
# Review records identify inclusive word indices after evaluating the entire reply.
# onset, end of useful sentence, first complete proposition, last required fact.
reviews=json.loads((out/"review.json").read_text(encoding="utf8"))
cal={"4d99dd9a","13ba8c4b","954029ef","43fbd31a"}
def inspect(path):
    row=json.loads(path.read_text())
    tag=path.name[6:14]
    src=path.with_name(path.name.replace(".row.json",".json"))
    raw=json.loads(src.read_text())
    pcm=src.with_suffix(".pcmtrace")
    a,r,stamp,meta=decode(pcm,row)
    assert meta["sha256"]==raw["sha256"]
    words=raw["words"]
    size=r//100
    frames=a[:len(a)//size*size].reshape(-1,size)
    idx=np.flatnonzero((np.abs(frames)>=512).sum(axis=1)>=8)
    runs=np.split(idx,np.where(np.diff(idx)>16)[0]+1) if len(idx) else []
    spans=[]
    for run in runs:
        if len(run)<2:continue
        i,j=map(int,(run[0],run[-1]))
        spans.append((i*size+int(np.flatnonzero(abs(frames[i])>=512)[0]),
                      j*size+int(np.flatnonzero(abs(frames[j])>=512)[-1])))
    def boundary(i,onset):
        w=words[i]
        x=w["startSample"] if onset else w["endSample"]-1
        if onset and i==0:return spans[0][0]
        if not onset and i==len(words)-1:return spans[-1][1]
        if onset and i>0:
            # In a long pause Whisper sometimes attaches the new sentence to
            # the very end of the acknowledgement. Review the islands as well.
            gaps=[(s-e,s) for (_,e),(s,_) in zip(spans,spans[1:])
                  if s-e>r and e>=words[i-1]["startSample"]-.25*r
                  and s<=words[fact]["endSample"] and e<=x+.4*r]
            if gaps:return max(gaps)[1]
        if onset and i>0 and w["startMs"]-words[i-1]["endMs"]>350:
            candidates=[s for s,e in spans if abs(s-x)<.75*r and e>=x-.1*r and s>words[i-1]["endSample"]]
            if candidates:return min(candidates,key=lambda s:abs(s-x))
        return x
    phase="pilot" if tag in cal else ("control" if row["code"][1] in "057" else "comparison")
    result=dict(id=tag,code=row['code'],phase=phase,
        audio=raw["firstAudioMs"],sentence=None,fact=None,complete=None,
        oldKeyword=raw["meaningfulMs"],oldSufficient=raw["sufficientMs"],
        sentenceSample=None,factSample=None,completeSample=None,
        searches=len(row["search"]),requests=row["requests"],cancels=row["cancels"],
        unexpected=int(row.get("unexpectedAutomatic",False)),
        input=row.get("firstUsage",{}).get("inputTokens"),status="review",sentenceText="")
    result.update(hash=meta["sha256"],callbackGap=meta["maxCallbackGapMs"],
        endpoint=row["endpointNs"]/1e6,connected=row.get("connected"),audioStart=row.get("audioStart"),
        sourceSearches=json.dumps(row["search"],separators=(",",":")),
        finalInput=row.get("tokens",{}).get("inputTokens"),finalOutput=row.get("tokens",{}).get("outputTokens"),
        prewarm=next((v.split()[0] for v in row["network"] if "startup_prewarm close" in v),None))
    for key in ("rtcPartial","rpcPartial","actionable","spec","workerStart","delegation","final","consensus",
                "delta","message","verified1","verified2","inject","ack","context","speakable","end","sleep"):
        result[key]=row.get(key)
    if not spans:result["status"]="silent"
    elif tag in reviews:
        start,end,fact,complete,note=reviews[tag]
        result["status"]=note
        if start is not None:
            assert 0<=start<=end<len(words) and start<=fact<=end
            result["sentenceText"]="".join(w['word'] for w in words[start:end+1]).strip()
            for k,i in (("sentence",start),("fact",fact),("complete",complete)):
                if i is None:continue
                sample=boundary(i,k=="sentence")
                result[k+"Sample"]=sample
                result[k]=stamp(sample)
            assert result["sentence"]<=result["fact"]<=(result["complete"] or float("inf"))
    if tag=="3f8a2c7a":
        # Listening review: original English-only ASR does not align Hindi.
        result["sentenceText"]="Perth Test draw raha."
        for key,sec in [("fact",16.5),("complete",26.5)]:
            result[key+"Sample"]=round(r*sec)
            result[key]=stamp(round(r*sec))
    if result["status"]=="review":
        print(tag,row["code"]," ".join(str(i)+w["word"] for i,w in enumerate(words)))
    return result

rows=[inspect(p) for p in sorted(data.glob("*.row.json"),key=lambda p:p.stat().st_mtime)
      if p.with_name(p.name.replace(".row.json",".json")).exists()]
def save(name,items):
    with (out/name).open("w",newline="",encoding="utf8") as f:
        writer=csv.DictWriter(f,fieldnames=list(items[0]))
        writer.writeheader();writer.writerows(items)
if rows:save("trials.csv",rows)
stats=[]
for code in "ABCDE":
    group=[x for x in rows if x['phase']=="comparison" and x["code"][0]==code and x["code"][1] in "12346"]
    if not group:continue
    item=dict(code=code,n=len(group),silent=sum(x["status"]=="silent" for x in group),
              searches=sum(x["searches"] for x in group),unexpected=sum(x["unexpected"] for x in group),
              cancels=sum(x["cancels"] for x in group))
    for k in ["audio","sentence","fact","complete","input"]:
        vals=sorted(x[k] for x in group if x[k] is not None)
        item[k+"N"]=len(vals)
        item[k+"Median"]=round(statistics.median(vals),2) if vals else None
        item[k+"P95"]=vals[math.ceil(.95*len(vals))-1] if vals else None
    stats.append(item)
if stats:save("summary.csv",stats)
