package io.moonshot.realtime;

import java.util.*;
import java.util.regex.*;

/**
 * Conservative on-device parsing. Only the current question and one completed
 * turn are used. Unrecognised requests remain on the normal voice path.
 */
final class LookupIntent {
    static final int HOLD_MS=480;
    final String kind,subject,period,scope,context;
    LookupIntent(String kind,String subject,String period,String scope,String context){
        this.kind=kind;this.subject=subject;this.period=period;this.scope=scope;this.context=context;
    }
    String key(){return kind+" / "+subject+" / "+period+" / "+scope;}
    String request(String text){
        return context.isEmpty()?text:"Previous lookup topic (context only): "+context+"\nCurrent question: "+text;
    }
    String change(LookupIntent next){
        if(next==null)return "intent incomplete or unsupported";
        if(!kind.equals(next.kind))return "lookup changed";
        if(!subject.equals(next.subject))return "entity changed";
        if(!period.equals(next.period))return "time changed";
        if(!scope.equals(next.scope)||!context.equals(next.context))return "requested detail changed";
        return "";
    }
    static String norm(String s){
        return s.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{M}\\p{N}]+"," ").trim();
    }
    private static final Pattern DATE=Pattern.compile("\\b(?:(?:last|next|this) (?:week|month|year|season)|right now|today|yesterday|tomorrow|tonight|(?:\\d{1,2} )?(?:january|february|march|april|may|june|july|august|september|october|november|december)(?: \\d{1,2}(?:st|nd|rd|th)?)?|(?:19|20)\\d\\d)\\b");
    private static final Pattern REGION=Pattern.compile("\\b(?:sri lanka|new zealand|south africa|west indies|united states|united kingdom|india|australia|england|pakistan|bangladesh|afghanistan|ireland|france|germany|canada|japan|brazil|china|nepal|spain|zimbabwe|scotland|netherlands|usa|uk)\\b");
    private static final Pattern COMPANY=Pattern.compile("\\b(?:nvidia|google|openai|microsoft|apple|meta|anthropic|amazon|tesla|samsung|intel|amd|qualcomm|adobe|netflix|xai|deepmind)\\b");
    private static final Pattern PERSON=Pattern.compile("\\b\\p{Lu}[\\p{Ll}]{1,}(?:[-']\\p{L}+)?(?: +\\p{Lu}\\p{Ll}+(?:[-']\\p{L}+)?)\\b");
    private static final Pattern MORE=Pattern.compile("\\b(?:other|remaining|rest of(?: the)?|previous|first|second|third|last) (?:odis?|games?|match(?:es)?|tests?)\\b");
    private static final Pattern DETAIL=Pattern.compile("\\b(?:first|second|third|fourth|fifth|1st|2nd|3rd|4th|5th|final|semi final|quarter final|full scorecard|batting|bowling|wickets|highlights|lineup|injury|injuries|independent sources|stock price|earnings|share price|revenue|resignation|reinstatement|export controls|tariffs|patents|release date|pricing|availability|features|from reuters|from ap|in hindi|in english)\\b");
    private static final Pattern TAIL=Pattern.compile("\\b(?:and|or|about|between|from|by|versus|vs|that was|in|on|for|during|related to|instead of|except|rather than|actually|no|not|last|next|the|sri|new|south|united)$");
    private static final Pattern CORRECTION=Pattern.compile("\\b(?:actually|cancel that|i meant|i mean|rather than|instead of|sorry i meant)\\b");
    private static String parts(Pattern p,String text){
        LinkedHashSet<String> found=new LinkedHashSet<>();
        Matcher m=p.matcher(text);while(m.find())found.add(m.group());
        return String.join(", ",found);
    }
    static boolean stop(String text){
        String q=norm(text);
        return SleepCommand.matches(text)||q.matches("(?:(?:ok|okay|great|thanks|please) )*(?:go to sleep(?: now)?|cancel (?:the )?(?:task|search))");
    }
    private static String name(String text){
        Matcher m=PERSON.matcher(text);
        while(m.find()){
            String s=norm(m.group());
            if(!REGION.matcher(s).find()&&!s.matches("world cup|test match|prime minister|what about|tell me|could you|can you|the .*|.* (?:news|cup|series|test|results|match|model)"))return s;
        }
        return "";
    }
    static LookupIntent parse(String text,LookupIntent previous){
        String q=norm(text);
        if(q.matches(".*\\b(?:repeat|say that again|you just said|you (?:already )?told me|remind me what you|what did (?:i|you) (?:say|ask)|summarize|recap|translate|read back)\\b.*"))return null;
        if(q.isEmpty()||stop(q)||q.matches(".*\\b(?:don t|do not|never|no need to|stop|cancel) (?:look|search|check|fetch|tell|research).*"))return null;
        Matcher fix=CORRECTION.matcher(q);
        int cut=0;while(fix.find())cut=fix.end();
        if(cut>0){
            String tail=q.substring(cut).trim();
            if(tail.isEmpty())return null;
            // Do not guess a missing subject when a correction is elliptical.
            q=tail;previous=null;
        }
        if(TAIL.matcher(q).find()||q.matches(".*\\b(?:except|excluding|not|without|instead of|do not|don t)\\b.*"))return null;
        String date=parts(DATE,q),detail=parts(DETAIL,q),company=parts(COMPANY,q);
        String region=parts(REGION,q);
        String[] teams=region.split(", ");
        String who=cut==0?name(text):"";
        boolean follow=q.matches("^(?:(?:and|okay|ok|so|great) )*(?:what about|how about|what were|and the|the rest|who won|what happened|tell me more).*");
        if(previous!=null&&previous.kind.equals("series")&&teams.length<2&&region.isEmpty()
                &&MORE.matcher(q).find()&&company.isEmpty()&&who.isEmpty()){
            String when=date.isEmpty()?previous.period:date;
            return new LookupIntent("series",previous.subject,when,parts(MORE,q)+" "+detail,
                    ("cricket: "+previous.subject+" "+when).trim());
        }
        if(teams.length==2&&q.matches(".*\\b(?:vs|versus|between|against|v)\\b.*")){
            if(q.matches(".*\\bworld cup\\b.*")&&q.matches(".*\\b(?:scored|runs|wickets|playing xi)\\b.*")){
                if(who.isEmpty()||date.isEmpty())return null;
                return new LookupIntent("player",region+" world cup "+who,date,
                        (q.contains("wicket")?"bowling":"batting")+" "+detail,"");
            }
            String format=parts(Pattern.compile("\\b(?:test|odi|t20|t20i|cricket|world cup|series|ipl)\\b"),q);
            if(!format.isEmpty()&&q.matches(".*\\b(?:results?|scores?|won|winning|winner)\\b.*")){
                String metric=q.matches(".*\\bscores?\\b.*")?"score":"result";
                // Present-tense score lookups already ask for the current score.
                // Never infer this for past results or override an explicit date.
                if(date.isEmpty() && metric.equals("score")
                        && q.matches(".*\\bwhat (?:is|s) (?:the )?(?:current |live )?score of .+")
                        && !q.matches(".*\\b(?:previous|last|past|earlier|former|first|second|third|final|old|was|were|ended|won|ago|next|upcoming)\\b.*"))
                    date="right now";
                return new LookupIntent("series",region.replace(", "," vs ")+" ("+format+")",date,metric+" "+detail,"");
            }
        }
        if(teams.length==1&&q.matches(".*\\b(?:who is|who s|current|name|tell me|search|look up)\\b.*\\b(?:president|prime minister) of "+region+"\\b.*"))
            return new LookupIntent("office",region+" "+(q.contains("prime minister")?"prime minister":"president"),date,detail,"");
        if(company.contains(","))return null;
        if(q.matches(".*\\b(?:speech ai|speech to text|text to speech|voice ai|speech recognition|voice model|speech model)\\b.*")
                &&q.matches(".*\\b(?:latest|new|dropped|released|launched|announced|release)\\b.*")){
            if(company.isEmpty())return null;
            String area=parts(Pattern.compile("\\b(?:speech ai|speech to text|text to speech|voice ai|speech recognition|voice model|speech model)\\b"),q);
            return new LookupIntent("release",company+" "+area,date,detail,"");
        }
        boolean news=q.matches(".*\\b(?:news|headlines|updates?|developments)\\b.*");
        if(follow&&previous!=null&&previous.kind.equals("news")&&company.isEmpty()&&!who.isEmpty()){
            String when=date.isEmpty()?previous.period:date;
            return new LookupIntent("news",who,when,detail,previous.subject+" news "+when);
        }
        if(news&&(!company.isEmpty()||!who.isEmpty())){
            String subject=(company+" "+who).trim();
            return new LookupIntent("news",subject,date,detail,"");
        }
        return null;
    }
}
