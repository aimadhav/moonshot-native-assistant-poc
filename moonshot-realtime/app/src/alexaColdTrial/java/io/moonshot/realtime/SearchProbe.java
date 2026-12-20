package io.moonshot.realtime;

import android.app.Instrumentation;
import android.os.Bundle;
import org.json.JSONArray;
import org.json.JSONObject;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import static io.moonshot.realtime.AppServer.json;

public final class SearchProbe extends Instrumentation {
    private final Bundle report = new Bundle();
    @Override public void onCreate(Bundle args) { start(); }

    @Override public void onStart() {
        int status = 1;
        var queue = new LinkedBlockingQueue<JSONObject>();
        try (AppServer app = new AppServer(getTargetContext(), (method, params) -> {
            if (method.equals("item/completed") || method.equals("turn/completed") ||
                    method.equals("item/started"))
                queue.offer(json("method", method, "params", params));
        })) {
            app.ready.get(25, TimeUnit.SECONDS);
            report.putString("stage", "account");
            if (!ConversationService.isPlus(app.request("account/read", json("refreshToken", false)).get())
                    || !ConversationService.includedUsage(app.request("account/rateLimits/read", json()).get()))
                throw new IllegalStateException();
            report.putString("stage", "thread");
            JSONObject result = app.request("thread/start", ConversationService.delegationThread(getTargetContext())).get();
            report.putString("model", result.optString("model"));
            String thread = result.getJSONObject("thread").getString("id");
            report.putString("stage", "turn");
            app.request("turn/start", json("threadId", thread, "input", new JSONArray().put(json("type","text",
                    "text","Search the web for the latest news about Nvidia and tell me the source.",
                    "text_elements",new JSONArray())))).get();
            int searches = 0;
            int sources = 0;
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(80);
            while (System.nanoTime() < until) {
                JSONObject event = queue.poll(1, TimeUnit.SECONDS);
                if (event == null) continue;
                JSONObject params = event.getJSONObject("params");
                if (!thread.equals(params.optString("threadId"))) continue;
                if ("turn/completed".equals(event.getString("method"))) {
                    String state = params.getJSONObject("turn").getString("status");
                    report.putString("stage", state);
                    report.putInt("searches", searches);
                    report.putInt("sources", sources);
                    if ("completed".equals(state) && sources > 0 && report.getBoolean("answered")) status = 0;
                    break;
                }
                JSONObject item = params.getJSONObject("item");
                String type = item.optString("type");
                if (event.getString("method").equals("item/started")) {
                    report.putString("started",report.getString("started","") + " " + type);
                    continue;
                }
                if ("webSearch".equals(item.optString("type"))) {
                    searches++;
                    JSONArray results = item.optJSONArray("results");
                    if (results != null) for (int i=0; i<results.length(); i++) {
                        String url = results.getJSONObject(i).optString("url");
                        if (url.startsWith("https://")) {
                            if (sources++ == 0) report.putString("firstHost", android.net.Uri.parse(url).getHost());
                        }
                    }
                } else if ("agentMessage".equals(item.optString("type"))) {
                    String answer = item.optString("text").replaceAll("[\\r\\n]+"," ");
                    report.putBoolean("answered", !answer.isBlank());
                }
            }
        } catch (Exception error) {
            report.putString("failure", error.getClass().getSimpleName());
        }
        finish(status, report);
    }
}
