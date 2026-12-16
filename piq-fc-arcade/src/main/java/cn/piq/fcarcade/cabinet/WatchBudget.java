// PIQ-authored code: additional permission in piq-fc-arcade/MD-ARCADE-LINKING-EXCEPTION.txt.
// PIQ-authored code: additional permission in piq-fc-arcade/SNES9X-LINKING-EXCEPTION.txt.
package cn.piq.fcarcade.cabinet;

import java.util.*;

/** Complete-recipient-frame rolling egress budget; ticks are server ticks, not client supplied time. */
public final class WatchBudget {
    public static final int SOURCE_BYTES=2*1024*1024, GLOBAL_BYTES=8*1024*1024;
    private static final class Window {
        final long[] ticks=new long[20];
        final int[] bytes=new int[20],video=new int[20];
        int recipients;
        long refill=-1,credit,lastSent=-1,waiting=-1;
        long controlWait=-1,observerWait=-1,lastControl=-1,lastObserver=-1;
        // A pair of control copies is atomic. Let it accumulate enough credit even
        // when individual observer copies fit earlier, then serve a waiting observer.
        boolean turn(long now,boolean controls){
            if(controls){
                controlWait=now;
                return observerWait<0||now-observerWait>1||lastObserver>=lastControl;
            }
            observerWait=now;
            return controlWait<0||now-controlWait>1||lastControl>lastObserver;
        }
        long used(long now,int[] amounts){
            long total=0;
            for(int i=0;i<20;i++)if(now>=ticks[i]&&now-ticks[i]<20)total+=amounts[i];
            return total;
        }
        // Allow one extra 50 ms PCM block for jitter. Pace video within the remaining
        // bytes; unused credit can accumulate for large frames but never bypass the cap.
        long videoLimit(int limit){
            int blocks=recipients>4*WatchLedger.MAX_VIEWERS?20:21;
            return Math.max(CabinetRoomMedia.MAX_FRAME+256*CabinetRoomMedia.MAX_CHUNKS,
                    limit-recipients*blocks*(9600+256));
        }
        boolean permitsVideo(long now,int amount,long target){
            long elapsed=refill<0?1:Math.clamp(now-refill,0,20);
            credit=Math.min(20*Math.max(target,amount),credit+elapsed*target);refill=now;
            return used(now,video)+amount<=Math.max(target,amount)&&credit>=20L*amount;
        }
        void add(long now,int amount,boolean picture){
            int slot=(int)(now%20);
            if(ticks[slot]!=now){ticks[slot]=now;bytes[slot]=0;video[slot]=0;}
            bytes[slot]+=amount;
            if(picture){video[slot]+=amount;credit-=20L*amount;lastSent=now;waiting=-1;}
        }
    }
    private final Window global=new Window();
    private final Map<UUID,Window> sources=new HashMap<>();
    /** Only MEDIA viewers and real control recipients count towards the PCM reserve. */
    void audience(UUID source,int recipients){
        if(recipients<0||recipients>WatchLedger.MAX_VIEWERS+2)throw new IllegalArgumentException("media audience");
        var window=sources.get(source);
        if(window==null){
            if(recipients==0||sources.size()>=WatchLedger.MAX_SOURCES)return;
            window=new Window();sources.put(source,window);
        }
        global.recipients+=recipients-window.recipients;window.recipients=recipients;
    }
    public boolean tryReserve(UUID source,long now,int bytes) {
        return tryReserveMedia(source,now,bytes,true);
    }
    boolean tryReserveMedia(UUID source,long now,int bytes,boolean audio) {
        return tryReserveMedia(source,now,bytes,audio,false);
    }
    boolean tryReserveMedia(UUID source,long now,int bytes,boolean audio,boolean controls) {
        Objects.requireNonNull(source);if(now<0||bytes<=0||bytes>SOURCE_BYTES)return false;
        var window=sources.get(source);
        if(window==null){if(sources.size()>=WatchLedger.MAX_SOURCES)return false;window=new Window();sources.put(source,window);}
        if(global.used(now,global.bytes)+bytes>GLOBAL_BYTES||window.used(now,window.bytes)+bytes>SOURCE_BYTES)return false;
        boolean picture=!audio&&window.recipients>0;
        if(picture){
            if(!window.turn(now,controls))return false;
            long pool=global.videoLimit(GLOBAL_BYTES);
            long share=Math.min(window.videoLimit(SOURCE_BYTES),pool*window.recipients/global.recipients);
            if(!window.permitsVideo(now,bytes,share))return false;
            window.waiting=now;
            // If the global rate is the bottleneck, yield to a recently waiting source
            // that has gone longer without a frame. Never hold data or wait on a sender.
            if(global.recipients>4*WatchLedger.MAX_VIEWERS)
                for(var other:sources.values())if(other.recipients>0&&other.waiting>=0&&now-other.waiting<=1
                        &&other.lastSent<window.lastSent)return false;
            if(!global.permitsVideo(now,bytes,pool))return false;
            if(controls){window.controlWait=-1;window.lastControl=now;}
            else{window.observerWait=-1;window.lastObserver=now;}
        }
        global.add(now,bytes,picture);window.add(now,bytes,picture);return true;
    }
    /** Keep the global charge after source removal, preventing restart from refunding real egress. */
    public void remove(UUID source) {
        var old=sources.remove(source);if(old!=null)global.recipients-=old.recipients;
    }
    /** Independent lanes advance by admitted copies, not by incoming packet count.
     * When a batch fits no one, the first unserved recipient stays first in line. */
    static final class Rotation {
        private int video,audio;
        int start(boolean pcm,int size){return (pcm?audio:video)%size;}
        void advance(boolean pcm,int next){if(pcm)audio=next;else video=next;}
    }
}
