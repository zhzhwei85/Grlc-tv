package cn.grlctv.yn;

import android.graphics.*;

/** QA and promo films: am start -n cn.grlctv.yn/.MainActivity --es grlc.demo promo|off fills the widgets with
 *  made-up content, not saved: the weather in Miami, three Up Next videos whose pictures are Grlc's own CC0
 *  wallpapers, a song with drawn artwork, and consoles on HDMI ports (also on a stick, which has none). */
final class Promo {
    static volatile boolean on;
    /** Widget order for the film: Up Next and Weather, then Inputs with Now Playing, then Control. Smart Home is left
     *  out: on a real TV it would show the owner's own home. */
    static final String[] ORDER={"upnext","weather","inputs","music","control"};
    static final double[] MIAMI={25.77,-80.19};
    static final String CITY="迈阿密";
    /** {title, line, detail, wallpaper, progress} */
    static final Object[][] VIDEOS={
        {"银河之下","剩余 18 分钟 · YouTube","星空之夜 · YouTube 剩余 18 分钟",R.drawable.wp_milkyway,.62f},
        {"静海 4K","下一集 · YouTube","日出时的海浪 · YouTube 下一集",R.drawable.dc_wjdsd,.0f},
        {"第一缕光","剩余 6 分钟 · YouTube","山间黎明 · YouTube 剩余 6 分钟",R.drawable.dc_wjdsd,.86f},
    };
    static final String SONG="黄金时刻",ARTIST="诺瓦巷",SOURCE="YouTube Music";
    static final long SONG_LENGTH=412000,SONG_START=38000;
    static long since=0,offset=SONG_START;static boolean playing=true;
    static long position(){long p=offset+(playing?android.os.SystemClock.elapsedRealtime()-since:0);return Math.min(SONG_LENGTH,p);}
    static void toggle(){offset=position();since=android.os.SystemClock.elapsedRealtime();playing=!playing;}
    static void start(){since=android.os.SystemClock.elapsedRealtime();offset=SONG_START;playing=true;}

    /** Square cover art for the song: a warm dusk gradient with a low sun and its reflection. */
    static Bitmap artwork(int size){
        Bitmap b=Bitmap.createBitmap(size,size,Bitmap.Config.ARGB_8888);Canvas c=new Canvas(b);Paint p=new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setShader(new LinearGradient(0,0,0,size,new int[]{0xFF2B1B5A,0xFFB1416B,0xFFF59E5B,0xFFFFD08A},new float[]{0,.45f,.72f,1},Shader.TileMode.CLAMP));
        c.drawRect(0,0,size,size,p);p.setShader(null);
        p.setColor(0xFFFFF1D6);c.drawCircle(size*.5f,size*.66f,size*.17f,p);
        p.setColor(0xFF3A1F4F);c.drawRect(0,size*.7f,size,size,p);
        p.setColor(0x66FFE2B0);for(int i=0;i<5;i++){float y=size*(.74f+i*.045f),w=size*(.22f-i*.035f);c.drawRoundRect(size*.5f-w,y,size*.5f+w,y+size*.012f,size*.006f,size*.006f,p);}
        return b;
    }
}
