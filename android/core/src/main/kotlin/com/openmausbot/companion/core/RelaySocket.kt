package com.openmausbot.companion.core

import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.Executors
import javax.net.SocketFactory
import okhttp3.*
import okio.ByteString
import okio.ByteString.Companion.toByteString
import kotlinx.serialization.json.*

private const val WINDOW = 2*1024*1024
private const val DELTA = WINDOW-256*1024
private const val CREDIT = 1024*1024

internal class RelayAuthFailure: IOException("Could not verify the pinned computer. Pair again.")
internal class RelayUnavailable: IOException("Could not reach MausBot Relay.")
internal class RelayRevoked: IOException("This device was removed by the computer. Pair again.")
internal class RelayChannel(
    private val descriptor:RelayDescriptor,
    private val credential:String,
    private val outer:OkHttpClient,
    private val testUrl:String?=null, // only accessible by internal interop test; no QR or settings override
    private val testDirect:Boolean=false
):Closeable {
    private val lock=Object()
    private var socket:WebSocket?=null
    private var hello:RelayHandshake?=null
    private var keys:RelayKeys?=null
    private var failure:IOException?=null
    private var highest=0
    private var ping:Int?=null
    private var pingAt=0L
    private val streams=HashMap<Int,Stream>()
    private val timer=Executors.newSingleThreadScheduledExecutor { r -> Thread(r,"omb-relay-ping").apply{isDaemon=true} }
    val alive:Boolean get()=synchronized(lock){keys!=null&&failure==null}
    val terminalFailure:IOException? get()=synchronized(lock){
        failure?.takeIf{it is RelayAuthFailure || it is RelayRevoked}
    }
    private fun now()=System.nanoTime()/1_000_000
    private fun fail(error:IOException, code:Int=4000){
        if(failure!=null)return
        failure=error;keys=null;hello=null
        socket?.close(code,"");socket?.cancel()
        streams.values.forEach{it.reset=true;it.queue.clear()}
        streams.clear()
        timer.shutdownNow();lock.notifyAll()
    }
    private fun send(frame:ByteArray){
        val s=socket?:throw RelayUnavailable()
        val k=keys?:throw RelayUnavailable()
        if(!s.send(k.send.seal(frame).toByteString())){fail(RelayUnavailable());throw RelayUnavailable()}
    }
    private fun frame(type:Int,flags:Int,id:Int,len:Int,data:ByteArray=byteArrayOf())=
        ByteBuffer.allocate(12+data.size).put(0.toByte()).put(type.toByte()).putShort(flags.toShort()).putInt(id).putInt(len).put(data).array()
    private fun process(data:ByteArray){
        val plain=keys!!.receive.open(data)
        val b=ByteBuffer.wrap(plain)
        require(b.get().toInt()==0)
        val type=b.get().toInt();val flags=b.short.toInt() and 65535;val id=b.int;val len=b.int
        require(type in 0..3 && flags in 0..15)
        if(type==2){
            require(id==0&&b.remaining()==0&&(flags==1||flags==2))
            if(flags==1)send(frame(2,2,0,len))
            else if(ping==len)ping=null
            return
        }
        if(type==3){require(flags==0&&id==0&&b.remaining()==0&&len in 0..3);fail(if(len==3)RelayRevoked() else RelayUnavailable(),1000);return}
        require(id>0&&id%2==1&&id<=highest&&len>=0&&flags and 1==0)
        if(type==0)require(len<=65507&&b.remaining()==len) else require(b.remaining()==0)
        if(flags and 8!=0)require(type==1&&flags==8&&len==0)
        val s=streams[id]?:return // late frames for locally reset stream
        if(flags==8){s.reset=true;s.queue.clear();streams.remove(id);lock.notifyAll();return}
        if(flags and 2!=0){
            require(!s.acked&&type==1&&len==DELTA&&flags==2)
            s.acked=true
        } else require(s.acked)
        if(type==1){
            require(len<=WINDOW-s.sendWindow)
            s.sendWindow+=len
        }else{
            require(!s.remoteFin&&len<=s.receiveWindow)
            s.receiveWindow-=len
            if(len>0)s.queue.addLast(ByteArray(len).also{b.get(it)})
        }
        if(flags and 4!=0){require(!s.remoteFin);s.remoteFin=true}
        if(s.remoteFin&&s.localFin)streams.remove(id)
        lock.notifyAll()
    }
    private fun startHandshake(ws:WebSocket){
        require(hello==null&&keys==null)
        val pub=RelayCrypto.unb64(descriptor.k)
        hello=RelayHandshake.start(pub,RelayCrypto.psk(credential,pub),1)
        check(ws.send(hello!!.message1.toByteString()))
    }
    fun dial(timeout:Int, host:String?=null){
        synchronized(lock){checkFailure()}
        descriptor.validated()
        require(descriptor.routes!="local"&&descriptor.h!=null&&descriptor.r!=null)
        val node=host?:descriptor.r.first()
        require(node in descriptor.r)
        val url=testUrl?:"wss://$node/v1/phone"
        val protocol=if(testDirect)"omb-e2e.v1" else "omb-relay.v1"
        // The wire peer must be the requested relay, not a redirected origin.
        val websocketClient=outer.newBuilder()
            .followRedirects(false).followSslRedirects(false).build()
        val listener=object:WebSocketListener(){
            override fun onOpen(ws:WebSocket,response:Response)=synchronized(lock){
                if(failure!=null){ws.cancel();return@synchronized}
                socket=ws
                if(response.header("Sec-WebSocket-Protocol")!=protocol){
                    fail(RelayAuthFailure());return@synchronized
                }
                try{
                    if(testDirect)startHandshake(ws)
                    else check(ws.send(buildJsonObject {put("t","phone");put("v",1);put("hid",descriptor.h);put("adm",RelayCrypto.b64(RelayCrypto.admission(credential,RelayCrypto.unb64(descriptor.h))))}.toString()))
                }catch(e:Exception){fail(RelayUnavailable())}
            }
            override fun onMessage(ws:WebSocket,text:String)=synchronized(lock){
                if(failure!=null)return@synchronized
                try {
                    require(hello==null&&keys==null&&!testDirect&&text.length<=4096)
                    require(CompanionJson.parseToJsonElement(text).jsonObject["t"]==JsonPrimitive("ready"))
                    startHandshake(ws)
                }catch(e:Exception){fail(RelayAuthFailure())}
            }
            override fun onMessage(ws:WebSocket,bytes:ByteString)=synchronized(lock){
                if(failure!=null)return@synchronized
                try{
                    if(keys==null){
                        keys=requireNotNull(hello).finish(bytes.toByteArray());hello=null
                        timer.scheduleAtFixedRate({synchronized(lock){
                            if(failure==null){
                                try {
                                    if(ping!=null&&now()-pingAt>=10000)fail(RelayUnavailable(),1001)
                                    else if(ping==null && now()-pingAt>=20000){
                                        ping=ByteBuffer.wrap(RelayCrypto.random(4)).int;pingAt=now()
                                        send(frame(2,1,0,ping!!))
                                    }
                                }catch(e:Exception){fail(RelayUnavailable())}
                            }
                        }},1,1,TimeUnit.SECONDS)
                        pingAt=now();lock.notifyAll()
                    }else process(bytes.toByteArray())
                }catch(e:Exception){fail(RelayAuthFailure())}
            }
            override fun onFailure(ws:WebSocket,t:Throwable,response:Response?)=synchronized(lock){fail(RelayUnavailable())}
            override fun onClosed(ws:WebSocket,code:Int,reason:String)=synchronized(lock){fail(RelayUnavailable(),1000)}
            override fun onClosing(ws:WebSocket,code:Int,reason:String)=synchronized(lock){fail(RelayUnavailable(),1000)}
        }
        val pendingSocket=websocketClient.newWebSocket(Request.Builder().url(url).header("Sec-WebSocket-Protocol",protocol).build(),listener)
        synchronized(lock){
            val end=now()+timeout.coerceIn(1000,20000)
            try {
                while(keys==null){checkFailure();await(end)}
            }catch(e:Exception){pendingSocket.cancel();fail(if(e is RelayAuthFailure)e else RelayUnavailable());throw e}
        }
    }
    private fun checkFailure(){failure?.let{throw it}}
    private fun await(until:Long){
        val remaining=until-now()
        if(remaining<=0)throw SocketTimeoutException("Relay timed out")
        try{lock.wait(remaining)}catch(e:InterruptedException){Thread.currentThread().interrupt();throw InterruptedIOException()}
    }
    fun open(timeout:Int):Stream = synchronized(lock){
        checkFailure();require(keys!=null&&streams.size<64&&highest<Int.MAX_VALUE-2)
        highest=if(highest==0)1 else highest+2
        val s=Stream(highest);streams[s.id]=s
        try{
            send(frame(1,1,s.id,DELTA))
            val end=now()+timeout.coerceIn(1000,20000)
            while(!s.acked){checkFailure();if(s.reset)throw SocketException("Relay refused stream");await(end)}
            s
        }catch(e:Exception){s.close();throw e}
    }
    internal inner class Stream(val id:Int):Closeable {
        var acked=false;var reset=false;var remoteFin=false;var localFin=false
        var sendWindow=256*1024;var receiveWindow=WINDOW
        var consumed=0;var offset=0
        val queue=ArrayDeque<ByteArray>()
        var timeout=0
        fun read(b:ByteArray,off:Int,len:Int):Int=synchronized(lock){
            if(len==0)return@synchronized 0
            checkFailure()
            if(reset)throw SocketException("Relay stream reset")
            val end=if(timeout==0)Long.MAX_VALUE else now()+timeout
            while(queue.isEmpty()){
                checkFailure();if(reset)throw SocketException("Relay stream reset");if(remoteFin)return@synchronized -1
                await(end)
            }
            val head=queue.first()
            val n=minOf(len,head.size-offset)
            head.copyInto(b,off,offset,offset+n);offset+=n
            if(offset==head.size){queue.removeFirst();offset=0}
            consumed+=n
            if(consumed>=CREDIT&&!remoteFin&&!reset){
                send(frame(1,0,id,consumed));receiveWindow+=consumed;consumed=0
            }
            n
        }
        fun write(b:ByteArray,off:Int,len:Int)=synchronized(lock){
            var pos=off;val end=off+len
            while(pos<end){
                val deadline=now()+maxOf(timeout,20000)
                while(sendWindow==0||(socket?.queueSize()?:0)>1024*1024){
                    checkFailure();if(reset||localFin)throw SocketException("Relay stream ended")
                    if(now()>=deadline)throw SocketTimeoutException("Relay write timed out")
                    try{lock.wait(10)}catch(e:InterruptedException){Thread.currentThread().interrupt();throw InterruptedIOException()}
                }
                checkFailure();if(reset||localFin)throw SocketException("Relay stream ended")
                val n=minOf(end-pos,sendWindow,65507)
                send(frame(0,0,id,n,b.copyOfRange(pos,pos+n)));sendWindow-=n;pos+=n
            }
        }
        fun fin()=synchronized(lock){
            if(!localFin&&!reset&&failure==null){
                localFin=true;send(frame(1,4,id,0));if(remoteFin)streams.remove(id)
            }
        }
        override fun close()=synchronized(lock){
            if(!reset){
                if(streams.remove(id)!=null&&failure==null){
                    try{send(frame(1,8,id,0))}catch(_:Exception){}
                }
                reset=true;queue.clear();lock.notifyAll()
            }
        }
    }
    override fun close()=synchronized(lock){fail(RelayUnavailable(),1000)}
}

/** Encrypted in-process sockets; no local listening port and no physical-address fallback. */
internal class RelaySocketFactory(private val d:RelayDescriptor,private val credential:String,private val outer:OkHttpClient,
    private val testUrl:String?=null,private val testDirect:Boolean=false):SocketFactory(),Closeable{
    @Volatile private var session:RelayChannel?=null
    private var hardFailure:IOException?=null
    @Volatile private var closed=false
    val host="h-"+RelayCrypto.unb64(requireNotNull(d.h)).joinToString(""){"%02x".format(it.toInt() and 255)}+".e2e.invalid"
    val dns=object:Dns { override fun lookup(hostname:String):List<InetAddress> = if(hostname==host)listOf(InetAddress.getByAddress(host,byteArrayOf(127,0,0,1))) else throw UnknownHostException("Relay destination rejected") }
    @Synchronized private fun stream(timeout:Int):RelayChannel.Stream{
        if(closed)throw RelayUnavailable()
        session?.terminalFailure?.let{hardFailure=it}
        hardFailure?.let{throw it}
        if(session?.alive!=true){
            session?.close();session=null
            for(node in requireNotNull(d.r)){
                val s=RelayChannel(d,credential,outer,testUrl,testDirect)
                session=s
                if(closed){s.close();throw RelayUnavailable()}
                try{s.dial(timeout,node);break}
                catch(e:RelayAuthFailure){hardFailure=e;s.close();throw e}
                catch(e:RelayRevoked){hardFailure=e;s.close();throw e}
                catch(e:Exception){
                    s.close();session=null
                    if(closed)throw RelayUnavailable()
                }
            }
        }
        val active=session?:throw RelayUnavailable()
        if(closed){active.close();throw RelayUnavailable()}
        return try{active.open(timeout)}catch(e:IOException){
            active.terminalFailure?.let{hardFailure=it}
            throw e
        }
    }
    override fun createSocket():Socket=object:Socket(){
        private var stream:RelayChannel.Stream?=null
        private var dead=false
        private var t=0
        override fun connect(endpoint:SocketAddress,timeout:Int){
            check(!dead&&stream==null)
            val dst=endpoint as? InetSocketAddress?:throw SocketException("Unsupported address")
            if(dst.hostString!=host||dst.port!=80)throw SocketException("Relay destination rejected")
            stream=stream(timeout.takeIf{it>0}?:20000).also{it.timeout=t}
        }
        override fun connect(endpoint:SocketAddress)=connect(endpoint,20000)
        override fun getInputStream():InputStream{val s=stream?:throw SocketException("Not connected");return object:InputStream(){
            override fun read():Int{val b=ByteArray(1);return if(read(b,0,1)<0)-1 else b[0].toInt() and 255}
            override fun read(b:ByteArray,off:Int,len:Int)=s.read(b,off,len)
        }}
        override fun getOutputStream():OutputStream{val s=stream?:throw SocketException("Not connected");return object:OutputStream(){
            override fun write(b:Int)=write(byteArrayOf(b.toByte()),0,1)
            override fun write(b:ByteArray,off:Int,len:Int)=s.write(b,off,len)
        }}
        override fun setSoTimeout(timeout:Int){require(timeout>=0);t=timeout;stream?.timeout=t}
        override fun getSoTimeout()=t
        override fun setTcpNoDelay(on:Boolean){}
        override fun setKeepAlive(on:Boolean){}
        override fun isConnected()=stream!=null&&!dead
        override fun isClosed()=dead
        override fun shutdownOutput(){stream?.fin()}
        override fun close(){if(!dead){dead=true;stream?.close()}}
    }
    override fun createSocket(h:String,p:Int):Socket=createSocket().apply{connect(InetSocketAddress(h,p))}
    override fun createSocket(h:String,p:Int,l:InetAddress,lp:Int):Socket=throw SocketException("Relay local bind unsupported")
    override fun createSocket(h:InetAddress,p:Int):Socket=throw SocketException("Relay literal unsupported")
    override fun createSocket(h:InetAddress,p:Int,l:InetAddress,lp:Int):Socket=throw SocketException("Relay local bind unsupported")
    override fun close(){closed=true;session?.close()}
}
