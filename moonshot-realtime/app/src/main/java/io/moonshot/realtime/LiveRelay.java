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
        }
    }
    static String norm(String s){return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}\\p{M}]+"," ").trim();}
    static boolean lookup(String q){
        return q.matches(".*\\b(search|look up|latest|today|yesterday|current|live|weather|forecast|news|score|cricket|stock price|web|internet|revenue)\\b.*");
    }
    private void decision(String action,String reason){
        app.journal.write("decision",json("voiceThread",owner,"thread",worker.isEmpty()?owner:worker,"turn",turn,
            "revision",rev,"action",action,"reason",reason));
    }
    private final Runnable confirm=this::confirmQuery;
    private void confirmQuery(){
        if(closed||settled||submitted||automatic)return;
        String text=rtc.length()>=side.length()?rtc:side;
        if(!lookup(norm(text))){decision("skip","no lookup keyword at confirmation");return;}
        speech=audio.live().latestEnergyNs();
        if(speech>0&&System.nanoTime()-speech<550000000L){decision("defer","microphone still active");retry();return;}
        decision("settle","quiet period elapsed");settle(text);
    }
    void retry(){main.removeCallbacks(confirm);main.postDelayed(confirm,750);}
    void input(String part,boolean done,boolean rpc){
        if(closed||part.isBlank())return;
        if(automatic){decision("skip","automatic worker owns this turn");return;}
        long now=System.nanoTime();
        String text=part;
        if(!done){
            if(submitted||now-changed>6000000000L){
                rtc=side="";settled=submitted=false;edits=0;inject=0;
                if(!question.isEmpty())cancel(now-changed>6000000000L?"transcript gap over six seconds":"new input after submission");
            }
            changed=now;
            if(rpc)text=side+=part;else text=rtc+=part;
        }else if(submitted||settled){decision("ignore final",submitted?"already submitted":"already settled");return;}
        String q=norm(text);
        if(SleepCommand.matches(text)||q.matches("(please )?cancel (the )?(search|task)")){
            main.removeCallbacks(confirm);cancel("sleep or cancel command");rtc=side="";return;
        }
        if(!lookup(q)){decision("no speculative route","no lookup keyword");return;}
        if(done){decision("settle",rpc?"App Server final":"WebRTC final");main.removeCallbacks(confirm);settle(text);return;}
        if(settled){settled=false;}
        if(question.isEmpty()&&q.length()>=32&&q.split(" ").length>=7){
            decision("schedule speculation","lookup keyword with at least seven words and 32 characters");
            long stamp=changed;
            main.postDelayed(()->{
                if(!closed&&!automatic&&!settled&&!submitted&&question.isEmpty()&&changed==stamp)start(rtc.length()>=side.length()?rtc:side);
                else if(!closed)decision("skip scheduled start","new fragment or another route already owns request");
            },250);
        }else decision("wait",question.isEmpty()?"short partial":"request already in progress");
        retry();
    }
    void settle(String text){
        if(submitted||closed)return;
        speech=audio.live().latestEnergyNs();
        log("QUESTION_END_ESTIMATE nsEnd="+speech);
        app.journal.write("settled_question",json("voiceThread",owner,"revision",rev,"text",text));
        String q=norm(text);
        if(!question.isEmpty()&&!q.equals(norm(question))&&edits==0){
            String old=norm(question);
            if(!q.startsWith(old+" ")||q.substring(old.length()).trim().matches(".*\\b(actually|instead|not|except|yesterday|today|tomorrow|last|from|in|on|between|versus|vs|\\d+)\\b.*")||
                    q.length()-old.length()>22){
                edits++;cancel(!q.startsWith(old+" ")?"changed transcript prefix":q.length()-old.length()>22?"extension over 22 characters":"new qualifier, correction or number");
            }
        }
        settled=true;
        if(question.isEmpty())start(text);
        else decision("reuse",q.equals(norm(question))?"normalized request unchanged":edits>0?"revision limit reached":"short extension without qualifier");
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
            app.request("turn/start",json("threadId",worker,"input",new JSONArray().put(json("type","text","text",text,"text_elements",new JSONArray()))))
                .whenComplete((a,b)->main.post(()->{
                    if(b!=null){if(v==rev&&!closed)failed("turn start failed");return;}
                    JSONObject t=a.optJSONObject("turn");
                    if(t!=null&&v==rev)turn=t.optString("id");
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
                if(!question.isEmpty()&&!submitted&&!worker.isEmpty()&&!turn.isEmpty()){
                    decision("interrupt automatic","independent worker has active turn");log("DUPLICATE_INTERRUPT");
                    app.request("turn/interrupt",json("threadId",id,"turnId",t.optString("id")));
                }else{
                    main.removeCallbacks(confirm);
                    cancel("automatic fallback without active independent turn");automatic=true;rtc=side="";speech=audio.live().latestEnergyNs();
                    log("FASTSEARCH_FALLBACK endpointNs="+speech);
                }
            }
            if(m.equals("turn/completed")&&automatic){automatic=false;submitted=true;}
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
        app.request("thread/realtime/appendSpeech",json("threadId",owner,"text",answer))
           .whenComplete((r,e)->log(e==null?"SPEECH_ACCEPTED":"SPEECH_FAILED"));
    }
    void cancel(String reason){
        decision("release",reason);
        if(!question.isEmpty())app.journal.write("release_revision",json("voiceThread",owner,"thread",worker,
            "revision",rev,"interruptRequested",!turn.isEmpty()&&!submitted));
        rev++;
        if(!turn.isEmpty()&&!submitted)app.request("turn/interrupt",json("threadId",worker,"turnId",turn));
        worker=turn=question=answer=line="";urls.clear();
    }
    void close(){closed=true;audio.monitor=null;main.removeCallbacks(confirm);cancel("call closed");}
}
