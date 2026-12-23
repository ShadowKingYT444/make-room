package com.makeroom.app;

import android.net.Uri;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.File;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** Only included in a MAKEROOM_TEST_APK=1 build. Uses files in the app's private cache. */
public final class Fixture {
    /** Each line of cache/bench/mode is "rate jobs". Times the two bench clips and checks each copy. */
    private static JSONObject bench(MainActivity app, String modes) throws Exception {
        JSONObject out=new JSONObject();
        int round=0;
        for(String mode:modes.trim().split("\n")){
            String[] p=mode.trim().split(" ");
            Encoder.RATE=Integer.parseInt(p[0]);
            java.util.concurrent.ExecutorService pool=java.util.concurrent.Executors.newFixedThreadPool(Integer.parseInt(p[1]));
            java.util.List<java.util.concurrent.Future<String>> jobs=new java.util.ArrayList<>();
            long t=android.os.SystemClock.elapsedRealtime();
            for(int i=1;i<=2;i++){
                final int k=i;
                jobs.add(pool.submit(()->{
                    File in=new File(app.getCacheDir(),"bench/"+k+".mp4"),to=new File(app.getCacheDir(),"bench-out-"+k+".mp4");
                    if(to.exists())to.delete();
                    long a=android.os.SystemClock.elapsedRealtime();
                    try{
                        Encoder.encode(app,Uri.fromFile(in),to,22000000,app.cancel,x->{});
                        long b=android.os.SystemClock.elapsedRealtime();
                        JSONObject q=LastCopy.compareEncoding(app,Uri.fromFile(in),Uri.fromFile(to),12,app.cancel);
                        return (b-a)+" encode, "+(android.os.SystemClock.elapsedRealtime()-b)+" check, "+to.length()/1000000+" MB, "+q.getDouble("quality");
                    }finally{to.delete();}
                }));
            }
            JSONArray r=new JSONArray();
            for(java.util.concurrent.Future<String> f:jobs)r.put(f.get());
            pool.shutdown();
            out.put(++round+": "+mode,r.put(android.os.SystemClock.elapsedRealtime()-t));
        }
        return out;
    }
    public static JSONObject run(MainActivity app) throws Exception {
        File mode=new File(app.getCacheDir(),"bench/mode");
        if(mode.length()>0)return bench(app,new String(java.nio.file.Files.readAllBytes(mode.toPath())));
        Map<String,Uri> sources=new LinkedHashMap<>();
        for(int i=1;i<=3;i++){
            File f=new File(app.getCacheDir(),"sample"+i+".mp4");
            if(!f.isFile())throw new Exception("Test clip missing");
            sources.put("v"+i,Uri.fromFile(f));
        }
        JSONObject r=LastCopy.review(app,sources,Collections.singleton("v1"),app.cancel,p->{});
        JSONArray risks=r.getJSONArray("risk");
        JSONArray sizes=new JSONArray();
        for(int i=0;i<Math.min(3,risks.length());i++){
            JSONObject part=risks.getJSONObject(i);
            File out=new File(app.getCacheDir(),"test-rescue-"+i+".mp4");
            if(out.exists())out.delete();
            try{
                Encoder.rescue(app,sources.get("v1"),out,5800000,Math.round(1e6*part.getDouble("start")),
                    Math.round(1e6*part.getDouble("end")),app.cancel,p->{});
                sizes.put(out.length());
            }finally{out.delete();}
        }
        // Trims that start between two sampled slots. A trim of the long clip has nothing of its own.
        JSONArray trims=new JSONArray();
        File[] cut=new File(app.getCacheDir(),"trims").listFiles();
        if(cut!=null)for(File f:cut){
            Map<String,Uri> pair=new LinkedHashMap<>();
            pair.put("trim",Uri.fromFile(f));
            pair.put("long",sources.get("v1"));
            long t=android.os.SystemClock.elapsedRealtime();
            JSONObject lost=LastCopy.review(app,pair,Collections.singleton("trim"),app.cancel,p->{});
            JSONObject back=LastCopy.review(app,pair,Collections.singleton("long"),app.cancel,p->{});
            trims.put(new JSONObject().put("name",f.getName()).put("lost",lost.getDouble("duration"))
                .put("reverse",back.getDouble("duration")).put("parts",back.getJSONObject("files").getJSONArray("long").length())
                .put("ms",android.os.SystemClock.elapsedRealtime()-t));
        }
        // Repeats has to group the original, the re-sent copy and the trim, and leave the "z-" clips out.
        java.util.List<Catalog.Clip> library=new java.util.ArrayList<>();
        File[] mixed=new File(app.getCacheDir(),"repeats").listFiles();
        if(mixed!=null)for(File f:mixed)library.add(new Catalog.Clip(library.size()+1,f.getName(),f,
            f.getName().contains("trim")?5:12,f.getName().contains("original")?1920:640,360));
        JSONArray groups=library.isEmpty()?new JSONArray():Repeats.find(app,library);
        JSONObject names=new JSONObject();
        for(Catalog.Clip c:library)names.put(c.id,c.name);
        return new JSONObject().put("trims",trims).put("groups",groups).put("names",names).put("risk",risks).put("sizes",sizes);
    }
}
