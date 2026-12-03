package cn.grlctv.yn;

import android.content.ContentUris;
import android.content.Context;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.locks.ReentrantLock;
import org.json.JSONObject;

/** Photos and videos sent from a phone, kept only in Grlc's own app storage (files/media). No permission needed. */
public final class MediaLibrary {
    public static final class Item {
        public final File file;
        public final String name;
        public final boolean video;
        Item(File file, String name, boolean video) { this.file=file; this.name=name; this.video=video; }
    }
    /** A place pictures can be browsed: the device's own storage or a mounted USB drive. */
    public static final class Root {
        public final String label;
        public final File dir;
        Root(String label, File dir) { this.label=label; this.dir=dir; }
    }
    /** One entry of the system media index, for Android versions that forbid browsing folders directly. */
    public static final class Indexed {
        public final Uri uri;
        public final String name;
        public final long size;
        public final boolean video;
        public final String where;
        final long added;
        Indexed(Uri uri, String name, long size, long added, boolean video, String where) {
            this.uri=uri; this.name=name; this.size=size; this.added=added; this.video=video; this.where=where;
        }
    }
    private static final HashSet<String> IMAGES = new HashSet<>(Arrays.asList(
            "jpg","jpeg","png","webp","bmp","gif","heic","heif"));
    private static final HashSet<String> VIDEOS = new HashSet<>(Arrays.asList(
            "mp4","m4v","mkv","webm","mov","avi","ts","3gp"));
    /** 400 MB: a phone video is big, but the TV keeps a few of them at most. */
    public static final long LIMIT = 400L*1024*1024;
    /** 1 GB in all: app storage is shared with caches, and a phone can otherwise fill it one upload at a time. */
    public static final long TOTAL = 1024L*1024*1024;
    /** Space kept free on top of the file being copied — block accounting, and the write can run a little long. */
    static final long HEADROOM = 8L*1024*1024;
    private static final ReentrantLock SAVE_LOCK = new ReentrantLock();

    private MediaLibrary() {}

    public static File dir(Context c) {
        File d=new File(c.getFilesDir(),"media");
        if(!d.exists()&&!d.mkdirs())return c.getFilesDir();
        return d;
    }
    public static String extension(String name) {
        int dot=name==null?-1:name.lastIndexOf('.');
        return dot<0?"":name.substring(dot+1).toLowerCase(Locale.US);
    }
    public static boolean isImage(String name){ return IMAGES.contains(extension(name)); }
    public static boolean isVideo(String name){ return VIDEOS.contains(extension(name)); }
    /** The file name without the "<timestamp>-" prefix that keeps uploads unique. */
    public static String display(String fileName) {
        int dash=fileName.indexOf('-');
        return dash>0&&dash<fileName.length()-1?fileName.substring(dash+1):fileName;
    }
    public static List<Item> items(Context c) {
        ArrayList<Item> out=new ArrayList<>();
        File[] files=dir(c).listFiles();
        if(files==null)return out;
        Arrays.sort(files, Comparator.comparingLong(File::lastModified).reversed());
        for(File f:files){
            if(!f.isFile()||f.length()==0||f.getName().endsWith(".part"))continue;
            String n=display(f.getName());
            if(isImage(n))out.add(new Item(f,n,false));
            else if(isVideo(n))out.add(new Item(f,n,true));
        }
        return out;
    }
    /** Bytes already used by the library. */
    public static long usage(Context c) {
        File[] files=dir(c).listFiles();
        long used=0;
        if(files!=null)for(File f:files){
            if(!f.isFile()||f.getName().endsWith(".part"))continue;
            String n=display(f.getName());
            if(isImage(n)||isVideo(n))used+=f.length();
        }
        return used;
    }
    /** Free space on the partition the library lives on. Our own 1 GB quota is not the limit that bites first:
     *  boxes often have their /data almost full, and a copy that runs out halfway leaves a file that will not open. */
    public static long freeBytes(Context c) {
        try{
            return new android.os.StatFs(dir(c).getAbsolutePath()).getAvailableBytes();
        }catch(RuntimeException ignored){ return Long.MAX_VALUE; }
    }
    /** Copies an upload into the library, keeping the phone's file name for the list. A file that fails halfway
     *  is deleted, so a rejected upload never leaves a partial file behind. */
    public static Item save(Context c, InputStream in, String originalName, long length) throws IOException {
        String clean=sanitize(originalName);
        if(!isImage(clean)&&!isVideo(clean))throw new IOException("unsupported");
        try {
            SAVE_LOCK.lockInterruptibly();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IOException("interrupted", e);
        }
        try {
            return saveLocked(c,in,clean,length);
        } finally {
            SAVE_LOCK.unlock();
        }
    }

    private static Item saveLocked(Context c, InputStream in, String clean, long length) throws IOException {
        if(length>LIMIT)throw new IOException("too large");
        File directory=dir(c);
        long used=usage(c);
        if(length>0&&length>TOTAL-used)throw new IOException("quota");
        // Ask the disk before copying: the declared size is known for a U 盘 file and a phone upload, and an
        // unknown size still gets the bare-minimum check. The headroom covers the filesystem's own bookkeeping.
        long free=freeBytes(c);
        long needed=length>0?length+HEADROOM:HEADROOM;
        if(free<needed)throw new IOException("no space");
        File[] abandoned=directory.listFiles((dir,name)->name.endsWith(".part"));
        if(abandoned!=null)for(File file:abandoned)file.delete();
        File staging=null;
        File target=null;
        FileOutputStream out=null;
        long stamp=System.currentTimeMillis();
        for(int attempt=0;attempt<32;attempt++,stamp++){
            File candidate=new File(directory,stamp+"-"+clean+".part");
            if(candidate.exists())continue;
            out=new FileOutputStream(candidate);
            staging=candidate;
            break;
        }
        if(staging==null)throw new IOException("create");
        byte[] buffer=new byte[64*1024];
        long total=0;
        try(FileOutputStream file=out){
            int read;
            while((read=in.read(buffer))>0){
                if(Thread.currentThread().isInterrupted())throw new IOException("interrupted");
                if(total>LIMIT-read)throw new IOException("too large");
                if(total>TOTAL-used-read)throw new IOException("quota");
                total+=read;
                file.write(buffer,0,read);
            }
            if(Thread.currentThread().isInterrupted())throw new IOException("interrupted");
            if(total==0)throw new IOException("empty");
            if(length>0&&total!=length)throw new IOException("truncated");
            file.flush();
            file.getFD().sync();
        }catch(IOException|RuntimeException e){
            staging.delete();
            throw e;
        }
        for(int attempt=0;attempt<32;attempt++,stamp++){
            File candidate=new File(directory,stamp+"-"+clean);
            if(candidate.exists())continue;
            try{
                if(Build.VERSION.SDK_INT>=26)java.nio.file.Files.move(staging.toPath(),candidate.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE);
                else if(!staging.renameTo(candidate))continue;
                target=candidate;
                break;
            }catch(java.nio.file.FileAlreadyExistsException exists){}
        }
        if(target==null){staging.delete();throw new IOException("create");}
        return new Item(target,display(target.getName()),isVideo(clean));
    }
    public static void delete(Item item){ if(item!=null)item.file.delete(); }

    /* ---------- 拍摄日期（「那年今天」用） ---------- */
    /**
     * 拷进库里的文件丢掉了原来的时间戳，屏保的「那年今天」要靠这份 sidecar：库目录下的 index.json，
     * 文件名 → 拍摄时间（epoch ms）。没有拍摄信息的（改名图、下载图）记文件自己的修改时间。
     */
    private static File indexFile(Context c){return new File(dir(c),"index.json");}
    private static final Object INDEX_LOCK=new Object();

    /** 记录一个刚入库文件的拍摄日期。只在后台线程调用：EXIF 和 MediaMetadataRetriever 都要读文件。 */
    public static void recordTaken(Context c,Item item){
        if(item==null||item.file==null)return;
        long taken=takenAt(item.file,item.video);
        synchronized(INDEX_LOCK){
            try{
                File dest=indexFile(c);
                long modified=dest.lastModified();
                JSONObject index=dest.isFile()
                        ?(indexReadAt==modified?indexCache:readIndex(c))
                        :new JSONObject();
                index.put(item.file.getName(),taken);
                File tmp=new File(dest.getParentFile(),dest.getName()+".tmp");
                try{
                    try(FileOutputStream out=new FileOutputStream(tmp)){
                        out.write(index.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
                        out.getFD().sync();
                    }
                    if(!tmp.renameTo(dest))return;
                }finally{if(tmp.isFile())tmp.delete();}
                indexReadAt=dest.lastModified();
                indexCache=index;
            }catch(Exception ignored){}
        }
    }
    /** 文件的拍摄时间：图片看 EXIF，视频看元数据；都拿不到就退回文件的修改时间（不会返回 0）。 */
    private static long takenAt(File file,boolean video){
        try{
            if(video){
                android.media.MediaMetadataRetriever r=new android.media.MediaMetadataRetriever();
                try{
                    r.setDataSource(file.getAbsolutePath());
                    String at=r.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE); // UTC，如 20240501T093000
                    if(at!=null&&at.length()>=8){
                        java.text.SimpleDateFormat f=new java.text.SimpleDateFormat("yyyyMMdd",java.util.Locale.US);
                        f.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                        java.util.Date d=f.parse(at.substring(0,8));
                        if(d!=null)return d.getTime();
                    }
                }finally{try{r.release();}catch(Exception ignored){}}
            }else{
                android.media.ExifInterface exif=new android.media.ExifInterface(file.getAbsolutePath());
                String at=exif.getAttribute(android.media.ExifInterface.TAG_DATETIME_ORIGINAL);
                if(at==null||at.isEmpty())at=exif.getAttribute(android.media.ExifInterface.TAG_DATETIME);
                if(at!=null){
                    java.util.Date d=new java.text.SimpleDateFormat("yyyy:MM:dd HH:mm:ss",java.util.Locale.US).parse(at);
                    if(d!=null)return d.getTime();
                }
            }
        }catch(Exception ignored){}
        return file.lastModified();
    }
    private static long indexReadAt=Long.MIN_VALUE;
    private static JSONObject indexCache=new JSONObject();
    /** 「那年今天」：这张库里的文件是不是今天的日子（去年或更早）。是就返回「2024 年的今天」，否则 null。 */
    public static String thatDayLabel(Context c,File file){
        if(file==null)return null;
        long taken;
        synchronized(INDEX_LOCK){
            try{
                File index=indexFile(c);
                if(!index.isFile())return null;
                long modified=index.lastModified();
                if(indexReadAt!=modified){JSONObject loaded=readIndex(c);indexCache=loaded;indexReadAt=modified;}
                taken=indexCache.optLong(file.getName(),0);
            }catch(Exception ignored){return null;}
        }
        if(taken<=0)return null;
        java.util.Calendar takenDay=java.util.Calendar.getInstance();takenDay.setTimeInMillis(taken);
        java.util.Calendar now=java.util.Calendar.getInstance();
        if(takenDay.get(java.util.Calendar.MONTH)!=now.get(java.util.Calendar.MONTH)
            ||takenDay.get(java.util.Calendar.DAY_OF_MONTH)!=now.get(java.util.Calendar.DAY_OF_MONTH)
            ||takenDay.get(java.util.Calendar.YEAR)>=now.get(java.util.Calendar.YEAR))return null;
        return takenDay.get(java.util.Calendar.YEAR)+" 年的今天";
    }
    private static JSONObject readIndex(Context c) throws IOException,org.json.JSONException {
        try(java.io.BufferedReader r=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream(indexFile(c)),java.nio.charset.StandardCharsets.UTF_8))){
            StringBuilder b=new StringBuilder();String line;
            while((line=r.readLine())!=null)b.append(line);
            return new JSONObject(b.length()==0?"{}":b.toString());
        }
    }

    /** The places to browse: the device's own storage, then every mounted drive StorageManager knows
     *  about, plus the usual vendor mount points for drives it does not describe. */
    public static List<Root> roots(Context c){
        ArrayList<Root> out=new ArrayList<>();
        HashSet<String> seen=new HashSet<>();
        add(out,seen,"本机存储",Environment.getExternalStorageDirectory());
        StorageManager sm=(StorageManager)c.getSystemService(Context.STORAGE_SERVICE);
        if(sm!=null){
            try{
                for(StorageVolume volume:sm.getStorageVolumes()){
                    if(volume.isPrimary())continue;
                    if(!"mounted".equals(volume.getState()))continue;
                    File dir=volumeDir(volume);
                    if(dir==null)continue;
                    CharSequence description=volume.getDescription(c);
                    String name=description==null?"":description.toString().trim();
                    addVolume(out,seen,name.isEmpty()?"U 盘":"U 盘（"+name+"）",dir);
                }
            }catch(RuntimeException ignored){}
        }
        // Whatever path the firmware chose, the drive is in the app's mount table: read it instead of guessing
        // vendor conventions. This is what puts the U 盘 row on the real mount root, files included.
        addMounts(out,seen);
        // Vendor boxes often mount a stick at a path StorageManager does not describe. These directories
        // hold one sub-directory per drive (/mnt/usb/sda1), so their children are the drives.
        for(String container:new String[]{"/storage","/mnt/usb","/mnt/usbhost","/mnt/udisk","/mnt/media_rw"}){
            File[] children=new File(container).listFiles();
            if(children==null)continue;
            for(File child:children){
                String name=child.getName();
                if(name.startsWith(".")||name.equals("emulated")||name.equals("self")||name.equals("enc_emulated"))continue;
                addVolume(out,seen,"U 盘（"+name+"）",child);
            }
        }
        // Older firmwares mount the drive itself straight at one of these paths.
        for(String mount:new String[]{"/mnt/sda1","/mnt/sdb1","/mnt/sdc1","/mnt/usbdrive","/mnt/extsd","/mnt/usbotg"}){
            addVolume(out,seen,"U 盘（"+new File(mount).getName()+"）",new File(mount));
        }
        return out;
    }
    /** Filesystems a plugged-in drive arrives as. "fuse" is added by path: since Android 11 every volume,
     *  the phone's own storage included, is served through FUSE. */
    private static final HashSet<String> DISK_TYPES = new HashSet<>(Arrays.asList(
            "vfat","exfat","texfat","tntfs","ntfs","ntfs3","fuseblk","sdfat","msdos","udf","iso9660"));
    /** Every mount of a disk filesystem, or of a secondary volume, in the app's own mount table. Reading the
     *  table finds the drive wherever the firmware put it; a container or an unusual path no longer hides it. */
    private static void addMounts(List<Root> out,HashSet<String> seen){
        java.io.BufferedReader reader=null;
        try{
            reader=new java.io.BufferedReader(new java.io.InputStreamReader(new java.io.FileInputStream("/proc/self/mounts")));
            String line;
            while((line=reader.readLine())!=null){
                String[] fields=line.split(" ");
                if(fields.length<3)continue;
                String point=unescape(fields[1]);
                String type=fields[2];
                if(point.equals("/")||point.startsWith("/system")||point.startsWith("/vendor")
                        ||point.startsWith("/product")||point.startsWith("/data")||point.startsWith("/apex")
                        ||point.startsWith("/dev")||point.startsWith("/storage/emulated")||point.startsWith("/storage/self")
                        ||point.startsWith("/mnt/user")||point.startsWith("/mnt/runtime")||point.startsWith("/mnt/asec")
                        ||point.startsWith("/mnt/appfuse")||point.startsWith("/mnt/vendor")||point.startsWith("/mnt/product")
                        ||point.startsWith("/mnt/expand"))continue;
                boolean volume=point.matches("/storage/[A-Za-z0-9._-]+");
                boolean disk=DISK_TYPES.contains(type)||(type.equals("fuse")&&point.startsWith("/mnt/"));
                if(!volume&&!disk)continue;
                File dir=new File(point);
                if(!dir.isDirectory())continue;
                addVolume(out,seen,"U 盘（"+dir.getName()+"）",dir);
            }
        }catch(java.io.IOException|RuntimeException ignored){
        }finally{
            if(reader!=null)try{reader.close();}catch(java.io.IOException ignored){}
        }
    }
    /** /proc/mounts escapes spaces and other separators as \040 and the like. */
    private static String unescape(String path){
        return path.replace("\\040"," ").replace("\\011","\t").replace("\\012","\n").replace("\\134","\\");
    }
    /** Some firmwares hand out the parent of the real mount — a folder whose only children are sda1, sdb1
     *  and the like. Browsing that folder shows two empty-looking sub-folders and none of the drive's files,
     *  so the actual mount points are listed instead. */
    private static void addVolume(List<Root> out,HashSet<String> seen,String label,File dir){
        if(dir==null||!isDir(dir)||!dir.canRead())return;
        File[] children=dir.listFiles();
        if(children!=null&&isMountContainer(children)){
            for(File child:children)
                if(child.isDirectory())add(out,seen,"U 盘（"+child.getName()+"）",child);
            return;
        }
        add(out,seen,label,dir);
    }
    /** True when every visible entry is a folder named like a block device (sda1, usb0) or a volume UUID,
     *  which is what a firmware's mount parent looks like; a stick's own root has files, or ordinary folder
     *  names. Hidden entries are ignored — a container often carries a .Trash or similar of its own. */
    private static boolean isMountContainer(File[] children){
        int devices=0;
        for(File child:children){
            String name=child.getName();
            if(name.startsWith("."))continue;
            if(!isDir(child))return false;
            if(!(name.matches("(?i)sd[a-z][0-9]*")||name.matches("(?i)usb.*")||name.matches("(?i)[0-9a-f]{4}-[0-9a-f]{4}")))return false;
            devices++;
        }
        return devices>0;
    }
    /** The folder a StorageVolume is mounted at; older releases only expose it through hidden methods. */
    private static File volumeDir(StorageVolume volume){
        if(Build.VERSION.SDK_INT>=30){
            File dir=volume.getDirectory();
            if(dir!=null)return dir;
        }
        for(String method:new String[]{"getPathFile","getPath"}){
            try{
                Object value=volume.getClass().getMethod(method).invoke(volume);
                if(value instanceof File)return (File)value;
                if(value instanceof String)return new File((String)value);
            }catch(Exception ignored){}
        }
        return null;
    }
    private static void add(List<Root> out,HashSet<String> seen,String label,File dir){
        if(dir==null||!isDir(dir)||!dir.canRead())return;
        String path=dir.getAbsolutePath();
        // A drive nested inside the device's own storage (or listed twice by a vendor mount) is the same place.
        for(Root root:out)if(path.startsWith(root.dir.getAbsolutePath()+"/"))return;
        if(!seen.add(path))return;
        out.add(new Root(label,dir));
    }
    /** One picture or video found by a recursive scan. */
    public static final class Found {
        public final File file;
        /** Path below the folder searched, for telling two files with the same name apart. */
        public final String path;
        public final boolean video;
        public final long size;
        Found(File file,String path,boolean video,long size){ this.file=file; this.path=path; this.video=video; this.size=size; }
    }
    private static final int NONE=0,IMAGE=1,VIDEO=2;
    /** A picture or video, by name or, for a nameless camera file, by its first bytes. Size is deliberately
     *  not checked here: a broken mount reports nonsense sizes, and the import itself enforces the 400 MB cap. */
    public static boolean isMedia(File file){
        if(isDir(file))return false;
        String name=file.getName();
        if(isImage(name)||isVideo(name))return true;
        return extension(name).isEmpty()&&sniff(file)!=NONE;
    }
    public static boolean isVideoFile(File file){
        if(isVideo(file.getName()))return true;
        return extension(file.getName()).isEmpty()&&sniff(file)==VIDEO;
    }
    /** Basic facts for the picker: pixels for a picture, pixels and length for a video. Null when the file
     *  will not open; that is left to the import itself, which reports its own error. */
    public static String info(File file){
        try{
            if(isVideoFile(file)){
                android.media.MediaMetadataRetriever retriever=new android.media.MediaMetadataRetriever();
                try{
                    retriever.setDataSource(file.getAbsolutePath());
                    int w=number(retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH));
                    int h=number(retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
                    int ms=number(retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION));
                    StringBuilder out=new StringBuilder();
                    if(w>0&&h>0)out.append(w).append('×').append(h);
                    if(ms>0){
                        if(out.length()>0)out.append(" · ");
                        out.append(clock(ms));
                    }
                    return out.length()==0?null:out.toString();
                }finally{ try{retriever.release();}catch(Exception ignored){} }
            }
            android.graphics.BitmapFactory.Options probe=new android.graphics.BitmapFactory.Options();
            probe.inJustDecodeBounds=true;
            android.graphics.BitmapFactory.decodeFile(file.getAbsolutePath(),probe);
            return probe.outWidth>0&&probe.outHeight>0?probe.outWidth+"×"+probe.outHeight:null;
        }catch(RuntimeException ignored){ return null; }
    }
    private static int number(String value){
        if(value==null)return 0;
        try{ return Integer.parseInt(value.trim()); }catch(NumberFormatException e){ return 0; }
    }
    private static String clock(int ms){
        int seconds=Math.max(1,Math.round(ms/1000f));
        return (seconds/60)+":"+(seconds%60<10?"0":"")+(seconds%60);
    }
    /** What the first bytes say, for a file whose name gives nothing away. */
    private static int sniff(File file){
        byte[] head=new byte[16];
        int read;
        try(InputStream in=new java.io.FileInputStream(file)){ read=in.read(head); }
        catch(java.io.IOException|RuntimeException ignored){ return NONE; }
        if(read<8)return NONE;
        int b0=head[0]&0xFF,b1=head[1]&0xFF,b2=head[2]&0xFF,b3=head[3]&0xFF;
        if(b0==0xFF&&b1==0xD8&&b2==0xFF)return IMAGE;
        if(b0==0x89&&head[1]=='P'&&head[2]=='N'&&head[3]=='G')return IMAGE;
        if(head[0]=='G'&&head[1]=='I'&&head[2]=='F'&&head[3]=='8')return IMAGE;
        if(head[0]=='B'&&head[1]=='M')return IMAGE;
        if(b0==0x1A&&b1==0x45&&b2==0xDF&&b3==0xA3)return VIDEO; // Matroska / WebM
        if(head[0]=='F'&&head[1]=='L'&&head[2]=='V')return VIDEO;
        if(head[0]=='O'&&head[1]=='g'&&head[2]=='g'&&head[3]=='S')return VIDEO;
        if(read>=12&&head[4]=='f'&&head[5]=='t'&&head[6]=='y'&&head[7]=='p'){
            String brand=new String(head,8,4,java.nio.charset.StandardCharsets.US_ASCII).trim().toLowerCase(Locale.US);
            if(brand.equals("heic")||brand.equals("heix")||brand.equals("hevc")||brand.equals("mif1")
                    ||brand.equals("avif")||brand.equals("msf1"))return IMAGE;
            return VIDEO; // isom, mp41, mp42, avc1 and the rest are moving pictures
        }
        if(read>=12&&head[0]=='R'&&head[1]=='I'&&head[2]=='F'&&head[3]=='F'){
            if(head[8]=='W'&&head[9]=='E'&&head[10]=='B'&&head[11]=='P')return IMAGE;
            if(head[8]=='A'&&head[9]=='V'&&head[10]=='I'&&head[11]==' ')return VIDEO;
        }
        return NONE;
    }
    /** A folder, even where the mount answers isFile()/isDirectory() wrongly: a folder is what can be listed. */
    public static boolean isDir(File file){
        if(file.isDirectory())return true;
        return !file.isFile()&&file.list()!=null;
    }
    /** Every picture and video under a folder, sub-folders included, nearest level first. Bounded so a huge
     *  drive still answers: maxDepth levels down, maxCount files, and the caller can abandon the walk. */
    public static List<Found> scan(File root,int maxDepth,int maxCount,boolean[] cancel){
        ArrayList<Found> found=new ArrayList<>();
        if(root==null||!isDir(root))return found;
        ArrayList<File> dirs=new ArrayList<>();
        ArrayList<Integer> depths=new ArrayList<>();
        dirs.add(root);depths.add(0);
        int head=0,visited=0;
        while(head<dirs.size()&&found.size()<maxCount&&visited<20000){
            if(cancel!=null&&cancel[0])break;
            File dir=dirs.get(head);
            int depth=depths.get(head);
            head++;visited++;
            File[] children=list(dir);
            if(children==null)continue;
            for(File child:children){
                String name=child.getName();
                if(name.startsWith("."))continue;
                if(isDir(child)){
                    // Android's own folders and Windows' lost+found never hold a wallpaper worth listing.
                    if(depth+1<=maxDepth&&!name.equalsIgnoreCase("Android")
                            &&!name.equalsIgnoreCase("System Volume Information")
                            &&!name.equalsIgnoreCase("LOST.DIR")){
                        dirs.add(child);depths.add(depth+1);
                    }
                }else if(isMedia(child)){
                    found.add(new Found(child,relative(root,child),isVideoFile(child),child.length()));
                    if(found.size()>=maxCount)break;
                }
            }
        }
        return found;
    }
    private static File[] list(File dir){
        File[] children=dir.listFiles();
        if(children!=null)return children;
        // A mount that refuses listFiles() may still answer to plain list().
        String[] names=dir.list();
        if(names==null)return null;
        File[] out=new File[names.length];
        for(int i=0;i<names.length;i++)out[i]=new File(dir,names[i]);
        return out;
    }
    private static String relative(File root,File child){
        String base=root.getAbsolutePath(),path=child.getAbsolutePath();
        if(path.startsWith(base)){
            path=path.substring(base.length());
            if(path.startsWith("/"))path=path.substring(1);
        }
        return path;
    }
    /** Images and videos the system has indexed on the device and on mounted drives, newest first. This is
     *  the fallback for Android 10+, which will not let an app list folders directly. */
    public static List<Indexed> indexed(Context c,int limit){
        ArrayList<Indexed> all=new ArrayList<>();
        if(Build.VERSION.SDK_INT>=29){
            for(String volume:MediaStore.getExternalVolumeNames(c)){
                String where=MediaStore.VOLUME_EXTERNAL_PRIMARY.equals(volume)?"本机存储":"U 盘";
                indexed(c,all,MediaStore.Images.Media.getContentUri(volume),false,where,null,limit);
                indexed(c,all,MediaStore.Video.Media.getContentUri(volume),true,where,null,limit);
            }
        }else{
            // One external collection spans every mounted volume; the path says which one a file is on.
            indexed(c,all,MediaStore.Images.Media.EXTERNAL_CONTENT_URI,false,null,MediaStore.MediaColumns.DATA,limit);
            indexed(c,all,MediaStore.Video.Media.EXTERNAL_CONTENT_URI,true,null,MediaStore.MediaColumns.DATA,limit);
        }
        all.sort(Comparator.comparingLong((Indexed d)->d.added).reversed());
        return all.size()>limit?new ArrayList<>(all.subList(0,limit)):all;
    }
    private static void indexed(Context c,List<Indexed> out,Uri base,boolean video,String where,String pathColumn,int limit){
        String[] cols=pathColumn==null
                ?new String[]{MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,MediaStore.MediaColumns.SIZE,MediaStore.MediaColumns.DATE_ADDED}
                :new String[]{MediaStore.MediaColumns._ID,MediaStore.MediaColumns.DISPLAY_NAME,MediaStore.MediaColumns.SIZE,MediaStore.MediaColumns.DATE_ADDED,pathColumn};
        String selection=Build.VERSION.SDK_INT>=30?MediaStore.MediaColumns.IS_TRASHED+"=0":null;
        int found=0;
        try(Cursor cur=c.getContentResolver().query(base,cols,selection,null,MediaStore.MediaColumns.DATE_ADDED+" DESC")){
            if(cur==null)return;
            while(found<limit&&cur.moveToNext()){
                String name=cur.getString(1);
                long length=cur.getLong(2);
                if(name==null||length<=0||length>LIMIT)continue;
                if(video?!isVideo(name):!isImage(name))continue;
                String label=where;
                if(label==null){
                    String path=cur.getString(4);
                    label=path!=null&&path.startsWith("/storage/emulated")?"本机存储":"U 盘";
                }
                out.add(new Indexed(ContentUris.withAppendedId(base,cur.getLong(0)),name,length,cur.getLong(3),video,label));
                found++;
            }
        }catch(RuntimeException ignored){ /* permission denied, or a volume that vanished mid-query */ }
    }
    private static String sanitize(String name) {
        if(name==null||name.isEmpty())return "upload";
        name=name.replace('\\','/');
        int slash=name.lastIndexOf('/');
        if(slash>=0)name=name.substring(slash+1);
        StringBuilder out=new StringBuilder();
        for(int i=0;i<name.length()&&out.length()<80;i++){
            char ch=name.charAt(i);
            if(Character.isLetterOrDigit(ch)||ch=='.'||ch=='-'||ch=='_'||ch==' '||ch>127)out.append(ch);
            else out.append('_');
        }
        return out.length()==0?"upload":out.toString();
    }
}
