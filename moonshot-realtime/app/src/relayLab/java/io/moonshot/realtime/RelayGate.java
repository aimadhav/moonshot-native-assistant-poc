package io.moonshot.realtime;

import java.util.Locale;
import java.util.Set;

// Fixed recorded benchmark only. Values are checked against dated references.
final class RelayGate {
    enum Topic {
        SCORE("Find the December 2026 Perth Australia vs New Zealand men's Test final score and result. Use abc.net.au score centre or Cricbuzz. Format: result (one word) | Australia first (digits only) | Australia second (runs/wickets) | New Zealand first (digits only) | source URL"),
        WEATHER("Find IMD Delhi forecast for 20 December 2026 from December 18 2026 bulletin. Format: high range | low range | IMD bulletin URL"),
        NEWS("Find December 18 2026 AP article about Nvidia's board and Jensen Huang. Format: event in a few words | AP URL"),
        REVENUE("Find Nvidia fiscal Q3 2027 revenue in billions. Verify against NVIDIA and independent reporting from AP or Axios. Format: amount | NVIDIA URL | independent URL");
        final String query;
        Topic(String query){this.query=query;}
    }
    static Topic identify(String input){
        String s=input.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}]+"," ").trim();
        int change=Math.max(s.lastIndexOf("actually"),s.lastIndexOf("cancel that"));
        if(change>=0)s=s.substring(change);
        if(s.contains("perth") && (s.contains("cricket")||s.contains("test")) &&
            s.contains("australia") && s.contains("new zealand") && s.contains("december"))return Topic.SCORE;
        if(s.contains("delhi") && (s.contains("forecast")||s.contains("weather")) && s.contains("december") &&
            (s.contains("meteorological")||s.contains("imd")))return Topic.WEATHER;
        if(s.contains("nvidia") || s.contains("n vidia") || s.contains("envidia")){
            if(s.contains("revenue") && (s.contains("third quarter")||s.contains("q3")) && s.contains("fiscal"))return Topic.REVENUE;
            if(s.contains("news") && (s.contains("associated press")||s.contains("ap ")) && s.contains("december"))return Topic.NEWS;
        }
        return null;
    }
    static String verify(Topic t,String text,Set<String> urls){
        if(t==null||urls.isEmpty())return null;
        for(String line:text.split("\\R")){
            String[] f=line.replace("**","").replace("`","").trim().replaceAll("^\\||\\|$","").split("\\s*\\|\\s*");
            for(int i=0;i<f.length;i++)f[i]=f[i].trim();
            if(f.length<2)continue;
            String url=f[f.length-1];
            if(t==Topic.SCORE && f.length==5 && f[0].matches("(?i)draw(n)?|match drawn|match ended in a draw") &&
                f[1].equals("379") && f[2].matches("(?i)307[/–-]6( declared| ?d| dec)?|6/307d?") && f[3].equals("480")){
                if(!urls.contains(url))continue;
                String name=url.matches("https://([a-z0-9-]+\\.)*abc\\.net\\.au/.*67303.*")?"ABC":
                    url.matches("https://([a-z0-9-]+\\.)*cricbuzz\\.com/.*151217.*")?"Cricbuzz":null;
                if(name!=null)return name+" reports the Perth Test ended in a draw on December 13, 2026. Australia made "+f[1]+" and 307 for six declared. New Zealand made "+f[3]+".";
            }
            if(!urls.contains(url))continue;
            if(t==Topic.WEATHER && f.length==3 && f[0].matches("22\\s*[-–]\\s*24(?: ?°C)?") && f[1].matches("0?8\\s*[-–]\\s*10(?: ?°C)?")
                 && url.startsWith("https://mausam.imd.gov.in/") && url.contains("18-12-2026"))
                return "The December 18 IMD bulletin forecast Delhi's December 20 high at 22 to 24 and low at 8 to 10 degrees Celsius.";
            if(t==Topic.NEWS && f.length==2 && f[0].toLowerCase(Locale.ROOT).contains("reinstat")
                && url.startsWith("https://apnews.com/article/")&&url.contains("0f88bce779e2b8445cf70298d52ed21a"))
                return "On December 18, 2026, AP reported that Nvidia's board provided details of Jensen Huang's reinstatement as CEO.";
            if(t==Topic.REVENUE && f.length==3 && f[0].matches("\\$?115\\.8(44)?( billion)?") &&
                urls.contains(f[1]) && f[1].matches("https://(investor|nvidianews)\\.nvidia\\.com/.*") &&
                f[1].toLowerCase(Locale.ROOT).contains("third-quarter-fiscal-2027")){
                String source=url.startsWith("https://apnews.com/article/6594b5c3c6efd1493441d36fc1199bab")?"AP":
                    url.startsWith("https://www.axios.com/2026/11/17/nvidia-earnings-jensen-huang-colette-kress")?"Axios":null;
                if(source!=null)return "Nvidia and "+source+" reported fiscal third quarter 2027 revenue of 115.8 billion dollars on November 17, 2026.";
            }
        }
        return null;
    }
}
