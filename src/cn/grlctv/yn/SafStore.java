package cn.grlctv.yn;

import android.Manifest;
import android.app.Activity;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.os.Environment;
import android.os.ParcelFileDescriptor;
import android.provider.DocumentsContract;
import android.text.TextUtils;
import android.util.Base64;
import android.util.Log;
import android.widget.Toast;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.net.URLConnection;
import java.security.MessageDigest;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

final class SafStore {
    static final int REQUEST_TREE=904;
    static final int REQUEST_FILE_TREE=905;

    static final long MAX_FILE_BYTES=5L*1024*1024*1024;
    private static final long UPLOAD_SESSION_MS=TimeUnit.HOURS.toMillis(2);
    private static final int MAX_UPLOAD_SESSIONS=8;
    private static final Map<String,UploadSession> uploadSessions=new ConcurrentHashMap<>();
    private static final Object uploadCommitLock=new Object();
    private static final int MAX_ITEMS=200;
    private static final int MAX_ROOTS=32;
    private static final int MAX_TRANSFER_ITEMS=100;
    private static final String HANDLE_PREFIX="g1.";
    private static final int MAX_HANDLE_LENGTH=4096;
    private static final int MAX_DOCUMENT_ID_BYTES=2048;
    private static final int MAX_TREE_URI_LENGTH=8192;
    private static final int MAX_NAME_BYTES=255;
    private static final int MAX_NAME_CHARS=255;
    private static final int BUFFER_BYTES=64*1024;
    interface TransferProgress {
        void onFile(String name,int index,int count);
        void onProgress(long copied,long total);
    }
    private static final int BASE64_FLAGS=Base64.URL_SAFE|Base64.NO_WRAP|Base64.NO_PADDING;
    private static final String[] META_COLUMNS={
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
    };
    private static final String[] CHILD_COLUMNS=META_COLUMNS;
    private static final String[] NAME_COLUMNS={
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME
    };
    private static final String META_SORT=DocumentsContract.Document.COLUMN_DISPLAY_NAME+" COLLATE NOCASE ASC";
    private static final String CHILD_SORT="CASE WHEN "+DocumentsContract.Document.COLUMN_MIME_TYPE
            +"='"+DocumentsContract.Document.MIME_TYPE_DIR+"' THEN 0 ELSE 1 END, "
            +DocumentsContract.Document.COLUMN_DISPLAY_NAME+" COLLATE NOCASE ASC, "
            +DocumentsContract.Document.COLUMN_LAST_MODIFIED+" DESC";

    private SafStore() {}

    static void choose(Activity activity) {
        Intent picker=new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        picker.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                |Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                |Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            if(picker.resolveActivity(activity.getPackageManager())!=null){
                activity.startActivityForResult(picker,REQUEST_TREE);
                return;
            }
            activity.startActivityForResult(new Intent(activity,DirectoryPickerActivity.class),REQUEST_FILE_TREE);
        }catch(RuntimeException e){
            Toast.makeText(activity,"无法打开目录选择器，请稍后重试。",Toast.LENGTH_LONG).show();
        }
    }

    static boolean takeResult(Activity activity,int request,int result,Intent data) {
        if(request==REQUEST_FILE_TREE){
            if(result!=Activity.RESULT_OK||data==null||data.getData()==null)return false;
            return acceptFileTree(activity,data.getData());
        }
        if(request!=REQUEST_TREE||result!=Activity.RESULT_OK)return false;
        Uri granting=null;
        int grantingFlags=0;
        boolean hadRead=false;
        try {
            if(data==null)throw new StoreException("invalid");
            Uri picked=data.getData();
            Tree tree=tree(picked);
            granting=tree.uri;
            hadRead=permission(activity,granting).read;
            int takeFlags=data.getFlags()&(Intent.FLAG_GRANT_READ_URI_PERMISSION
                    |Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
            if((takeFlags&Intent.FLAG_GRANT_READ_URI_PERMISSION)==0)throw new StoreException("denied");
            grantingFlags=takeFlags;
            ContentResolver resolver=activity.getContentResolver();
            resolver.takePersistableUriPermission(tree.uri,takeFlags);
            Permission permission=permission(activity,tree.uri);
            if(!permission.read||((takeFlags&Intent.FLAG_GRANT_WRITE_URI_PERMISSION)!=0&&!permission.write)){
                throw new StoreException("denied");
            }
            Metadata metadata=metadata(resolver,tree,documentUri(tree,tree.id),tree.id);
            if(!metadata.dir)throw new StoreException("invalid");
            LanPreferences.setTree(activity,tree.uri);
            LanPreferences.set(activity,LanPreferences.FILE_WRITE,true);
            LanService.broadcastState(LanService.isRunning());
            return true;
        }catch(StoreException e){
            releaseQuietly(activity,granting,grantingFlags,hadRead);
            Toast.makeText(activity,"目录授权失败，请重新选择并允许访问。",Toast.LENGTH_LONG).show();
            return false;
        }catch(RuntimeException e){
            releaseQuietly(activity,granting,grantingFlags,hadRead);
            Toast.makeText(activity,"目录授权失败，请重新选择并允许访问。",Toast.LENGTH_LONG).show();
            return false;
        }
    }

    static boolean acceptFileTree(Context context,Uri picked) {
        if(!"file".equalsIgnoreCase(picked.getScheme())||picked.getPath()==null)return false;
        try{
            Tree tree=tree(picked);
            File directory=tree.root;
            Permission permission=permission(context,tree.uri);
            if(directory==null||!directory.isDirectory()||!permission.read||!permission.write){
                Toast.makeText(context,"目录不可写或存储权限不足，请重新选择。",Toast.LENGTH_LONG).show();
                return false;
            }
            boolean saved=SettingSchema.edit(LanPreferences.prefs(context))
                    .putString(LanPreferences.TREE,tree.uri.toString())
                    .putBoolean(LanPreferences.FILE_WRITE,true)
                    .commit();
            if(!saved){
                Toast.makeText(context,"目录保存失败，请重新选择。",Toast.LENGTH_LONG).show();
                return false;
            }
            LanService.broadcastState(LanService.isRunning());
            return true;
        }catch(StoreException e){
            Log.e("GrlcDirectory","Directory rejected: "+e.code+" uri="+picked);
            Toast.makeText(context,"目录授权失败，请重新选择。",Toast.LENGTH_LONG).show();
            return false;
        }catch(RuntimeException e){
            Log.e("GrlcDirectory","Directory authorization failed",e);
            Toast.makeText(context,"目录授权失败，请重新选择。",Toast.LENGTH_LONG).show();
            return false;
        }
    }

    static JSONObject receiveTree(Context context,String handle) {
        try {
            HandleRef ref=resolveHandle(context,handle,false);
            Permission permission=permission(context,ref.tree.uri);
            if(!permission.read||!permission.write)return error("denied: 此目录未允许写入。");
            Uri selected=ref.tree.uri;
            if(ref.tree.root!=null){
                Directory directory=openFileDirectory(ref.tree,ref.value);
                selected=Uri.fromFile(directory.file.getCanonicalFile());
            }else{
                if(!ref.value.isEmpty()){
                    // A document tree used to be accepted only at its root, which made the web
                    // picker unable to choose any subdirectory of internal storage. Resolve the
                    // folder the user actually picked and persist that subtree instead.
                    Directory directory=openDirectory(context.getContentResolver(),ref.tree,ref.value);
                    selected=DocumentsContract.buildTreeDocumentUri(ref.tree.authority,directory.id);
                    try{
                        context.getContentResolver().takePersistableUriPermission(selected,
                                Intent.FLAG_GRANT_READ_URI_PERMISSION|Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    }catch(RuntimeException e){return error("denied: 无法保存此子目录的访问权限。");}
                    Permission child=permission(context,selected);
                    if(!child.read||!child.write)return error("denied: 此子目录未允许写入。");
                }else{
                    boolean persisted=false;
                    for(UriPermission grant:context.getContentResolver().getPersistedUriPermissions())
                        if(ref.tree.uri.equals(grant.getUri())&&grant.isReadPermission()&&grant.isWritePermission()){persisted=true;break;}
                    if(!persisted)return error("denied: 请先在电视端授权此目录。");
                }
            }
            if(!SettingSchema.edit(LanPreferences.prefs(context))
                    .putString(LanPreferences.TREE,selected.toString())
                    .putBoolean(LanPreferences.FILE_WRITE,true).commit())
                return error("io: 接收目录保存失败。");
            LanService.broadcastState(LanService.isRunning());
            return status(context);
        }catch(StoreException e){return error(e.code);}
        catch(IOException e){return error("io");}
        catch(RuntimeException e){return error("io");}
    }

    static JSONObject status(Context context) {
        boolean authorized=false,writable=false,writeEnabled=false;
        String label="";
        try {
            Tree tree=readTree(context);
            Permission permission=permission(context,tree.uri);
            if(tree.root!=null){
                if(permission.read&&tree.root.isDirectory()){
                    authorized=true;
                    writable=permission.write;
                    writeEnabled=LanPreferences.fileWrite(context)&&writable;
                    label=fileLabel(tree.root);
                }
            }else if(permission.read){
                Metadata metadata=metadata(context.getContentResolver(),tree,
                        documentUri(tree,tree.id),tree.id);
                if(metadata.dir){
                    authorized=true;
                    writable=permission.write;
                    writeEnabled=LanPreferences.fileWrite(context)&&writable;
                    label=metadata.name;
                }
            }
        }catch(StoreException|RuntimeException ignored){}
        return json("ok",true,"authorized",authorized,"writable",writable,
                "writeEnabled",writeEnabled,"label",label);
    }

    static JSONObject roots(Context context) {
        JSONArray items=new JSONArray();
        for(RootEntry root:availableRoots(context)){
            items.put(json("handle",root.tree.handlePrefix==null?"":root.tree.handlePrefix,
                    "id",rootId(root.tree),"name",root.label,"writable",root.writable,
                    "current",root.current));
        }
        return json("ok",true,"items",items);
    }

    private static List<RootEntry> availableRoots(Context context) {
        List<RootEntry> roots=new ArrayList<>();
        Set<String> seen=new HashSet<>();
        try {
            Tree current=readTree(context);
            if(permission(context,current.uri).read)addRoot(roots,seen,current,true,context);
        }catch(StoreException|RuntimeException ignored){}
        try {
            List<UriPermission> permissions=context.getContentResolver().getPersistedUriPermissions();
            if(permissions!=null)for(UriPermission permission:permissions){
                try {
                    Tree tree=tree(permission.getUri());
                    if(permission.isReadPermission())addRoot(roots,seen,tree,false,context);
                }catch(StoreException|RuntimeException ignored){}
            }
        }catch(RuntimeException ignored){}
        addFileRoot(new File(Environment.getExternalStorageDirectory(),""),roots,seen,context);
        addFileRoot(new File("/storage/emulated/0"),roots,seen,context);
        addFileChildren(new File("/storage"),roots,seen,context);
        addFileChildren(new File("/mnt/media_rw"),roots,seen,context);
        addFileChildren(new File("/mnt/usb"),roots,seen,context);
        addFileChildren(new File("/mnt/extsd"),roots,seen,context);
        return roots;
    }

    private static void addFileChildren(File parent,List<RootEntry> roots,Set<String> seen,Context context) {
        File[] children=parent.listFiles();
        if(children!=null)for(File child:children)if(child.isDirectory())addFileRoot(child,roots,seen,context);
    }

    private static void addFileRoot(File file,List<RootEntry> roots,Set<String> seen,Context context) {
        if(file==null)return;
        try {
            Tree tree=tree(Uri.fromFile(file.getCanonicalFile()));
            if(permission(context,tree.uri).read)addRoot(roots,seen,tree,false,context);
        }catch(StoreException|RuntimeException|IOException ignored){}
    }

    private static void addRoot(List<RootEntry> roots,Set<String> seen,Tree tree,boolean current,Context context) {
        if(roots.size()>=MAX_ROOTS)return;
        try {
            String key=tree.root!=null?tree.root.getCanonicalPath():tree.uri.toString();
            if(!seen.add(key))return;
            Permission permission=permission(context,tree.uri);
            String label;
            if(tree.root!=null)label=fileLabel(tree.root);
            else{
                Metadata metadata=metadata(context.getContentResolver(),tree,documentUri(tree,tree.id),tree.id);
                label=metadata.name.isEmpty()?tree.authority:metadata.name;
            }
            if(!current)tree=tree.withHandlePrefix(HANDLE_PREFIX+rootId(tree)+".");
            roots.add(new RootEntry(tree,label,permission.write,current));
        }catch(StoreException|RuntimeException|IOException ignored){}
    }

    private static HandleRef resolveHandle(Context context,String handle,boolean write)throws StoreException {
        if(handle==null||handle.length()>MAX_HANDLE_LENGTH)throw new StoreException("invalid");
        if(!handle.startsWith(HANDLE_PREFIX))return new HandleRef(authorizedTree(context,write),handle);
        int split=handle.indexOf('.',HANDLE_PREFIX.length());
        if(split<=HANDLE_PREFIX.length())throw new StoreException("invalid");
        String id=handle.substring(HANDLE_PREFIX.length(),split);
        Tree selected=null;
        for(RootEntry root:availableRoots(context))if(rootId(root.tree).equals(id)){selected=root.tree;break;}
        if(selected==null)throw new StoreException("invalid");
        Permission permission=permission(context,selected.uri);
        if(!permission.read||(write&&(!LanPreferences.fileWrite(context)||!permission.write)))
            throw new StoreException("denied");
        return new HandleRef(selected,handle.substring(split+1));
    }

    private static String rootId(Tree tree) {
        String identity=tree.root!=null?tree.root.getAbsolutePath():tree.uri.toString();
        try {
            byte[] digest=MessageDigest.getInstance("SHA-256").digest(identity.getBytes(StandardCharsets.UTF_8));
            StringBuilder out=new StringBuilder();
            for(int i=0;i<10;i++)out.append(String.format(Locale.US,"%02x",digest[i]&0xff));
            return (tree.root!=null?"f":"s")+out;
        }catch(Exception ignored){return "r"+Integer.toHexString(identity.hashCode());}
    }

    static JSONObject list(Context context,String handle) {
        cleanupUploadSessions();
        try {
            HandleRef ref=resolveHandle(context,handle,false);
            Tree tree=ref.tree;
            String localHandle=ref.value;
            if(tree.root!=null)return listFile(context,tree,localHandle);
            Directory directory=openDirectory(context.getContentResolver(),tree,localHandle);
            cleanupDirectoryUploads(context,tree,directory);
            List<Item> items=new ArrayList<>();
            Set<String> seen=new HashSet<>();
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri,directory.id);
            requireAuthority(tree,children);
            try(Cursor cursor=context.getContentResolver().query(children,CHILD_COLUMNS,null,null,CHILD_SORT)){
                if(cursor==null)throw new StoreException("io");
                while(cursor.moveToNext()&&items.size()<MAX_ITEMS){
                    String id=cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                    if(!validDocumentId(id)||id.equals(directory.id)||!seen.add(id))continue;
                    Uri child=documentUri(tree,id);
                    if(!isChild(context.getContentResolver(),directory.uri,child))continue;
                    String mime=text(cursor.getString(cursor.getColumnIndexOrThrow(
                            DocumentsContract.Document.COLUMN_MIME_TYPE)),255);
                    boolean dir=DocumentsContract.Document.MIME_TYPE_DIR.equals(mime);
                    long size=nonNegative(cursor.getLong(cursor.getColumnIndexOrThrow(
                            DocumentsContract.Document.COLUMN_SIZE)));
                    long modified=nonNegative(cursor.getLong(cursor.getColumnIndexOrThrow(
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED)));
                    String childName=display(cursor.getString(cursor.getColumnIndexOrThrow(
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME)));
                    if(isUploadTemp(childName))continue;
                    items.add(new Item(encodeHandle(tree,id),childName,dir,mime,size,modified));
                }
            }
            Collections.sort(items,new Comparator<Item>(){
                @Override public int compare(Item a,Item b){
                    if(a.dir!=b.dir)return a.dir?-1:1;
                    int name=a.name.compareToIgnoreCase(b.name);
                    return name!=0?name:a.name.compareTo(b.name);
                }
            });
            JSONArray array=new JSONArray();
            for(Item item:items){
                array.put(json("handle",item.handle,"name",item.name,"dir",item.dir,
                        "mime",item.mime,"size",item.size,"modified",item.modified));
            }
            return json("ok",true,"dir",directory.handle,"name",directory.name,"items",array);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(RuntimeException e){
            return error("io");
        }
    }

    static JSONObject mkdir(Context context,String dirHandle,String name) {
        try {
            String clean=normalizeName(name);
            HandleRef ref=resolveHandle(context,dirHandle,true);
            Tree tree=ref.tree;
            String localHandle=ref.value;
            if(tree.root!=null)return mkdirFile(tree,localHandle,clean);
            Directory directory=openDirectory(context.getContentResolver(),tree,localHandle);
            if(nameExists(context.getContentResolver(),tree,directory,clean))throw new StoreException("conflict");
            Uri created=DocumentsContract.createDocument(context.getContentResolver(),directory.uri,
                    DocumentsContract.Document.MIME_TYPE_DIR,clean);
            String id=createdId(context.getContentResolver(),tree,directory,created);
            Uri uri=documentUri(tree,id);
            Metadata metadata=metadata(context.getContentResolver(),tree,uri,id);
            if(!metadata.dir||!metadata.name.equals(clean)){
                deleteQuietly(context.getContentResolver(),uri);
                throw new StoreException("conflict");
            }
            return json("ok",true,"handle",encodeHandle(tree,id),"name",metadata.name);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }
    }

    static JSONObject delete(Context context,String handle) {
        try {
            HandleRef ref=resolveHandle(context,handle,true);
            Tree tree=ref.tree;
            String localHandle=ref.value;
            if(localHandle.isEmpty())return error("invalid");
            if(tree.root!=null)return deleteFile(tree,localHandle);
            ContentResolver resolver=context.getContentResolver();
            String id=decodeHandle(localHandle,tree);
            if(id.equals(tree.id))return error("invalid");
            Uri root=documentUri(tree,tree.id);
            Uri uri=documentUri(tree,id);
            if(!isChild(resolver,root,uri))return error("invalid");
            Metadata metadata=metadata(resolver,tree,uri,id);
            if(isUploadTemp(metadata.name))return error("protected");
            if(metadata.dir&&hasChildren(resolver,tree,id))return error("not empty");
            if(!DocumentsContract.deleteDocument(resolver,uri))return error("io");
            return json("ok",true);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }
    }

    private static JSONObject deleteFile(Tree tree,String handle) {
        try{
            File target=new File(tree.root,decodeFileHandle(handle)).getCanonicalFile();
            if(!within(tree.root,target)||target.equals(tree.root.getCanonicalFile()))return error("invalid");
            if(isUploadTemp(target.getName()))return error("protected");
            if(!target.exists())return error("missing");
            if(target.isDirectory()){
                String[] children=target.list();
                if(children==null)return error("io");
                if(children.length>0)return error("not empty");
            }
            if(!target.delete())return error("io");
            return json("ok",true);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }
    }

    static ContentResult openContent(Context context,String handle) {
        try{
            HandleRef ref=resolveHandle(context,handle,false);
            if(ref.value.isEmpty())return ContentResult.error("invalid");
            if(ref.tree.root!=null){
                File file=new File(ref.tree.root,decodeFileHandle(ref.value)).getCanonicalFile();
                if(!within(ref.tree.root,file)||!file.isFile())return ContentResult.error("invalid");
                if(isUploadTemp(file.getName()))return ContentResult.error("protected");
                FileInputStream input=new FileInputStream(file);
                return new ContentResult(new Content(input,file.length(),mimeType(file.getName()),file.getName()));
            }
            ContentResolver resolver=context.getContentResolver();
            String id=decodeHandle(ref.value,ref.tree);
            Uri root=documentUri(ref.tree,ref.tree.id),uri=documentUri(ref.tree,id);
            if(id.equals(ref.tree.id)||!isChild(resolver,root,uri))return ContentResult.error("invalid");
            Metadata metadata=metadata(resolver,ref.tree,uri,id);
            if(metadata.dir)return ContentResult.error("invalid");
            if(isUploadTemp(metadata.name))return ContentResult.error("protected");
            InputStream input=resolver.openInputStream(uri);
            if(input==null)return ContentResult.error("io");
            return new ContentResult(new Content(input,metadata.size,metadata.mime,metadata.name));
        }catch(StoreException e){
            return ContentResult.error(e.code);
        }catch(SecurityException e){
            return ContentResult.error("denied");
        }catch(IOException|RuntimeException e){
            return ContentResult.error("io");
        }
    }

    static PlaybackTarget playback(Context context,String handle) {
        try{
            SourceFile source=sourceFile(context,resolveHandle(context,handle,false));
            return new PlaybackTarget(source.file,source.uri,source.name,source.mime);
        }catch(StoreException|IOException|RuntimeException e){
            return null;
        }
    }

    static final class PlaybackTarget {
        final File file;
        final Uri uri;
        final String name,mime;
        PlaybackTarget(File file,Uri uri,String name,String mime){
            this.file=file;this.uri=uri;this.name=name;this.mime=mime;
        }
    }

    static JSONObject transfer(Context context,JSONArray sources,String destination,String mode) {
        return transfer(context,sources,destination,mode,null,null);
    }

    static JSONObject transfer(Context context,JSONArray sources,String destination,String mode,
                               JSONObject choices,TransferProgress progress) {
        if(sources==null||sources.length()==0||sources.length()>MAX_TRANSFER_ITEMS||mode==null
                ||(!mode.equals("copy")&&!mode.equals("move")))return error("invalid");
        try{
            HandleRef ref=resolveHandle(context,destination,true);
            Directory directory=ref.tree.root!=null?openFileDirectory(ref.tree,ref.value)
                    :openDirectory(context.getContentResolver(),ref.tree,ref.value);
            JSONArray results=new JSONArray();
            int succeeded=0;
            for(int i=0;i<sources.length();i++){
                String handle=sources.optString(i);
                if(progress!=null)progress.onFile(handle,i,sources.length());
                JSONObject result=transferOne(context,handle,ref.tree,directory,mode.equals("move"),choices,progress);
                results.put(result);
                if(result.optBoolean("ok"))succeeded++;
            }
            return json("ok",true,"partial",succeeded<sources.length(),
                    "mode",mode,"destination",directory.handle,"results",results);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(RuntimeException e){
            return error("io");
        }
    }

    static JSONObject checkConflicts(Context context,JSONArray sources,String destination) {
        if(sources==null||sources.length()==0||sources.length()>MAX_TRANSFER_ITEMS)return error("invalid");
        try{
            HandleRef ref=resolveHandle(context,destination,true);
            Directory directory=ref.tree.root!=null?openFileDirectory(ref.tree,ref.value)
                    :openDirectory(context.getContentResolver(),ref.tree,ref.value);
            JSONArray conflicts=new JSONArray();
            for(int i=0;i<sources.length();i++){
                String handle=sources.optString(i);
                try{
                    HandleRef sourceRef=resolveHandle(context,handle,false);
                    SourceFile source=sourceFile(context,sourceRef);
                    JSONObject target=findDestination(context,ref.tree,directory,source.name);
                    if(target==null)continue;
                    boolean identical=!target.optBoolean("dir")&&source.size==target.optLong("size",-1)
                            &&sameContent(context,source,target.optString("handle"));
                    conflicts.put(json("handle",handle,"name",source.name,"size",source.size,
                            "targetHandle",target.optString("handle"),"targetSize",target.optLong("size"),
                            "identical",identical));
                }catch(StoreException|IOException e){
                    conflicts.put(json("handle",handle,"name",handle,"error","io"));
                }
            }
            return json("ok",true,"destination",directory.handle,"conflicts",conflicts);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(RuntimeException e){
            return error("io");
        }
    }

    private static JSONObject transferOne(Context context,String handle,Tree destinationTree,
                                           Directory destination,boolean move,JSONObject choices,
                                           TransferProgress progress) {
        String name=handle;
        try{
            HandleRef ref=resolveHandle(context,handle,false);
            SourceFile source=sourceFile(context,ref);
            name=source.name;
            JSONObject existing=findDestination(context,destinationTree,destination,source.name);
            if(existing!=null&&choices!=null&&"skip".equals(choices.optString(handle)))
                return json("name",source.name,"ok",true,"action","skip","skipped",true,"size",source.size);
            if(move&&source.tree.root!=null&&destinationTree.root!=null
                    &&source.file.getParentFile().getCanonicalFile().equals(destination.file.getCanonicalFile()))
                return json("name",name,"ok",false,"action","move","error","same location");
            Target target=copySource(context,source,destinationTree,destination,progress);
            String warning="";
            if(move){
                JSONObject deleted=delete(context,handle);
                if(!deleted.optBoolean("ok"))warning="已复制到目标位置，但源文件删除失败，两份文件都已保留。";
            }
            return json("name",source.name,"ok",true,"action",move?"move":"copy",
                    "targetName",target.name,"targetHandle",target.handle,"size",target.size,"warning",warning);
        }catch(StoreException e){
            return json("name",name,"ok",false,"action",move?"move":"copy","error",e.code);
        }catch(SecurityException e){
            return json("name",name,"ok",false,"action",move?"move":"copy","error","denied");
        }catch(IOException|RuntimeException e){
            return json("name",name,"ok",false,"action",move?"move":"copy","error","io");
        }
    }

    private static SourceFile sourceFile(Context context,HandleRef ref)throws StoreException,IOException {
        if(ref.value.isEmpty())throw new StoreException("invalid");
        if(ref.tree.root!=null){
            File file=new File(ref.tree.root,decodeFileHandle(ref.value)).getCanonicalFile();
            if(!within(ref.tree.root,file)||!file.isFile())throw new StoreException("invalid");
            if(isUploadTemp(file.getName()))throw new StoreException("protected");
            return new SourceFile(ref.tree,file,null,file.getName(),mimeType(file.getName()),file.length());
        }
        ContentResolver resolver=context.getContentResolver();
        String id=decodeHandle(ref.value,ref.tree);
        Uri root=documentUri(ref.tree,ref.tree.id),uri=documentUri(ref.tree,id);
        if(id.equals(ref.tree.id)||!isChild(resolver,root,uri))throw new StoreException("invalid");
        Metadata metadata=metadata(resolver,ref.tree,uri,id);
        if(metadata.dir)throw new StoreException("invalid");
        if(isUploadTemp(metadata.name))throw new StoreException("protected");
        return new SourceFile(ref.tree,null,uri,metadata.name,metadata.mime,metadata.size);
    }

    private static JSONObject findDestination(Context context,Tree tree,Directory directory,String name)
            throws StoreException,IOException {
        if(tree.root!=null){
            File target=new File(directory.file,name);
            if(!target.exists())return null;
            boolean dir=target.isDirectory();
            String handle=dir?null:encodeFileHandle(tree,relativeFile(tree.root,target));
            return json("handle",handle==null?"":handle,"name",name,"size",dir?0:target.length(),"dir",dir);
        }
        ContentResolver resolver=context.getContentResolver();
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri,directory.id);
        requireAuthority(tree,children);
        try(Cursor cursor=resolver.query(children,CHILD_COLUMNS,null,null,null)){
            if(cursor==null)throw new StoreException("io");
            while(cursor.moveToNext()){
                String childName=cursor.getString(1);
                if(!name.equals(childName))continue;
                String id=cursor.getString(0);
                boolean dir=DocumentsContract.Document.MIME_TYPE_DIR.equals(cursor.getString(2));
                long size=cursor.isNull(3)?0:Math.max(0,cursor.getLong(3));
                return json("handle",dir?"":encodeHandle(tree,id),"name",childName,"size",size,"dir",dir);
            }
            return null;
        }catch(RuntimeException e){
            throw new StoreException("io");
        }
    }

    private static boolean sameContent(Context context,SourceFile source,String targetHandle)throws StoreException {
        ContentResult target=openContent(context,targetHandle);
        if(target.content==null)return false;
        MessageDigest sourceHash=sha256(),targetHash=sha256();
        try(InputStream input=source.file!=null?new FileInputStream(source.file)
                :context.getContentResolver().openInputStream(source.uri);
            InputStream other=target.content.input){
            if(input==null||other==null)return false;
            byte[] buffer=new byte[BUFFER_BYTES];
            int read;
            while((read=input.read(buffer))!=-1)sourceHash.update(buffer,0,read);
            while((read=other.read(buffer))!=-1)targetHash.update(buffer,0,read);
            return MessageDigest.isEqual(sourceHash.digest(),targetHash.digest());
        }catch(IOException|RuntimeException e){
            return false;
        }
    }

    private static MessageDigest sha256(){
        try{return MessageDigest.getInstance("SHA-256");}
        catch(java.security.NoSuchAlgorithmException e){throw new IllegalStateException(e);}
    }

    private static Target copySource(Context context,SourceFile source,Tree destinationTree,
                                     Directory destination,TransferProgress progress)throws StoreException,IOException {
        InputStream input=source.file!=null?new FileInputStream(source.file)
                :context.getContentResolver().openInputStream(source.uri);
        if(input==null)throw new StoreException("io");
        try{
            if(destinationTree.root!=null)return copyToFile(source,input,destinationTree,destination.file,progress);
            return copyToSaf(context,source,input,destinationTree,destination,progress);
        }finally{
            try{input.close();}catch(IOException ignored){}
        }
    }

    private static Target copyToFile(SourceFile source,InputStream input,Tree tree,File directory,
                                     TransferProgress progress)throws StoreException,IOException {
        File temporary=File.createTempFile(".grlc-upload-copy-",".part",directory);
        boolean committed=false;
        try{
            long copied=copyStream(input,temporary,source.size,progress);
            synchronized(uploadCommitLock){
                for(int attempt=0;attempt<100;attempt++){
                    String name=uniqueName(source.name,attempt);
                    File target=new File(directory,name);
                    if(target.exists())continue;
                    if(temporary.renameTo(target)){
                        committed=true;
                        return new Target(name,encodeFileHandle(tree,relativeFile(tree.root,target)),copied);
                    }
                }
            }
            throw new StoreException("conflict");
        }finally{
            if(!committed)temporary.delete();
        }
    }

    private static Target copyToSaf(Context context,SourceFile source,InputStream input,Tree tree,
                                    Directory directory,TransferProgress progress)throws StoreException,IOException {
        ContentResolver resolver=context.getContentResolver();
        for(int attempt=0;attempt<100;attempt++){
            String name=uniqueName(source.name,attempt);
            if(nameExists(resolver,tree,directory,name))continue;
            Uri created;
            try{
                created=DocumentsContract.createDocument(resolver,directory.uri,source.mime,name);
            }catch(FileNotFoundException e){
                continue;
            }
            if(created==null)throw new StoreException("io");
            String id=createdId(resolver,tree,directory,created);
            Uri uri=documentUri(tree,id);
            boolean complete=false;
            try{
                Metadata metadata=metadata(resolver,tree,uri,id);
                if(metadata.dir)throw new StoreException("io");
                OutputStream output=resolver.openOutputStream(uri,"w");
                if(output==null)throw new StoreException("io");
                long copied;
                try(OutputStream stream=new BufferedOutputStream(output,BUFFER_BYTES)){
                    copied=copyStream(input,stream,source.size,progress);
                }
                complete=true;
                return new Target(metadata.name,encodeHandle(tree,id),copied);
            }finally{
                if(!complete)deleteQuietly(resolver,uri);
            }
        }
        throw new StoreException("conflict");
    }

    private static long copyStream(InputStream input,OutputStream output,long expected)
            throws IOException,StoreException {
        return copyStream(input,output,expected,null);
    }

    private static long copyStream(InputStream input,OutputStream output,long expected,TransferProgress progress)
            throws IOException,StoreException {
        byte[] buffer=new byte[BUFFER_BYTES];
        long total=0;
        int emptyReads=0;
        int read;
        while((read=input.read(buffer))!=-1){
            if(read==0){if(++emptyReads>100)throw new StoreException("io");continue;}
            emptyReads=0;
            if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
            if(total>MAX_FILE_BYTES-read)throw new StoreException("too large");
            output.write(buffer,0,read);
            total+=read;
            if(progress!=null)progress.onProgress(total,expected);
        }
        if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
        output.flush();
        if(expected>0&&total!=expected)throw new StoreException("length");
        return total;
    }

    private static long copyStream(InputStream input,File file,long expected)throws IOException,StoreException {
        return copyStream(input,file,expected,null);
    }

    private static long copyStream(InputStream input,File file,long expected,TransferProgress progress)
            throws IOException,StoreException {
        try(OutputStream output=new BufferedOutputStream(new FileOutputStream(file),BUFFER_BYTES)){
            return copyStream(input,output,expected,progress);
        }
    }

    private static String uniqueName(String name,int attempt) {
        if(attempt<=0)return name;
        int dot=name.lastIndexOf('.');
        String base=dot>0?name.substring(0,dot):name;
        String extension=dot>0?name.substring(dot):"";
        return base+" ("+attempt+")"+extension;
    }

    private static boolean hasChildren(ContentResolver resolver,Tree tree,String id)throws StoreException {
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri,id);
        requireAuthority(tree,children);
        try(Cursor cursor=resolver.query(children,NAME_COLUMNS,null,null,null)){
            if(cursor==null)throw new StoreException("io");
            return cursor.moveToFirst();
        }
    }

    private static boolean isUploadTemp(String name) {
        return name!=null&&name.startsWith(".grlc-upload-")&&name.endsWith(".part");
    }

    private static void cleanupDirectoryUploads(Context context,Tree tree,Directory directory) {
        long cutoff=System.currentTimeMillis()-UPLOAD_SESSION_MS;
        if(tree.root!=null){
            File[] files=directory.file.listFiles();
            if(files==null)return;
            for(File file:files){
                if(!file.isFile()||!isUploadTemp(file.getName())||file.lastModified()>=cutoff||activeTemporary(file))continue;
                file.delete();
            }
            return;
        }
        ContentResolver resolver=context.getContentResolver();
        try{
            Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri,directory.id);
            requireAuthority(tree,children);
            try(Cursor cursor=resolver.query(children,CHILD_COLUMNS,null,null,CHILD_SORT)){
                if(cursor==null)return;
                while(cursor.moveToNext()){
                    String name=cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DISPLAY_NAME));
                    if(!isUploadTemp(name)||nonNegative(cursor.getLong(cursor.getColumnIndexOrThrow(
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED)))>=cutoff)continue;
                    String id=cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                    if(!validDocumentId(id))continue;
                    Uri uri=documentUri(tree,id);
                    if(!isChild(resolver,directory.uri,uri)||activeTemporary(uri))continue;
                    DocumentsContract.deleteDocument(resolver,uri);
                }
            }
        }catch(StoreException|IOException|RuntimeException ignored){}
    }

    private static boolean activeTemporary(File file) {
        for(UploadSession session:uploadSessions.values())synchronized(session){
            if(session.temporaryFile==null)continue;
            try{if(session.temporaryFile.getCanonicalFile().equals(file.getCanonicalFile()))return true;}
            catch(IOException ignored){if(session.temporaryFile.equals(file))return true;}
        }
        return false;
    }

    private static boolean activeTemporary(Uri uri) {
        for(UploadSession session:uploadSessions.values())synchronized(session){
            if(uri.equals(session.temporaryUri))return true;
        }
        return false;
    }

    static JSONObject upload(Context context,String dirHandle,String name,InputStream input,long length) {
        if(length<0)return error("invalid");
        if(length>MAX_FILE_BYTES)return error("too large");
        if(input==null)return error("io");
        Uri temporary=null,finalUri=null;
        boolean complete=false;
        try {
            String clean=normalizeName(name);
            HandleRef ref=resolveHandle(context,dirHandle,true);
            Tree tree=ref.tree;
            String localHandle=ref.value;
            if(tree.root!=null)return uploadFile(tree,localHandle,clean,input,length);
            Directory directory=openDirectory(context.getContentResolver(),tree,localHandle);
            if(nameExists(context.getContentResolver(),tree,directory,clean))throw new StoreException("conflict");
            String mime=mimeType(clean);
            for(int attempt=0;attempt<8&&temporary==null;attempt++){
                String temporaryName=".grlc-upload-"+UUID.randomUUID()+".part";
                if(nameExists(context.getContentResolver(),tree,directory,temporaryName))continue;
                Uri created;
                try{
                    created=DocumentsContract.createDocument(context.getContentResolver(),directory.uri,mime,temporaryName);
                }catch(FileNotFoundException e){
                    continue;
                }
                String id=createdId(context.getContentResolver(),tree,directory,created);
                Uri candidate=documentUri(tree,id);
                Metadata metadata=metadata(context.getContentResolver(),tree,candidate,id);
                if(metadata.dir||!metadata.name.equals(temporaryName)){
                    deleteQuietly(context.getContentResolver(),candidate);
                    continue;
                }
                temporary=candidate;
            }
            if(temporary==null)throw new StoreException("io");
            OutputStream output=context.getContentResolver().openOutputStream(temporary,"w");
            if(output==null)throw new StoreException("io");
            long total=0;
            int emptyReads=0;
            byte[] buffer=new byte[BUFFER_BYTES];
            try(OutputStream stream=new BufferedOutputStream(output,BUFFER_BYTES)){
                int read;
                while((read=input.read(buffer))!=-1){
                    if(read==0){
                        if(++emptyReads>100)throw new StoreException("io");
                        continue;
                    }
                    emptyReads=0;
                    if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
                    if(total>MAX_FILE_BYTES-read)throw new StoreException("too large");
                    if(read>length-total)throw new StoreException("length");
                    stream.write(buffer,0,read);
                    total+=read;
                }
                if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
                if(total!=length)throw new StoreException("length");
                stream.flush();
            }
            String id;
            Metadata metadata;
            synchronized(uploadCommitLock){
                if(nameExists(context.getContentResolver(),tree,directory,clean))throw new StoreException("conflict");
                Uri renamed=DocumentsContract.renameDocument(context.getContentResolver(),temporary,clean);
                id=createdId(context.getContentResolver(),tree,directory,renamed);
                finalUri=documentUri(tree,id);
                metadata=metadata(context.getContentResolver(),tree,finalUri,id);
                if(metadata.dir||!metadata.name.equals(clean)){
                    throw new StoreException("conflict");
                }
            }
            temporary=null;
            complete=true;
            return json("ok",true,"handle",encodeHandle(tree,id),"name",metadata.name,"size",total);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }finally{
            if(!complete){
                if(temporary!=null)deleteQuietly(context.getContentResolver(),temporary);
                if(finalUri!=null)deleteQuietly(context.getContentResolver(),finalUri);
            }
        }
    }

    static JSONObject startUpload(Context context,String id,String dirHandle,String name,long length) {
        if(!validUploadId(id))return error("invalid");
        if(length<=0)return error("invalid");
        if(length>MAX_FILE_BYTES)return error("too large");
        cleanupUploadSessions();
        UploadSession existing=uploadSessions.get(id);
        if(existing!=null){
            synchronized(existing){
                if(!sameUpload(existing,dirHandle,name,length))return error("conflict");
                existing.touched=System.currentTimeMillis();
                return uploadStatus(existing);
            }
        }
        if(uploadSessions.size()>=MAX_UPLOAD_SESSIONS)return error("busy");
        UploadSession session=null;
        Uri temporaryUri=null;
        File temporaryFile=null;
        try {
            String clean=normalizeName(name);
            HandleRef ref=resolveHandle(context,dirHandle,true);
            Tree tree=ref.tree;
            String localHandle=ref.value;
            Directory directory;
            if(tree.root!=null){
                directory=openFileDirectory(tree,localHandle);
                cleanupDirectoryUploads(context,tree,directory);
                File target=new File(directory.file,clean);
                if(target.exists())throw new StoreException("conflict");
                temporaryFile=File.createTempFile(".grlc-upload-",".part",directory.file);
            }else{
                directory=openDirectory(context.getContentResolver(),tree,localHandle);
                cleanupDirectoryUploads(context,tree,directory);
                if(nameExists(context.getContentResolver(),tree,directory,clean))throw new StoreException("conflict");
                String temporaryName=".grlc-upload-"+id+".part";
                if(nameExists(context.getContentResolver(),tree,directory,temporaryName))throw new StoreException("conflict");
                Uri created=DocumentsContract.createDocument(context.getContentResolver(),directory.uri,mimeType(clean),temporaryName);
                if(created==null)throw new StoreException("io");
                String temporaryId=createdId(context.getContentResolver(),tree,directory,created);
                temporaryUri=documentUri(tree,temporaryId);
                Metadata temporaryMetadata=metadata(context.getContentResolver(),tree,temporaryUri,temporaryId);
                if(temporaryMetadata.dir||!temporaryMetadata.name.equals(temporaryName)){
                    deleteQuietly(context.getContentResolver(),temporaryUri);
                    throw new StoreException("io");
                }
            }
            session=new UploadSession(id,dirHandle,clean,length,tree,directory,temporaryUri,temporaryFile,context.getContentResolver());
            UploadSession raced=uploadSessions.putIfAbsent(id,session);
            if(raced!=null){
                deleteUpload(session);
                synchronized(raced){
                    if(!sameUpload(raced,dirHandle,name,length))return error("conflict");
                    raced.touched=System.currentTimeMillis();
                    return uploadStatus(raced);
                }
            }
            return uploadStatus(session);
        }catch(StoreException e){
            if(session!=null)deleteUpload(session);
            else{
                if(temporaryUri!=null)deleteQuietly(context.getContentResolver(),temporaryUri);
                if(temporaryFile!=null)temporaryFile.delete();
            }
            return error(e.code);
        }catch(SecurityException e){
            if(session!=null)deleteUpload(session);
            else{
                if(temporaryUri!=null)deleteQuietly(context.getContentResolver(),temporaryUri);
                if(temporaryFile!=null)temporaryFile.delete();
            }
            return error("denied");
        }catch(IOException|RuntimeException e){
            if(session!=null)deleteUpload(session);
            else{
                if(temporaryUri!=null)deleteQuietly(context.getContentResolver(),temporaryUri);
                if(temporaryFile!=null)temporaryFile.delete();
            }
            return error("io");
        }
    }

    static JSONObject appendUpload(Context context,String id,long offset,InputStream input,long length) {
        if(input==null||offset<0||length<0)return error("invalid");
        UploadSession session=uploadSessions.get(id);
        if(session==null)return error("expired");
        synchronized(session){
            if(session.finished)return error("conflict");
            if(offset>session.received)return error("offset");
            if(offset>session.length||length>session.length-offset)return error("length");
            long remaining=length;
            long duplicate=Math.min(session.received-offset,length);
            byte[] buffer=new byte[BUFFER_BYTES];
            byte[] uploaded=new byte[BUFFER_BYTES];
            int emptyReads=0;
            boolean outputOpened=false;
            long confirmed=session.received;
            long appended=0;
            try{
                if(duplicate>0){
                    try(InputStream stored=openUploadRead(context,session,offset)){
                        while(duplicate>0){
                            int read=input.read(buffer,0,(int)Math.min(buffer.length,duplicate));
                            if(read<0)throw new StoreException("length");
                            if(read==0){if(++emptyReads>100)return error("io");continue;}
                            emptyReads=0;
                            int saved=0;
                            while(saved<read){
                                int count=stored.read(uploaded,saved,read-saved);
                                if(count<0)throw new StoreException("invalid");
                                if(count==0){if(++emptyReads>100)throw new StoreException("io");continue;}
                                emptyReads=0;saved+=count;
                            }
                            for(int i=0;i<read;i++)if(buffer[i]!=uploaded[i])throw new StoreException("invalid");
                            duplicate-=read;remaining-=read;offset+=read;
                        }
                    }
                }
                if(remaining==0){session.touched=System.currentTimeMillis();return uploadStatus(session);}
                OutputStream output=openAppend(context,session);
                outputOpened=true;
                try{
                    while(remaining>0){
                        int read=input.read(buffer,0,(int)Math.min(buffer.length,remaining));
                        if(read<0)throw new StoreException("length");
                        if(read==0){if(++emptyReads>100)throw new StoreException("io");continue;}
                        emptyReads=0;
                        if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
                        output.write(buffer,0,read);
                        appended+=read;
                        remaining-=read;
                    }
                    output.flush();
                }finally{output.close();}
                session.received=confirmed+appended;
                outputOpened=false;
                session.touched=System.currentTimeMillis();
                return uploadStatus(session);
            }catch(StoreException e){
                if(!rollbackUpload(session,confirmed,outputOpened))discardUpload(id);
                if(isTerminalUploadError(e.code))discardUpload(id);
                return error(e.code);
            }catch(SecurityException e){
                discardUpload(id);
                return error("denied");
            }catch(IOException|RuntimeException e){
                if(!rollbackUpload(session,confirmed,outputOpened))discardUpload(id);
                return error("io");
            }
        }
    }

    private static InputStream openUploadRead(Context context,UploadSession session,long offset)throws IOException {
        FileInputStream input;
        if(session.temporaryFile!=null)input=new FileInputStream(session.temporaryFile);
        else{
            ParcelFileDescriptor descriptor=session.resolver.openFileDescriptor(session.temporaryUri,"r");
            if(descriptor==null)throw new FileNotFoundException();
            input=new FileInputStream(descriptor.getFileDescriptor());
        }
        try{
            input.getChannel().position(offset);
            return input;
        }catch(IOException|RuntimeException e){
            input.close();
            throw e;
        }
    }

    private static boolean rollbackUpload(UploadSession session,long offset,boolean outputOpened) {
        if(!outputOpened)return true;
        try{
            if(session.temporaryFile!=null){
                try(RandomAccessFile file=new RandomAccessFile(session.temporaryFile,"rw")){file.setLength(offset);}
            }else{
                ParcelFileDescriptor descriptor=session.resolver.openFileDescriptor(session.temporaryUri,"rw");
                if(descriptor==null)return false;
                try(FileInputStream input=new FileInputStream(descriptor.getFileDescriptor())){
                    FileChannel channel=input.getChannel();
                    channel.truncate(offset);
                    channel.force(true);
                }
            }
            return true;
        }catch(IOException|RuntimeException e){
            return false;
        }
    }

    static JSONObject uploadStatus(String id) {
        UploadSession session=uploadSessions.get(id);
        if(session==null)return error("expired");
        synchronized(session){
            if(session.finished)return session.result;
            return json("ok",true,"uploadId",session.id,"offset",session.received,"size",session.length);
        }
    }

    static JSONObject finishUpload(Context context,String id) {
        UploadSession session=uploadSessions.get(id);
        if(session==null)return error("expired");
        synchronized(session){
            if(session.finished)return session.result;
            if(session.received!=session.length){
                discardUpload(id);
                return error("length");
            }
            try{
                JSONObject result;
                if(session.temporaryFile!=null){
                    File target=new File(session.directory.file,session.name);
                    synchronized(uploadCommitLock){
                        if(target.exists())throw new StoreException("conflict");
                        if(!session.temporaryFile.renameTo(target))throw new StoreException("io");
                    }
                    session.temporaryFile=null;
                    result=json("ok",true,"handle",encodeFileHandle(session.tree,relativeFile(session.tree.root,target)),
                            "name",session.name,"size",session.length);
                }else{
                    synchronized(uploadCommitLock){
                        if(nameExists(context.getContentResolver(),session.tree,session.directory,session.name))
                            throw new StoreException("conflict");
                        Uri renamed=DocumentsContract.renameDocument(context.getContentResolver(),session.temporaryUri,session.name);
                        String documentId=createdId(context.getContentResolver(),session.tree,session.directory,renamed);
                        Uri finalUri=documentUri(session.tree,documentId);
                        Metadata metadata=metadata(context.getContentResolver(),session.tree,finalUri,documentId);
                        if(metadata.dir||!metadata.name.equals(session.name)){
                            deleteQuietly(context.getContentResolver(),finalUri);
                            throw new StoreException("conflict");
                        }
                        session.temporaryUri=null;
                        result=json("ok",true,"handle",encodeHandle(session.tree,documentId),"name",metadata.name,"size",session.length);
                    }
                }
                session.finished=true;
                session.result=result;
                session.touched=System.currentTimeMillis();
                return result;
            }catch(StoreException e){
                discardUpload(id);
                return error(e.code);
            }catch(SecurityException e){
                discardUpload(id);
                return error("denied");
            }catch(IOException|RuntimeException e){
                discardUpload(id);
                return error("io");
            }
        }
    }

    static JSONObject abortUpload(String id) {
        UploadSession session=uploadSessions.remove(id);
        if(session==null)return error("expired");
        synchronized(session){deleteUpload(session);}
        return json("ok",true);
    }

    private static void discardUpload(String id) {
        UploadSession session=uploadSessions.remove(id);
        if(session!=null)synchronized(session){deleteUpload(session);}
    }

    private static boolean isTerminalUploadError(String code) {
        return "denied".equals(code)||"invalid".equals(code)||"too large".equals(code)
                ||"conflict".equals(code)||"interrupted".equals(code)||"length".equals(code);
    }

    static void abortAllUploads() {
        for(String id:uploadSessions.keySet())abortUpload(id);
    }

    private static OutputStream openAppend(Context context,UploadSession session)throws IOException {
        if(session.temporaryFile!=null)return new FileOutputStream(session.temporaryFile,true);
        ContentResolver resolver=context.getContentResolver();
        try{
            OutputStream output=resolver.openOutputStream(session.temporaryUri,"wa");
            if(output!=null)return output;
        }catch(FileNotFoundException|RuntimeException ignored){}
        ParcelFileDescriptor descriptor=resolver.openFileDescriptor(session.temporaryUri,"rw");
        if(descriptor==null)throw new FileNotFoundException();
        FileInputStream input=new FileInputStream(descriptor.getFileDescriptor());
        FileChannel channel=input.getChannel();
        channel.position(session.received);
        return Channels.newOutputStream(channel);
    }

    private static void cleanupUploadSessions() {
        long now=System.currentTimeMillis();
        for(Map.Entry<String,UploadSession> entry:uploadSessions.entrySet()){
            UploadSession session=entry.getValue();
            synchronized(session){
                if(now-session.touched>UPLOAD_SESSION_MS&&uploadSessions.remove(entry.getKey(),session))
                    deleteUpload(session);
            }
        }
    }

    private static void deleteUpload(UploadSession session) {
        if(session.temporaryFile!=null){session.temporaryFile.delete();session.temporaryFile=null;}
        if(session.temporaryUri!=null){deleteQuietly(session.resolver,session.temporaryUri);session.temporaryUri=null;}
    }

    private static boolean sameUpload(UploadSession session,String dirHandle,String name,long length) {
        return session.dirHandle.equals(dirHandle)&&session.name.equals(name)&&session.length==length;
    }

    private static boolean validUploadId(String id) {
        if(id==null||id.length()<8||id.length()>80)return false;
        for(int i=0;i<id.length();i++){
            char c=id.charAt(i);
            if(!((c>='A'&&c<='Z')||(c>='a'&&c<='z')||(c>='0'&&c<='9')||c=='-'||c=='_'))return false;
        }
        return true;
    }

    private static JSONObject uploadStatus(UploadSession session) {
        return json("ok",true,"uploadId",session.id,"offset",session.received,"size",session.length);
    }

    private static Tree authorizedTree(Context context,boolean write)throws StoreException {
        Tree tree=readTree(context);
        Permission permission=permission(context,tree.uri);
        if(!permission.read||(write&&(!LanPreferences.fileWrite(context)||!permission.write))){
            throw new StoreException("denied");
        }
        return tree;
    }

    private static Tree readTree(Context context)throws StoreException {
        String raw=LanPreferences.tree(context);
        if(TextUtils.isEmpty(raw)||raw.length()>MAX_TREE_URI_LENGTH)throw new StoreException("denied");
        try{
            return tree(Uri.parse(raw));
        }catch(StoreException e){
            throw e;
        }catch(RuntimeException e){
            throw new StoreException("denied");
        }
    }

    private static Tree tree(Uri uri)throws StoreException {
        if(uri==null||uri.getUserInfo()!=null||uri.getQuery()!=null||uri.getFragment()!=null)
            throw new StoreException("invalid");
        if("file".equalsIgnoreCase(uri.getScheme())){
            if(!TextUtils.isEmpty(uri.getAuthority())||TextUtils.isEmpty(uri.getPath()))throw new StoreException("invalid");
            try{
                File root=new File(uri.getPath()).getCanonicalFile();
                if(!root.isAbsolute())throw new StoreException("invalid");
                return new Tree(uri,null,null,root);
            }catch(IOException e){
                throw new StoreException("invalid");
            }
        }
        if(!"content".equalsIgnoreCase(uri.getScheme())||TextUtils.isEmpty(uri.getAuthority())
                ||!DocumentsContract.isTreeUri(uri))throw new StoreException("invalid");
        List<String> path=uri.getPathSegments();
        if(path==null||path.size()!=2||!"tree".equals(path.get(0)))throw new StoreException("invalid");
        String id=DocumentsContract.getTreeDocumentId(uri);
        if(!validDocumentId(id))throw new StoreException("invalid");
        String authority=uri.getAuthority();
        for(int i=0;i<authority.length();i++){
            char c=authority.charAt(i);
            if(Character.isISOControl(c)||Character.isWhitespace(c))throw new StoreException("invalid");
        }
        return new Tree(uri,authority,id,null);
    }

    private static Permission permission(Context context,Uri treeUri) {
        Tree tree;
        try{tree=tree(treeUri);}catch(StoreException e){return new Permission(false,false);}
        if(tree.root!=null){
            boolean own=appOwned(context,tree.root);
            boolean read=own||context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                    ==PackageManager.PERMISSION_GRANTED;
            boolean write=own||context.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                    ==PackageManager.PERMISSION_GRANTED;
            return new Permission(read&&tree.root.canRead(),write&&tree.root.canWrite());
        }
        try{
            List<UriPermission> permissions=context.getContentResolver().getPersistedUriPermissions();
            if(permissions!=null)for(UriPermission permission:permissions){
                if(treeUri.equals(permission.getUri())){
                    return new Permission(permission.isReadPermission(),permission.isWritePermission());
                }
            }
        }catch(RuntimeException ignored){}
        return new Permission(false,false);
    }

    private static String fileLabel(File file) {
        File primary=Environment.getExternalStorageDirectory();
        if(primary!=null&&file.equals(primary))return "内部存储";
        String name=file.getName();
        return name.isEmpty()?file.getAbsolutePath():name;
    }

    private static boolean appOwned(Context context,File file) {
        File own=context.getExternalFilesDir(null);
        return own!=null&&within(own,file);
    }

    private static boolean within(File root,File file) {
        String parent=root.getPath(),child=file.getPath();
        if(!parent.endsWith(File.separator))parent+=File.separator;
        return child.equals(root.getPath())||child.startsWith(parent);
    }

    private static JSONObject listFile(Context context,Tree tree,String handle) {
        try{
            Directory directory=openFileDirectory(tree,handle);
            cleanupDirectoryUploads(context,tree,directory);
            File[] children=directory.file.listFiles();
            if(children==null)throw new StoreException("io");
            List<Item> items=new ArrayList<>();
            for(File child:children){
                if(!child.exists()||isUploadTemp(child.getName()))continue;
                String relative=relativeFile(tree.root,child);
                String name=display(child.getName());
                boolean dir=child.isDirectory();
                long size=dir?0:nonNegative(child.length());
                long modified=nonNegative(child.lastModified());
                String mime=dir?DocumentsContract.Document.MIME_TYPE_DIR:mimeType(name);
                items.add(new Item(encodeFileHandle(tree,relative),name,dir,mime,size,modified));
                if(items.size()>=MAX_ITEMS)break;
            }
            Collections.sort(items,new Comparator<Item>(){
                @Override public int compare(Item a,Item b){
                    if(a.dir!=b.dir)return a.dir?-1:1;
                    int name=a.name.compareToIgnoreCase(b.name);
                    return name!=0?name:a.name.compareTo(b.name);
                }
            });
            JSONArray array=new JSONArray();
            for(Item item:items){
                array.put(json("handle",item.handle,"name",item.name,"dir",item.dir,
                        "mime",item.mime,"size",item.size,"modified",item.modified));
            }
            return json("ok",true,"dir",directory.handle,"name",directory.name,"items",array);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }
    }

    private static JSONObject mkdirFile(Tree tree,String dirHandle,String name) {
        try{
            Directory directory=openFileDirectory(tree,dirHandle);
            File target=new File(directory.file,name);
            if(target.exists())throw new StoreException("conflict");
            if(!target.mkdir())throw new StoreException("io");
            return json("ok",true,"handle",encodeFileHandle(tree,relativeFile(tree.root,target)),"name",name);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }
    }

    private static JSONObject uploadFile(Tree tree,String dirHandle,String name,InputStream input,long length) {
        File temporary=null;
        boolean complete=false;
        try{
            Directory directory=openFileDirectory(tree,dirHandle);
            File target=new File(directory.file,name);
            if(target.exists())throw new StoreException("conflict");
            temporary=File.createTempFile(".grlc-upload-",".part",directory.file);
            long total=0;
            int emptyReads=0;
            byte[] buffer=new byte[BUFFER_BYTES];
            try(OutputStream stream=new BufferedOutputStream(new FileOutputStream(temporary),BUFFER_BYTES)){
                int read;
                while((read=input.read(buffer))!=-1){
                    if(read==0){
                        if(++emptyReads>100)throw new StoreException("io");
                        continue;
                    }
                    emptyReads=0;
                    if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
                    if(total>MAX_FILE_BYTES-read)throw new StoreException("too large");
                    if(read>length-total)throw new StoreException("length");
                    stream.write(buffer,0,read);
                    total+=read;
                }
                if(Thread.currentThread().isInterrupted())throw new StoreException("interrupted");
                if(total!=length)throw new StoreException("length");
                stream.flush();
            }
            synchronized(uploadCommitLock){
                if(target.exists())throw new StoreException("conflict");
                if(!temporary.renameTo(target))throw new StoreException("io");
            }
            complete=true;
            return json("ok",true,"handle",encodeFileHandle(tree,relativeFile(tree.root,target)),
                    "name",name,"size",total);
        }catch(StoreException e){
            return error(e.code);
        }catch(SecurityException e){
            return error("denied");
        }catch(IOException|RuntimeException e){
            return error("io");
        }finally{
            if(!complete&&temporary!=null)temporary.delete();
        }
    }

    private static Directory openFileDirectory(Tree tree,String handle)throws StoreException {
        if(handle==null)throw new StoreException("invalid");
        try{
            String relative=handle.isEmpty()?"":decodeFileHandle(handle);
            File directory=relative.isEmpty()?tree.root:new File(tree.root,relative);
            File canonical=directory.getCanonicalFile();
            if(!within(tree.root,canonical)||!canonical.isDirectory())throw new StoreException("invalid");
            String name=canonical.equals(tree.root)?fileLabel(canonical):canonical.getName();
            return new Directory(relative,encodeFileHandle(tree,relative),null,name,canonical);
        }catch(IOException e){
            throw new StoreException("io");
        }
    }

    private static String relativeFile(File root,File file)throws IOException {
        File canonicalRoot=root.getCanonicalFile(),canonicalFile=file.getCanonicalFile();
        if(!within(canonicalRoot,canonicalFile))throw new IOException("outside");
        if(canonicalFile.equals(canonicalRoot))return "";
        return canonicalFile.getPath().substring(canonicalRoot.getPath().length()+1)
                .replace(File.separatorChar,'/');
    }

    private static String encodeFileHandle(Tree tree,String relative) {
        String encoded=relative.isEmpty()?"":encodeHandle(relative.getBytes(StandardCharsets.UTF_8));
        return tree.handlePrefix==null?encoded:tree.handlePrefix+encoded;
    }

    private static String decodeFileHandle(String handle)throws StoreException {
        if(handle.length()>MAX_HANDLE_LENGTH)throw new StoreException("invalid");
        for(int i=0;i<handle.length();i++){
            char c=handle.charAt(i);
            if(!((c>='A'&&c<='Z')||(c>='a'&&c<='z')||(c>='0'&&c<='9')||c=='-'||c=='_'))
                throw new StoreException("invalid");
        }
        if((handle.length()&3)==1)throw new StoreException("invalid");
        final byte[] bytes;
        try{bytes=Base64.decode(handle,BASE64_FLAGS);}
        catch(RuntimeException e){throw new StoreException("invalid");}
        if(bytes.length==0||bytes.length>MAX_TREE_URI_LENGTH||!encodeHandle(bytes).equals(handle))
            throw new StoreException("invalid");
        final String relative;
        try{
            relative=StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        }catch(CharacterCodingException e){
            throw new StoreException("invalid");
        }
        if(relative.isEmpty()||relative.startsWith("/")||relative.indexOf('\\')>=0)
            throw new StoreException("invalid");
        for(int i=0;i<relative.length();i++){
            char c=relative.charAt(i);
            if(Character.isISOControl(c)||Character.getType(c)==Character.FORMAT)
                throw new StoreException("invalid");
        }
        for(String segment:relative.split("/",-1)){
            if(segment.isEmpty()||segment.equals(".")||segment.equals(".."))throw new StoreException("invalid");
        }
        return relative;
    }

    private static Directory openDirectory(ContentResolver resolver,Tree tree,String handle)throws StoreException {
        if(handle==null)throw new StoreException("invalid");
        String id=decodeHandle(handle,tree);
        Uri root=documentUri(tree,tree.id);
        Uri uri;
        if(handle.isEmpty()){
            uri=root;
        }else{
            if(id.equals(tree.id))throw new StoreException("invalid");
            uri=documentUri(tree,id);
            if(!isChild(resolver,root,uri))throw new StoreException("invalid");
        }
        Metadata metadata=metadata(resolver,tree,uri,id);
        if(!metadata.dir)throw new StoreException("invalid");
        return new Directory(id,handle.isEmpty()?encodeHandle(tree,""):encodeHandle(tree,id),uri,metadata.name);
    }

    private static Metadata metadata(ContentResolver resolver,Tree tree,Uri uri,String expectedId)throws StoreException {
        try(Cursor cursor=resolver.query(uri,META_COLUMNS,null,null,META_SORT)){
            if(cursor==null||!cursor.moveToFirst())throw new StoreException("io");
            String id=cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
            if(!validDocumentId(id)||!id.equals(expectedId))throw new StoreException("io");
            String mime=text(cursor.getString(cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_MIME_TYPE)),255);
            long size=nonNegative(cursor.getLong(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_SIZE)));
            long modified=nonNegative(cursor.getLong(cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_LAST_MODIFIED)));
            return new Metadata(display(cursor.getString(cursor.getColumnIndexOrThrow(
                    DocumentsContract.Document.COLUMN_DISPLAY_NAME))),mime,size,modified,
                    DocumentsContract.Document.MIME_TYPE_DIR.equals(mime));
        }
    }

    private static boolean nameExists(ContentResolver resolver,Tree tree,Directory directory,String name)throws StoreException {
        Uri children=DocumentsContract.buildChildDocumentsUriUsingTree(tree.uri,directory.id);
        requireAuthority(tree,children);
        try(Cursor cursor=resolver.query(children,NAME_COLUMNS,null,null,META_SORT)){
            if(cursor==null)throw new StoreException("io");
            while(cursor.moveToNext()){
                String existing=Normalizer.normalize(display(cursor.getString(cursor.getColumnIndexOrThrow(
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME))),Normalizer.Form.NFC);
                if(!name.equalsIgnoreCase(existing))continue;
                String id=cursor.getString(cursor.getColumnIndexOrThrow(DocumentsContract.Document.COLUMN_DOCUMENT_ID));
                if(!validDocumentId(id)||id.equals(directory.id))return true;
                if(!isChild(resolver,directory.uri,documentUri(tree,id)))throw new StoreException("invalid");
                return true;
            }
        }
        return false;
    }

    private static String createdId(ContentResolver resolver,Tree tree,Directory directory,Uri result)throws StoreException {
        if(result==null||!"content".equalsIgnoreCase(result.getScheme())
                ||!tree.authority.equalsIgnoreCase(result.getAuthority()))throw new StoreException("io");
        final String id;
        try{
            id=DocumentsContract.getDocumentId(result);
        }catch(RuntimeException e){
            throw new StoreException("io");
        }
        if(!validDocumentId(id))throw new StoreException("io");
        if(!isChild(resolver,directory.uri,documentUri(tree,id)))throw new StoreException("invalid");
        return id;
    }

    private static boolean isChild(ContentResolver resolver,Uri parent,Uri child)throws StoreException {
        if(parent.equals(child))return false;
        try{
            return DocumentsContract.isChildDocument(resolver,parent,child);
        }catch(FileNotFoundException e){
            throw new StoreException("denied");
        }
    }

    private static Uri documentUri(Tree tree,String id)throws StoreException {
        try{
            Uri uri=DocumentsContract.buildDocumentUriUsingTree(tree.uri,id);
            requireAuthority(tree,uri);
            if(!id.equals(DocumentsContract.getDocumentId(uri)))throw new StoreException("invalid");
            return uri;
        }catch(StoreException e){
            throw e;
        }catch(RuntimeException e){
            throw new StoreException("invalid");
        }
    }

    private static void requireAuthority(Tree tree,Uri uri)throws StoreException {
        if(uri==null||!"content".equalsIgnoreCase(uri.getScheme())
                ||!tree.authority.equalsIgnoreCase(uri.getAuthority()))throw new StoreException("denied");
    }

    private static String normalizeName(String name)throws StoreException {
        if(name==null||name.length()>MAX_NAME_CHARS*4)throw new StoreException("invalid");
        for(int i=0;i<name.length();i++){
            char c=name.charAt(i);
            if(Character.isISOControl(c)||Character.getType(c)==Character.FORMAT)throw new StoreException("invalid");
        }
        int start=0,end=name.length();
        while(start<end&&space(name.charAt(start)))start++;
        while(end>start&&space(name.charAt(end-1)))end--;
        String clean=Normalizer.normalize(name.substring(start,end),Normalizer.Form.NFC);
        if(clean.isEmpty()||clean.equals(".")||clean.equals("..")
                ||clean.indexOf('/')>=0||clean.indexOf('\\')>=0)throw new StoreException("invalid");
        byte[] bytes=clean.getBytes(StandardCharsets.UTF_8);
        if(bytes.length>MAX_NAME_BYTES||!new String(bytes,StandardCharsets.UTF_8).equals(clean)
                ||clean.codePointCount(0,clean.length())>MAX_NAME_CHARS)throw new StoreException("invalid");
        return clean;
    }

    private static boolean space(char c) {
        return Character.isWhitespace(c)||Character.isSpaceChar(c);
    }

    private static boolean validDocumentId(String id) {
        if(id==null||id.isEmpty()||id.length()>MAX_DOCUMENT_ID_BYTES)return false;
        byte[] bytes=id.getBytes(StandardCharsets.UTF_8);
        if(bytes.length==0||bytes.length>MAX_DOCUMENT_ID_BYTES
                ||!new String(bytes,StandardCharsets.UTF_8).equals(id))return false;
        String lower=id.toLowerCase(Locale.US);
        if(lower.contains("%2e")||lower.contains("%2f")||lower.contains("%5c"))return false;
        for(int i=0;i<id.length();i++){
            char c=id.charAt(i);
            if(Character.isISOControl(c)||Character.getType(c)==Character.FORMAT||c=='\\')return false;
        }
        String[] segments=id.split("/",-1);
        for(String segment:segments){
            if(segment.isEmpty())return false;
            int colon=segment.indexOf(':');
            String leaf=colon<0?segment:segment.substring(colon+1);
            if(leaf.equals(".")||leaf.equals("..")||(leaf.isEmpty()&&colon<0))return false;
        }
        return true;
    }

    private static String decodeHandle(String handle,Tree tree)throws StoreException {
        if(handle.isEmpty())return tree.id;
        if(handle.length()>MAX_HANDLE_LENGTH)throw new StoreException("invalid");
        for(int i=0;i<handle.length();i++){
            char c=handle.charAt(i);
            if(!((c>='A'&&c<='Z')||(c>='a'&&c<='z')||(c>='0'&&c<='9')||c=='-'||c=='_'))throw new StoreException("invalid");
        }
        if((handle.length()&3)==1)throw new StoreException("invalid");
        final byte[] bytes;
        try{
            bytes=Base64.decode(handle,BASE64_FLAGS);
        }catch(RuntimeException e){
            throw new StoreException("invalid");
        }
        if(bytes.length==0||bytes.length>MAX_DOCUMENT_ID_BYTES
                ||!encodeHandle(bytes).equals(handle))throw new StoreException("invalid");
        final String id;
        try{
            id=StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(bytes)).toString();
        }catch(CharacterCodingException e){
            throw new StoreException("invalid");
        }
        if(!validDocumentId(id))throw new StoreException("invalid");
        return id;
    }

    private static String encodeHandle(Tree tree,String id) {
        String encoded=encodeHandle(id.getBytes(StandardCharsets.UTF_8));
        return tree.handlePrefix==null?encoded:tree.handlePrefix+encoded;
    }

    private static String encodeHandle(byte[] bytes) {
        return Base64.encodeToString(bytes,BASE64_FLAGS);
    }

    private static String mimeType(String name) {
        String mime=URLConnection.guessContentTypeFromName(name);
        return TextUtils.isEmpty(mime)?"application/octet-stream":mime;
    }

    private static String display(String value) {
        if(value==null)return "";
        StringBuilder clean=new StringBuilder();
        int characters=0;
        for(int offset=0;offset<value.length();){
            int codePoint=value.codePointAt(offset);
            offset+=Character.charCount(codePoint);
            if(characters>=MAX_NAME_CHARS)break;
            int type=Character.getType(codePoint);
            clean.appendCodePoint(Character.isISOControl(codePoint)||type==Character.FORMAT?' ':codePoint);
            characters++;
        }
        return clean.toString().trim();
    }

    private static String text(String value,int maximum) {
        if(value==null)return "";
        StringBuilder clean=new StringBuilder();
        for(int i=0;i<value.length()&&clean.length()<maximum;i++){
            char c=value.charAt(i);
            clean.append(Character.isISOControl(c)||Character.getType(c)==Character.FORMAT?' ':c);
        }
        return clean.toString();
    }

    private static long nonNegative(long value) {
        return value<0?0:value;
    }

    private static void releaseQuietly(Context context,Uri uri,int flags,boolean hadRead) {
        if(uri==null||hadRead||flags==0)return;
        try{
            context.getContentResolver().releasePersistableUriPermission(uri,flags);
        }catch(RuntimeException ignored){}
    }

    private static void deleteQuietly(ContentResolver resolver,Uri uri) {
        try{
            DocumentsContract.deleteDocument(resolver,uri);
        }catch(IOException|RuntimeException ignored){}
    }

    private static JSONObject error(String code) {
        String message;
        switch(code){
            case "denied":message="目录未授权、授权已失效或不允许写入。";break;
            case "conflict":message="目录中已存在同名项目。";break;
            case "not empty":message="文件夹非空，请先删除其中的文件。";break;
            case "protected":message="临时上传文件由应用自动管理，不能手动删除。";break;
            case "missing":message="文件或文件夹不存在，可能已被删除。";break;
            case "too large":message="单个文件不能超过 5 GB。";break;
            case "length":message="文件长度与声明长度不一致。";break;
            case "invalid":message="目录句柄或名称无效。";break;
            case "interrupted":message="上传已中断。";break;
            case "expired":message="上传会话已过期，请重新上传。";break;
            case "offset":message="上传偏移不正确，请重新读取进度。";break;
            case "busy":message="上传任务较多，请稍后重试。";break;
            default:message="文件服务暂时不可用，请重试。";
        }
        return json("ok",false,"error",code+" · "+message);
    }

    private static JSONObject json(Object... pairs) {
        JSONObject object=new JSONObject();
        try{
            for(int i=0;i+1<pairs.length;i+=2)object.put((String)pairs[i],pairs[i+1]);
        }catch(JSONException ignored){}
        return object;
    }

    private static final class StoreException extends Exception {
        private static final long serialVersionUID=1L;
        final String code;
        StoreException(String code){super(code);this.code=code;}
    }

    static final class ContentResult {
        final Content content;
        final JSONObject error;
        ContentResult(Content content){this.content=content;this.error=null;}
        ContentResult(JSONObject error){this.content=null;this.error=error;}
        static ContentResult error(String code){return new ContentResult(SafStore.error(code));}
    }

    static final class Content implements AutoCloseable {
        final InputStream input;
        final long length;
        final String mime,name;
        Content(InputStream input,long length,String mime,String name){
            this.input=input;this.length=Math.max(0,length);this.mime=mime;this.name=name;
        }
        @Override public void close(){try{input.close();}catch(IOException ignored){}}
    }

    private static final class RootEntry {
        final Tree tree;
        final String label;
        final boolean writable,current;
        RootEntry(Tree tree,String label,boolean writable,boolean current){
            this.tree=tree;this.label=label;this.writable=writable;this.current=current;
        }
    }

    private static final class HandleRef {
        final Tree tree;
        final String value;
        HandleRef(Tree tree,String value){this.tree=tree;this.value=value;}
    }

    private static final class SourceFile {
        final Tree tree;
        final File file;
        final Uri uri;
        final String name,mime;
        final long size;
        SourceFile(Tree tree,File file,Uri uri,String name,String mime,long size){
            this.tree=tree;this.file=file;this.uri=uri;this.name=name;this.mime=mime;this.size=size;
        }
    }

    private static final class Target {
        final String name,handle;
        final long size;
        Target(String name,String handle,long size){this.name=name;this.handle=handle;this.size=size;}
    }

    private static final class UploadSession {
        final String id,dirHandle,name;
        final long length;
        final Tree tree;
        final Directory directory;
        final ContentResolver resolver;
        Uri temporaryUri;
        File temporaryFile;
        long received;
        long touched=System.currentTimeMillis();
        boolean finished;
        JSONObject result;
        UploadSession(String id,String dirHandle,String name,long length,Tree tree,Directory directory,
                      Uri temporaryUri,File temporaryFile,ContentResolver resolver){
            this.id=id;this.dirHandle=dirHandle;this.name=name;this.length=length;this.tree=tree;
            this.directory=directory;this.temporaryUri=temporaryUri;this.temporaryFile=temporaryFile;this.resolver=resolver;
        }
    }

    private static final class Tree {
        final Uri uri;
        final String authority,id;
        final File root;
        final String handlePrefix;
        Tree(Uri uri,String authority,String id){this(uri,authority,id,null);}
        Tree(Uri uri,String authority,String id,File root){this(uri,authority,id,root,null);}
        Tree(Uri uri,String authority,String id,File root,String handlePrefix){
            this.uri=uri;this.authority=authority;this.id=id;this.root=root;this.handlePrefix=handlePrefix;
        }
        Tree withHandlePrefix(String prefix){return new Tree(uri,authority,id,root,prefix);}
    }

    private static final class Permission {
        final boolean read,write;
        Permission(boolean read,boolean write){this.read=read;this.write=write;}
    }

    private static final class Directory {
        final String id,handle,name;
        final Uri uri;
        final File file;
        Directory(String id,String handle,Uri uri,String name){this(id,handle,uri,name,null);}
        Directory(String id,String handle,Uri uri,String name,File file){
            this.id=id;this.handle=handle;this.uri=uri;this.name=name;this.file=file;
        }
    }

    private static final class Metadata {
        final String name,mime;
        final long size,modified;
        final boolean dir;
        Metadata(String name,String mime,long size,long modified,boolean dir){
            this.name=name;this.mime=mime;this.size=size;this.modified=modified;this.dir=dir;
        }
    }

    private static final class Item {
        final String handle,name,mime;
        final boolean dir;
        final long size,modified;
        Item(String handle,String name,boolean dir,String mime,long size,long modified){
            this.handle=handle;this.name=name;this.dir=dir;this.mime=mime;this.size=size;this.modified=modified;
        }
    }
}
