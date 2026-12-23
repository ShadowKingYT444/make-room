package com.makeroom.app;

import android.app.Activity;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Insets;
import android.os.Build;
import android.os.Bundle;
import android.view.WindowInsets;
import android.webkit.JavascriptInterface;
import android.webkit.WebResourceRequest;
import android.webkit.WebResourceResponse;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.FrameLayout;
import org.json.JSONObject;
import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

public class MainActivity extends Activity {
    static final String HOST = "appassets.androidplatform.net";
    static final String ORIGIN = "https://" + HOST;
    final ExecutorService worker = Executors.newSingleThreadExecutor();
    final AtomicBoolean cancel = new AtomicBoolean();
    final AtomicBoolean enough = new AtomicBoolean();
    WebView web;
    Vault vault;
    boolean dev;
    boolean visible;
    @Override protected void onStart(){
        super.onStart();
        visible=true;
        getSystemService(NotificationManager.class).cancel(ProcessingService.READY);
    }
    /** One low-priority thread, only while the app is open and nothing else is running. */
    private volatile java.util.concurrent.atomic.AtomicBoolean quiet=new java.util.concurrent.atomic.AtomicBoolean(true);
    private Thread reader;
    private void prepareRepeats(){
        Thread before=reader;
        if(before!=null&&before.isAlive()&&!quiet.get())return;
        java.util.concurrent.atomic.AtomicBoolean stop=quiet=new java.util.concurrent.atomic.AtomicBoolean(false);
        java.util.Collection<Catalog.Clip> clips=vault.catalog.items.values();
        reader=new Thread(()->{
            try{if(before!=null)before.join();}catch(InterruptedException e){return;}
            Repeats.warm(this,clips,stop);
        },"repeats");
        reader.start();
    }
    @Override protected void onStop(){
        quiet.set(true);
        visible=false;
        super.onStop();
    }
    int consent = -1;
    // Android grants this with video access. It keeps the filming location on smaller copies.
    static final String PLACE = "android.permission.ACCESS_MEDIA_LOCATION";

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        dev = (getApplicationInfo().flags & android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
            && getIntent().getBooleanExtra("test",false);
        vault = new Vault(this);
        web = new WebView(this);
        WebView.setWebContentsDebuggingEnabled(dev);
        FrameLayout frame = new FrameLayout(this);
        frame.setBackgroundColor(0xff0c0e10);
        web.setBackgroundColor(0xff0c0e10);
        frame.addView(web);
        frame.setOnApplyWindowInsetsListener((view,insets)->{
            Insets i = insets.getInsets(WindowInsets.Type.systemBars()|WindowInsets.Type.displayCutout()|WindowInsets.Type.ime());
            view.setPadding(i.left,i.top,i.right,i.bottom);
            return WindowInsets.CONSUMED;
        });
        setContentView(frame);
        WebSettings settings = web.getSettings();
        settings.setJavaScriptEnabled(true);
        settings.setAllowContentAccess(false);
        settings.setAllowFileAccess(false);
        settings.setBlockNetworkLoads(true);
        settings.setMediaPlaybackRequiresUserGesture(false);
        settings.setCacheMode(WebSettings.LOAD_NO_CACHE);
        web.setWebViewClient(new WebViewClient() {
            @Override public boolean shouldOverrideUrlLoading(WebView v, WebResourceRequest r) {return true;}
            @Override public WebResourceResponse shouldInterceptRequest(WebView v,WebResourceRequest r) {
                String path = r.getUrl().getPath();
                try {
                    if (!HOST.equals(r.getUrl().getHost()) || !"https".equals(r.getUrl().getScheme())
                        || path==null || path.contains("..") || !r.getMethod().equals("GET")) return missing();
                    if (path.startsWith("/api/jobs/device/media/"))
                        return vault.serve(path.substring(path.lastIndexOf('/')+1),r.getRequestHeaders());
                    if (path.equals("/")) path="/index.html";
                    if (!(path.equals("/index.html") || path.equals("/mark.svg") || path.startsWith("/assets/"))) return missing();
                    InputStream in=getAssets().open(path.substring(1));
                    String mime=path.endsWith(".js")?"application/javascript":path.endsWith(".css")?"text/css":
                        path.endsWith(".svg")?"image/svg+xml":path.endsWith(".woff2")?"font/woff2":"text/html";
                    return new WebResourceResponse(mime, mime.startsWith("font/")?null:"UTF-8",in);
                } catch(Exception e) {return missing();}
            }
        });
        web.addJavascriptInterface(new Bridge(),"Room");
        if(Build.VERSION.SDK_INT>=33)getOnBackInvokedDispatcher().registerOnBackInvokedCallback(
                android.window.OnBackInvokedDispatcher.PRIORITY_DEFAULT, this::onBackPressed);
        web.loadUrl(ORIGIN+"/");
        // Already allowed to read videos: Android grants this one without asking again.
        if(allowed()&&checkSelfPermission(PLACE)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{PLACE},14);
    }

    static WebResourceResponse missing(){
        return new WebResourceResponse("text/plain","UTF-8",404,"Not found",null,new ByteArrayInputStream(new byte[0]));
    }
    String permission(){return Build.VERSION.SDK_INT>=33?"android.permission.READ_MEDIA_VIDEO":"android.permission.READ_EXTERNAL_STORAGE";}
    boolean allowed(){return checkSelfPermission(permission())==PackageManager.PERMISSION_GRANTED;}
    void evaluate(String code){
        runOnUiThread(()->{if(!isDestroyed())web.evaluateJavascript(code,null);});
    }
    void respond(int token,Object result,String error){
        String value=error!=null?JSONObject.quote(error):String.valueOf(result);
        evaluate("window.roomResult?.("+token+","+(error==null)+","+value+")");
    }
    /** Which video is being worked on, for the picture and time estimate on the progress screen. */
    void work(JSONObject detail){evaluate("window.roomWork?.("+detail+")");}
    void status(String stage,int percent){
        ProcessingService.progress(this,stage,percent);
        evaluate("window.roomStatus?.("+JSONObject.quote(stage)+","+percent+")");
    }
    class Bridge {
        @JavascriptInterface public void stop(){cancel.set(true);}
        /** Stop encoding but keep the copies that are already finished. */
        @JavascriptInterface public void finish(){enough.set(true);cancel.set(true);}
        @JavascriptInterface public void call(int token, String method, String json){
            if(method.equals("alerts") || method.equals("allowAlerts")){
                runOnUiThread(()->{
                    // Only the optional Notify me button may open this prompt.
                    boolean enabled=getSystemService(NotificationManager.class).areNotificationsEnabled();
                    if(!enabled && method.equals("allowAlerts") && Build.VERSION.SDK_INT>=33 && consent==-1){
                        consent=token;
                        requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"},12);
                    }else respond(token,enabled,null);
                });
                return;
            }
            if(method.equals("permission")){
                runOnUiThread(()->{
                    if(consent!=-1){respond(token,null,"Finish the open Android dialog first.");return;}
                    if(allowed()){respond(token,true,null);return;}
                    consent=token;
                    requestPermissions(Build.VERSION.SDK_INT>=34
                      ?new String[]{permission(),"android.permission.READ_MEDIA_VISUAL_USER_SELECTED",PLACE}
                      :new String[]{permission(),PLACE},10);
                });
                return;
            }
            worker.execute(()->{
                if(method.equals("sample"))cancel.set(false);
                if(!method.equals("scan")&&!method.equals("access")&&!method.equals("pending")&&!method.equals("idle"))quiet.set(true);
                boolean processing=method.equals("prepare") || method.equals("duplicates") || method.equals("repeats")
                    || method.equals("save") || method.equals("review");
                if(processing)ProcessingService.begin(MainActivity.this,"Preparing videos");
                try{
                    cancel.set(false);
                    JSONObject params=new JSONObject(json);
                    if(method.equals("access")){respond(token,allowed(),null);return;}
                    if(method.equals("idle")){if(allowed()&&visible)prepareRepeats();respond(token,true,null);return;}
                    if(!allowed()&&!vault.demo&&!method.equals("sample"))throw new Exception("Allow video access so the latest recordings can be protected.");
                    if(dev&&method.equals("verifyTrashRequest")){
                        // Construct but never launch Android's consent request during the test.
                        respond(token,vault.trash(params)!=null,null);
                        return;
                    }
                    if(dev&&method.equals("fixture")){
                        try {
                            respond(token,Class.forName("com.makeroom.app.Fixture")
                              .getMethod("run",MainActivity.class).invoke(null,MainActivity.this),null);
                        } catch(java.lang.reflect.InvocationTargetException e){ throw new Exception(e.getCause()); }
                        return;
                    }
                    if(method.equals("trash") || method.equals("purge")){
                        boolean purge=method.equals("purge");
                        PendingIntent intent=purge?vault.purge():vault.trash(params);
                        runOnUiThread(()->{
                            if(consent!=-1){respond(token,null,"An Android request is already open.");return;}
                            consent=token;
                            try{startIntentSenderForResult(intent.getIntentSender(),purge?13:11,null,0,0,0);}
                            catch(Exception e){consent=-1;respond(token,null,"Android couldn’t open Trash.");}
                        });
                        return;
                    }
                    Object result=vault.dispatch(method,params);
                    respond(token,result,null);
                    if(processing && (!method.equals("prepare") || params.optBoolean("encode",true))
                            && (!method.equals("review") || params.getJSONArray("remove").length()>0))
                        ProcessingService.completed(MainActivity.this);
                }catch(Exception e){
                    if(dev)android.util.Log.e("MakeRoom","Operation failed: "+method,e);
                    respond(token,null,cancel.get()?"Canceled":e.getMessage()==null?"Couldn’t complete this operation.":e.getMessage());
                }finally{if(processing)ProcessingService.end(MainActivity.this);}
            });
        }
    }
    @Override public void onRequestPermissionsResult(int code,String[] names,int[] grants){
        super.onRequestPermissionsResult(code,names,grants);
        if(code==10){respond(consent,allowed(),null);consent=-1;}
        if(code==12){respond(consent,getSystemService(NotificationManager.class).areNotificationsEnabled(),null);consent=-1;}
    }
    @Override public void onActivityResult(int code,int result,Intent data){
        super.onActivityResult(code,result,data);
        if(code==11&&result==RESULT_OK&&vault.finishing)getSharedPreferences("unfinished",0).edit().remove("cleanup").apply();
        if(code==11&&result==RESULT_OK)vault.trashed=new java.util.ArrayList<>(vault.pendingTrash);
        if(code==13&&result==RESULT_OK)vault.trashed.clear();
        if(code==11||code==13){respond(consent,result==RESULT_OK,null);consent=-1;}
    }
    @Override public void onBackPressed(){
        web.evaluateJavascript("window.roomBack?.() ?? false",v->{if(!"true".equals(v))moveTaskToBack(true);});
    }
    @Override protected void onDestroy(){
        cancel.set(true);
        worker.shutdownNow();
        web.destroy();
        super.onDestroy();
    }
}
