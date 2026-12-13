package cn.grlctv.yn;

import android.content.Context;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/** Foreground-only LAN settings and uploads. No account, token, cloud service or third-party server dependency. */
public final class UploadServer {
    public interface Listener extends LanSettings.Provider{
        void onSaved(MediaLibrary.Item item);
        void onError(String message);
        void onSettingsSaved(HashSet<String> keys);
        byte[] qr(String name);
    }
    interface DlnaApi{
        default boolean active(){return true;}
        String description(String host);
        byte[] icon();
        String scpd(String service);
        DlnaResponse control(String service,String soapAction,String body);
        String subscribe(String service,String callback,String timeout);
        void unsubscribe(String sid);
    }
    interface ControlApi{
        JSONObject state();
        JSONObject action(JSONObject request,java.net.InetAddress client);
        byte[] frame();
        JSONObject roots();
        JSONObject receiveTree(String handle);
        SafStore.ContentResult content(String handle);
        JSONObject transfer(JSONArray sources,String destination,String mode);
        JSONObject conflicts(JSONArray sources,String destination);
        JSONObject transferStart(JSONArray sources,String destination,String mode,JSONObject choices);
        JSONObject transferStatus(String id);
        JSONObject play(String handle);
        JSONObject list(String dir);
        JSONObject mkdir(String dir,String name);
        JSONObject delete(String handle);
        JSONObject upload(String dir,String name,InputStream input,long length);
        JSONObject uploadStart(String id,String dir,String name,long length);
        JSONObject uploadChunk(String id,long offset,InputStream input,long length);
        JSONObject uploadStatus(String id);
        JSONObject uploadFinish(String id);
        JSONObject uploadAbort(String id);
    }
    static final class DlnaResponse{
        int code=200;
        String type="text/xml; charset=utf-8";
        String body="";
    }
    private static final int MAX_JSON=64*1024;
    private static final int MAX_CHUNK_BYTES=64*1024*1024;
    private static final int MAX_WORKERS=4;
    private static final int HEADER_TIMEOUT_MS=2000;
    private static final long MAX_REQUEST_MS=TimeUnit.HOURS.toMillis(2);
    /** 上传允许手机灭屏暂停几十秒，但不能让空连接占着 worker 直到两小时总期限。 */
    static final int BODY_IDLE_TIMEOUT_MS=60000;
    /** Read-only ring buffer of recent DLNA HTTP traffic, exposed through /api/control/state. */
    private static final java.util.Deque<String> DLNA_TRACE=new java.util.concurrent.ConcurrentLinkedDeque<>();
    static JSONArray dlnaTrace(){JSONArray out=new JSONArray();for(String line:DLNA_TRACE)out.put(line);return out;}
    static void traceDlna(String line){
        while(DLNA_TRACE.size()>=80)DLNA_TRACE.pollFirst();
        DLNA_TRACE.addLast(System.currentTimeMillis()+" "+line);
    }
    private static String head(String value){return value==null||value.isEmpty()?"-":value;}
    private static String clip(String value,int max){
        if(value==null)return "-";
        String text=value.replaceAll("\\s+"," ");
        return text.length()>max?text.substring(0,max)+"...":text;
    }
    private final Context context;
    private final Listener listener;
    private final LanSettings settings;
    private final DlnaApi dlna;
    private final ControlApi controlApi;
    private final int requestedPort;
    private final byte[] page;
    private ServerSocket socket;
    private Thread thread;
    private int port;
    private volatile boolean running;
    private volatile boolean failed;
    private final Object lifecycleLock=new Object();
    private long generation;
    private final Set<Socket> clients=java.util.Collections.synchronizedSet(new HashSet<>());
    private final Set<Thread> workers=java.util.Collections.synchronizedSet(new HashSet<>());
    private final Semaphore permits=new Semaphore(MAX_WORKERS);
    private final ScheduledExecutorService deadlines=Executors.newSingleThreadScheduledExecutor(r->{Thread t=new Thread(r,"脱岗TV 请求时限");t.setDaemon(true);return t;});

    UploadServer(Context context,int port,Listener listener,LanSettings settings){
        this(context,port,listener,settings,null);
    }
    UploadServer(Context context,int port,Listener listener,LanSettings settings,DlnaApi dlna){
        this(context,port,listener,settings,dlna,null);
    }
    UploadServer(Context context,int port,Listener listener,LanSettings settings,DlnaApi dlna,ControlApi controlApi){
        this.context=context.getApplicationContext();this.listener=listener;this.settings=settings;this.dlna=dlna;this.controlApi=controlApi;this.requestedPort=port;
        this.page=pageBytes();
    }
    boolean start(){
        try{
            socket=new ServerSocket();socket.setReuseAddress(true);
            try{socket.bind(new InetSocketAddress(java.net.InetAddress.getByName("0.0.0.0"),requestedPort));}
            catch(IOException v4){socket.close();socket=new ServerSocket();socket.setReuseAddress(true);socket.bind(new InetSocketAddress(requestedPort));}
            port=socket.getLocalPort();if(port!=requestedPort){socket.close();socket=null;failed=true;return false;}
        }catch(IOException e){failed=true;return false;}
        synchronized(lifecycleLock){generation++;running=true;}
        thread=new Thread(this::loop,"脱岗TV 局域网");thread.setDaemon(true);thread.start();return true;
    }
    int port(){return port;}
    boolean failed(){return failed;}
    void stop(){
        synchronized(lifecycleLock){running=false;generation++;}
        deadlines.shutdownNow();
        try{if(socket!=null)socket.close();}catch(IOException ignored){}socket=null;
        Socket[] accepted; synchronized(clients){accepted=clients.toArray(new Socket[0]);}
        for(Socket client:accepted)try{client.close();}catch(IOException ignored){}
        Thread[] activeWorkers; synchronized(workers){activeWorkers=workers.toArray(new Thread[0]);}
        for(Thread worker:activeWorkers)worker.interrupt();
    }
    private boolean active(long token){return running&&token==generation;}
    private static void closeQuietly(Socket socket){try{socket.close();}catch(IOException ignored){}}

    private void loop(){
        while(running){
            final ServerSocket server=socket;if(server==null)return;final Socket client;
            try{client=server.accept();}catch(IOException e){if(!running)return;continue;}
            while(running){try{if(permits.tryAcquire(200,TimeUnit.MILLISECONDS))break;}catch(InterruptedException e){closeQuietly(client);Thread.currentThread().interrupt();return;}}
            if(!running){closeQuietly(client);permits.release();return;}
            try{client.setSoTimeout(HEADER_TIMEOUT_MS);}catch(IOException e){closeQuietly(client);permits.release();continue;}
            final long token; synchronized(lifecycleLock){if(!running){closeQuietly(client);permits.release();continue;}token=generation;clients.add(client);}
            final ScheduledFuture<?> deadline;
            try{deadline=deadlines.schedule(()->closeQuietly(client),MAX_REQUEST_MS,TimeUnit.MILLISECONDS);}
            catch(RuntimeException e){clients.remove(client);closeQuietly(client);permits.release();continue;}
            Thread worker=new Thread(()->{
                workers.add(Thread.currentThread());
                try(Socket c=client){handle(c,token);}
                catch(IOException|RuntimeException ignored){}
                finally{deadline.cancel(false);clients.remove(client);workers.remove(Thread.currentThread());permits.release();}
            },"脱岗TV 局域网请求");
            worker.setDaemon(true);worker.start();
        }
    }
    private void handle(Socket client,long token)throws IOException{
        String remote=client.getInetAddress().getHostAddress();
        if(!allowedClient(client)){
            traceDlna("HTTP REJECT client "+remote);
            respond(client,403,"text/plain; charset=utf-8","仅允许局域网访问。",false,new HashMap<>());return;}
        BufferedInputStream input=new BufferedInputStream(client.getInputStream(),8192);
        Request request=readRequest(input);
        if(request==null){
            traceDlna("HTTP REJECT bad-request "+remote);
            respond(client,400,"text/plain; charset=utf-8","请求格式不正确。",false,new HashMap<>());return;}
        traceDlna("HTTP "+remote+" "+request.method+" "+request.path
                +" host="+head(request.headers.get("host"))
                +" origin="+head(request.headers.get("origin")));
        try{client.setSoTimeout(20000);}catch(IOException ignored){}
        String path=request.path;int mark=path.indexOf('?');String route=mark<0?path:path.substring(0,mark);
        boolean dlnaControl=route.startsWith("/dlna/control/");
        if(!validHost(request.headers.get("host"))||!validOrigin(request.headers.get("host"),request.headers.get("origin"),request.method.equals("POST")&&!dlnaControl)){
            traceDlna("HTTP REJECT host/origin "+remote+" "+request.method+" "+path);
            respond(client,403,"text/plain; charset=utf-8","请求地址不被允许。",false,new HashMap<>());return;
        }
        if(route.startsWith("/dlna/")){
            handleDlna(client,request,route,path,input,token);return;
        }
        if(route.equals("/")||route.equals("/upload")){
            if(request.method.equals("GET")||request.method.equals("HEAD")){
                respond(client,200,"text/html; charset=utf-8",new String(page,StandardCharsets.UTF_8),request.method.equals("HEAD"),securityHeaders(true));return;
            }
            if(!route.equals("/upload")){method(client,"GET, HEAD");return;}
        }
        if(route.equals("/api/state")){
            if(!request.method.equals("GET")&&!request.method.equals("HEAD")){method(client,"GET, HEAD");return;}
            respondJson(client,200,settings.state(),request.method.equals("HEAD"));return;
        }
        if(route.equals("/api/options")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            String kind=query(path,"kind"),q=query(path,"q");if(q.length()>80)q=q.substring(0,80);
            if(!kind.equals("city")&&!kind.equals("city2")&&!kind.equals("app")&&!kind.equals("scenes")&&!kind.equals("holidays")){respondJson(client,400,error("不支持选项。"));return;}
            respondJson(client,200,settings.options(kind,q),false);return;
        }
        if(route.equals("/api/settings")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"设置内容过大。":"没有收到设置。"));return;}
            String body=readBody(input,request.length);
            if(body==null){respondJson(client,400,error("设置内容不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception e){respondJson(client,400,error("设置格式不正确。"));return;}
            LanSettings.Result result; synchronized(lifecycleLock){if(!active(token))return;result=settings.save(json);}
            if(!result.ok){respondJson(client,result.conflict?409:400,stateError(result));return;}
            JSONObject out=new JSONObject();try{out.put("ok",true).put("state",result.state).put("changed",new JSONArray(result.keys));}catch(Exception ignored){}
            respondJson(client,200,out,false);if(active(token))listener.onSettingsSaved(result.keys);return;        }
        if(route.equals("/api/action")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"操作内容过大。":"没有收到操作。"));return;}
            String body=readBody(input,request.length);
            if(body==null){respondJson(client,400,error("操作内容不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception e){respondJson(client,400,error("操作格式不正确。"));return;}
            LanSettings.ActionResult result;synchronized(lifecycleLock){if(!active(token))return;result=settings.act(json);}
            if(!result.ok){respondJson(client,400,actionError(result));return;}
            JSONObject out=new JSONObject();try{out.put("ok",true).put("message",result.message).put("state",result.state);}catch(Exception ignored){}
            respondJson(client,200,out,false);return;
        }
        if(route.equals("/api/control/state")){
            if(!request.method.equals("GET")&&!request.method.equals("HEAD")){method(client,"GET, HEAD");return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.state():error("控制服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?200:503,out,request.method.equals("HEAD"));return;
        }
        if(route.equals("/api/control/frame")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("控制服务未启动。"));return;}
            byte[] image=controlApi.frame();
            if(image==null||image.length==0){respond(client,503,"text/plain; charset=utf-8","同屏触控未开启。",false,securityHeaders(false));return;}
            Map<String,String> headers=securityHeaders(false);headers.put("Cache-Control","no-store, no-cache, must-revalidate, max-age=0");headers.put("Pragma","no-cache");
            respondBytes(client,200,"image/jpeg",image,false,headers);return;
        }
        if(route.equals("/api/control/action")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"操作内容过大。":"没有收到操作。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("操作内容不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception e){respondJson(client,400,error("操作格式不正确。"));return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.action(json,client.getInetAddress()):error("控制服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?(out.optBoolean("ok")?200:400):503,out,false);return;
        }
        if(route.equals("/api/files/roots")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.roots():error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/receive")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,411,error("没有收到目录选择。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("目录选择不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("目录选择格式不正确。"));return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.receiveTree(json.optString("handle")):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/content")){
            if(!request.method.equals("GET")&&!request.method.equals("HEAD")){method(client,"GET, HEAD");return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            String handle=query(path,"handle");
            if(handle==null||handle.isEmpty()){respondJson(client,400,error("缺少文件句柄。"));return;}
            SafStore.ContentResult opened=controlApi.content(handle);
            if(opened==null||opened.content==null){
                JSONObject out=opened!=null&&opened.error!=null?opened.error:error("文件不存在。");
                respondJson(client,fileCode(out.optString("error")),out,false);return;
            }
            SafStore.Content content=opened.content;
            try{
                long start=0,end=content.length-1;
                int code=200;
                String range=request.headers.get("range");
                if(range!=null&&!range.isEmpty()){
                    long[] parsed=parseRange(range,content.length);
                    if(parsed==null){
                        Map<String,String> headers=securityHeaders(false);headers.put("Content-Range","bytes */"+content.length);
                        respond(client,416,"text/plain; charset=utf-8","请求的文件范围无效。",false,headers);return;
                    }
                    start=parsed[0];end=parsed[1];code=206;
                }
                Map<String,String> headers=securityHeaders(false);
                headers.put("Accept-Ranges","bytes");
                headers.put("Content-Disposition","inline; filename*=UTF-8''"
                        +URLEncoder.encode(content.name==null?"file":content.name,"UTF-8").replace("+","%20"));
                if(code==206)headers.put("Content-Range","bytes "+start+"-"+end+"/"+content.length);
                respondStream(client,code,content.mime,content.input,start,end-start+1,
                        request.method.equals("HEAD"),headers,token);
            }finally{
                content.close();
            }
            return;
        }
        if(route.equals("/api/files/play")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,411,error("没有收到播放请求。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("播放请求不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("播放请求格式不正确。"));return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.play(json.optString("handle")):error("播放服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?(out.optBoolean("ok")?200:400):503,out,false);return;
        }
        if(route.equals("/api/files/transfer/status")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            String id=query(path,"id");
            JSONObject out=active(token)&&controlApi!=null?controlApi.transferStatus(id):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?(out.optBoolean("ok")?200:400):503,out,false);return;
        }
        if(route.equals("/api/files/conflicts")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error("传输列表无效。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("传输列表不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("传输列表格式不正确。"));return;}
            JSONArray sources=json.optJSONArray("sources");
            JSONObject out=active(token)&&controlApi!=null
                    ?controlApi.conflicts(sources,json.optString("destination")):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/transfer/start")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error("传输列表无效。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("传输列表不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("传输列表格式不正确。"));return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.transferStart(json.optJSONArray("sources"),
                    json.optString("destination"),json.optString("mode"),json.optJSONObject("choices")):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/transfer")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"传输列表过大。":"没有收到传输列表。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("传输列表不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("传输列表格式不正确。"));return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            JSONArray sources=json.optJSONArray("sources");
            JSONObject out=controlApi.transfer(sources,json.optString("destination"),json.optString("mode"));
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/list")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            String dir=query(path,"dir");if(dir.length()>8192)dir=dir.substring(0,8192);
            JSONObject out=active(token)&&controlApi!=null?controlApi.list(dir):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?(out.optBoolean("ok")?200:400):503,out,false);return;
        }
        if(route.equals("/api/files/mkdir")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"目录信息过大。":"没有收到目录信息。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("目录信息不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception e){respondJson(client,400,error("目录格式不正确。"));return;}
            JSONObject out=active(token)&&controlApi!=null?controlApi.mkdir(json.optString("dir"),json.optString("name")):error("文件服务未启动。");
            respondJson(client,active(token)&&controlApi!=null?(out.optBoolean("ok")?200:400):503,out,false);return;
        }
        if(route.equals("/api/files/delete")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"删除信息过大。":"没有收到删除信息。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("删除信息不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception e){respondJson(client,400,error("删除格式不正确。"));return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            JSONObject out=controlApi.delete(json.optString("handle"));
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/upload/start")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"上传信息过大。":"没有收到上传信息。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("上传信息不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("上传信息格式不正确。"));return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            JSONObject out=controlApi.uploadStart(json.optString("uploadId"),json.optString("dir"),json.optString("name"),json.optLong("size",-1));
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/upload/chunk")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            client.setSoTimeout(BODY_IDLE_TIMEOUT_MS);
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            if(request.length<=0){respond(client,411,"text/plain; charset=utf-8","没有收到文件分块。",false,securityHeaders(false));return;}
            if(request.length>MAX_CHUNK_BYTES){respond(client,413,"text/plain; charset=utf-8","文件分块过大。",false,securityHeaders(false));drainRejectedBody(client,input,request.length);return;}
            String id=query(path,"uploadId"),offsetText=query(path,"offset");
            long offset;try{offset=Long.parseLong(offsetText);}catch(RuntimeException ignored){respondJson(client,400,error("分块偏移不正确。"));drainRejectedBody(client,input,request.length);return;}
            if(id.isEmpty()||offset<0){respondJson(client,400,error("分块信息不正确。"));drainRejectedBody(client,input,request.length);return;}
            Limited body=new Limited(input,request.length);
            JSONObject out=controlApi.uploadChunk(id,offset,body,request.length);
            int code=active(token)&&controlApi!=null?fileCode(out.optString("error")):503;
            respondJson(client,code,out,false);if(code>=400)drainRejectedBody(client,input,body.remaining());
            return;
        }
        if(route.equals("/api/files/upload/status")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            JSONObject out=controlApi.uploadStatus(query(path,"uploadId"));
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/upload/finish")||route.equals("/api/files/upload/abort")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respondJson(client,request.length>MAX_JSON?413:411,error(request.length>MAX_JSON?"上传信息过大。":"没有收到上传信息。"));return;}
            String body=readBody(input,request.length);if(body==null){respondJson(client,400,error("上传信息不完整。"));return;}
            JSONObject json;try{json=new JSONObject(body);}catch(Exception ignored){respondJson(client,400,error("上传信息格式不正确。"));return;}
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            JSONObject out=route.endsWith("/finish")?controlApi.uploadFinish(json.optString("uploadId")):controlApi.uploadAbort(json.optString("uploadId"));
            respondJson(client,active(token)&&controlApi!=null?fileCode(out.optString("error")):503,out,false);return;
        }
        if(route.equals("/api/files/upload")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            client.setSoTimeout(BODY_IDLE_TIMEOUT_MS);
            if(!active(token)||controlApi==null){respondJson(client,503,error("文件服务未启动。"));return;}
            if(request.length<=0){respond(client,411,"text/plain; charset=utf-8","没有收到文件。",false,securityHeaders(false));return;}
            if(request.length>SafStore.MAX_FILE_BYTES){respond(client,413,"text/plain; charset=utf-8","文件太大，单个文件不能超过 5 GB。",false,securityHeaders(false));drainRejectedBody(client,input,request.length);return;}
            String dir=query(path,"dir"),name=query(path,"name");
            Limited body=new Limited(input,request.length);
            JSONObject out=controlApi.upload(dir,name,body,request.length);
            int code=out.optBoolean("ok")?201:400;
            String error=out.optString("error");
            if(error.contains("too large"))code=413;else if(error.contains("denied"))code=403;else if(error.contains("conflict"))code=409;
            respondJson(client,code,out,false);if(code>=400)drainRejectedBody(client,input,body.remaining());
            return;
        }
        if(route.equals("/api/qr")){
            if(!request.method.equals("GET")){method(client,"GET");return;}
            String name=query(path,"name");
            if(!name.equals("qr_wx_pay")&&!name.equals("qr_ali_pay")&&!name.equals("qr_wx_tip")){respond(client,404,"text/plain; charset=utf-8","没有这个图片。",false,securityHeaders(false));return;}
            byte[] image=active(token)?listener.qr(name):null;
            if(image==null){respond(client,404,"text/plain; charset=utf-8","没有这个图片。",false,securityHeaders(false));return;}
            respondBytes(client,200,"image/png",image,false,securityHeaders(false));return;
        }
        if(route.equals("/upload")){
            if(!request.method.equals("POST")){method(client,"GET, HEAD, POST");return;}
            client.setSoTimeout(BODY_IDLE_TIMEOUT_MS);
            upload(client,request,path,token,input);return;
        }
        respond(client,404,"text/plain; charset=utf-8","没有这个页面。",false,securityHeaders(false));
    }
    private void handleDlna(Socket client,Request request,String route,String path,InputStream input,long token)throws IOException{
        if(!active(token)||dlna==null||!dlna.active()){respond(client,503,"text/plain; charset=utf-8","DLNA 未启动。",false,new HashMap<>());return;}
        traceDlna("REQ "+client.getInetAddress().getHostAddress()+" "+request.method+" "+path
                +" soap="+head(request.headers.get("soapaction"))
                +" callback="+head(request.headers.get("callback"))
                +" host="+head(request.headers.get("host")));
        if(route.equals("/dlna/description.xml")||route.equals("/dlna/icon.png")||route.matches("/dlna/[^/]+\\.xml")){
            if(!request.method.equals("GET")&&!request.method.equals("HEAD")){method(client,"GET, HEAD");return;}
            boolean head=request.method.equals("HEAD");
            if(route.equals("/dlna/description.xml")){
                String xml=dlna.description(request.headers.get("host"));
                if(xml==null){respond(client,404,"text/plain; charset=utf-8","没有设备描述。",false,new HashMap<>());return;}
                respond(client,200,"application/xml; charset=utf-8",xml,head,securityHeaders(false));return;
            }
            if(route.equals("/dlna/icon.png")){
                byte[] png=dlna.icon();
                if(png==null){respond(client,404,"text/plain; charset=utf-8","没有图标。",false,new HashMap<>());return;}
                respondBytes(client,200,"image/png",png,head,securityHeaders(false));return;
            }
            String service=route.substring("/dlna/".length(),route.length()-4);
            String xml=dlna.scpd(service);
            if(xml==null){respond(client,404,"text/plain; charset=utf-8","没有这个服务。",false,new HashMap<>());return;}
            respond(client,200,"application/xml; charset=utf-8",xml,head,securityHeaders(false));return;
        }
        if(route.startsWith("/dlna/control/")){
            if(!request.method.equals("POST")){method(client,"POST");return;}
            if(request.length<=0||request.length>MAX_JSON){respond(client,request.length>MAX_JSON?413:411,"text/plain; charset=utf-8","DLNA 请求大小不正确。",false,new HashMap<>());return;}
            String service=route.substring("/dlna/control/".length());
            if(!service.equals("ConnectionManager")&&!service.equals("AVTransport")&&!service.equals("RenderingControl")){respond(client,404,"text/plain; charset=utf-8","没有这个服务。",false,new HashMap<>());return;}
            String body=readBody(input,request.length);if(body==null){respond(client,400,"text/plain; charset=utf-8","DLNA 请求不完整。",false,new HashMap<>());return;}
            String action=request.headers.get("soapaction");
            traceDlna("SOAP "+service+" action="+head(action)+" body="+clip(body,4000));
            DlnaResponse out=dlna.control(service,action,body);
            if(out==null)out=new DlnaResponse();
            traceDlna("RESP "+out.code+" "+clip(out.body,1000));
            respond(client,out.code,out.type,out.body==null?"":out.body,false,new HashMap<>());return;
        }
        if(route.startsWith("/dlna/events/")){
            String service=route.substring("/dlna/events/".length());
            if(!service.equals("AVTransport")&&!service.equals("RenderingControl")){respond(client,404,"text/plain; charset=utf-8","没有这个事件服务。",false,new HashMap<>());return;}
            if(request.method.equals("SUBSCRIBE")){
                // Windows/Play To sends the callback in the Callback header; the query-string form
                // is the legacy alternative. Accepting both is required before it will send Play.
                String callback=request.headers.get("callback");
                if(callback==null||callback.isEmpty())callback=query(path,"callback");
                String timeout=request.headers.get("timeout");
                String sid=dlna.subscribe(service,callback,timeout==null?"Second-1800":timeout);
                traceDlna("SUBSCRIBE "+service+" callback="+head(callback)+" timeout="+head(timeout)+" sid="+head(sid));
                if(sid==null){respond(client,400,"text/plain; charset=utf-8","订阅地址不被允许。",false,new HashMap<>());return;}
                Map<String,String> headers=new HashMap<>();headers.put("SID",sid);headers.put("Timeout","Second-1800");
                respond(client,200,"text/plain; charset=utf-8","",false,headers);return;
            }
            if(request.method.equals("UNSUBSCRIBE")){
                String sid=request.headers.get("sid");if(sid!=null)dlna.unsubscribe(sid);
                respond(client,200,"text/plain; charset=utf-8","",false,new HashMap<>());return;
            }
            method(client,"SUBSCRIBE, UNSUBSCRIBE");return;
        }
        respond(client,404,"text/plain; charset=utf-8","没有这个 DLNA 页面。",false,new HashMap<>());
    }
    private void upload(Socket client,Request request,String path,long token,InputStream input)throws IOException{
        if(!active(token))return;
        if(request.length<=0){respond(client,411,"text/plain; charset=utf-8","没有收到文件。",false,securityHeaders(false));return;}
        if(request.length>MediaLibrary.LIMIT){respond(client,413,"text/plain; charset=utf-8","文件太大，单个文件请小于 400 MB。",false,securityHeaders(false));drainRejectedBody(client,input,request.length);return;}
        String name=query(path,"name");
        Limited body=new Limited(input,request.length);
        boolean accepted=false;
        try{
            MediaLibrary.Item item=MediaLibrary.save(context,body,name,request.length);
            if(!active(token)){MediaLibrary.delete(item);return;}
            accepted=true;
            respond(client,201,"text/plain; charset=utf-8","ok",false,securityHeaders(false));listener.onSaved(item);
        }catch(IOException e){
            String reason=e.getMessage();
            if("too large".equals(reason))respond(client,413,"text/plain; charset=utf-8","单个文件请小于 400 MB。",false,securityHeaders(false));
            else if("quota".equals(reason))respond(client,413,"text/plain; charset=utf-8","电视上的 脱岗TV 空间已满，请先删除一些照片或视频。",false,securityHeaders(false));
            else if("empty".equals(reason))respond(client,400,"text/plain; charset=utf-8","没有收到文件内容。",false,securityHeaders(false));
            else respond(client,415,"text/plain; charset=utf-8","只支持图片和视频。",false,securityHeaders(false));
            if(active(token))listener.onError(e.getMessage());
        }finally{
            if(!accepted)drainRejectedBody(client,input,body.remaining());
        }
    }
    private static int fileCode(String error){
        if(error==null||error.isEmpty())return 200;
        if(error.contains("too large"))return 413;
        if(error.contains("denied"))return 403;
        if(error.contains("conflict")||error.contains("offset")||error.contains("not empty"))return 409;
        if(error.contains("expired"))return 410;
        if(error.contains("missing"))return 404;
        if(error.contains("protected"))return 403;
        if(error.contains("busy"))return 503;
        return 400;
    }
    private void method(Socket client,String allow)throws IOException{
        Map<String,String> headers=securityHeaders(false);headers.put("Allow",allow);
        respond(client,405,"text/plain; charset=utf-8","请求方法不被允许。",false,headers);
    }
    private static boolean allowedClient(Socket client){
        java.net.InetAddress address=client.getInetAddress();return address.isLoopbackAddress()||Net.lanIp(address.getHostAddress());
    }
    private boolean validHost(String host){
        Authority authority=authority(host);
        if(authority==null)return false;
        if(authority.port!=-1&&authority.port!=port)return false;
        if(authority.name.equalsIgnoreCase("localhost"))return true;
        if(!literal(authority.name))return false;
        try{
            java.net.InetAddress address=java.net.InetAddress.getByName(authority.name);
            if(address.isLoopbackAddress())return true;
            String ip=address.getHostAddress();
            for(java.util.Enumeration<java.net.NetworkInterface> n=java.net.NetworkInterface.getNetworkInterfaces();n!=null&&n.hasMoreElements();){
                for(java.util.Enumeration<java.net.InetAddress> a=n.nextElement().getInetAddresses();a.hasMoreElements();)if(a.nextElement().getHostAddress().equals(ip))return true;
            }
        }catch(Exception ignored){}
        return false;
    }
    private static Authority authority(String value){
        if(value==null||value.isEmpty())return null;String host=value.trim(),name;int supplied=-1;
        if(host.startsWith("[")){
            int end=host.indexOf(']');if(end<0)return null;name=host.substring(1,end);
            if(end+1<host.length()){if(host.charAt(end+1)!=':')return null;supplied=parsePort(host.substring(end+2));}
        }else{
            int colon=host.lastIndexOf(':');
            if(colon>=0){if(host.indexOf(':')!=colon)return null;name=host.substring(0,colon);supplied=parsePort(host.substring(colon+1));}
            else name=host;
        }
        if(name.isEmpty()||supplied<-1)return null;return new Authority(name,supplied);
    }
    private static boolean literal(String name){return name.indexOf(':')>=0||name.matches("[0-9.]+");}
    private static String normalizedHost(String name){
        if(name.startsWith("[")&&name.endsWith("]"))name=name.substring(1,name.length()-1);
        if(literal(name))try{return java.net.InetAddress.getByName(name).getHostAddress().toLowerCase(java.util.Locale.US);}catch(Exception ignored){}
        return name.toLowerCase(java.util.Locale.US);
    }
    private static int parsePort(String value){try{int p=Integer.parseInt(value);return p>=1&&p<=65535?p:-2;}catch(RuntimeException e){return -2;}}
    private static boolean validOrigin(String host,String origin,boolean requireOrigin){
        if(origin==null||origin.isEmpty())return !requireOrigin;
        if(origin.equals("null")||(!origin.startsWith("http://")&&!origin.startsWith("https://")))return false;
        try{
            java.net.URI uri=new java.net.URI(origin);String originHost=uri.getHost();if(originHost==null||!uri.getScheme().equalsIgnoreCase("http"))return false;
            if(uri.getRawUserInfo()!=null||uri.getRawQuery()!=null||uri.getRawFragment()!=null||(uri.getRawPath()!=null&&!uri.getRawPath().isEmpty()))return false;
            if(!originHost.equalsIgnoreCase("localhost")&&!literal(originHost.replace("[","").replace("]","")))return false;
            Authority expected=authority(host);if(expected==null)return false;int p=uri.getPort();if(p<0)p=80;
            int expectedPort=expected.port<0?80:expected.port;
            return normalizedHost(originHost).equals(normalizedHost(expected.name))&&p==expectedPort;
        }catch(Exception ignored){return false;}
    }
    private static final class Authority{final String name;final int port;Authority(String name,int port){this.name=name;this.port=port;}}
    private static Request readRequest(InputStream in)throws IOException{
        Request r=new Request();int total=0,count=0;
        String line;while((line=readLine(in))!=null){total+=line.length()+2;if(total>16384||++count>64)return null;if(line.isEmpty())break;
            if(r.method==null){String[] p=line.split(" ");if(p.length!=3||!p[2].startsWith("HTTP/1.")||!p[1].startsWith("/"))return null;r.method=p[0];r.path=p[1];}
            else{int colon=line.indexOf(':');if(colon<=0)return null;String key=line.substring(0,colon).trim().toLowerCase(java.util.Locale.US),value=line.substring(colon+1).trim();
                if(key.equals("content-length")){if(r.length>=0)return null;r.length=parseLength(value);if(r.length<0)return null;}
                else if(key.equals("transfer-encoding"))return null;else r.headers.put(key,value);}
        }
        if(r.method==null)return null;return r;
    }
    private static long parseLength(String value){if(!value.matches("[0-9]+"))return -1;try{return Long.parseLong(value);}catch(RuntimeException e){return -1;}}
    private static String readBody(InputStream in,long length)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream((int)Math.min(length,8192));byte[] buffer=new byte[8192];long left=length;
        while(left>0){int n=in.read(buffer,0,(int)Math.min(buffer.length,left));if(n<0)return null;out.write(buffer,0,n);left-=n;}
        return new String(out.toByteArray(),StandardCharsets.UTF_8);
    }
    private static String query(String path,String key){
        int mark=path.indexOf('?');if(mark<0)return key.equals("name")?"upload":"";
        for(String pair:path.substring(mark+1).split("&")){int eq=pair.indexOf('=');if(eq<=0||!pair.substring(0,eq).equals(key))continue;try{return URLDecoder.decode(pair.substring(eq+1),"UTF-8");}catch(Exception ignored){return key.equals("name")?"upload":"";}}
        return key.equals("name")?"upload":"";
    }
    private static String readLine(InputStream in)throws IOException{
        ByteArrayOutputStream out=new ByteArrayOutputStream(128);int ch;
        while((ch=in.read())!=-1){if(ch=='\n')break;if(ch!='\r')out.write(ch);if(out.size()>8192)return null;}
        if(ch==-1&&out.size()==0)return null;return new String(out.toByteArray(),StandardCharsets.UTF_8);
    }
    private byte[] pageBytes(){
        try(InputStream in=context.getResources().openRawResource(R.raw.lan_config)){
            ByteArrayOutputStream out=new ByteArrayOutputStream();byte[] buffer=new byte[8192];int n;while((n=in.read(buffer))>=0)out.write(buffer,0,n);return out.toByteArray();
        }catch(IOException e){return "<!doctype html><meta charset=utf-8><p>页面加载失败</p>".getBytes(StandardCharsets.UTF_8);}
    }
    private static JSONObject error(String message){JSONObject o=new JSONObject();try{o.put("error",message);}catch(Exception ignored){}return o;}
    private static JSONObject stateError(LanSettings.Result result){JSONObject o=new JSONObject();try{o.put("error",result.error).put("state",result.state);}catch(Exception ignored){}return o;}
    private static JSONObject actionError(LanSettings.ActionResult result){JSONObject o=new JSONObject();try{o.put("error",result.error).put("state",result.state);}catch(Exception ignored){}return o;}
    private static void respondJson(Socket client,int code,JSONObject json)throws IOException{respondJson(client,code,json,false);}
    private static void respondJson(Socket client,int code,JSONObject json,boolean head)throws IOException{respond(client,code,"application/json; charset=utf-8",json.toString(),head,securityHeaders(false));}
    private static Map<String,String> securityHeaders(boolean html){
        Map<String,String> h=new HashMap<>();h.put("X-Content-Type-Options","nosniff");h.put("Referrer-Policy","no-referrer");
        h.put("Content-Security-Policy",html?"default-src 'none'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; connect-src 'self'; img-src 'self' data:; media-src 'self'; base-uri 'none'; form-action 'none'":"default-src 'none'");return h;
    }
    private static void drainRejectedBody(Socket client,InputStream input,long remaining){
        if(remaining<=0)return;
        try{
            // Let the client receive the rejection before it stops sending.
            client.shutdownOutput();
            client.setSoTimeout(20000);
            byte[] buffer=new byte[8192];
            while(remaining>0){
                int read=input.read(buffer,0,(int)Math.min(buffer.length,remaining));
                if(read<0)return;
                remaining-=read;
            }
        }catch(IOException ignored){}
    }
    private static void respond(Socket client,int code,String type,String body,boolean headOnly,Map<String,String> headers)throws IOException{
        respondBytes(client,code,type,body.getBytes(StandardCharsets.UTF_8),headOnly,headers);
    }
    private static void respondBytes(Socket client,int code,String type,byte[] bytes,boolean headOnly,Map<String,String> headers)throws IOException{
        StringBuilder header=new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
            .append("Content-Type: ").append(type).append("\r\nContent-Length: ").append(bytes.length).append("\r\nCache-Control: no-store\r\nConnection: close\r\n");
        for(Map.Entry<String,String> e:headers.entrySet())header.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");header.append("\r\n");
        OutputStream out=client.getOutputStream();out.write(header.toString().getBytes(StandardCharsets.US_ASCII));if(!headOnly)out.write(bytes);out.flush();
    }
    private static void respondStream(Socket client,int code,String type,InputStream input,long start,long length,
                                      boolean headOnly,Map<String,String> headers,long token)throws IOException{
        StringBuilder header=new StringBuilder("HTTP/1.1 ").append(code).append(' ').append(reason(code)).append("\r\n")
            .append("Content-Type: ").append(type).append("\r\nContent-Length: ").append(length)
            .append("\r\nCache-Control: no-store\r\nConnection: close\r\n");
        for(Map.Entry<String,String> e:headers.entrySet())header.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");header.append("\r\n");
        OutputStream out=client.getOutputStream();out.write(header.toString().getBytes(StandardCharsets.US_ASCII));out.flush();
        if(headOnly)return;
        byte[] buffer=new byte[64*1024];
        long skip=start;
        while(skip>0){
            int skipped=input.read(buffer,0,(int)Math.min(buffer.length,skip));
            if(skipped<0)throw new IOException("short file");
            skip-=skipped;
        }
        long remaining=length;
        while(remaining>0){
            int read=input.read(buffer,0,(int)Math.min(buffer.length,remaining));
            if(read<0)throw new IOException("short file");
            out.write(buffer,0,read);remaining-=read;
        }
        out.flush();
    }
    private static long[] parseRange(String value,long length){
        if(length<=0||!value.startsWith("bytes="))return null;
        String span=value.substring(6);
        if(span.indexOf(',')>=0)return null;
        int dash=span.indexOf('-');
        if(dash<0)return null;
        try{
            String left=span.substring(0,dash),right=span.substring(dash+1);
            long start,end;
            if(left.isEmpty()){
                long suffix=Long.parseLong(right);
                if(suffix<=0)return null;
                start=Math.max(0,length-suffix);end=length-1;
            }else{
                start=Long.parseLong(left);
                if(right.isEmpty())end=length-1;else end=Long.parseLong(right);
            }
            if(start<0||end<start||start>=length)return null;
            end=Math.min(end,length-1);
            return new long[]{start,end};
        }catch(RuntimeException ignored){return null;}
    }
    private static String reason(int code){switch(code){case 200:return"OK";case 201:return"Created";case 206:return"Partial Content";case 400:return"Bad Request";case 403:return"Forbidden";case 404:return"Not Found";case 405:return"Method Not Allowed";case 409:return"Conflict";case 411:return"Length Required";case 413:return"Payload Too Large";case 415:return"Unsupported Media Type";case 416:return"Range Not Satisfiable";case 500:return"Internal Server Error";case 503:return"Service Unavailable";default:return"Error";}}
    private static final class Request{String method,path;long length=-1;final Map<String,String> headers=new HashMap<>();}
    private static final class Limited extends InputStream{
        private final InputStream in;private long left;Limited(InputStream in,long left){this.in=in;this.left=left;}
        @Override public int read()throws IOException{if(left<=0)return-1;int b=in.read();if(b>=0)left--;return b;}
        @Override public int read(byte[] b,int off,int len)throws IOException{if(left<=0)return-1;int n=in.read(b,off,(int)Math.min(len,left));if(n>0)left-=n;return n;}
        long remaining(){return left;}
    }
}
