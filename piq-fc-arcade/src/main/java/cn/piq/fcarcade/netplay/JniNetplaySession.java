// SPDX-License-Identifier: GPL-3.0-or-later
// PIQ-authored code: additional permission in piq-fc-arcade/SNES9X-LINKING-EXCEPTION.txt.
// PIQ-authored code: additional permission in piq-fc-arcade/MD-ARCADE-LINKING-EXCEPTION.txt.
package cn.piq.fcarcade.netplay;

import cn.piq.retro.libretro.*;
import cn.piq.retro.replay.ReplayGuard;
import cn.piq.retro.netplay.RollbackTimeline;
import cn.piq.retro.netplay.RollbackTimeline.Input;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.locks.LockSupport;
import java.util.function.*;
import static cn.piq.fcarcade.netplay.JniNetplayCodec.*;

/**
 * FC JNI rollback with digital pads or server-authorized Zapper input.
 * Native work, rollback and serialization have one owner.
 * The existing server relay, not a peer field, determines input lanes. No ROMs travel here.
 * New peers replay confirmed history without stopping existing players. A predictive
 * controller owns input only from its first unconfirmed frame, never from the seed.
 */
public final class JniNetplaySession implements AutoCloseable {
    private static final int PREDICTION=12, RETAIN=16;
    private static final long TIMEOUT=TimeUnit.SECONDS.toNanos(30);
    // > 30 s of input at the supported maximum 61 Hz. Keep inputs, not native snapshots.
    private static final int JOIN_HISTORY=2048, JOIN_BATCH=16;
    private final Input[] confirmedInputs=new Input[JOIN_HISTORY];
    private final NetplayProcess.Grant grant;
    private final Callable<byte[]> content;
    private final Consumer<NetplayChunk> sender;
    private final Supplier<LibretroRuntime> factory;
    private final boolean gunMode;
    private final NetplayProfile generic;
    private final Callable<Map<String,byte[]>> auxiliary;
    private final NetplayCabinetInputs cabinet;
    private final int ports;
    private final NetplayGunMailbox gunInputs=new NetplayGunMailbox();
    private final ArrayBlockingQueue<Event> events=new ArrayBlockingQueue<>(512);
    private final ArrayBlockingQueue<NetplayProcess.Frame> pictures=new ArrayBlockingQueue<>(3);
    private final Map<UUID,Peer> peers=new LinkedHashMap<>();
    private final NavigableMap<Long,Integer> futurePads=new TreeMap<>();
    private final NavigableMap<Long,Input> canonicalFuture=new TreeMap<>();
    private final NavigableMap<Long,String> digests=new TreeMap<>();
    private final NavigableMap<Long,String> pendingDigests=new TreeMap<>();
    private final CompletableFuture<Void> terminated=new CompletableFuture<>();
    private final Object intakeLock=new Object();
    private int intakeBytes;
    private volatile boolean started,closing,closed,ready;
    private final long replayEpoch=ReplayGuard.epoch();
    private volatile boolean discardSave;
    private volatile boolean activated;
    private final PadSamples padSamples=new PadSamples();
    private volatile long delivered,replayed,confirmedVisible,rejectedPeers;
    private final NetplayPeerRejections peerRejections=new NetplayPeerRejections();
    private volatile String failure,phase="准备 JNI 联机内容",saveStatus="不保存进度";
    private volatile NetplayProcess.Persistence persistence;
    /** Trusted host adapter for a native-owned NVRAM file, separate from gameplay checkpoints. */
    public interface OperatingFiles {
        LibretroOperatingFile prepare(NetplaySaveState.Identity game)throws Exception;
        void normalClose(boolean normal);
        void abort();
    }
    private OperatingFiles operatingFiles;
    public synchronized void operatingFiles(OperatingFiles value){
        if(started||closed||!grant.host()||generic==null||operatingFiles!=null)throw new IllegalStateException("Bind host operating files before start");
        operatingFiles=Objects.requireNonNull(value);
    }
    private CompletableFuture<byte[]> capture;
    private CompletableFuture<Void> commit=CompletableFuture.completedFuture(null);
    private volatile LibretroRuntime core;
    private RollbackTimeline<LibretroProcess.Output> timeline;
    private NetplaySaveState.Identity identity;
    private long confirmed,lastHostNext,lastTraffic,nextSave,lastSaved=-1;
    private int lastP1,lastP2;
    private Peer joining,pendingController,remote;
    private AssemblyState incomingSeed;
    private long nextPresent;
    private double audioNext,audioSource;
    private float audioPrevious;
    private record Event(NetplayChunk chunk,int port) {}
    private static final class Peer {
        final UUID ticket;final int port;
        long rx,tx,deadline=System.nanoTime()+TIMEOUT,lastPad=-1,lastDigest=-1,lastInput=System.nanoTime();
        boolean hello,active,seedSent;
        long catchUp=-1,firstPad=-1;
        Digest joinProof;
        byte[] seed;
        int seedOffset;
        long seedFrame,sendAt;
        Peer(UUID ticket,int port){this.ticket=ticket;this.port=port;}
    }
    private static final class AssemblyState {
        final Seed offer;final NetplaySaveTransfer.Assembly assembly;
        AssemblyState(Seed offer){this.offer=offer;assembly=new NetplaySaveTransfer.Assembly(offer.bytes());}
    }
    public JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender) {
        this(grant,content,sender,false);
    }
    public JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,boolean gun) {
        this(grant,content,sender,gun,()->new LibretroJniRuntime(profile(gun),NetplayProcess.class));
    }
    /** Trusted test/core adapter injection; never supplied by network metadata. */
    JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,Supplier<LibretroRuntime> factory) {
        this(grant,content,sender,false,factory);
    }
    JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,boolean gun,Supplier<LibretroRuntime> factory) {
        this(grant,content,sender,gun,factory,null,Map::of,null);
    }
    public JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,NetplayProfile profile) {
        this(grant,content,sender,profile,Map::of,null);
    }
    public JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,NetplayProfile profile,
                            Callable<Map<String,byte[]>> auxiliary,NetplayCabinetInputs cabinet) {
        this(grant,content,sender,profile,auxiliary,cabinet,false);
    }
    public JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,NetplayProfile profile,
                            Callable<Map<String,byte[]>> auxiliary,NetplayCabinetInputs cabinet,boolean waitForActivation) {
        this(grant,content,sender,false,()->new LibretroJniRuntime(Objects.requireNonNull(profile.jni()),profile.owner()),profile,auxiliary,cabinet,waitForActivation);
    }
    JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,boolean gun,Supplier<LibretroRuntime> factory,
                     NetplayProfile generic,Callable<Map<String,byte[]>> auxiliary,NetplayCabinetInputs cabinet) {
        this(grant,content,sender,gun,factory,generic,auxiliary,cabinet,false);
    }
    JniNetplaySession(NetplayProcess.Grant grant,Callable<byte[]> content,Consumer<NetplayChunk> sender,boolean gun,Supplier<LibretroRuntime> factory,
                     NetplayProfile generic,Callable<Map<String,byte[]>> auxiliary,NetplayCabinetInputs cabinet,boolean waitForActivation) {
        this.grant=Objects.requireNonNull(grant);this.content=Objects.requireNonNull(content);
        Objects.requireNonNull(sender);
        this.sender=chunk->{if(ReplayGuard.valid(replayEpoch)&&!discardSave)sender.accept(chunk);};this.factory=Objects.requireNonNull(factory);
        this.gunMode=gun;this.generic=generic;
        this.auxiliary=Objects.requireNonNull(auxiliary);this.cabinet=cabinet;
        ports=generic==null?2:generic.ports();activated=!waitForActivation;
        if(generic!=null&&(generic.jni()==null||cabinet==null&&ports!=2)||gun&&cabinet!=null
                ||grant.port()>=ports||gun&&!grant.host()&&grant.player()||waitForActivation&&!grant.host())throw new IllegalArgumentException("JNI input lane/profile is not supported");
    }
    public static LibretroProfile profile() {
        return profile(false);
    }
    public static LibretroProfile profile(boolean gun) {
        var p=cn.piq.fcarcade.core.libretro.GenericLibretroNesCore.profile(gun);
        return new LibretroProfile(p.name(),p.extension(),p.fullPath(),p.devices(),gun,p.options(),
                Map.of("windows-x64",new LibretroProfile.Artifact(
                        "/core/libretro-jni-netplay/windows-x64/mesen_piq_jni_netplay_r2.dll",
                        "591976547fa49a29ad3c20acecd96ef46eed0a7376398295a9468cfaae55c05c")));
    }
    public synchronized void persistence(NetplayProcess.Persistence value) {
        if(started||closed||!grant.host())throw new IllegalStateException("主持启动前绑定保存");
        persistence=Objects.requireNonNull(value);saveStatus="等待 JNI 试验存档";
    }
    private cn.piq.retro.libretro.LibretroContentFiles fileContent;
    public synchronized void fileContent(cn.piq.retro.libretro.LibretroContentFiles files) {
        if(started||closing||closed||fileContent!=null||generic==null||!generic.jni().fullPath())throw new IllegalStateException("Verified file preparation state");
        java.util.Objects.requireNonNull(files);
        if(!generic.contentName().equals(files.mainName())||files.main().size()<16||files.main().size()>generic.maxRomBytes()
                ||files.files().entrySet().stream().anyMatch(e->!NetplayProfile.safeName(e.getKey())||!e.getKey().equals(files.mainName())&&e.getValue().size()>16*1024*1024))throw new IllegalArgumentException("Verified file profile/budget mismatch");
        fileContent=files;
    }
    public synchronized void start() {
        if(!ReplayGuard.valid(replayEpoch)){closeWithoutSave();return;}
        if(started||closed)return;started=true;
        var thread=new Thread(this::run,"PIQ-FC-JNI-Netplay-owner");thread.setDaemon(true);thread.start();
    }
    /** Preserve short taps between frame samples. Never replay stale edges after a stall,
     * or queue pre-join input while a controller is still restoring the host's history. */
    static final class PadSamples {
        private final ArrayDeque<Integer> edges=new ArrayDeque<>(4);
        private int held;
        private long lastSample;
        private boolean sampling;
        synchronized void offer(int mask,long now){
            if(held==mask)return;
            held=mask;
            if(sampling&&now-lastSample<=200_000_000L){
                if(edges.size()>=4)edges.clear();
                edges.addLast(mask);
            }
        }
        synchronized void clear(){edges.clear();held=0;sampling=false;}
        synchronized int sample(long now){
            if(!sampling||now-lastSample>200_000_000L)edges.clear();
            sampling=true;lastSample=now;
            return edges.isEmpty()?held:edges.removeFirst();
        }
    }
    public void input(int value){
        if(activated&&!gunMode&&cabinet==null&&!closing&&!closed&&grant.port()>=0)
            padSamples.offer(value&65535,System.nanoTime());
    }
    /** Called only by the existing authenticated server-input route, never by peer rollback packets. */
    public void authoritativeGun(long revision,long sequence,int buttons,int aim) {
        if(activated&&gunMode&&grant.host()&&!closing&&!closed)gunInputs.offer(revision,sequence,buttons,aim,System.nanoTime());
    }
    public boolean ready(){return ready&&!closing&&!closed;}
    public boolean active(){return activated&&!closing&&!closed;}
    public synchronized void activate(){
        if(!grant.host()||!ready())throw new IllegalStateException("JNI 主持尚未准备就绪");
        activated=true;phase=runningLabel();
    }
    public String error(){var c=core;String nativeError=c==null?"":c.diagnosticError();return failure!=null?failure:nativeError.isBlank()?null:nativeError;}
    public String status(){return error()!=null?"JNI Netplay 停止："+error():closed?"已结束":phase;}
    public long framesReceived(){return delivered;}
    public long replayedFrames(){return replayed;}
    public NetplayProcess.Frame poll(){return pictures.poll();}
    public String saveStatus(){return saveStatus;}
    public boolean canSave(){return grant.host()&&active()&&ready()&&persistence!=null&&persistence.enabled();}
    public CompletableFuture<Void> terminated(){return terminated;}
    /** No core invocation; includes a reserved, loading or still-closing native owner. */
    public boolean nativeSlotHeld(){var value=core;return value instanceof LibretroJniRuntime runtime&&runtime.nativeSlotHeld();}
    public String diagnostic(){return status()+"\nJNI 试验；确认帧："+confirmedVisible+"；呈现帧："+delivered+"；重演帧："+replayed+"；拒绝异常连接："+rejectedPeers+"\n"+peerRejections.snapshot().text()+"\n存档："+saveStatus;}
    private void rejected(int port,NetplayPeerRejections.Code code){
        rejectedPeers++;
        var evidence=peerRejections.record(code,port,confirmed,timeline==null?-1:timeline.next());
        if(NetplayPeerRejections.shouldLog(evidence.count()))System.getLogger("PIQ-Netplay-Rejection").log(System.Logger.Level.WARNING,evidence.text());
    }
    public synchronized CompletableFuture<byte[]> checkpoint() {
        if(!ReplayGuard.valid(replayEpoch)||discardSave)return CompletableFuture.failedFuture(new IllegalStateException("Replay retired this runtime"));
        if(!grant.host()||!active()||!ready())return CompletableFuture.failedFuture(new IllegalStateException("JNI 主持未就绪或尚未激活"));
        if(capture==null||capture.isDone())capture=new CompletableFuture<byte[]>().orTimeout(15,TimeUnit.SECONDS);
        return capture;
    }
    public synchronized CompletableFuture<Void> saveNow() {
        if(!ReplayGuard.valid(replayEpoch)||discardSave)return CompletableFuture.failedFuture(new IllegalStateException("Replay retired this runtime"));
        if(persistence==null)return CompletableFuture.failedFuture(new IllegalStateException("本局未启用保存"));
        if(!commit.isDone())return commit;
        saveStatus="正在保存 JNI 试验进度…";
        commit=checkpoint().thenCompose(bytes->ReplayGuard.valid(replayEpoch)&&!discardSave?persistence.save(bytes):CompletableFuture.failedFuture(new IllegalStateException("Replay retired this save")));
        commit.whenComplete((unused,error)->saveStatus=error==null?"JNI 试验进度已保存到服务器":"保存未确认，保留最近确认版本");
        return commit;
    }
    /** Network thread does bounded copying/enqueue only; no native work or server-side authority expansion. */
    public void receive(NetplayChunk chunk,int authorizedPort) {
        if(!ReplayGuard.valid(replayEpoch))return;
        if(closed||closing||chunk.session()!=grant.session()||authorizedPort< -1||authorizedPort>=ports)return;
        if(!grant.host()&&!chunk.ticket().equals(grant.ticket()))return;
        synchronized(intakeLock) {
            if(chunk.byteLength()>2*1024*1024-intakeBytes||!events.offer(new Event(chunk,authorizedPort))) {
                failure="JNI Netplay 接收队列超限，已停止";closing=true;return;
            }
            intakeBytes+=chunk.byteLength();
        }
    }
    @Override public synchronized void close() {
        if(!ReplayGuard.valid(replayEpoch))discardSave=true;
        if(closing||closed)return;
        closing=true;padSamples.clear();gunInputs.close();
        if(!started){
            if(cabinet!=null)cabinet.close();
            try{if(persistence!=null)persistence.abort();if(operatingFiles!=null)operatingFiles.abort();terminated.complete(null);}
            catch(RuntimeException|LinkageError error){failure="JNI 存档准备撤销未确认";terminated.completeExceptionally(error);}
            finally{closed=true;}
        }
    }
    /** Does not take a final checkpoint; native release remains on the owner thread. */
    public synchronized void closeWithoutSave(){discardSave=true;close();}
    private void run() {
        try {
            if(!ReplayGuard.valid(replayEpoch)){discardSave=true;return;}
            byte[] rom=fileContent==null?content.call():null;
            if(fileContent==null&&(rom==null||rom.length<16||rom.length>(generic==null?NetplayProfile.fc():generic).maxRomBytes()))throw new IOException("ROM 大小异常");
            var extras=new TreeMap<String,byte[]>();var hashes=new TreeMap<String,String>();
            var supplied=fileContent==null?Objects.requireNonNull(auxiliary.call()):Map.<String,byte[]>of();
            if(supplied.size()>4||generic==null&&!supplied.isEmpty()||generic!=null&&!generic.jni().fullPath()&&!supplied.isEmpty())throw new IOException("此核心不支持该辅助文件清单");
            long total=rom==null?0:rom.length;var names=new HashSet<String>();
            for(var e:supplied.entrySet()) {
                if(!NetplayProfile.safeName(e.getKey())||e.getKey().equalsIgnoreCase(generic.contentName())
                        ||!names.add(e.getKey().toLowerCase(Locale.ROOT))||e.getValue()==null||e.getValue().length<1||e.getValue().length>16*1024*1024)throw new IOException("辅助文件边界异常");
                byte[] bytes=e.getValue().clone();total+=bytes.length;if(total>128L*1024*1024)throw new IOException("内容清单超过上限");
                extras.put(e.getKey(),bytes);hashes.put(e.getKey(),NetplaySaveState.hash(bytes));
            }
            if(fileContent!=null)hashes.putAll(fileContent.auxiliaryHashes());
            String romHash=fileContent==null?NetplaySaveState.hash(rom):fileContent.main().sha256();
            identity=generic==null?FcNetplaySaves.jniIdentity(gunMode,romHash):NetplaySaveState.identity(generic,romHash,hashes);
            byte[] saved=null;
            if(fileContent==null&&persistence!=null){saved=persistence.load(identity);if(saved!=null)NetplaySaveState.decode(saved,identity);if(!persistence.enabled())persistence=null;}
            if(closing||!ReplayGuard.valid(replayEpoch)){discardSave=true;return;}
            phase="正在加载本机核心："+runningLabel();
            core=factory.get();LibretroProcess.Info info;
            if(operatingFiles!=null){
                if(!(core instanceof LibretroJniRuntime runtime))throw new IOException("Operating files require JNI owner runtime");
                runtime.operatingFile(operatingFiles.prepare(identity));
            }
            if(!ReplayGuard.valid(replayEpoch)){discardSave=true;return;}
            if(fileContent!=null)info=core.loadFiles(fileContent,()->{if(closing)throw new IOException("JNI content preparation cancelled");});
            else if(generic!=null&&generic.jni().fullPath()){extras.put(generic.contentName(),rom);info=core.loadBundle(generic.contentName(),extras);}
            else info=core.load(rom);
            if(!ReplayGuard.valid(replayEpoch)){discardSave=true;return;}
            if(closing)return;
            phase="正在校验本机状态恢复："+runningLabel();
            // File selection and owner-thread staging may be separated in time. No save lease
            // is opened until the staged bytes have passed the captured SHA-256 checks.
            if(fileContent!=null&&persistence!=null){saved=persistence.load(identity);if(saved!=null)NetplaySaveState.decode(saved,identity);if(!persistence.enabled())persistence=null;}
            if((generic==null&&(info.width()!=256||info.height()!=240||core.rotation()!=0))||info.fps()<(generic==null?59:49)||info.fps()>61
                    ||!core.capabilities().contains(LibretroRuntime.Capability.STATE)
                    ||gunMode&&!core.capabilities().contains(LibretroRuntime.Capability.LIGHT_GUN))throw new IOException("需要可回滚核心与匹配输入设备/时序");
            // Probe before networking. Restoring a snapshot must round-trip with no side effects.
            core.run(List.of(neutral()),0);core.reset();
            // Mesen queues reset until retro_run. Drain it before restoring a room seed;
            // serializing immediately after reset can round-trip yet reset on the next frame.
            core.run(List.of(neutral()),0);
            byte[] probe=core.serialize();core.restore(probe);
            if(probe.length>RollbackTimeline.MAX_STATE||!Arrays.equals(probe,core.serialize()))throw new IOException("核心不能精确恢复，未开始 JNI Netplay");
            long frame=0;
            if(saved!=null){var parts=NetplaySaveState.decode(saved,identity);restore(parts);frame=parts.frame();}
            if(closing||!ReplayGuard.valid(replayEpoch)){discardSave=true;return;}
            timeline=newTimeline(frame);confirmed=lastHostNext=frame;
            nextSave=System.nanoTime()+TimeUnit.SECONDS.toNanos(30);
            nextPresent=System.nanoTime();
            if(grant.host()){ready=true;phase=activated?runningLabel():"JNI 已准备就绪，等待开局授权";}
            else{
                // Native loading and rollback probing precede the network handshake.
                // They must not spend the host's response timeout.
                remote=new Peer(grant.ticket(),grant.port());peers.put(remote.ticket,remote);
                if(closing)return;
                lastTraffic=System.nanoTime();
                control(remote,NetplayChunk.OPEN);phase="等待 JNI 主持与种子状态";
            }
            while(!closing) {
                if(!ReplayGuard.valid(replayEpoch)){discardSave=true;break;}
                if(!activated){LockSupport.parkNanos(500_000L);continue;}
                drain();expire();
                if(error()!=null)throw new IOException(error());
                long now=System.nanoTime();
                if(grant.host()) {
                    confirm();prepareJoin();sendSeed();catchUpReplicas(now);
                    if(timeline.next()-confirmed<PREDICTION&&now>=nextPresent)hostFrame();
                    handleCapture();
                    if(persistence!=null&&now>=nextSave){nextSave=now+TimeUnit.SECONDS.toNanos(30);saveNow();}
                } else if(ready){
                    // Consume a bounded catch-up batch after a delayed ordered delivery.
                    // Do not skip emulated frames or expand the authority window.
                    for(int n=0;n<4;n++) {
                        long before=timeline.next();
                        boolean joiningPad=predictive(remote)&&remote.firstPad<0;
                        long backlog=lastHostNext-before;
                        if(!joiningPad&&System.nanoTime()<nextPresent&&(backlog<=4||smoothReplica(backlog)))break;
                        peerFrame();checkDigests();
                        if(timeline.next()==before)break;
                    }
                    checkDigests();
                }
                if(grant.host()||ready)trim();
                confirmedVisible=confirmed;replayed=timeline.replayedFrames();
                LockSupport.parkNanos(500_000L);
            }
            if(!discardSave&&ReplayGuard.valid(replayEpoch)&&grant.host()&&activated&&failure==null&&ready&&persistence!=null)finishSave();
        } catch(Exception|LinkageError error) {
            if(failure==null)failure=error.getMessage()==null?error.getClass().getSimpleName():error.getMessage();
        } finally {
            ready=false;closing=true;gunInputs.close();if(cabinet!=null)cabinet.close();
            try{sender.accept(new NetplayChunk(grant.session(),grant.ticket(),NetplayChunk.CLOSE,0,new byte[0]));}catch(RuntimeException ignored){}
            synchronized(this){if(capture!=null&&!capture.isDone())capture.completeExceptionally(new IOException("JNI 运行已结束，未取得新快照"));}
            // A faulty persistence adapter must never strand the native owner/slot.
            Throwable cleanupFailure=null;
            try{if(persistence!=null)persistence.abort();}
            catch(RuntimeException|LinkageError error){cleanupFailure=error;failure="JNI 存档通道撤销未确认；原进度保留";}
            try{if(operatingFiles!=null)operatingFiles.normalClose(!discardSave&&ReplayGuard.valid(replayEpoch)&&grant.host()&&activated&&failure==null&&timeline!=null);if(core!=null)core.close();}
            catch(RuntimeException|LinkageError error){if(cleanupFailure!=null)error.addSuppressed(cleanupFailure);cleanupFailure=error;
                failure=error instanceof cn.piq.retro.libretro.LibretroJniRuntime.PostCloseException?error.getMessage():"JNI 核心关闭未确认；须正常重启客户端";
                if(operatingFiles!=null)operatingFiles.normalClose(false);}
            finally{if(operatingFiles!=null)try{operatingFiles.abort();}catch(RuntimeException error){if(cleanupFailure==null)cleanupFailure=error;else cleanupFailure.addSuppressed(error);}}
            closed=true;
            if(cleanupFailure==null)terminated.complete(null);else terminated.completeExceptionally(cleanupFailure);
            pictures.clear();events.clear();
        }
    }
    private RollbackTimeline<LibretroProcess.Output> newTimeline(long frame) {
        return new RollbackTimeline<>(new RollbackTimeline.Core<>() {
            public byte[] save(){return core.serialize();}
            public void restore(byte[] state){core.restore(state);audioSource=audioNext=0;audioPrevious=0;stereoSource=stereoNext=0;previousLeft=previousRight=0;}
            public LibretroProcess.Output step(int a,int b,boolean present){return core.run(List.of(new LibretroProcess.Controls(new int[]{a,b},0)),present?3:0);}
            public LibretroProcess.Output step(Input frame,boolean present) {
                validateInput(frame);
                int[] pads=Arrays.copyOf(new int[]{frame.p1(),frame.p2(),frame.p3(),frame.p4()},ports);
                return core.run(List.of(new LibretroProcess.Controls(pads,frame.gun())),present?3:0);
            }
        },frame);
    }
    private LibretroProcess.Controls neutral(){return new LibretroProcess.Controls(new int[ports],gunMode?65536:0);}
    private void drain() {
        for(int n=0;n<128;n++) {
            // Backpressure on decoded Commands, not permission to accept arbitrary
            // future frames. Let emulation consume this ordered prefix before
            // draining the next burst from the already bounded ingress queue.
            if(!grant.host()&&ready&&lastHostNext-timeline.next()>=8)return;
            Event event=events.poll();if(event==null)return;
            synchronized(intakeLock){intakeBytes-=event.chunk().byteLength();}
            var chunk=event.chunk();var peer=peers.get(chunk.ticket());
            if(chunk.kind()==NetplayChunk.CLOSE){if(peer!=null)drop(peer,false);continue;}
            if(grant.host()&&chunk.kind()==NetplayChunk.OPEN) {
                if(gunMode&&event.port()!=-1){rejected(event.port(),NetplayPeerRejections.Code.INPUT_DEVICE);continue;}
                if(peer==null&&peers.size()<8&&event.port()!=0){peer=new Peer(chunk.ticket(),event.port());peers.put(peer.ticket,peer);control(peer,NetplayChunk.ACK);}continue;
            }
            if(peer==null)continue;
            if(!grant.host()&&chunk.kind()==NetplayChunk.ACK&&!peer.hello){peer.hello=true;send(peer,new Hello(identity));continue;}
            try {
                if(event.port()!=peer.port||chunk.kind()!=NetplayChunk.DATA||chunk.sequence()!=peer.rx++)throw new IllegalArgumentException("JNI Netplay 包序列或授权席位异常");
                var message=decode(chunk.bytes());
                if(grant.host())hostMessage(peer,message);else peerMessage(peer,message);
                lastTraffic=System.nanoTime();
            } catch(IllegalArgumentException invalidPeer) {
                // A bad spectator/controller must not terminate the host or overwrite its good save.
                // A client cannot continue without a valid authority, so its host failure still stops it.
                if(!grant.host())throw invalidPeer;
                rejected(peer.port,NetplayPeerRejections.classify(invalidPeer));drop(peer,true);
            }
        }
    }
    private void hostMessage(Peer peer,Message message) {
        if(message instanceof Hello hello&&!peer.hello) {
            if(!identity.equals(hello.identity())){rejected(peer.port,NetplayPeerRejections.Code.IDENTITY);drop(peer,true);return;}
            peer.hello=true;return;
        }
        if(message instanceof Ready value&&peer.seedSent&&!peer.active&&value.frame()==peer.seedFrame) {
            if(predictive(peer)&&(remote!=null||pendingController!=peer))throw new IllegalArgumentException("重复 2P 授权");
            peer.active=true;peer.catchUp=peer.seedFrame;peer.sendAt=0;
            // A slow core can take longer than the prediction window to replay a large
            // seed backlog. Verify its progress via the normal ordered digest round trip
            // before requesting live input. Only this peer waits, with a bounded deadline.
            if(predictive(peer)&&confirmed-peer.seedFrame>PREDICTION/2){
                peer.joinProof=new Digest(confirmed,NetplaySaveState.hash(timeline.stateBefore(confirmed)));
                peer.deadline=System.nanoTime()+TIMEOUT;
            }else peer.deadline=Long.MAX_VALUE;
            return;
        }
        if(message instanceof Pad value&&peer.active&&peer==remote&&peer.port==1) {
            long frame=value.frame();if(frame!=(peer.lastPad>=0?peer.lastPad+1:peer.firstPad)||frame>timeline.next()+PREDICTION)throw new IllegalArgumentException("2P 输入帧越界或重放");
            peer.lastPad=frame;peer.lastInput=System.nanoTime();
            if(frame<timeline.next()) {timeline.supply(frame,1,value.mask());lastP2=timeline.input(timeline.next()-1).p2();confirm();broadcastCommands();}
            else {if(futurePads.size()>=PREDICTION+1||futurePads.putIfAbsent(frame,value.mask())!=null)throw new IllegalArgumentException("2P 预输入超限");}
            return;
        }
        if(message instanceof Digest value&&peer.active) {
            if(peer.joinProof!=null&&value.frame()==peer.joinProof.frame()){
                if(peer.catchUp<value.frame()||value.frame()<=peer.lastDigest||!peer.joinProof.equals(value))
                    throw new IllegalArgumentException("JNI Netplay 确认状态 CRC 不一致（追帧）");
                peer.joinProof=null;peer.lastDigest=value.frame();peer.deadline=Long.MAX_VALUE;return;
            }
            String expected=digests.get(value.frame());
            if(value.frame()<=peer.lastDigest||expected==null||!expected.equals(value.sha()))throw new IllegalArgumentException("JNI Netplay 确认状态 CRC 不一致，未继续覆盖存档");
            peer.lastDigest=value.frame();return;
        }
        throw new IllegalArgumentException("JNI Netplay 当前阶段不接受此消息");
    }
    private void peerMessage(Peer peer,Message message) {
        if(message instanceof Seed seed&&!ready&&incomingSeed==null&&seed.port()==grant.port()) {
            incomingSeed=new AssemblyState(seed);return;
        }
        if(message instanceof Part part&&!ready&&incomingSeed!=null){incomingSeed.assembly.append(part.offset(),part.data());return;}
        if(message instanceof End&&!ready&&incomingSeed!=null) {
            var parts=NetplaySaveState.decode(unpack(incomingSeed.assembly.finish()),identity);
            if(parts.frame()!=incomingSeed.offer.frame())throw new IllegalArgumentException("种子帧号不一致");
            restore(parts);timeline=newTimeline(parts.frame());confirmed=lastHostNext=parts.frame();
            incomingSeed=null;ready=true;peer.active=true;peer.deadline=Long.MAX_VALUE;
            phase=runningLabel();send(peer,new Ready(parts.frame()));nextPresent=System.nanoTime();return;
        }
        if(message instanceof Commands commands&&ready) {
            if(commands.confirmed()<confirmed||commands.next()<lastHostNext||commands.next()>timeline.next()+32)
                throw new IllegalArgumentException("主持时间线倒退或超限：confirmed="+commands.confirmed()+"/"+confirmed
                        +" next="+commands.next()+" previous="+lastHostNext+" local="+timeline.next());
            // The ordered stream contains a fully confirmed prefix. Its first prediction
            // is unambiguous: no Pad is accepted before this controller owns the lane.
            if(predictive(peer)&&peer.firstPad<0&&commands.confirmed()<commands.next()){
                if(commands.confirmed()!=lastHostNext||commands.next()!=lastHostNext+1||commands.inputs().getLast().known()!=1)
                    throw new IllegalArgumentException("2P 首帧授权异常");
                peer.firstPad=commands.confirmed();
            }
            var corrections=new ArrayList<Input>();
            for(var command:commands.inputs()) {
                validateInput(command);
                if(command.frame()<timeline.oldest())continue;
                if(command.frame()<timeline.next()) {
                    var local=timeline.input(command.frame());
                    if(peer.firstPad>=0&&command.frame()>=peer.firstPad) {
                        if((command.known()&2)!=0&&local.p2()!=command.p2())throw new IllegalArgumentException("主持更改已提交的 2P 输入");
                        if((command.known()&2)==0)command=new Input(command.frame(),command.p1(),local.p2(),command.p3(),command.p4(),command.gun(),command.known()|2);
                    }
                    corrections.add(command);
                } else canonicalFuture.put(command.frame(),command);
            }
            if(canonicalFuture.size()>32)throw new IllegalArgumentException("主持预输入超限");
            if(!corrections.isEmpty())timeline.canonical(corrections);
            confirmed=commands.confirmed();lastHostNext=commands.next();
            if(timeline.next()>timeline.oldest()){var latest=timeline.input(timeline.next()-1);lastP1=latest.p1();lastP2=latest.p2();}
            return;
        }
        if(message instanceof Digest digest&&ready) {
            if(digest.frame()>confirmed||digest.frame()<timeline.oldest()||pendingDigests.size()>=8
                    ||pendingDigests.putIfAbsent(digest.frame(),digest.sha())!=null)throw new IllegalArgumentException("CRC 不在确认窗口或重复");
            checkDigests();return;
        }
        throw new IllegalArgumentException("JNI Netplay 接收阶段异常");
    }
    private void hostFrame() {
        if(!reserveFrame())return;
        if(cabinet!=null) {
            int[] pads=cabinet.next(System.nanoTime());
            Arrays.fill(pads,ports,pads.length,0);
            publish(timeline.advance(new Input(timeline.next(),pads[0],pads[1],pads[2],pads[3],0,3)));
            confirm();broadcastCommands();pace();return;
        }
        if(gunMode) {
            var sample=gunInputs.next(System.nanoTime());
            var frame=new Input(timeline.next(),NetplayProcess.retroPad(sample.buttons()),0,0,0,sample.aim(),3);
            publish(timeline.advance(frame));confirm();broadcastCommands();pace();return;
        }
        Integer received=futurePads.remove(timeline.next());int known=1;
        if(remote==null){lastP2=0;known=3;}else if(received!=null){lastP2=received;known=3;}
        lastP1=padSamples.sample(System.nanoTime());
        publish(timeline.advance(lastP1,lastP2,known));confirm();broadcastCommands();pace();
    }
    private void peerFrame() {
        if(!reserveFrame())return;
        long frame=timeline.next();Input canonical=canonicalFuture.get(frame);
        boolean remotePad=remote.firstPad>=0&&frame>=remote.firstPad;
        if(!remotePad&&canonical==null||remotePad&&frame>=lastHostNext+2)return;
        canonicalFuture.remove(frame);
        int a=canonical==null?lastP1:canonical.p1(),b=remotePad?padSamples.sample(System.nanoTime()):canonical.p2();
        int known=canonical==null?0:canonical.known();
        if(remotePad){if(canonical!=null&&(known&2)!=0&&canonical.p2()!=b)throw new IllegalArgumentException("2P 提交前帧已被确认");known|=2;send(remote,new Pad(frame,b));}
        lastP1=a;lastP2=b;
        publish(timeline.advance(new Input(frame,a,b,canonical==null?0:canonical.p3(),canonical==null?0:canonical.p4(),canonical==null?0:canonical.gun(),known)));pace();
    }
    private void validateInput(Input frame) {
        if(cabinet!=null){
            int[] pads={frame.p1(),frame.p2(),frame.p3(),frame.p4()};
            if(frame.gun()!=0||frame.known()!=3||((frame.p1()|frame.p2()|frame.p3()|frame.p4())&~4095)!=0)throw new IllegalArgumentException("需要服务器已授权的端口帧");
            for(int p=ports;p<pads.length;p++)if(pads[p]!=0)throw new IllegalArgumentException("输入超过核心真实端口数");
            return;
        }
        if(frame.p3()!=0||frame.p4()!=0||(!gunMode&&frame.gun()!=0)
                ||gunMode&&(frame.p2()!=0||frame.known()!=3))throw new IllegalArgumentException("输入与房间设备不匹配");
    }
    private void checkDigests() {
        while(!pendingDigests.isEmpty()&&pendingDigests.firstKey()<=timeline.next()) {
            var digest=pendingDigests.pollFirstEntry();
            String actual=NetplaySaveState.hash(timeline.stateBefore(digest.getKey()));
            if(!actual.equals(digest.getValue()))throw new IllegalArgumentException("JNI Netplay 确认状态 CRC 不一致");
            send(remote,new Digest(digest.getKey(),actual));
        }
    }
    private void confirm() {
        while(confirmed<timeline.next()){
            Input frame=timeline.input(confirmed);
            if(frame.known()!=3)break;
            confirmedInputs[(int)(confirmed%JOIN_HISTORY)]=frame;
            confirmed++;
        }
    }
    private void broadcastCommands() {
        if(timeline.next()==timeline.oldest())return;
        var commands=new Commands(confirmed,timeline.next(),timeline.inputs(timeline.oldest(),timeline.next()));
        for(var p:peers.values())if(p.active&&p.catchUp<0)send(p,commands);
        // Confirmed state hashes are independent of video/audio. Retain bounded history for ACKs.
        long frame=confirmed-confirmed%60;
        if(frame>=timeline.oldest()&&frame>0&&!digests.containsKey(frame)) {
            String hash=NetplaySaveState.hash(timeline.stateBefore(frame));digests.put(frame,hash);
            while(digests.size()>64)digests.pollFirstEntry();
            for(var p:peers.values())if(p.active&&p.catchUp<0&&p.seedFrame<frame)send(p,new Digest(frame,hash));
        }
    }
    private boolean predictive(Peer p){return cabinet==null&&p.port==1;}
    private void prepareJoin() {
        if(joining!=null)return;
        for(var p:peers.values())if(p.hello&&!p.active&&!p.seedSent) {
            if(predictive(p)){
                if(remote!=null||pendingController!=null){drop(p,true);return;}
                if(confirmed!=timeline.next())continue;
            }
            byte[] seed;
            try{seed=NetplaySaveTransfer.pack(checkpointAt(confirmed));}
            catch(IOException tooLarge){drop(p,true);return;}
            if(seed.length>SEED_LIMIT){drop(p,true);return;}
            if(predictive(p))pendingController=p;
            joining=p;p.seed=seed;p.seedFrame=confirmed;p.deadline=System.nanoTime()+TIMEOUT;
            send(p,new Seed(seed.length,confirmed,p.port));return;
        }
    }
    private void sendSeed() {
        var p=joining;if(p==null||p.seedSent||System.nanoTime()<p.sendAt)return;
        int end=Math.min(p.seed.length,p.seedOffset+PART);
        send(p,new Part(p.seedOffset,Arrays.copyOfRange(p.seed,p.seedOffset,end)));
        p.seedOffset=end;p.sendAt=System.nanoTime()+25_000_000L; // <=640 kB/s, shares existing relay budget.
        if(end==p.seed.length){
            send(p,new End());p.seedSent=true;p.seed=null;
            joining=null; // A slow Ready must not block another seed transfer.
        }
    }
    /** One bounded ordered prefix per ready replica. Digest boundaries are replayed after
     * their inputs, before joining the live broadcast. The receiver drains at < 8 frames
     * of lookahead, so 16 more fit inside the unchanged 32-frame authority window. */
    private void catchUpReplicas(long now) {
        for(var p:peers.values()){
            if(p.catchUp<0||now<p.sendAt)continue;
            long from=p.catchUp;
            if(confirmed-from>JOIN_HISTORY){
                rejected(p.port,NetplayPeerRejections.Code.PREPARATION_TIMEOUT);drop(p,true);return;
            }
            if(from<confirmed){
                long until=confirmed;
                if(p.joinProof!=null&&from<p.joinProof.frame())until=p.joinProof.frame();
                int count=(int)Math.min(until-from,JOIN_BATCH);
                var batch=new ArrayList<Input>(count);
                for(int i=0;i<count;i++)batch.add(confirmedInputs[(int)((from+i)%JOIN_HISTORY)]);
                long end=from+count;
                send(p,new Commands(end,end,batch));
                digests.subMap(from,false,end,true).forEach((f,hash)->send(p,new Digest(f,hash)));
                if(p.joinProof!=null&&end==p.joinProof.frame()&&!digests.containsKey(end))send(p,p.joinProof);
                p.catchUp=end;p.sendAt=now+8_000_000L;
                if(end<confirmed)continue;
            }
            if(p.joinProof!=null)continue;
            // In a predictive room the unconfirmed suffix can change. Send only its latest
            // version and continue using the ordinary canonical correction path from here.
            if(confirmed<timeline.next())
                send(p,new Commands(confirmed,timeline.next(),timeline.inputs(confirmed,timeline.next())));
            p.catchUp=-1;
            if(predictive(p)){
                // A single owner changes lanes between frames. The next hostFrame broadcasts
                // this first unconfirmed frame; prior commands are immutable history.
                p.firstPad=confirmed;p.lastInput=System.nanoTime();
                pendingController=null;remote=p;futurePads.clear();lastP2=0;
            }
        }
    }
    private void expire() {
        long now=System.nanoTime();
        for(var p:List.copyOf(peers.values()))if(now>p.deadline){if(grant.host())rejected(p.port,NetplayPeerRejections.Code.PREPARATION_TIMEOUT);drop(p,true);}
        if(!grant.host()&&now-lastTraffic>TIMEOUT)throw new IllegalStateException("JNI 主持超时，请重新加入");
        if(grant.host()&&remote!=null&&now-remote.lastInput>TIMEOUT){rejected(remote.port,NetplayPeerRejections.Code.INPUT_TIMEOUT);drop(remote,true);}
    }
    private void drop(Peer peer,boolean notify) {
        peers.remove(peer.ticket);if(joining==peer)joining=null;
        if(pendingController==peer)pendingController=null;
        if(grant.host()&&remote==peer) {
            // Disconnection finalizes only already simulated predictions; future input is neutral.
            for(long f=confirmed;f<timeline.next();f++)if((timeline.input(f).known()&2)==0)timeline.supply(f,1,timeline.input(f).p2());
            remote=null;futurePads.clear();lastP2=0;confirm();broadcastCommands();
        }
        if(notify)control(peer,NetplayChunk.CLOSE);
        if(!grant.host()){failure="JNI Netplay 连接已结束，请重新加入";closing=true;}
    }
    private void trim() {long before=Math.max(timeline.oldest(),Math.min(confirmed,timeline.next())-RETAIN);timeline.discardBefore(before);}
    /** Reserve history before consuming an input edge or sending its Pad. A catch-up
     * batch may fill the window before the loop's usual trim; only confirmed history
     * can make room. Check due CRCs before discarding their snapshots. */
    private boolean reserveFrame() {
        if(timeline.canAdvance())return true;
        if(!grant.host())checkDigests();
        trim();
        return timeline.canAdvance();
    }
    // Smooth short delivery bursts for cabinet replicas (including MD). Never delay a
    // first frame just to build up a buffer. For long gaps use the original bounded fast path
    // until the ordered queue is small again; never synthesize an input or a picture.
    private boolean smoothReplica(long backlog){
        return cabinet!=null&&!grant.host()&&backlog<=10&&events.size()<=5;
    }
    static long replicaDue(long now,long previous,long interval,long remaining){
        long step=remaining>=5?interval*3/4:interval;
        return Math.clamp(previous+step,now,now+step);
    }
    private void pace(){
        long now=System.nanoTime();long interval=(long)(1_000_000_000d/core.info().fps());
        if(smoothReplica(lastHostNext-timeline.next()+1)){
            nextPresent=replicaDue(now,nextPresent,interval,lastHostNext-timeline.next());return;
        }
        // A burst of early catch-up frames must not buy a matching pause in the future.
        nextPresent=Math.clamp(nextPresent+interval,now-interval,now+interval);
    }
    private void publish(LibretroProcess.Output output) {
        int width=output.info().width(),height=output.info().height();
        if(output.rgba().length!=width*height*4||generic==null&&(width!=256||height!=240))throw new IllegalStateException("JNI 画面大小异常");
        if(generic!=null) {
            short[] pcm=stereoResample(output.stereo(),output.info().sampleRate(),generic.sampleRate());
            int clockwiseRotation=core.rotation(); // JNI has already converted libretro CCW to the public CW convention.
            var picture=new NetplayProcess.Frame(timeline.next(),output.rgba(),new float[0],width,height,
                    generic.rawJniAspect(output.info().aspect(),clockwiseRotation),pcm,generic.sampleRate(),clockwiseRotation);
            while(!pictures.offer(picture))pictures.poll();delivered++;return;
        }
        float[] mono=mono44100(output.stereo(),output.info().sampleRate());
        var picture=new NetplayProcess.Frame(timeline.next(),output.rgba(),mono,256,240,output.info().aspect(),new short[0],44100,0);
        while(!pictures.offer(picture))pictures.poll();delivered++;
    }
    private double stereoSource,stereoNext;
    private short previousLeft,previousRight;
    private short[] stereoResample(short[] samples,double inputRate,int outputRate) {
        if(samples.length>32768||(samples.length&1)!=0)throw new IllegalArgumentException("音频上限");
        short[] out=new short[65536];int size=0;double ratio=inputRate/outputRate;
        for(int i=0;i<samples.length;i+=2) {
            while(stereoNext<=stereoSource) {
                if(size>=out.length)throw new IllegalArgumentException("重采样音频上限");
                double f=stereoSource==0?1:Math.clamp(stereoNext-(stereoSource-1),0,1);
                out[size++]=(short)Math.round(previousLeft+(samples[i]-previousLeft)*f);
                out[size++]=(short)Math.round(previousRight+(samples[i+1]-previousRight)*f);stereoNext+=ratio;
            }
            previousLeft=samples[i];previousRight=samples[i+1];stereoSource++;
        }
        return Arrays.copyOf(out,size);
    }
    private String runningLabel(){return (generic==null?"FC":generic.jni().name())+" JNI Netplay";}
    private float[] mono44100(short[] samples,double rate) {
        if(samples.length>32768||(samples.length&1)!=0)throw new IllegalArgumentException("音频上限");
        var buffer=new float[16384];int count=0;double step=rate/44100d;
        for(int i=0;i<samples.length;i+=2) {
            float current=(samples[i]+samples[i+1])/65536f;
            while(audioNext<=audioSource) {
                if(count==buffer.length)throw new IllegalArgumentException("音频重采样上限");
                double fraction=audioSource==0?1:Math.clamp(audioNext-(audioSource-1),0,1);
                buffer[count++]=(float)(audioPrevious+(current-audioPrevious)*fraction);audioNext+=step;
            }
            audioPrevious=current;audioSource++;
        }
        return Arrays.copyOf(buffer,count);
    }
    private byte[] checkpointAt(long frame) {
        byte[] state=timeline.stateBefore(frame),current=core.serialize();
        try {core.restore(state);var memory=core.saveMemory();return NetplaySaveState.encode(new NetplaySaveState.Parts(identity,frame,core.serialize(),memory.ram(),memory.rtc()));}
        finally {core.restore(current);}
    }
    private synchronized void handleCapture() {
        if(!ReplayGuard.valid(replayEpoch)||discardSave)return;
        if(capture==null||capture.isDone()||confirmed<=lastSaved)return;
        try {byte[] state=checkpointAt(confirmed);lastSaved=confirmed;capture.complete(state);}
        catch(RuntimeException error){capture.completeExceptionally(error);}
    }
    private void restore(NetplaySaveState.Parts parts) {
        core.restoreSaveMemory(new LibretroSaveMemory(parts.ram(),parts.rtc()));core.restore(parts.state());
        if(!Arrays.equals(parts.state(),core.serialize()))throw new IllegalArgumentException("JNI 种子/存档恢复不精确");
    }
    private void finishSave() {
        try {
            if(!ReplayGuard.valid(replayEpoch)||discardSave)return;
            // Stop gameplay, then finish the same authorized host transaction off the MC thread.
            for(var p:List.copyOf(peers.values()))drop(p,false);
            try{commit.get(30,TimeUnit.SECONDS);}catch(ExecutionException ignored){}
            if(!ReplayGuard.valid(replayEpoch)||discardSave)return;
            if(!reserveFrame())throw new IllegalStateException("Rollback history exhausted before final save");
            timeline.advance(new Input(timeline.next(),0,0,0,0,gunMode?65536:0,3));confirm();
            byte[] state=checkpointAt(confirmed);
            if(!ReplayGuard.valid(replayEpoch)||discardSave)return;
            persistence.save(state).get(30,TimeUnit.SECONDS);
            if(!ReplayGuard.valid(replayEpoch)||discardSave)return;
            persistence.finish().get(10,TimeUnit.SECONDS);saveStatus="最终 JNI 试验进度已保存";
        } catch(Exception error) {saveStatus="最终保存未确认，保留最近确认版本";}
    }
    private static byte[] unpack(byte[] bytes) {try{return NetplaySaveTransfer.unpack(bytes);}catch(IOException e){throw new IllegalArgumentException("种子压缩损坏",e);}}
    private void send(Peer peer,Message message){sender.accept(new NetplayChunk(grant.session(),peer.ticket,NetplayChunk.DATA,peer.tx++,encode(message)));}
    private void control(Peer peer,int kind){sender.accept(new NetplayChunk(grant.session(),peer.ticket,kind,0,new byte[0]));}
}
