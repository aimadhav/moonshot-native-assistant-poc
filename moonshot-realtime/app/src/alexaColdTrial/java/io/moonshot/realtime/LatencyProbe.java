package io.moonshot.realtime;

import android.app.Instrumentation;
import android.os.*;
import org.json.*;
import java.util.*;
import java.util.concurrent.*;
import static io.moonshot.realtime.AppServer.json;

public final class LatencyProbe extends Instrumentation {
    static final String[] Q = {
        "Search the web for the latest Australia vs New Zealand men's Test cricket score in Perth. State live or final, score, date and source.",
        "Search the web for today's weather forecast in New Delhi, India. Give date, high and low in Celsius and source.",
        "Search the web for the latest Nvidia news. Give one dated headline and source.",
        "Search the web and check two independent sources for Nvidia's most recently reported quarterly revenue. Give fiscal quarter, revenue and both sources.",
        "Search the web for the latest Nvidia news. Give one dated headline and source."
    };
    static final String SHORT = "For factual requests use live web search. Start immediately. Use one focused lookup if sufficient. Verify date and match status. Search again if needed for accuracy or requested sources. Return the fact first in one short sentence with date and sources. If uncertain say so. No preamble. No commands or file access.";
    final Bundle report = new Bundle();
    final LinkedBlockingQueue<JSONObject> queue = new LinkedBlockingQueue<>();
    final List<String> timing = new CopyOnWriteArrayList<>();
    Bundle args;
    long epoch;
    AppServer app;
    String phase = "start";
    static long ms(){return System.nanoTime()/1000000;}
    @Override public void onCreate(Bundle args){this.args=args; start();}
    void emit(String key,Object value){
        Bundle b = new Bundle(); b.putString(key,String.valueOf(value)); sendStatus(2,b);
    }
    void boot() throws Exception {
        epoch=ms();
        app=new AppServer(getTargetContext(),(method,p)->{
            if (method.matches("item/(started|completed|agentMessage/delta)|thread/tokenUsage/updated|turn/completed|thread/realtime/(sdp|transcript/done|error|closed)"))
                queue.offer(json("m",method,"p",p,"t",ms()));
        },s->timing.add((ms()-epoch)+" "+s));
        app.ready.get(25,TimeUnit.SECONDS);
        emit("bootMs",ms()-epoch);
    }
    JSONObject rpc(String m,JSONObject p)throws Exception { phase=m;return app.request(m,p).get(28,TimeUnit.SECONDS); }
    void check()throws Exception {
        if(!ConversationService.isPlus(rpc("account/read",json("refreshToken",false))))throw new Exception("login");
        JSONObject usage=rpc("account/rateLimits/read",json());
        if(!ConversationService.includedUsage(usage))throw new Exception("quota");
        JSONObject limits=usage.has("rateLimitsByLimitId")?usage.getJSONObject("rateLimitsByLimitId").getJSONObject("codex"):usage.getJSONObject("rateLimits");
        for(String key:List.of("primary","secondary")){
            JSONObject window=limits.optJSONObject(key);
            if(window!=null){
                emit(key,window.optInt("usedPercent"));
                if(window.optInt("usedPercent")>=95) {phase="reserve";throw new Exception();}
            }
        }
    }
    void network() throws Exception {
        phase="network";
        String host="chatgpt.com";
        long t=ms();
        var ip=java.net.InetAddress.getByName(host);
        long dns=ms();
        try(var socket=new java.net.Socket()){
            socket.connect(new java.net.InetSocketAddress(ip,443),6000);
            long tcp=ms();
            var factory=(javax.net.ssl.SSLSocketFactory)javax.net.ssl.SSLSocketFactory.getDefault();
            try(var ssl=(javax.net.ssl.SSLSocket)factory.createSocket(socket,host,443,true)){
                var params=ssl.getSSLParameters();params.setEndpointIdentificationAlgorithm("HTTPS");ssl.setSSLParameters(params);
                ssl.setSoTimeout(7000);ssl.startHandshake();
                emit("control",json("dns",dns-t,"tcp",tcp-dns,"tls",ms()-tcp));
            }
        }
    }
    void screen(String model,String effort,boolean simple,int delay,int count,boolean same)throws Exception{
        String thread=null;
        for(int i=0;i<count;i++){
            if(i>0){
                if("yes".equals(args.getString("cold"))){app.close();boot();thread=null;}
                check();
            }
            timing.clear();queue.clear();
            long start=ms();
            JSONObject row=json("q",i,"start",start-epoch,"delay",delay,"model",model,"simple",simple);
            if(!same || thread==null){
                JSONObject config=ConversationService.delegationThread(getTargetContext());
                config.put("model",model);
                if(simple)config.put("developerInstructions",SHORT);
                if(!effort.equals("default"))config.getJSONObject("config").put("model_reasoning_effort",effort);
                JSONObject r=rpc("thread/start",config);
                thread=r.getJSONObject("thread").getString("id");
                row.put("effort",r.optString("reasoningEffort")).put("actual",r.optString("model"));
                row.put("threadMs",ms()-start);
                Thread.sleep(delay);
            }
            long t=ms();row.put("sent",t-epoch);
            String question=Q[i%5];
            if("yes".equals(args.getString("current")) && i%5==4)
                question="Search the web for the current Australia versus New Zealand men's Test score in Adelaide, live or final. Give innings, time and source.";
            rpc("turn/start",json("threadId",thread,"input",new JSONArray().put(json("type","text","text",question,"text_elements",new JSONArray()))));
            row.put("ack",ms()-t);
            long begin=0;JSONArray searches=new JSONArray();row.put("search",searches);
            boolean done=false;
            while(ms()-t<90000){
                JSONObject e=queue.poll(1,TimeUnit.SECONDS); if(e==null)continue;
                JSONObject p=e.getJSONObject("p");
                if(!thread.equals(p.optString("threadId")))continue;
                String m=e.getString("m");long at=e.getLong("t")-t;
                if(m.equals("turn/completed")){
                    row.put("end",at).put("status",p.getJSONObject("turn").optString("status"));done=true;break;
                }
                if(m.equals("thread/tokenUsage/updated")){
                    JSONObject u=p.getJSONObject("tokenUsage").optJSONObject("last");if(u!=null)row.put("tokens",u);continue;
                }
                if(m.equals("item/agentMessage/delta")){
                    if(!row.has("firstDelta"))row.put("firstDelta",at);
                    if(searches.length()>0 && !row.has("postSearchDelta"))row.put("postSearchDelta",at);
                    continue;
                }
                JSONObject item=p.optJSONObject("item");if(item==null)continue;
                if(item.optString("type").equals("webSearch")){
                    if(m.equals("item/started"))begin=at;
                    else {
                        JSONArray results=item.optJSONArray("results");
                        JSONArray urls=new JSONArray();
                        if(results!=null)for(int j=0;j<Math.min(3,results.length());j++){
                            String url=results.getJSONObject(j).optString("url").split("[?#]")[0];
                            if(url.startsWith("https://"))urls.put(url);
                        }
                        searches.put(json("start",begin,"end",at,"urls",urls));
                    }
                } else if(m.equals("item/completed")&&item.optString("type").equals("agentMessage")){
                    String text=item.optString("text").replaceAll("\\s+"," ");
                    row.put("answer",text.substring(0,Math.min(480,text.length()))).put("message",at);
                }
            }
            row.put("trace",new JSONArray(timing));emit("row",row);
            if(!done || !"completed".equals(row.optString("status")))throw new Exception();
        }
    }
    @Override public void onStart(){
        int code=1;
        try{
            boot();check();
            String mode=args.getString("mode","catalog");
            JSONArray models=rpc("model/list",json("limit",100)).getJSONArray("data");
            String model=args.getString("model","gpt-5.6-luna");
            String effort=args.getString("effort","default");
            boolean valid=false;
            for(int j=0;j<models.length();j++){
                JSONObject m=models.getJSONObject(j);
                String name=m.optString("model");
                JSONArray efforts=m.optJSONArray("supportedReasoningEfforts");
                List<String> levels=new ArrayList<>();
                if(efforts!=null)for(int k=0;k<efforts.length();k++)levels.add(efforts.getJSONObject(k).optString("reasoningEffort"));
                if(name.equals(model)&&(levels.contains(effort)||"default".equals(effort)))valid=true;
                if("catalog".equals(mode))emit("model",name+" "+m.optString("defaultReasoningEffort")+" "+levels);
            }
            if("catalog".equals(mode)){for(int i=0;i<5;i++)network();}
            else if("audio".equals(mode)||"delegate".equals(mode))audio();
            else if(valid && "screen".equals(mode))screen(model,effort,"yes".equals(args.getString("short")),Math.min(8000,Integer.parseInt(args.getString("delay","0"))),Math.min(10,Integer.parseInt(args.getString("count","5"))),"yes".equals(args.getString("same")));
            else throw new Exception();
            code=0;
        } catch(Exception e){ report.putString("failure",phase+" "+e.getClass().getSimpleName());}
        finally{if(app!=null)app.close();finish(code,report);}
    }
    void audio() throws Exception {
        boolean delegate="delegate".equals(args.getString("mode"));
        var context=getTargetContext();
        var main=new Handler(Looper.getMainLooper());
        var voice=rpc("thread/realtime/listVoices",json()).getJSONObject("voices").getString("defaultV1");
        int count=Math.min(5,Integer.parseInt(args.getString("count","1")));
        for(int i=0;i<(delegate?1:count);i++){
            if(i>0)check();
            queue.clear();
            var feed=new RtpDiagnostic(new byte[RtpDiagnostic.CLIP_BYTES],"","",context.getCacheDir(),1);
            var offer=new CompletableFuture<String>();var connected=new CompletableFuture<Boolean>();
            var call=new RtcCall(context,main,offer::complete,s->{if(s.equals("CONNECTED"))connected.complete(true);},v->{},0,feed,v->{},v->{});
            long start=ms();
            try{
                runOnMainSync(call::start);
                JSONObject cfg=ConversationService.delegationThread(context);
                if(delegate && "yes".equals(args.getString("short"))){
                    cfg.put("developerInstructions",SHORT);
                    cfg.getJSONObject("config").put("model_reasoning_effort","low");
                }
                String thread=rpc("thread/start",cfg).getJSONObject("thread").getString("id");
                String prompt="Wait silently for a fact in text. Speak only the supplied fact verbatim once. Never delegate.";
                if(delegate) prompt="Delegate every user question to Codex for web search exactly once. Wait silently until a verified answer arrives. Say only the answer and source, briefly, fact first.";
                rpc("thread/realtime/start",json("threadId",thread,"version","v3","outputModality","audio","voice",voice,"model","gpt-live-1-codex",
                    "includeStartupContext",false,"clientManagedHandoffs",!delegate,"delegationAckFiller",false,
                    "prompt",prompt,"realtimeStartInstructions",prompt,
                    "transport",json("type","webrtc","sdp",offer.get(10,TimeUnit.SECONDS))));
                while(ms()-start<20000){
                    JSONObject e=queue.poll(1,TimeUnit.SECONDS);
                    if(e!=null && e.getString("m").endsWith("/sdp")){
                        String sdp=e.getJSONObject("p").getString("sdp");
                        runOnMainSync(()->call.answer(sdp,new byte[0]));break;
                    }
                }
                connected.get(10,TimeUnit.SECONDS);
                long established=ms();
                runOnMainSync(()->{call.enableMicrophone();feed.arm();});
                Thread.sleep(600);
                if(delegate){
                    emit("setup",established-start);
                    for(int k=0;k<count;k++){
                        if(k>0)check();
                        var tags=new ConcurrentHashMap<String,Long>();
                        queue.clear();feed.resetPlaybackProbe();
                        long base=ms();
                        call.probeEvent=type->tags.putIfAbsent(type,ms()-base);
                        rpc("thread/realtime/appendText",json("threadId",thread,"role","user","text",Q[k]));
                        JSONObject result=json("q",k,"start",base-epoch);
                        JSONArray searches=new JSONArray();
                        long lastStart=0;
                        while(ms()-base<75000){
                            if(result.has("end") && ms()-base>result.optLong("end")+18000)break;
                            JSONObject e=queue.poll(250,TimeUnit.MILLISECONDS);if(e==null)continue;
                            JSONObject p=e.getJSONObject("p");long at=e.getLong("t")-base;
                            String method=e.getString("m");
                            JSONObject item=p.optJSONObject("item");
                            if(item!=null && "webSearch".equals(item.optString("type"))){
                                if(method.equals("item/started"))lastStart=at;
                                else searches.put(json("start",lastStart,"end",at));
                            }
                            if(method.equals("item/agentMessage/delta")&&!result.has("delta"))result.put("delta",at);
                            if(method.equals("turn/completed"))result.put("end",at);
                            if(method.endsWith("/transcript/done")&&"assistant".equals(p.optString("role"))){
                                if (!tags.containsKey("delegation.context.appended") || !result.has("end")) {
                                    result.put("earlySpeech",at);
                                    continue;
                                }
                                String answer=p.optString("text");
                                result.put("spoken",answer.substring(0,Math.min(240,answer.length()))).put("spokenDone",at);
                                if(result.has("end")||!tags.containsKey("delegation.created"))break;
                            }
                            if(result.has("end")&&at>result.optLong("end")+12000)break;
                        }
                        Thread.sleep(900);
                        emit("delegated",result.put("events",new JSONObject(tags)).put("search",searches)
                            .put("audio",feed.firstAudioNs()==0?-1:feed.firstAudioNs()/1000000-base).put("trace",new JSONArray(timing)));
                        timing.clear();
                        if(!result.has("end") || !result.has("spoken") || searches.length()==0)break;
                    }
                    rpc("thread/realtime/stop",json("threadId",thread));return;
                }
                long inject=ms();
                rpc("thread/realtime/appendText",json("threadId",thread,"role","user","text","Say exactly: Paris is the capital of France."));
                long ack=ms();
                boolean match=false;
                while(ms()-inject<12000){
                    JSONObject e=queue.poll(200,TimeUnit.MILLISECONDS);
                    if(e!=null && e.getString("m").endsWith("/transcript/done")){
                        var p=e.getJSONObject("p");
                        if("assistant".equals(p.optString("role"))){
                            match=p.optString("text").toLowerCase(Locale.ROOT).contains("paris is the capital of france");break;
                        }
                    }
                }
                Thread.sleep(800);
                emit("audio",json("setup",established-start,"injectedMs",inject-epoch,"ack",ack-inject,"decoded",feed.firstAudioNs()==0?-1:feed.firstAudioNs()/1000000-inject,"match",match));
                rpc("thread/realtime/stop",json("threadId",thread));
                if(feed.firstAudioNs()==0)break;
            } finally {runOnMainSync(call::close);}
        }
    }
}
