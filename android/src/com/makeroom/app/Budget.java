package com.makeroom.app;

import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/** One trial per video and at most twenty videos, so every allocation can be compared. */
final class Budget {
    static JSONObject choose(JSONArray items,long target,Set<String> pins,Set<String> remove,JSONArray rescue)throws Exception{
        int n=items.length();
        long total=0, fixed=0;
        JSONArray entries=new JSONArray();
        for(int i=0;i<n;i++)total+=items.getJSONObject(i).getLong("size");
        for(int i=0;i<rescue.length();i++)fixed+=rescue.getJSONObject(i).getLong("size");
        // Read the choices once. Up to twenty videos means a million combinations.
        long[][] sizes=new long[2][n];
        double[][] scores=new double[2][n];
        boolean[] gone=new boolean[n];
        int free=0;
        for(int i=0;i<n;i++){
            JSONObject v=items.getJSONObject(i);
            JSONArray options=v.getJSONArray("options");
            gone[i]=remove.contains(v.getString("id"));
            if(!gone[i]&&!pins.contains(v.getString("id"))&&options.length()>1)free|=1<<i;
            for(int k=0;k<Math.min(2,options.length());k++){
                sizes[k][i]=options.getJSONObject(k).getLong("size");
                scores[k][i]=options.getJSONObject(k).getDouble("quality");
            }
        }
        double floor=-1,sum=-1;
        int choice=0;
        long maximum=Long.MIN_VALUE,saved=Long.MIN_VALUE;
        for(int mask=0;mask<(1<<n);mask++){
            double lowest=1,quality=0;
            long amount=total-fixed;
            if((mask&~free)!=0)continue;
            for(int i=0;i<n;i++){
                if(gone[i])continue;
                int index=(mask>>i)&1;
                amount-=sizes[index][i];
                double q=scores[index][i];lowest=Math.min(lowest,q);quality+=q;
            }
            maximum=Math.max(maximum,amount);
            if(Math.min(target,amount)>Math.min(target,saved)
                || (Math.min(target,amount)==Math.min(target,saved) &&
                    (lowest>floor||lowest==floor&&(quality>sum||quality==sum&&amount>saved)))){
                saved=amount;floor=lowest;sum=quality;choice=mask;
            }
        }
        JSONObject choices=new JSONObject();
        for(int i=0;i<n;i++){
            JSONObject v=items.getJSONObject(i);
            String id=v.getString("id");
            if(remove.contains(id))continue;
            int index=(choice>>i)&1;
            choices.put(id,index);
            JSONObject o=v.getJSONArray("options").getJSONObject(index);
            entries.put(new JSONObject().put("key",o.getString("key")).put("size",o.getLong("size"))
                .put("type",index>0?"smaller":"original").put("name",v.getString("name")));
        }
        for(int i=0;i<rescue.length();i++)entries.put(new JSONObject(rescue.getJSONObject(i).toString()).put("type","rescue"));
        return new JSONObject().put("total",total).put("saved",saved).put("maximum",maximum).put("choices",choices)
            .put("rescues",rescue).put("feasible",saved>=target).put("output",total-saved).put("target",target).put("entries",entries);
    }
}
