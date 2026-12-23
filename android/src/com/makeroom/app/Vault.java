package com.makeroom.app;

import android.app.PendingIntent;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.ContentUris;
import android.graphics.Bitmap;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Environment;
import android.provider.MediaStore;
import android.util.Size;
import android.webkit.WebResourceResponse;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.function.IntConsumer;
import com.makeroom.app.Catalog.Clip;

/** All app operations receive opaque ids issued by this activity's MediaStore scan. */
final class Vault {
    final MainActivity app;
    final Catalog catalog;
    final ContentResolver resolver;
    final File scratch;
    final Map<String,Clip> batch=Collections.synchronizedMap(new LinkedHashMap<>());
    final Map<String,File> versions=new ConcurrentHashMap<>();
    final Map<String,JSONObject> reviews=new HashMap<>();
    final Map<String,String> verified=new LinkedHashMap<>();
    final Map<String,String> extras=new HashMap<>();
    final Map<String,Clip> duplicateSnapshot=new HashMap<>();
    final Semaphore thumbs=new Semaphore(2);
    JSONArray videos=new JSONArray();
    String receipt="";
    Set<String> replaceable=new LinkedHashSet<>();
    /** What the last approved request moved to Trash. Only these can be deleted from here. */
    ArrayList<Uri> pendingTrash=new ArrayList<>(),trashed=new ArrayList<>();
    volatile boolean demo,finishing;

    Vault(MainActivity app){
        this.app=app;
        catalog=new Catalog(app);
        resolver=app.getContentResolver();
        scratch=new File(app.getCacheDir(),"plans");
        scratch.mkdirs();
        clear();
    }
    void clear(){
        File[] files=scratch.listFiles();
        if(files!=null)for(File f:files)if(f.isFile())f.delete();
        versions.clear();reviews.clear();batch.clear();videos=new JSONArray();
        verified.clear();replaceable.clear();receipt="";demo=false;
    }
    void check() throws InterruptedException{
        if(app.cancel.get() || Thread.currentThread().isInterrupted())throw new InterruptedException("Canceled");
    }
    static Set<String> ids(JSONArray a)throws Exception{
        Set<String> out=new LinkedHashSet<>();
        if(a!=null)for(int i=0;i<a.length();i++)out.add(a.getString(i));
        return out;
    }
    Object dispatch(String method, JSONObject data)throws Exception{
        switch(method){
            case "scan":clear();return catalog.scan();
            case "duplicates":{
                JSONArray groups=catalog.duplicates();
                duplicateSnapshot.clear();extras.clear();
                for(int i=0;i<groups.length();i++){
                    JSONArray g=groups.getJSONArray(i);
                    for(int j=0;j<g.length();j++){
                        String id=g.getString(j);
                        Clip v=catalog.items.get(id);
                        duplicateSnapshot.put(id,v);
                        if(j>0&&!v.locked)extras.put(id,g.getString(0));
                    }
                }
                return groups;
            }
            case "prepare":return prepare(ids(data.getJSONArray("ids")),data.optBoolean("encode",true),data.optLong("stopAt",0));
            case "sample":return sample();
            case "pending":return pending();
            case "unlock":{
                String id=data.getString("id");
                Clip old=batch.get(id);
                if(old!=null)same(old,false);
                catalog.unlock(id);
                if(old!=null)old.locked=false;
                return true;
            }
            case "repeats":clear();catalog.scan();return Repeats.find(app,catalog.items.values());
            case "forget":prefs().edit().remove("cleanup").apply();return true;
            case "review":return review(ids(data.getJSONArray("remove")));
            case "plan":return plan(data);
            case "save":return publish(data);
            case "clear":clear();return true;
            default:throw new Exception("Unknown action.");
        }
    }
    static void require(boolean ok,String message)throws IOException{if(!ok)throw new IOException(message);}
    void same(Clip old,boolean writable)throws Exception{
        Clip current=old==null?null:catalog.items.get(old.id);
        require(current!=null&&old.uri.equals(current.uri)&&old.modified==current.modified&&
                old.size==current.size&&old.name.equals(current.name)&&old.taken==current.taken,
                "The library changed. Refresh and review the selection again.");
        if(writable)require(!current.locked&&!old.locked,"A protected video cannot be moved to Trash.");
    }
    int bitrate(Clip v, boolean rescue){
        double original=8.0*v.size/Math.max(v.duration,.001);
        double floor=Math.max(320000, v.width*(double)v.height*0.85);
        return (int)Math.min(45000000, Math.max(floor, original*(rescue?0.97:0.53)));
    }
    /** Three bundled clips: a long take and two shorter edits of it. Nothing touches the gallery. */
    JSONObject sample()throws Exception{
        clear();
        File dir=new File(app.getCacheDir(),"samples");
        dir.mkdirs();
        String[] names={"Beach flyover.mp4","Beach - first cut.mp4","Beach - ending, no sound.mp4"};
        for(int i=0;i<3;i++){
            check();
            File out=new File(dir,(i+1)+".mp4");
            try(InputStream in=app.getAssets().open("samples/"+(i+1)+".mp4")){
                if(!out.isFile()||out.length()!=in.available()){
                    try(OutputStream to=new FileOutputStream(out)){
                        byte[] buf=new byte[262144];int n;
                        while((n=in.read(buf))!=-1)to.write(buf,0,n);
                    }
                }
            }
            try(MediaMetadataRetriever r=new MediaMetadataRetriever()){
                r.setDataSource(out.getAbsolutePath());
                Clip v=new Clip(i+1,names[i],out,
                    Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION))/1000.,
                    Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)),
                    Integer.parseInt(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)));
                batch.put(v.id,v);
                videos.put(entry(v).put("audio",
                    "yes".equalsIgnoreCase(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO))));
            }
        }
        demo=true;
        return job();
    }
    private static JSONObject entry(Clip v)throws Exception{
        JSONArray options=new JSONArray();
        options.put(new JSONObject().put("crf",0).put("size",v.size).put("key",v.id).put("quality",1).put("worst",0));
        return v.json().put("options",options).put("overlap",0).put("skip_reason","").put("audio",true);
    }
    private JSONObject job()throws Exception{
        return new JSONObject().put("items",videos).put("demo",demo).put("state","ready").put("id","device")
            .put("warnings",new JSONArray()).put("progress",100);
    }
    private android.content.SharedPreferences prefs(){return app.getSharedPreferences("unfinished",0);}
    /** Copies are saved but the originals are still here. Survive a closed app. */
    private void remember()throws Exception{
        JSONArray originals=new JSONArray();
        for(String id:replaceable)originals.put(batch.get(id).json());
        prefs().edit().putString("cleanup",new JSONObject().put("receipt",receipt)
            .put("originals",originals).put("verified",new JSONObject(verified)).toString()).commit();
    }
    /** Reload an unfinished cleanup when every original is unchanged. Trash checks the copies again. */
    JSONObject pending()throws Exception{
        String text=prefs().getString("cleanup",null);
        if(text==null)return new JSONObject().put("receipt","");
        JSONObject saved=new JSONObject(text);
        JSONArray originals=saved.getJSONArray("originals"),ids=new JSONArray();
        clear();
        long bytes=0;
        for(int i=0;i<originals.length();i++){
            JSONObject o=originals.getJSONObject(i);
            Clip v=catalog.items.get(o.getString("id"));
            if(v==null||v.locked||v.size!=o.getLong("size")||v.modified!=o.getLong("modified")||!v.name.equals(o.getString("name"))){
                clear();prefs().edit().remove("cleanup").apply();
                return new JSONObject().put("receipt","");
            }
            batch.put(v.id,v);replaceable.add(v.id);ids.put(v.id);bytes+=v.size;
        }
        JSONObject files=saved.getJSONObject("verified");
        for(Iterator<String> k=files.keys();k.hasNext();){String uri=k.next();verified.put(uri,files.getString(uri));}
        receipt=saved.getString("receipt");
        return new JSONObject().put("receipt",receipt).put("written",verified.size()).put("bytes",bytes).put("originals",ids);
    }
    Clip find(String id){
        Clip v=batch.get(id);
        return v!=null?v:catalog.items.get(id);
    }
    /** Permanently delete only what this session just moved to Trash. Android asks again. */
    PendingIntent purge()throws Exception{
        require(!trashed.isEmpty(),"There is nothing from this session in Trash.");
        return MediaStore.createDeleteRequest(resolver,trashed);
    }
    void checkSpace(long bytes)throws Exception{
        require(scratch.getUsableSpace() > bytes + 150000000L,
                "Low working space. Try fewer or shorter videos.");
    }
    JSONObject prepare(Set<String> selected,boolean encode,long stopAt)throws Exception{
        require(!selected.isEmpty()&&selected.size()<=(encode?20:8),encode?"Choose up to 20 videos at once.":"Compare up to eight videos at once.");
        clear();
        Map<String,Clip> before=catalog.items;
        catalog.scan();
        for(String id:selected){
            Clip v=before.get(id);
            // Comparing is read-only, so the newest videos can be compared too.
            // Saving and Trash still refuse protected originals.
            same(v,encode);
            require(v.duration>0&&v.size>0,"Choose a playable video.");
            batch.put(id,v);
        }
        int n=batch.size();
        Set<String> finished=new LinkedHashSet<>();
        long measured=0,made=0;
        app.enough.set(false);
        try{
            for(Clip v:batch.values()){
                check();
                int i=videos.length();
                // Target jobs can end early. Show progress within the current
                // video and the savings actually measured on earlier trials.
                int offset=stopAt>0?0:i*100, divisor=stopAt>0?1:n;
                String detail=stopAt>0?"Video "+(i+1)+String.format(java.util.Locale.US,
                        " · %.1f MB of %.1f MB found",measured/1e6,stopAt/1e6):(i+1)+" of "+n;
                String stage=(encode?"Making a smaller copy · ":"Opening Last Copy · ")+detail;
                app.status(stage,offset/divisor);
                if(encode)app.work(new JSONObject().put("id",v.id).put("index",i+1).put("count",n)
                    .put("found",measured).put("goal",stopAt).put("size",v.size)
                    .put("guess",Math.max(0,Math.round(v.size-bitrate(v,false)*v.duration/8))));
                JSONObject o=entry(v);
                JSONArray options=o.getJSONArray("options");
                try(MediaMetadataRetriever r=new MediaMetadataRetriever()){
                    r.setDataSource(app,v.uri);
                    o.put("audio","yes".equalsIgnoreCase(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)));
                    String mime=r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_MIMETYPE);
                    if(mime!=null)o.put("codec",mime.replace("video/",""));
                    if(encode){
                        int br=bitrate(v,false);
                        require(br*v.duration/8 < v.size*.96,"Already compact for its resolution.");
                        checkSpace(v.size+made);
                        String k=v.id+"-small";
                        File dest=new File(scratch,k+".mp4");
                        Encoder.encode(app,v.uri,dest,br,app.cancel,progress->app.status(stage,(offset+progress*92/100)/divisor));
                        check();
                        Mp4Date.set(dest,v.captureTime());
                        require(dest.length()>0 && dest.length()<v.size,"Keeping original. No smaller copy available.");
                        JSONObject stat;
                        String comparison="Checking quality · "+detail;
                        app.status(comparison,(offset+92)/divisor);
                        try{
                            stat=LastCopy.compareEncoding(app,v.uri,Uri.fromFile(dest),v.duration,app.cancel);
                        }catch(Exception fallback){
                            check();
                            stat=score(r,dest,v.duration);
                        }
                        if(app.dev)android.util.Log.i("MakeRoom","Quality "+stat);
                        require(stat.getDouble("quality")>=.9,"The smaller copy didn’t match closely enough. Keeping original.");
                        made+=dest.length();
                        options.put(stat.put("key",k).put("crf",1).put("size",dest.length()));
                        versions.put(k,dest);
                    }
                }catch(Exception e){
                    // Use what is ready: drop the unfinished video and keep the rest.
                    if(app.enough.get()&&videos.length()>0){app.cancel.set(false);break;}
                    check();
                    if(app.dev)android.util.Log.w("MakeRoom","Preserving source "+v.id,e);
                    o.put("skip_reason",e.getMessage()==null?"Couldn’t verify a smaller copy. Keeping original.":e.getMessage());
                }
                videos.put(o);
                finished.add(v.id);
                if(options.length()>1)measured+=v.size-options.getJSONObject(1).getLong("size");
                if(stopAt>0 && measured>=stopAt || app.enough.get())break;
            }
            batch.keySet().retainAll(finished);
            check();
            return job();
        }catch(Exception e){clear();throw e;}
    }
    JSONObject score(MediaMetadataRetriever original,File dest,double duration)throws Exception{
        double worst=-1,when=0;
        try(MediaMetadataRetriever compressed=new MediaMetadataRetriever()){
            compressed.setDataSource(dest.getAbsolutePath());
            for(int i=0;i<7;i++){
                check();
                long t=(long)(duration*(i+.5)*1000000/7);
                Bitmap a=original.getScaledFrameAtTime(t,MediaMetadataRetriever.OPTION_CLOSEST,128,128);
                Bitmap b=compressed.getScaledFrameAtTime(t,MediaMetadataRetriever.OPTION_CLOSEST,128,128);
                if(a==null||b==null){if(a!=null)a.recycle();if(b!=null)b.recycle();continue;}
                int w=Math.min(a.getWidth(),b.getWidth()),h=Math.min(a.getHeight(),b.getHeight());
                int[] x=new int[w*h],y=new int[w*h];
                a.getPixels(x,0,w,0,0,w,h);b.getPixels(y,0,w,0,0,w,h);
                a.recycle();b.recycle();
                double sum=0;
                for(int p=0;p<x.length;p++)for(int s=0;s<=16;s+=8)
                    sum+=Math.abs(((x[p]>>s)&255)-((y[p]>>s)&255));
                double delta=sum/(x.length*765.);
                if(delta>worst){worst=delta;when=t/1e6;}
            }
        }
        require(worst>=0,"Cannot compare the new video. Keeping original.");
        return new JSONObject().put("quality",Math.min(.999999,1-worst)).put("worst",when);
    }
    JSONObject review(Set<String> remove)throws Exception{
        require(batch.keySet().containsAll(remove),"Select videos from this plan.");
        if(remove.isEmpty())return new JSONObject().put("risk",new JSONArray()).put("duration",0).put("removedBytes",0).put("files",new JSONObject());
        String key=new TreeSet<>(remove).toString();
        if(reviews.containsKey(key))return reviews.get(key);
        Map<String,Uri> uris=new LinkedHashMap<>();
        for(Clip v:batch.values())uris.put(v.id,v.uri);
        JSONObject result=LastCopy.review(app,uris,remove,app.cancel,p->app.status("Checking picture and sound",p));
        reviews.put(key,result);
        return result;
    }
    JSONObject rescue(JSONObject p)throws Exception{
        String id=p.getString("id");
        Clip v=batch.get(id);
        double start=p.getDouble("start"),end=p.getDouble("end");
        String key="rescue-"+id+"-"+Math.round(start*1e6)+"-"+Math.round(end*1e6);
        String name=v.name.replaceFirst("(?i)\\.[a-z0-9]+$","")
            +String.format(Locale.US," %d.%02d-%d.%02d.mp4",(int)start/60,(int)start%60,(int)end/60,(int)end%60);
        long size=v.size;
        if(start<=.001&&end>=v.duration-.001){key=id;name=v.name;}
        else{
            if(!versions.containsKey(key)){
                checkSpace((long)(v.size*(end-start)/v.duration));
                File dest=new File(scratch,key+".mp4");
                Encoder.rescue(app,v.uri,dest,bitrate(v,true),Math.round(start*1e6),Math.round(end*1e6),
                    app.cancel,progress->app.status("Rescuing unmatched footage",progress));
                check();
                if(v.captureTime()>0)Mp4Date.set(dest,v.captureTime()+Math.round(start*1000));
                versions.put(key,dest);
            }
            size=versions.get(key).length();
        }
        return new JSONObject().put("id",id).put("name",name).put("key",key).put("size",size).put("start",start).put("end",end);
    }
    JSONObject plan(JSONObject config)throws Exception{
        Set<String> remove=ids(config.getJSONArray("remove")),keep=ids(config.getJSONArray("keep")),pins=ids(config.getJSONArray("protected"));
        require(Collections.disjoint(remove,pins),"Keep protected originals in the plan.");
        JSONArray risk=review(remove).getJSONArray("risk"),rescues=new JSONArray();
        for(int i=0;i<risk.length();i++){
            JSONObject r=risk.getJSONObject(i);
            if(keep.remove(r.getString("key")))rescues.put(rescue(r));
        }
        require(keep.isEmpty(),"Rescue choices changed. Review the plan.");
        return Budget.choose(videos,config.getLong("target"),pins,remove,rescues);
    }
    private String titleFor(JSONObject entry) throws Exception {
        String key=entry.getString("key");
        String name=entry.getString("name").replaceAll("[^a-zA-Z0-9_. -]","_");
        name=name.substring(0,Math.min(64,name.length())).replaceFirst("(?i)\\.[a-z0-9]+$","");
        return entry.getString("type").equals("rescue")?"Kept "+name+".mp4":name+" (smaller).mp4";
    }

    /** Only unpublished temporary rows created here may ever be removed directly. */
    private Uri publishOne(JSONObject entry,boolean test)throws Exception{
        String key=entry.getString("key");
        File src=versions.get(key);
        require(src!=null&&src.isFile()&&src.length()==entry.getLong("size"),"Working file unavailable. Build a fresh plan.");
        Uri primary=MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY);
        ContentValues cv=new ContentValues();
        cv.put(MediaStore.MediaColumns.DISPLAY_NAME,titleFor(entry));
        cv.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_MOVIES+"/Make Room/");
        cv.put(MediaStore.MediaColumns.MIME_TYPE,"video/mp4");
        cv.put(MediaStore.MediaColumns.IS_PENDING,1);
        Uri created=resolver.insert(primary,cv);
        require(created!=null,"Android could not create a new video.");
        boolean pending=true;
        try{
            try(InputStream in=new FileInputStream(src);OutputStream out=resolver.openOutputStream(created,"w")){
                if(out==null)throw new IOException("Cannot open the new copy.");
                byte[] buf=new byte[262144];int n;
                while((n=in.read(buf))!=-1){check();out.write(buf,0,n);}
            }
            String hash=Catalog.digest(app,Uri.fromFile(src));
            require(hash.equals(Catalog.digest(app,created)),"Backup verification failed. Originals stay untouched.");
            check();
            if(!test){
                cv.clear();cv.put(MediaStore.MediaColumns.IS_PENDING,0);
                require(resolver.update(created,cv,null,null)==1,"Cannot publish the new video.");
                pending=false;
                verified.put(created.toString(),hash);
            }
            return created;
        }finally{
            if(pending)resolver.delete(created,null,null);
        }
    }
    JSONObject publish(JSONObject config)throws Exception{
        require(!demo,"The sample clips stay inside Make Room. Try this with your own videos.");
        require(receipt.isEmpty(),"This plan was already saved.");
        boolean test=app.dev&&config.optBoolean("checkOnly");
        catalog.scan();
        for(Clip v:batch.values())same(v,false);
        JSONObject result=plan(config);
        Set<String> remove=ids(config.getJSONArray("remove"));
        boolean complete=review(remove).getJSONArray("risk").length()==ids(config.getJSONArray("keep")).size();
        require(complete,"Rescue all unmatched moments before replacing an original.");
        JSONArray entries=result.getJSONArray("entries");
        Set<String> targets=new LinkedHashSet<>(remove);
        JSONObject choices=result.getJSONObject("choices");
        for(Clip v:batch.values())if(choices.optInt(v.id,0)>0)targets.add(v.id);
        long extra=0;
        Set<String> work=new HashSet<>();
        for(int i=0;i<entries.length();i++){
            JSONObject entry=entries.getJSONObject(i);
            String k=entry.getString("key");
            if(batch.containsKey(k)){targets.remove(k);continue;}
            if(work.add(k))extra+=entry.getLong("size");
        }
        for(String id:targets)same(batch.get(id),true);
        require(!targets.isEmpty()&&result.getLong("saved")>0,"Choose a plan that saves space first.");
        checkSpace(extra);
        int saved=0;
        List<Uri> written=new ArrayList<>();
        try{
        for(int i=0;i<entries.length();i++){
            JSONObject entry=entries.getJSONObject(i);
            if(!work.remove(entry.getString("key")))continue;
            app.status("Saving and verifying copies",saved*100/Math.max(1,entries.length()));
            written.add(publishOne(entry,test));saved++;
        }
        }catch(Exception e){
            // All or nothing. Only rows created a moment ago by this save are removed.
            for(Uri row:written)try{resolver.delete(row,null,null);}catch(Exception ignored){}
            verified.clear();
            throw e;
        }
        if(!test){
            replaceable=targets;
            receipt=UUID.randomUUID().toString();
            remember();
        }
        return new JSONObject().put("receipt",receipt).put("written",saved).put("bytes",extra)
            .put("originals",new JSONArray(targets)).put("checked",test);
    }
    PendingIntent trash(JSONObject data)throws Exception{
        require(app.allowed(),"Full video access required to check recent clips.");
        catalog.scan();
        Set<String> targets=ids(data.getJSONArray("ids"));
        require(!targets.isEmpty(),"Select at least one video.");
        boolean copies=data.optBoolean("duplicates",false);
        if(!copies){
            require(!receipt.isEmpty()&&receipt.equals(data.optString("receipt"))&&targets.equals(replaceable),
                "Save and verify the new copies first.");
            for(Map.Entry<String,String> file:verified.entrySet()){
                check();
                require(file.getValue().equals(Catalog.digest(app,Uri.parse(file.getKey()))),"A saved copy changed. Keep the originals.");
            }
            for(Clip source:batch.values())same(source,targets.contains(source.id));
        }else{
            for(String id:targets){
                check();
                String keep=extras.get(id);
                require(keep!=null&&!targets.contains(keep),"This is not a redundant copy.");
                Clip a=duplicateSnapshot.get(id),b=duplicateSnapshot.get(keep);
                same(a,true);same(b,false);
                require(a.size>0&&a.size==b.size&&Catalog.digest(app,a.uri).equals(Catalog.digest(app,b.uri)),"A duplicate changed. Scan again.");
            }
        }
        // Recheck after hashing, in case another app captured or modified a file.
        catalog.scan();
        ArrayList<Uri> uris=new ArrayList<>();
        for(String id:targets){
            Clip v=(copies?duplicateSnapshot:batch).get(id);
            same(v,true);
            if(copies)same(duplicateSnapshot.get(extras.get(id)),false);
            uris.add(v.uri);
        }
        check();
        pendingTrash=uris;finishing=!copies;
        return MediaStore.createTrashRequest(resolver,uris,true);
    }

    WebResourceResponse serve(String key, Map<String,String> request)throws Exception{
        if(!app.allowed()&&!demo)return MainActivity.missing();
        if(key.endsWith("-thumb")){
            Clip v=find(key.substring(0,key.length()-6));
            if(v==null)return MainActivity.missing();
            thumbs.acquire();
            try{
                Bitmap thumb;
                if("file".equals(v.uri.getScheme())){
                    try(MediaMetadataRetriever r=new MediaMetadataRetriever()){
                        r.setDataSource(v.uri.getPath());
                        thumb=r.getScaledFrameAtTime(1000000,MediaMetadataRetriever.OPTION_CLOSEST_SYNC,480,328);
                    }
                }else thumb=resolver.loadThumbnail(v.uri,new Size(480,328),null);
                if(thumb==null)return MainActivity.missing();
                ByteArrayOutputStream out=new ByteArrayOutputStream();
                thumb.compress(Bitmap.CompressFormat.JPEG,80,out);thumb.recycle();
                return new WebResourceResponse("image/jpeg",null,new ByteArrayInputStream(out.toByteArray()));
            }finally{thumbs.release();}
        }
        File file=versions.get(key);
        Clip video=find(key);
        if(file==null&&video==null)return MainActivity.missing();
        long length=file!=null?file.length():video.size;
        long start=0,end=length-1;
        boolean partial=false;
        for(Map.Entry<String,String> h:request.entrySet())if("Range".equalsIgnoreCase(h.getKey())&&h.getValue().matches("bytes=[0-9]+-[0-9]*")){
            String[] parts=h.getValue().substring(6).split("-",-1);
            start=Long.parseLong(parts[0]);
            if(parts[1].length()>0)end=Math.min(end,Long.parseLong(parts[1]));
            partial=true;
        }
        if(app.dev)android.util.Log.d("MakeRoom","Stream "+start+".."+end+" of "+length);
        if(start>end)return MainActivity.missing();
        InputStream stream=file!=null?new FileInputStream(file):resolver.openInputStream(video.uri);
        if(stream==null)return MainActivity.missing();
        try{
            // WebView applies the Range offset by calling skip() on the supplied
            // stream. A pre-positioned stream would seek twice near the MP4 tail.
            Map<String,String> h=new HashMap<>();
            h.put("Accept-Ranges","bytes");
            h.put("Cache-Control","no-store");
            if(partial)h.put("Content-Range","bytes "+start+"-"+end+"/"+length);
            String type=file==null&&!demo?resolver.getType(video.uri):"video/mp4";
            return new WebResourceResponse(type==null?"video/mp4":type,null,partial?206:200,
                partial?"Partial Content":"OK",h,new LimitedStream(stream,end+1));
        }catch(Exception e){stream.close();throw e;}
    }
    static final class LimitedStream extends FilterInputStream{
        long left;
        LimitedStream(InputStream stream,long count){super(stream);left=count;}
        @Override public long skip(long n)throws IOException{
            long consumed=super.skip(Math.min(n,left));left-=consumed;return consumed;
        }
        @Override public int available()throws IOException{return (int)Math.min(left,Integer.MAX_VALUE);}
        @Override public int read()throws IOException{if(left<=0)return -1;int n=super.read();if(n>=0)left--;return n;}
        @Override public int read(byte[] b,int off,int n)throws IOException{
            if(left<=0)return -1;
            int read=super.read(b,off,(int)Math.min(n,left));
            if(read>0)left-=read;
            return read;
        }
    }
}
