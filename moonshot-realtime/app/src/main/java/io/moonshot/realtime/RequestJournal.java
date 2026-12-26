package io.moonshot.realtime;

import android.app.*;
import android.content.Context;
import android.view.WindowManager;
import android.widget.*;
import org.json.*;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.*;
import static io.moonshot.realtime.AppServer.json;

/** Private diagnostic journal. Never serialize entire RPCs, credentials, or transport events. */
final class RequestJournal {
    private static final ExecutorService io=Executors.newSingleThreadExecutor();
    private final File dir;
    private final String session=UUID.randomUUID().toString();
    private static File file(File dir,int slot){return new File(dir,"reasoning-"+slot+".jsonl");}
    RequestJournal(Context c){dir=c.getNoBackupFilesDir();write("runtime_started",json());}
    // Only accessed by the log writer. Keys are local App Server identifiers.
    private final java.util.Map<String,JSONObject> threads=new java.util.HashMap<>();
    private final java.util.Map<Integer,JSONObject> requested=new java.util.HashMap<>();
    private final java.util.Map<String,Integer> autoRevision=new java.util.HashMap<>();
    private static final java.util.regex.Pattern secrets=java.util.regex.Pattern.compile(
        "(?i)\\b(?:bearer\\s+|sk-|eyJ[a-z0-9_-]*\\.|ghp_|github_pat_)[a-z0-9._~+/=-]+|"+
        "\\b(?:api[_ -]?key|(?:access|refresh|id)[_ -]?token|password|authorization|cookie|client_secret|x-amz-signature|signature|token)\\b[\\s:=\"']+[^\\s,;]+");
    static String safe(String text){
        return secrets.matcher(text).replaceAll("[redacted]");
    }
    private static Object clean(Object value)throws JSONException{
        if(value instanceof String s)return safe(s);
        if(value instanceof JSONObject j){
            JSONObject copy=new JSONObject();
            for(java.util.Iterator<String> k=j.keys();k.hasNext();){
                String key=k.next();
                copy.put(key,clean(j.opt(key)));
            }
            return copy;
        }
        if(value instanceof JSONArray a){
            JSONArray b=new JSONArray();
            for(int i=0;i<a.length();i++)b.put(clean(a.opt(i)));
            return b;
        }
        return value;
    }
    void write(String name,JSONObject fields){emit(name,()->fields);}
    private void emit(String name,Callable<JSONObject> build){
        long ns=System.nanoTime(),wall=System.currentTimeMillis();
        io.execute(()->{
            try{
                JSONObject fields=build.call();
                if(fields==null||dir==null)return;
                String thread=fields.optString("thread",fields.optString("voiceThread"));
                JSONObject meta=threads.get(thread);
                if(meta!=null){
                    // Attach metadata only to a writer-owned copy. The caller may still read its object.
                    fields=new JSONObject(fields.toString());
                    fields.put("threadInfo",meta);
                }
                File f=file(dir,0);
                if(f.length()>8388608)Files.move(f.toPath(),file(dir,1).toPath(),java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                String line=json("utc",Instant.ofEpochMilli(wall).toString(),"ns",ns,"runtime",session,
                    "event",name,"data",clean(fields)).toString()+"\n";
                try(FileOutputStream out=new FileOutputStream(f,true)){out.write(line.getBytes(StandardCharsets.UTF_8));}
            }catch(Exception e){android.util.Log.w("MoonshotAlexa","REQUEST_LOG_WRITE_FAILED");}
        });
    }
    static String text(JSONArray a){
        StringBuilder b=new StringBuilder();
        if(a!=null)for(int i=0;i<a.length();i++){
            JSONObject x=a.optJSONObject(i);
            if(x!=null&&x.optString("type").matches("text|input_text|output_text"))b.append(x.optString("text"));
        }
        return b.toString();
    }
    private static boolean tracked(String method){
        return method.matches("thread/start|thread/realtime/(start|stop|appendSpeech|appendText)|turn/(start|steer|interrupt)");
    }
    void worker(String owner,String id,int revision,String route,String model,String text){
        emit("worker_dispatch",()->{
            JSONObject info=threads.getOrDefault(id,new JSONObject());
            info.put("model",model).put("revision",revision).put("route",route).put("voiceThread",owner);
            threads.put(id,info);
            return json("thread",id,"text",text,"conversationContext","fresh read-only thread; only the submitted text and configured instructions",
                "fullUpstreamRequest","unobservable");
        });
    }
    void sent(JSONObject m){
        String method=m.optString("method");
        if(!tracked(method))return;
        emit("rpc_flushed",()->{
            JSONObject p=m.optJSONObject("params");if(p==null)return null;
            JSONObject cfg=p.optJSONObject("config");
            int rpc=m.optInt("id");
            String effort=cfg==null?p.optString("effort"):cfg.optString("model_reasoning_effort");
            if(method.equals("thread/start"))requested.put(rpc,json("startRpc",rpc,"requestedModel",p.optString("model"),"requestedEffort",effort));
            JSONObject data=json("rpc",rpc,"method",method,"thread",p.optString("threadId"),
                "turn",p.optString("turnId",p.optString("expectedTurnId")),"requestedModel",p.optString("model"),
                "requestedEffort",effort,"layer","Moonshot to App Server","fullUpstreamRequest","unobservable");
            for(String k:new String[]{"developerInstructions","baseInstructions","prompt","realtimeStartInstructions","includeStartupContext",
                    "clientManagedHandoffs","codexResponseHandoffMode","delegationAckFiller","voice","sandbox","approvalPolicy","ephemeral"})
                if(p.has(k))data.put(k,p.opt(k));
            if(p.has("input"))data.put("text",text(p.optJSONArray("input")));
            if(p.has("text"))data.put("text",p.optString("text"));
            if(p.has("initialItems")){
                JSONArray a=p.optJSONArray("initialItems"),list=new JSONArray();
                if(a!=null)for(int i=0;i<a.length();i++){
                    JSONObject x=a.optJSONObject(i);
                    if(x!=null&&x.has("text"))list.put(json("role",x.optString("role"),"text",x.optString("text")));
                }
                data.put("initialItems",list);
            }
            if(method.endsWith("appendSpeech"))data.put("channel","speakable");
            if(method.endsWith("appendText"))data.put("channel","conversation_item");
            return data;
        });
    }
    void result(int id,String method,JSONObject v,Throwable err){
        if(!tracked(method))return;
        emit("rpc_result",()->{
            JSONObject t=v==null?null:v.optJSONObject("thread"),u=v==null?null:v.optJSONObject("turn");
            String thread=t==null?"":t.optString("id");
            if(method.equals("thread/start")){
                JSONObject meta=requested.remove(id);
                if(meta==null)meta=json("startRpc",id);
                if(!thread.isEmpty()){
                    android.util.Log.i("MoonshotAlexa","THREAD_RPC id="+id+" thread="+thread);
                    meta.put("model",v.optString("model",meta.optString("requestedModel")))
                        .put("effort",v.optString("reasoningEffort",meta.optString("requestedEffort","unknown")));
                    threads.put(thread,meta);
                }
            }
            return json("rpc",id,"method",method,"success",err==null,"thread",thread,"turn",u==null?"":u.optString("id"));
        });
    }
    void rtc(String owner,JSONObject p){
        String type=p.optString("type");
        if(!type.matches("input_transcript.added|turn.done|delegation.created|.*\\.context.appended|conversation.item.input_audio_transcription.completed|response.(output_)?audio_transcript.(delta|done)|input_audio_buffer.speech_(started|stopped)"))return;
        emit("webrtc",()->{
            JSONObject item=p.optJSONObject("item"),t=p.optJSONObject("turn");
            JSONObject o=json("thread",owner,"type",type,"eventId",p.optString("event_id"),"channel",p.optString("channel","unreported"));
            if(item!=null){
                o.put("itemId",item.optString("id")).put("role",item.optString("role"))
                 .put("text",item.optString("text",text(item.optJSONArray("content"))));
                if(item.has("channel"))o.put("channel",item.optString("channel"));
            }
            if(t!=null)o.put("role",t.optString("role")).put("transcript",t.optString("transcript")).put("turn",t.optString("id"));
            for(String k:new String[]{"text","transcript","delta","item_id","delegation_id","response_id"})
                if(p.opt(k) instanceof String)o.put(k,p.optString(k));
            if(type.equals("delegation.created"))o.put("layer","GPT-Live handoff, not upstream model payload");
            return o;
        });
    }
    void event(String m,JSONObject p){
        if (m.equals("thread/tokenUsage/updated")) {
            emit("token_usage",()->{
                JSONObject usage=p.optJSONObject("tokenUsage");
                JSONObject last=usage==null?null:usage.optJSONObject("last");
                if(last==null)return null;
                long input=last.optLong("inputTokens",-1), cached=last.optLong("cachedInputTokens",-1);
                android.util.Log.i("MoonshotAlexa","CACHE_USAGE thread="+p.optString("threadId")+" turn="+p.optString("turnId")
                        +" input="+input+" cached="+cached+" uncached="+(cached>=0&&input>=cached?input-cached:-1));
                return json("thread",p.optString("threadId"),"turn",p.optString("turnId"),
                        "input",input,"cached",cached,"uncached",cached>=0&&input>=cached?input-cached:-1);
            });
            return;
        }
        if(!m.matches("thread/realtime/(transcript/(delta|done)|item/completed)|turn/(started|completed)|item/(started|completed|agentMessage/delta)"))return;
        emit(m,()->{
            JSONObject t=p.optJSONObject("turn"),i=p.optJSONObject("item");
            String thread=p.optString("threadId"),turn=p.optString("turnId",t==null?"":t.optString("id"));
            JSONObject o=json("thread",thread,"turn",turn);
            if(m.startsWith("turn/")){
                JSONObject meta=threads.get(thread);
                if(m.equals("turn/started")&&meta!=null&&!meta.has("voiceThread")){
                    int n=autoRevision.merge(thread,1,Integer::sum);
                    meta.put("route","automatic").put("revision",n).put("conversationContext","managed by App Server; upstream history unobservable");
                }
                return o.put("status",t==null?"":t.optString("status"));
            }
            if(m.contains("/transcript/")||m.equals("item/agentMessage/delta"))
                return o.put("role",p.optString("role",m.startsWith("item/")?"assistant":""))
                    .put("itemId",p.optString("itemId")).put("text",p.optString("delta",p.optString("text")));
            if(i==null)return null;
            String type=i.optString("type");o.put("type",type).put("itemId",i.optString("id"));
            if(type.equals("webSearch")){
                JSONObject a=i.optJSONObject("action");JSONArray results=i.optJSONArray("results"),sources=new JSONArray();
                if(results!=null)for(int j=0;j<results.length();j++){
                    JSONObject x=results.optJSONObject(j);if(x==null)continue;
                    sources.put(json("title",x.optString("title"),"domain",x.optString("domain"),"url",x.optString("url"),
                        "reference",x.optString("ref_id"),"published",x.optString("published_at")));
                }
                if(a!=null)for(String k:new String[]{"type","query","queries","url","pattern"})if(a.has(k))o.put("action_"+k,a.opt(k));
                return o.put("sourcesReported",results!=null).put("sources",sources);
            }
            if(type.equals("transcriptSegment")||type.equals("agentMessage")||type.equals("userMessage"))
                return o.put("role",i.optString("role")).put("phase",i.optString("phase"))
                    .put("text",i.optString("text",text(i.optJSONArray("content"))));
            return null;
        });
    }
    static final int EXPORT=7821;
    static void export(Activity a,android.net.Uri uri){
        File dir=a.getNoBackupFilesDir();
        io.execute(()->{
            String status="Request log exported";
            try(OutputStream out=a.getContentResolver().openOutputStream(uri,"wt")){
                if(out==null)throw new IOException();
                for(int i=1;i>=0;i--){File f=file(dir,i);if(f.exists())Files.copy(f.toPath(),out);}
            }catch(Exception e){status="Request log export failed";}
            String message=status;
            a.runOnUiThread(()->Toast.makeText(a,message,Toast.LENGTH_SHORT).show());
        });
    }
    static void show(Activity a){
        File dir=a.getNoBackupFilesDir();
        if(dir==null)return;
        io.execute(()->{
            StringBuilder b=new StringBuilder();
            try{
                for(int i=0;i<2&&b.length()<60000;i++){
                    File f=file(dir,i);if(!f.exists())continue;
                    var lines=Files.readAllLines(f.toPath(),StandardCharsets.UTF_8);
                    for(int j=lines.size()-1;j>=0&&b.length()<60000;j--){
                        try{
                            JSONObject r=new JSONObject(lines.get(j));
                            b.append(r.optString("utc")).append("  ").append(r.optString("event")).append("\n")
                                .append(r.optJSONObject("data").toString(1)).append("\n\n");
                        }catch(JSONException ignored){}
                    }
                }
            }catch(IOException e){b.append("Unable to read request log.");}
            a.runOnUiThread(()->{
                if(a.isFinishing()||a.isDestroyed())return;
                TextView text=new TextView(a);text.setPadding(28,12,28,12);text.setTextSize(13);
                text.setText(b.length()==0?"No requests recorded.":b.toString());
                ScrollView scroll=new ScrollView(a);scroll.addView(text);
                AlertDialog dialog=new AlertDialog.Builder(a).setTitle("Recent requests · UTC · newest first")
                    .setNegativeButton("Export JSONL",(d,w)->a.startActivityForResult(new android.content.Intent(android.content.Intent.ACTION_CREATE_DOCUMENT)
                        .addCategory(android.content.Intent.CATEGORY_OPENABLE).setType("application/octet-stream")
                        .putExtra(android.content.Intent.EXTRA_LOCAL_ONLY,true)
                        .putExtra(android.content.Intent.EXTRA_TITLE,"Moonshot-requests-"+System.currentTimeMillis()+".jsonl"),EXPORT))
                    .setView(scroll).setPositiveButton("Close",null)
                    .setNeutralButton("Clear log",(d,w)->new AlertDialog.Builder(a).setMessage("Delete all saved request logs?")
                        .setNegativeButton("Cancel",null).setPositiveButton("Delete",(dd,ww)->io.execute(()->{
                            boolean ok=true;
                            for(int i=0;i<2;i++){File f=file(dir,i);if(f.exists()&&!f.delete())ok=false;}
                            String msg=ok?"Request log cleared":"Could not clear request log";
                            a.runOnUiThread(()->Toast.makeText(a,msg,Toast.LENGTH_SHORT).show());
                        })).show()).create();
                dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
                dialog.show();
            });
        });
    }
}
