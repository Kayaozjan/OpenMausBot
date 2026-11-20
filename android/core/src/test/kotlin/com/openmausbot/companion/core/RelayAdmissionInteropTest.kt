package com.openmausbot.companion.core

import java.io.File
import java.net.InetAddress
import java.net.Proxy
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.ByteString
import kotlinx.serialization.json.*
import kotlin.test.*

/** Local-only relay fixture: exercises the admission and ready phase in addition to the
 * official encrypted transport fixture. No real pairing credential or public network. */
class RelayAdmissionInteropTest {
    private fun fixture(test:(JsonObject)->Unit) {
        val root=System.getenv("OMB_RELAY_FIXTURE_ROOT") ?: error("Set OMB_RELAY_FIXTURE_ROOT")
        val child=ProcessBuilder("node","--experimental-strip-types",File(root,"companion/src/e2e/interop-server.ts").absolutePath,"--port","0")
            .directory(File(root)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val line=child.inputStream.bufferedReader().readLine() ?: error("No fixture")
            test(CompanionJson.parseToJsonElement(line).jsonObject)
        } finally { child.destroy(); if(!child.waitFor(5,TimeUnit.SECONDS))child.destroyForcibly() }
    }
    private fun JsonObject.s(key:String)=get(key)!!.jsonPrimitive.content
    private inner class LocalRelay(val v:JsonObject):AutoCloseable {
        val client=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        val server=MockWebServer()
        val hostId=ByteArray(16){42}
        val descriptor=RelayDescriptor(1,v.s("k"),RelayCrypto.b64(hostId),listOf("relay1.openmausbot.com"))
        val allowed=AtomicInteger()
        val refused=AtomicInteger()
        val premature=AtomicInteger()
        private val lock=Any()
        private var upstream:WebSocket?=null
        private var downstream:WebSocket?=null
        private var ready=false
        val url:String
        init {
            server.enqueue(MockResponse().setHeader("Sec-WebSocket-Protocol","omb-relay.v1")
                .withWebSocketUpgrade(object:WebSocketListener(){
                    override fun onOpen(webSocket:WebSocket,response:Response) {
                        synchronized(lock){downstream=webSocket}
                    }
                    override fun onMessage(webSocket:WebSocket,text:String) {
                        synchronized(lock) {
                            val obj=runCatching{CompanionJson.parseToJsonElement(text).jsonObject}.getOrNull()
                            val expected=RelayCrypto.b64(RelayCrypto.admission(v.s("deviceToken"),hostId))
                            if(obj==null || obj.keys!=setOf("t","v","hid","adm")||
                                obj["t"]!=JsonPrimitive("phone")||obj["v"]!=JsonPrimitive(1)||
                                obj["hid"]!=JsonPrimitive(descriptor.h)||obj["adm"]!=JsonPrimitive(expected)||upstream!=null){
                                refused.incrementAndGet();webSocket.close(4404,"");return
                            }
                            allowed.incrementAndGet()
                            upstream=client.newWebSocket(Request.Builder().url(v.s("relayTransport")).header("Sec-WebSocket-Protocol","omb-e2e.v1").build(),object:WebSocketListener(){
                                override fun onOpen(webSocket:WebSocket,response:Response){
                                    synchronized(lock){
                                        ready=true
                                        downstream?.send("{\"t\":\"ready\"}")
                                    }
                                }
                                override fun onMessage(webSocket:WebSocket,bytes:ByteString){
                                    synchronized(lock){downstream?.send(bytes)}
                                }
                                override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){
                                    synchronized(lock){downstream?.close(1000, "fixture ended")}
                                }
                                override fun onClosing(webSocket:WebSocket,code:Int,reason:String){
                                    synchronized(lock){downstream?.close(1000, "fixture ended");webSocket.cancel()}
                                }
                            })
                        }
                    }
                    override fun onMessage(webSocket:WebSocket,bytes:ByteString){
                        synchronized(lock){
                            if(!ready){premature.incrementAndGet();webSocket.close(4400,"")}
                            else upstream?.send(bytes)
                        }
                    }
                    override fun onClosing(webSocket:WebSocket,code:Int,reason:String){
                        synchronized(lock){upstream?.cancel();webSocket.close(1000, "fixture ended")}
                    }
                    override fun onFailure(webSocket:WebSocket,t:Throwable,response:Response?){
                        synchronized(lock){upstream?.cancel()}
                    }
                }))
            server.start(InetAddress.getByName("127.0.0.1"),0)
            url=server.url("/v1/phone").toString().replaceFirst("http:","ws:")
        }
        override fun close(){
            synchronized(lock){downstream?.close(1000, "fixture ended");upstream?.cancel()}
            server.shutdown();client.dispatcher.executorService.shutdown();client.connectionPool.evictAll()
        }
        fun open(token:String):RelaySocketFactory=RelaySocketFactory(descriptor,token,client,url,false)
    }
    @Test fun admissionThenEncryptedHttp()=fixture{v->
        LocalRelay(v).use{relay->
            relay.open(v.s("deviceToken")).use{f->
                val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(f).dns(f.dns).followRedirects(false).callTimeout(20,TimeUnit.SECONDS).build()
                val request=Request.Builder().url("http://"+f.host+"/api/health").build()
                inner.newCall(request).execute().use{assertEquals(200,it.code);assertEquals("{\"ok\":true}",it.body!!.string())}
                assertEquals(1,relay.allowed.get());assertEquals(0,relay.premature.get())
                inner.connectionPool.evictAll()
            }
        }
    }
    @Test fun unadmittedTokenRefusedBeforeHandshake()=fixture{v->
        LocalRelay(v).use{relay->
            relay.open("synthetic-not-admitted").use{f->
                val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(f).dns(f.dns).followRedirects(false).callTimeout(10,TimeUnit.SECONDS).build()
                assertFailsWith<RelayUnavailable>{
                    inner.newCall(Request.Builder().url("http://"+f.host+"/api/health").build()).execute().close()
                }
                assertEquals(1,relay.refused.get());assertEquals(0,relay.allowed.get());assertEquals(0,relay.premature.get())
                inner.connectionPool.evictAll()
            }
        }
    }
}
