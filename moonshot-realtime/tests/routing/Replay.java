package io.moonshot.realtime;
import android.os.Handler;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import static io.moonshot.realtime.AppServer.json;

class RequestJournal {
    void write(String name,JSONObject o){
        if(name.equals("decision")&&o.optString("action").equals("reuse"))emit("reuse",o.optString("reason"));
        if(name.equals("relay")&&o.optString("event").startsWith("SCHEDULE "))emit("schedule",o.optString("event"));
    }
    static String text(JSONArray a){return a.optJSONObject(0).optString("text");}
    static void emit(String name,String s){
        System.out.println(Handler.now+"\t"+name+"\t"+Base64.getEncoder().encodeToString(s.getBytes(java.nio.charset.StandardCharsets.UTF_8)));
    }
    void worker(String owner,String id,int v,String route,String model,String text){emit(route,text);}
}
class RtpDiagnostic {LiveRelay monitor; RtpDiagnostic live(){return this;}long latestEnergyNs(){return 1;}String energyTrace(){return "";}}
class AppServer {
    int serial;RequestJournal journal=new RequestJournal();
    static JSONObject json(Object... a){JSONObject o=new JSONObject();for(int j=0;j<a.length;j+=2)o.put((String)a[j],a[j+1]);return o;}
    CompletableFuture<JSONObject> request(String m,JSONObject p){
        if(m.equals("thread/start"))serial++;
        if(m.equals("turn/interrupt"))RequestJournal.emit("interrupt",p.optString("threadId"));
        if(m.equals("thread/realtime/appendSpeech"))RequestJournal.emit("append",p.optString("text"));
        return CompletableFuture.completedFuture(json("thread",json("id","worker"+serial),"turn",json("id","W"+serial)));
    }
}
public class Replay {
    public static void main(String[] args)throws Exception{
        var h=new Handler();
        var app=new AppServer();
        var relay=new LiveRelay(app,h,"voice",new RtpDiagnostic(),json("model","test"));
        try(var reader=new BufferedReader(new InputStreamReader(System.in))){
            String line;
            while((line=reader.readLine())!=null){
                String[] f=line.split("\t",-1);
                h.advance(Long.parseLong(f[0]));
                String part=new String(Base64.getDecoder().decode(f[2]),java.nio.charset.StandardCharsets.UTF_8);
                switch(f[1]){
                    case "rtc" -> relay.rtc(json("type","input_transcript.added","item",json("text",part)));
                    case "rpc","finalrpc" -> relay.event("thread/realtime/transcript/"+(f[1].equals("rpc")?"delta":"done"),json("threadId","voice","role","user","delta",part,"text",part));
                    case "final" -> relay.rtc(json("type","turn.done","turn",json("role","user","transcript",part)));
                    case "handoff" -> relay.rtc(json("type","delegation.created","item",json("content",new JSONArray().put(json("type","input_text","text",part)))));
                    case "begin","end" -> relay.event(f[1].equals("begin")?"turn/started":"turn/completed",json("threadId","voice","turn",json("id",part)));
                    case "result" -> {
                        // A synthetic sourced answer, never a network request. Exercises state reset only.
                        String id="worker"+part;
                        relay.event("item/completed",json("threadId",id,"item",json("type","webSearch","results",new JSONArray().put(json("url","https://example.org")))));
                        relay.event("item/completed",json("threadId",id,"item",json("type","agentMessage","text","Result "+part+". | https://example.org")));
                        relay.event("turn/completed",json("threadId",id));
                    }
                    default -> throw new IllegalArgumentException(f[1]);
                }
            }
        }
        relay.close();
    }
}
