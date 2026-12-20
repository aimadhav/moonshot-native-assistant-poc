package android.os;
import java.util.*;
public class Handler {
    public static long now;
    private final TreeMap<Long,List<Runnable>> timers=new TreeMap<>();
    public void post(Runnable job){job.run();}
    public void postDelayed(Runnable job,long ms){timers.computeIfAbsent(now+ms,k->new ArrayList<>()).add(job);}
    public void removeCallbacks(Runnable job){for(var jobs:timers.values())jobs.remove(job);}
    public void advance(long t){
        while(!timers.isEmpty()&&timers.firstKey()<=t){
            now=timers.firstKey();
            for(var task:timers.pollFirstEntry().getValue())task.run();
        }
        now=t;
    }
}
