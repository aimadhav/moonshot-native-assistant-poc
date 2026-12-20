package io.moonshot.realtime;

import android.os.Handler;
import android.util.Log;
import org.json.*;
import java.util.*;
import static io.moonshot.realtime.AppServer.json;

// One instance per live call. All search state belongs to the service's main handler.
final class LiveRelay {
    private final AppServer app;
    private final Handler main;
    private final String owner;
    private final RtpDiagnostic audio;
    private final JSONObject config;
    private java.util.concurrent.CompletableFuture<JSONObject> prepared;
    private String rtc="",side="",question="",worker="",turn="",answer="",line="";
    private final Set<String> urls=new HashSet<>();
    private int rev, edits;
    private boolean closed,settled,submitted;
    private boolean automatic;
    private long changed;
    private volatile long speech,inject;
    private long lastSound;
    private volatile boolean heard;
    LiveRelay(AppServer app, Handler main,String owner,RtpDiagnostic audio,JSONObject config){
        this.app=app;this.main=main;this.owner=owner;this.audio=audio;this.config=config;
        audio.monitor=this;
        prepared=app.request("thread/start",config);
        log("BOTH_RELAYS_READY");
    }
    void log(String event){
        Log.i("MoonshotAlexa","RELAY "+event+" ns="+System.nanoTime());
        app.journal.write("relay",json("voiceThread",owner,"revision",rev,"event",event));
    }
    synchronized void playback(byte[] pcm){
        int n=0;
        for(int i=0;i+1<pcm.length;i+=2)if(Math.abs((int)(short)((pcm[i]&255)|(pcm[i+1]<<8)))>=512&&++n>=8){
            long now=System.nanoTime();
            if(now-lastSound>300000000L)log("AUDIO_ONSET endpointNs="+speech+" injectionNs="+inject);
            if(inject>0&&!heard&&now-inject>150000000L){heard=true;log("POST_INJECTION_AUDIO_CANDIDATE");}
            lastSound=now;return;
        }
        if(lastSound>0&&System.nanoTime()-lastSound>300000000L){
            log("AUDIO_END lastSampleNs="+lastSound);lastSound=0;
        }
    }
    void rtc(JSONObject p){
        if(closed)return;
        String type=p.optString("type");
        JSONObject item=p.optJSONObject("item"),t=p.optJSONObject("turn");
        if(type.equals("input_transcript.added")&&item!=null)input(item.optString("text"),false,false);
        if(type.equals("turn.done")&&t!=null){
            if("user".equals(t.optString("role")))input(t.optString("transcript"),true,false);
            else log("VOICE_TURN_DONE");
        }
        if(type.equals("delegation.created")){
            log("DELEGATION");
            if(!ended&&!automatic&&current==null){
                main.removeCallbacks(speculate);
                scheduled=null;blocked=true;
                decision("leave to voice","handoff arrived before speculative dispatch");
            }
            // A handoff can precede the final transcript. Do not treat a model
            // paraphrase as a user correction or use it to start a new lookup.
            String handoff=item==null?"":RequestJournal.text(item.optJSONArray("content"));
            if(!ended&&!automatic&&current!=null&&!blocked&&!handoff.isBlank()
                    &&LookupIntent.norm(handoff).equals(LookupIntent.norm(hasRtc?rtc:side))){
                input(handoff,true,false);
            }
        }
    }
    private LookupIntent previous,current,scheduled;
    private long scheduledAt;
    private int scheduleId;
    private boolean answered;
    private LookupIntent route(String text){
        LookupIntent next=LookupIntent.parse(text,previous);
        if(answered&&previous!=null&&previous.change(next).isEmpty()
                &&!LookupIntent.norm(text).matches(".*\\b(refresh|recheck|check again|search again|updated)\\b.*"))return null;
        return next;
    }
    private String readyText;
    private boolean ended,hasRtc,blocked;
    private long finalAt;
    private String lastFinal="";
    private final Runnable speculate=this::startIfReady;
    private void startIfReady(){
        LookupIntent candidate=scheduled;
        scheduled=null;
        if(closed||automatic||submitted||blocked||ended||!question.isEmpty())return;
        if(candidate==null)return;
        log("TIMER_FIRED token="+scheduleId+" scheduledNs="+scheduledAt+audio.live().energyTrace());
        current=candidate;
        start(candidate.request(readyText));
    }
    private void decision(String action,String reason){
        app.journal.write("decision",json("voiceThread",owner,"thread",worker.isEmpty()?owner:worker,"turn",turn,
            "revision",rev,"action",action,"reason",reason));
    }
    private void resetInput(){
        if(scheduled!=null)log("TIMER_CANCEL token="+scheduleId+" reason=next_input");
        main.removeCallbacks(speculate);
        scheduled=null;
        if(!question.isEmpty())cancel("next utterance");
        rtc=side="";settled=submitted=blocked=ended=hasRtc=false;edits=0;inject=0;current=null;
    }
    void input(String part,boolean done,boolean rpc){
        if(closed||part.isEmpty())return;
        long now=System.nanoTime();
        if(done){
            String n=LookupIntent.norm(part);
            if(n.isEmpty()||(n.equals(lastFinal)&&now-finalAt<3000000000L))return;
            lastFinal=n;finalAt=now;
            if(ended)resetInput();
            finishInput(part);
            return;
        }
        if(automatic)return;
        if(ended||submitted||now-changed>6000000000L){
            if(part.isBlank())return;
            resetInput();
        }
        changed=now;
        if(rpc){
            side+=part;
            if(hasRtc)return;
        }else{
            hasRtc=true;rtc+=part;
        }
        String text=hasRtc?rtc:side;
        if(part.isBlank())return; // keep standalone separators in the accumulator
        if(LookupIntent.stop(text)){
            main.removeCallbacks(speculate);scheduled=null;
            if(!blocked)cancel("voice stop or cancel");
            blocked=true;return;
        }
        if(blocked||current!=null)return;
        LookupIntent candidate=route(text);
        if(scheduled!=null&&scheduled.change(candidate).isEmpty())return;
        if(scheduled!=null)log("TIMER_CANCEL token="+scheduleId+" reason=intent_changed");
        main.removeCallbacks(speculate);
        scheduled=candidate;
        if(candidate!=null){
            long readyAt=System.nanoTime();
            int token=++scheduleId;
            readyText=text;
            decision("ready",candidate.kind+" intent with subject; waiting for trailing qualifiers");
            scheduledAt=System.nanoTime();
            main.postDelayed(speculate,LookupIntent.HOLD_MS);
            log("SCHEDULE token="+token+" source="+(rpc?"rpc":"rtc")+" inputNs="+now
                +" readyNs="+readyAt+" scheduledNs="+scheduledAt+" holdMs="+LookupIntent.HOLD_MS+audio.live().energyTrace());
        }
    }
    private void finishInput(String text){
        log("INPUT_CONFIRM"+audio.live().energyTrace());
        if(scheduled!=null)log("TIMER_CANCEL token="+scheduleId+" reason=settled");
        scheduled=null;
        main.removeCallbacks(speculate);
        ended=true;
        LookupIntent next=route(text);
        if(next!=null||LookupIntent.parse(text,previous)==null){
            previous=next;answered=false;
        }
        if(automatic||submitted||blocked||next==null){
            if(!automatic&&!submitted&&!question.isEmpty())cancel("final intent unsupported or cancelled");
            decision("leave to voice",automatic?"FastSearch owns the turn":"unresolved, direct or cancelled");
            return;
        }
        speech=audio.live().latestEnergyNs();
        log("QUESTION_END_ESTIMATE nsEnd="+speech);
        app.journal.write("settled_question",json("voiceThread",owner,"revision",rev,"text",text));
        if(current!=null){
            String reason=current.change(next);
            if(!reason.isEmpty()){
                edits++;cancel(reason);
            }else decision("reuse","same intent, subject, period and scope");
        }
        settled=true;current=next;
        if(question.isEmpty())start(next.request(text));
        deliver();
    }
    void start(String text){
        question=text;int v=++rev;
        String route=edits>0?"revised":settled?"settled":"speculative";
        decision(route,prepared==null?"fresh thread":"reuse prewarmed thread");
        log("WORKER_REQUEST rev="+v);
        var ready=prepared!=null?prepared:app.request("thread/start",config);
        prepared=null;
        ready.whenComplete((r,e)->main.post(()->{
            if(v!=rev||closed)return;
            if(e!=null||r.optJSONObject("thread")==null){failed("thread start failed");return;}
            worker=r.optJSONObject("thread").optString("id");
            app.journal.worker(owner,worker,v,route,r.optString("model",config.optString("model")),text);
            String requestedThread=worker;
            log("TURN_SUBMIT rev="+v+" route="+route+audio.live().energyTrace());
            app.request("turn/start",json("threadId",worker,"input",new JSONArray().put(json("type","text","text",text,"text_elements",new JSONArray()))))
                .whenComplete((a,b)->main.post(()->{
                    if(b!=null){if(v==rev&&!closed)failed("turn start failed");return;}
                    JSONObject t=a.optJSONObject("turn");
                    if(t!=null&&v==rev)turn=t.optString("id");
                    else if(t!=null&&!closed)app.request("turn/interrupt",json("threadId",requestedThread,"turnId",t.optString("id")));
                }));
        }));
        main.postDelayed(()->{if(!closed&&v==rev&&!submitted)failed("32 second timeout");},32000);
    }
    void failed(String why){decision("reject",why);log("NO_VERIFIED_ANSWER urls="+urls.size());answer="I couldn't verify that search. Please try again.";deliver();}
    void event(String m,JSONObject p){
        if(closed)return;
        String id=p.optString("threadId");
        JSONObject t=p.optJSONObject("turn"),item=p.optJSONObject("item");
        if(owner.equals(id)){
            if(m.equals("turn/started")&&t!=null){
                if(!question.isEmpty()&&settled&&!submitted&&!worker.isEmpty()&&!turn.isEmpty()){
                    decision("interrupt automatic","independent worker has active turn");log("DUPLICATE_INTERRUPT");
                    app.request("turn/interrupt",json("threadId",id,"turnId",t.optString("id")));
                }else{
                    main.removeCallbacks(speculate);
                    cancel("automatic fallback without active independent turn");automatic=true;rtc=side="";speech=audio.live().latestEnergyNs();
                    log("FASTSEARCH_FALLBACK endpointNs="+speech);
                }
            }
            if(m.equals("turn/completed")&&automatic){
                automatic=false;submitted=true;
                answered=t!=null&&"completed".equals(t.optString("status"));
            }
            if("user".equals(p.optString("role"))){
                if(m.equals("thread/realtime/transcript/delta"))input(p.optString("delta"),false,true);
                if(m.equals("thread/realtime/transcript/done"))input(p.optString("text"),true,true);
            }
            return;
        }
        if(worker.isEmpty()||!id.equals(worker)||submitted)return;
        if(m.equals("turn/started")&&t!=null)turn=t.optString("id");
        if(m.equals("item/completed")&&item!=null){
            if("webSearch".equals(item.optString("type"))){
                JSONArray a=item.optJSONArray("results");
                if(a!=null)for(int i=0;i<a.length();i++)if(a.optJSONObject(i)!=null)urls.add(a.optJSONObject(i).optString("url"));
                log("SEARCH_END");
            }
            if("agentMessage".equals(item.optString("type"))){candidate(item.optString("text"));line="";}
        }
        if(m.equals("item/agentMessage/delta")){
            line+=p.optString("delta");int at=line.lastIndexOf('\n');if(at>0)candidate(line.substring(0,at));
        }
        if(m.equals("turn/completed")){turn="";log("WORKER_DONE");if(answer.isEmpty())failed("worker completed without accepted line");}
    }
    void candidate(String s){
        if(!answer.isEmpty())return;
        for(String a:s.split("\\R")){
            String[] f=a.trim().split("\\s*\\|\\s*");
            String reason=f.length<2?"missing source delimiter":!f[0].endsWith(".")?"missing final period":
                f[0].length()>750?"answer over 750 characters":f[0].contains("://")?"embedded URL":null;
            if(reason!=null){decision("reject line",reason);continue;}
            boolean ok=true;
            for(int i=1;i<f.length;i++)ok&=f[i].startsWith("https://")&&urls.contains(f[i]);
            if(!ok)decision("reject line",urls.isEmpty()?"no retrieved URLs":"source not HTTPS or not in retrieved URL set");
            if(ok){decision("accept line","complete sentence and all HTTPS URLs matched returned sources");log("SOURCE_MATCH");answer=f[0];deliver();return;}
        }
    }
    void deliver(){
        if(!settled||submitted||answer.isEmpty()||closed)return;
        submitted=true;heard=false;inject=System.nanoTime();log("SPEECH_REQUEST endpointNs="+speech);
        int version=rev;
        boolean sourced=!urls.isEmpty()&&!answer.startsWith("I couldn't verify");
        app.request("thread/realtime/appendSpeech",json("threadId",owner,"text",answer))
           .whenComplete((r,e)->main.post(()->{
               if(!closed&&version==rev)answered=e==null&&sourced;
               log(e==null?"SPEECH_ACCEPTED":"SPEECH_FAILED");
           }));
    }
    void cancel(String reason){
        decision("release",reason);
        if(!question.isEmpty())app.journal.write("release_revision",json("voiceThread",owner,"thread",worker,
            "revision",rev,"interruptRequested",!turn.isEmpty()&&!submitted));
        rev++;
        if(!turn.isEmpty()&&!submitted)app.request("turn/interrupt",json("threadId",worker,"turnId",turn));
        worker=turn=question=answer=line="";urls.clear();
    }
    void close(){closed=true;audio.monitor=null;main.removeCallbacks(speculate);cancel("call closed");}
}
