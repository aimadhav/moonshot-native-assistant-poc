package org.json;
public class JSONObject extends java.util.HashMap<String,Object>{
 public String optString(String k){return (String)getOrDefault(k,"");}
 public String optString(String k,String def){return (String)getOrDefault(k,def);}
 public JSONObject optJSONObject(String k){return (JSONObject)get(k);}
 public JSONArray optJSONArray(String k){return (JSONArray)get(k);}
}
