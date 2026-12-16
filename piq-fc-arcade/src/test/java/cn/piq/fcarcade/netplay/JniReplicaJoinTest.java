// SPDX-License-Identifier: GPL-3.0-or-later
package cn.piq.fcarcade.netplay;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import org.junit.jupiter.api.Test;
import static cn.piq.fcarcade.netplay.JniNetplaySessionTest.*;
import static org.junit.jupiter.api.Assertions.*;

/** Real relay, seed, rollback and digest exchange with a deterministic test core. */
class JniReplicaJoinTest {
    @Test void padSamplesPreserveShortEdgesWithoutReplayingPreJoinOrStaleControls(){
        var pads=new JniNetplaySession.PadSamples();
        pads.offer(4,0);pads.offer(0,1);assertEquals(0,pads.sample(2));
        pads.offer(16,3);pads.offer(16,4);pads.offer(0,5);
        assertEquals(16,pads.sample(6));assertEquals(0,pads.sample(7));
        pads.offer(32,8);pads.offer(0,9);assertEquals(0,pads.sample(300_000_000L));
        for(int i=1;i<=5;i++)pads.offer(i,300_000_000L+i);
        assertEquals(5,pads.sample(300_000_010L));
        pads.clear();assertEquals(0,pads.sample(300_000_011L));
    }

    @Test void replicaRecoveryNeverBanksAPauseOrUnboundedDebt(){
        assertEquals(112,JniNetplaySession.replicaDue(100,100,12,3));
        assertEquals(112,JniNetplaySession.replicaDue(100,100,12,4));
        assertEquals(109,JniNetplaySession.replicaDue(100,100,12,5));
        assertEquals(109,JniNetplaySession.replicaDue(100,300,12,7));
        assertEquals(100,JniNetplaySession.replicaDue(100,0,12,7));
    }

    @Test void slowPredictiveControllerReplaysHistoryBeforeItsFirstPad()throws Exception {
        try(var room=new Room(false)){
            until(()->room.host.framesReceived()>10,room);
            var heldReady=new AtomicReference<NetplayChunk>();
            var firstPad=new AtomicLong(-1);
            var holdDigest=new CountDownLatch(1);
            var proof=new CountDownLatch(1);
            var key=new Object();
            JniNetplaySession player;
            synchronized(room.runs){
                var ticket=room.relay.grant(key,1);
                player=new JniNetplaySession(new NetplayProcess.Grant(700,ticket.id(),false,true,1),()->ROM,
                    chunk->{
                        if(chunk.kind()==NetplayChunk.DATA){
                            var m=JniNetplayCodec.decode(chunk.bytes());
                            if(m instanceof JniNetplayCodec.Ready){heldReady.set(chunk);return;}
                            if(m instanceof JniNetplayCodec.Digest){
                                proof.countDown();
                                try{holdDigest.await(5,TimeUnit.SECONDS);}
                                catch(InterruptedException e){Thread.currentThread().interrupt();}
                            }
                            if(m instanceof JniNetplayCodec.Pad pad)firstPad.compareAndSet(-1,pad.frame());
                        }
                        room.relay.receive(key,chunk);
                    },Core::new);
                room.runs.put(key,player);player.start();
            }
            try{
                until(()->heldReady.get()!=null,room);
                long before=room.host.framesReceived();
                var observer=room.join(-1);
                room.host.input(16);room.host.input(0);
                until(()->room.host.framesReceived()>before+25&&observer.framesReceived()>10,room);
                assertTrue(room.hostCore.applied.stream().anyMatch(c->(c.pads()[0]&16)!=0));
                assertEquals(-1,firstPad.get());assertEquals(0,player.framesReceived());
                room.relay.receive(key,heldReady.get());
                until(()->proof.getCount()==0,room);
                long atProof=room.host.framesReceived();
                until(()->room.host.framesReceived()>atProof+18,room);
                assertEquals(-1,firstPad.get(),"replay must not write historical input");
                long live=room.host.framesReceived();
                holdDigest.countDown();
                until(()->firstPad.get()>=0,room);
                assertTrue(firstPad.get()>=live);
                player.input(256);player.input(0);
                until(()->room.hostCore.applied.stream().anyMatch(c->(c.pads()[1]&256)!=0),room);
                until(()->room.host.framesReceived()>live+70&&player.framesReceived()>100,room);
                assertTrue(room.host.diagnostic().contains("拒绝异常连接：0"),room.host.diagnostic());
                assertFalse(player.canSave());room.healthy();
            }finally{holdDigest.countDown();}
        }
    }

    @Test void lateObserverDoesNotPausePredictiveControllerOrOtherObservers()throws Exception {
        try(var room=new Room(false)){
            until(room.host::ready,room);room.delay=25;
            var player=room.join(1);
            until(()->player.framesReceived()>20,room);
            var existing=room.join(-1);
            until(()->existing.framesReceived()>20,room);

            // Hold only the new observer's Ready upstream, never the relay owner thread.
            var pending=new AtomicReference<NetplayChunk>();
            var digestAcks=new AtomicInteger();
            var key=new Object();
            JniNetplaySession newcomer;
            synchronized(room.runs){
                var ticket=room.relay.grantObserver(key);
                newcomer=new JniNetplaySession(new NetplayProcess.Grant(700,ticket.id(),false,false),()->ROM,
                    chunk->{
                        if(chunk.kind()==NetplayChunk.DATA){
                            var m=JniNetplayCodec.decode(chunk.bytes());
                            if(m instanceof JniNetplayCodec.Ready){pending.set(chunk);return;}
                            if(m instanceof JniNetplayCodec.Digest)digestAcks.incrementAndGet();
                        }
                        room.relay.receive(key,chunk);
                    },Core::new);
                room.runs.put(key,newcomer);newcomer.start();
            }
            until(()->pending.get()!=null,room);
            long hostBefore=room.host.framesReceived(),playerBefore=player.framesReceived(),oldBefore=existing.framesReceived();
            player.input(64);room.host.input(1);
            var later=room.join(-1);
            until(()->room.host.framesReceived()>hostBefore+80&&player.framesReceived()>playerBefore+60
                    &&existing.framesReceived()>oldBefore+60&&later.framesReceived()>30,room);
            assertEquals(0,newcomer.framesReceived());
            room.relay.receive(key,pending.get());
            until(()->newcomer.framesReceived()>80&&digestAcks.get()>0,room);
            until(()->newcomer.framesReceived()>150,room);
            assertTrue(room.host.diagnostic().contains("拒绝异常连接：0"));
            assertFalse(newcomer.canSave());
            room.healthy();
        }
    }

    @Test void seededCabinetReplicaReplaysOnlyConfirmedFramesAndRejectsForgedDigest()throws Exception {
        var peers=new ConcurrentHashMap<Object,JniNetplaySession>();
        Object owner=new Object(),guest=new Object();
        var relay=new NetplayRelay<>(702,owner,(to,msg)->peers.get(to).receive(msg.chunk(),msg.port()));
        var hold=new AtomicReference<NetplayChunk>();
        var pads=new NetplayCabinetInputs(false);
        var host=new JniNetplaySession(new NetplayProcess.Grant(702,relay.grant(owner,0).id(),true,false,0),
                ()->ROM,chunk->relay.receive(owner,chunk),false,Core::new,null,Map::of,pads);
        var replica=new JniNetplaySession(new NetplayProcess.Grant(702,relay.grantObserver(guest).id(),false,false,-1),
                ()->ROM,chunk->{
                    if(chunk.kind()==NetplayChunk.DATA){
                        var msg=JniNetplayCodec.decode(chunk.bytes());
                        if(msg instanceof JniNetplayCodec.Ready){hold.set(chunk);return;}
                        if(msg instanceof JniNetplayCodec.Digest digest){
                            chunk=new NetplayChunk(702,chunk.ticket(),NetplayChunk.DATA,chunk.sequence(),
                                    JniNetplayCodec.encode(new JniNetplayCodec.Digest(digest.frame(),"f".repeat(64))));
                        }
                    }
                    relay.receive(guest,chunk);
                },false,Core::new,null,Map::of,new NetplayCabinetInputs(false));
        peers.put(owner,host);peers.put(guest,replica);
        try{
            host.start();replica.start();
            long until=System.nanoTime()+TimeUnit.SECONDS.toNanos(8),at=-1;
            boolean released=false;
            while(System.nanoTime()<until&&!host.diagnostic().contains("code=STATE_DIGEST")){
                relay.renew(peers.keySet());assertNull(host.error());
                if(!released)assertNull(replica.error());
                if(hold.get()!=null&&at<0)at=host.framesReceived();
                pads.input(1,(int)(host.framesReceived()%2),System.nanoTime());
                if(at>=0&&!released&&host.framesReceived()>at+65){
                    assertEquals(0,replica.framesReceived());
                    relay.receive(guest,hold.get());released=true;
                }
                Thread.sleep(4);
            }
            assertTrue(released);
            assertTrue(host.diagnostic().contains("code=STATE_DIGEST"),host.diagnostic());
            long before=host.framesReceived();
            while(host.framesReceived()<before+8&&System.nanoTime()<until)Thread.sleep(5);
            assertTrue(host.framesReceived()>=before+8);
            assertTrue(host.ready());
        }finally{
            peers.values().forEach(JniNetplaySession::close);
            for(var p:peers.values())p.terminated().get(5,TimeUnit.SECONDS);
            relay.close();
        }
    }
}
