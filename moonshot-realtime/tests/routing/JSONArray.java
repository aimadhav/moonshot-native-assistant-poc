package org.json;
public class JSONArray extends java.util.ArrayList<JSONObject>{
 public JSONArray put(JSONObject o){add(o);return this;}
 public int length(){return size();}
 public JSONObject optJSONObject(int i){return get(i);}
}
