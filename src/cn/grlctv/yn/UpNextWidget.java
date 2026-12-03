package cn.grlctv.yn;

import android.content.Context;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.view.*;
import android.widget.*;
import java.util.*;

/** 历史应用: the apps opened from 脱岗TV, most recent first. OK reopens the app. The list is this app's own
 *  record (remember() on launch); nothing is read from the system and nothing leaves the TV. */
final class UpNextWidget extends Widget {
    static final int SLOTS=4;
    static final float PAD=18,GAP_X=10,CARD_Y=3,LABEL_W=18;
    static final class Item{String key,title,line,pkg;}

    /** The caption is set vertically in the left margin, so the cards get the full height of the row. */
    final float left=PAD+LABEL_W;
    final float cardW=(w-left-PAD-GAP_X*(SLOTS-1))/SLOTS,cardH=WidgetBoard.ROW_H-CARD_Y*2;
    final FrameLayout cards;
    final TextView empty;
    String shown=null;   // null: nothing shown yet, so an empty list still shows its message

    UpNextWidget(Context context,WidgetBoard.Host host){
        super(context,host,WidgetBoard.width("upnext"));
        TextView caption=new TextView(context);
        caption.setText("历\n史\n应\n用");caption.setTextColor(ink(0xB3));caption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX,px(15));
        caption.setTypeface(Typeface.create("sans-serif-medium",Typeface.NORMAL));caption.setIncludeFontPadding(false);
        caption.setGravity(Gravity.CENTER);caption.setLineSpacing(px(2),1);caption.setLetterSpacing(.08f);
        addView(caption,pos(18,WidgetBoard.ROW_H,4,0));
        // A hairline separates the vertical label from the cards, so the words read as a margin, not as a card.
        View rule=new View(context);rule.setBackgroundColor(ink(0x1F));addView(rule,pos(1,76,27,(WidgetBoard.ROW_H-76)/2));
        cards=new FrameLayout(context);cards.setClipChildren(false);cards.setClipToPadding(false);addView(cards,new LayoutParams(-1,-1));
        empty=text("打开过的应用会出现在这里。",13,ink(0x99),"sans-serif");empty.setGravity(Gravity.CENTER);empty.setVisibility(GONE);addView(empty,pos(w-left-PAD,20,left,40));
        refresh();
    }
    @Override void refresh(){
        final Context app=getContext().getApplicationContext();
        WidgetBoard.IO.execute(()->{ArrayList<Item> items=load(app);post(()->show(items));});
    }

    private ArrayList<Item> load(Context context){
        ArrayList<Item> items=new ArrayList<>();HashSet<String> seen=new HashSet<>();
        int room=SLOTS;
        for(String pkg:recent(context)){
            if(room<=0)break;
            MainActivity.App a=host.app(pkg);if(a==null)continue;
            if(seen.contains(pkg))continue;seen.add(pkg);
            Item i=new Item();i.pkg=pkg;i.key="app:"+pkg;i.title=a.label;
            long at=lastUsed.containsKey(pkg)?lastUsed.get(pkg):0;i.line=at>0?ago(at):"最近使用";
            items.add(i);room--;
        }
        return items;
    }
    final HashMap<String,Long> lastUsed=new HashMap<>();
    /** Recently used apps: Grlc's own real-time record (remember() on launch). */
    private ArrayList<String> recent(Context context){
        ArrayList<String> out=new ArrayList<>();lastUsed.clear();
        for(String entry:host.prefs().getString("recent","").split(",")){
            String[] f=entry.split(":");if(f.length!=2||out.contains(f[0])||skip(context,f[0]))continue;
            try{long at=Long.parseLong(f[1]);int i=0;while(i<out.size()&&lastUsed.getOrDefault(out.get(i),0L)>at)i++;out.add(i,f[0]);lastUsed.put(f[0],at);}catch(NumberFormatException ignored){}
        }
        return out;
    }
    private static boolean skip(Context c,String pkg){return pkg.equals(c.getPackageName())||pkg.startsWith("com.android.")||pkg.startsWith("com.google.android.tv")||pkg.equals("com.google.android.katniss")||pkg.contains("launcher")||pkg.contains("setupwraith");}
    static String join(String a,String b){return a==null||a.isEmpty()?(b==null?"":b):b==null||b.isEmpty()?a:a+" · "+b;}
    static String ago(long at){long m=Math.max(0,(System.currentTimeMillis()-at)/60000);if(m<2)return "刚刚";if(m<60)return m+" 分钟前";if(m<1440)return m/60+" 小时前";long d=m/1440;return d==1?"昨天":d+" 天前";}

    /** Rebuilds the cards only when the list changed, and keeps focus on the same slot. */
    private void show(ArrayList<Item> items){
        StringBuilder key=new StringBuilder();for(Item i:items)key.append(i.key).append('|').append(i.line).append(';');
        key.append(light()?'L':'D');   // a wallpaper that flips the theme must repaint the captions too
        if(key.toString().equals(shown)||!isAttachedToWindow())return;shown=key.toString();
        int focusedSlot=-1;for(int s=0;s<cards.getChildCount();s++)if(cards.getChildAt(s).hasFocus())focusedSlot=s;
        cards.removeAllViews();
        empty.setVisibility(items.isEmpty()?VISIBLE:GONE);
        for(int s=0;s<items.size();s++)cards.addView(card(items.get(s),s),pos(cardW,cardH,left+s*(cardW+GAP_X),CARD_Y));
        if(focusedSlot>=0&&cards.getChildCount()>0)cards.getChildAt(Math.min(focusedSlot,cards.getChildCount()-1)).requestFocus();
    }
    private View card(Item item,int slot){
        Context c=getContext();
        FrameLayout cell=new FrameLayout(c);cell.setClipChildren(false);
        FrameLayout face=new FrameLayout(c);face.setClipToOutline(true);face.setElevation(0);
        // No card colour: the wallpaper shows through, and only the icon and text sit on top.
        face.setBackground(round(Color.TRANSPARENT,12));
        cell.addView(face,pos(cardW,cardH,0,0));
        // An app icon sits at just over half the card, leaving the bottom strip free for the time it was used.
        View art=host.art(item.pkg);if(art!=null){
            float s=Math.min(cardW*.55f,cardH*.5f);
            face.addView(art,pos(s,s,(cardW-s)/2,14));
        }
        TextView line=text(item.line==null?"":item.line,10.5f,ink(0xD9),"sans-serif");
        if(!light())line.setShadowLayer(px(5),0,px(1),0x99000000);
        line.setGravity(Gravity.CENTER);
        face.addView(line,pos(cardW-18,13,9,cardH-21));
        GradientDrawable rim=round(Color.TRANSPARENT,12);rim.setStroke(px(1.2f),0xF0FFFFFF);rim.setAlpha(0);face.setForeground(rim);
        face.setPivotX(px(cardW/2));face.setPivotY(px(cardH/2));
        cell.setFocusable(true);cell.setFocusableInTouchMode(true);cell.setSoundEffectsEnabled(false);cell.setContentDescription(item.title);
        cell.setOnFocusChangeListener((v,f)->{
            face.animate().cancel();float s=f?1.0f:1;
            if(motion()){face.animate().scaleX(s).scaleY(s).translationY(f?-px(1):0).setDuration(f?460:300).setInterpolator(f?spring:ease).start();
                line.animate().translationY(f?px(3):0).setDuration(300).setInterpolator(ease).start();}
            else{face.setScaleX(s);face.setScaleY(s);}
            face.setElevation(px(f?12:0));rim.setAlpha(f?220:0);cell.setTranslationZ(px(f?20:0));
            if(f){host.hero("upnext:"+item.key,item.title,"");host.step(slot);}
        });
        cell.setOnClickListener(v->{host.open();press(face,1.03f);host.launch(item.pkg);});
        return cell;
    }
}
