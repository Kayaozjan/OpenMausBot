package com.openmausbot.companion.core

import java.io.File
import java.net.Proxy
import java.util.concurrent.TimeUnit
import okhttp3.*
import kotlin.test.*
import kotlinx.serialization.json.*

/** Live JVM interop against upstream Node fixture, no customer account or server. */
class RelaySocketInteropTest {
    private fun runFixture(test:(JsonObject)->Unit){
        val root=System.getenv("OMB_RELAY_FIXTURE_ROOT") ?: error("Set OMB_RELAY_FIXTURE_ROOT")
        val proc=ProcessBuilder("node","--experimental-strip-types",File(root,"companion/src/e2e/interop-server.ts").absolutePath,"--port","0")
            .directory(File(root)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        try {
            val line=proc.inputStream.bufferedReader().readLine() ?:error("No interop fixture")
            test(CompanionJson.parseToJsonElement(line).jsonObject)
        }finally{proc.destroy();if(!proc.waitFor(5,TimeUnit.SECONDS))proc.destroyForcibly()}
    }
    private fun JsonObject.s(k:String)=get(k)!!.jsonPrimitive.content
    private fun desc(v:JsonObject)=RelayDescriptor(1,v.s("k"),RelayCrypto.b64(ByteArray(16){7}),listOf("relay1.openmausbot.com"))
    @Test fun httpAndFlowControl()=runFixture{v->
        val outer=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build()
        RelaySocketFactory(desc(v),v.s("deviceToken"),outer,v.s("relayTransport"),true).use{factory->
            val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(factory).dns(factory.dns)
                .followRedirects(false).callTimeout(30,TimeUnit.SECONDS).build()
            fun get(path:String)=inner.newCall(Request.Builder().url("http://"+factory.host+path).build()).execute().use{
                assertEquals(200,it.code);it.body!!.bytes()
            }
            assertEquals("{\"ok\":true}",get("/api/health").decodeToString())
            val body=get("/bytes?n=3000000")
            assertEquals(3000000,body.size)
            assertTrue(body.indices.all{body[it]==(it%251).toByte()})
            assertEquals("{\"ok\":true}",get("/api/health").decodeToString())
        }
    }
    @Test fun impostorHardStop()=runFixture{v->
        RelaySocketFactory(desc(v),v.s("deviceToken"),OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),v.s("wrongKey"),true).use{factory->
            val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(factory).dns(factory.dns)
                .followRedirects(false).callTimeout(20,TimeUnit.SECONDS).build()
            repeat(2){assertFailsWith<RelayAuthFailure>{
                inner.newCall(Request.Builder().url("http://"+factory.host+"/api/health").build()).execute().close()
            }}
        }
    }
    @Test fun eventStreamAndCloseReleaseReader()=runFixture{v->
        RelaySocketFactory(desc(v),v.s("deviceToken"),OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),v.s("relayTransport"),true).use{factory->
            val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(factory).dns(factory.dns)
                .followRedirects(false).callTimeout(0,TimeUnit.SECONDS).readTimeout(10,TimeUnit.SECONDS).build()
            fun get(path:String)=inner.newCall(Request.Builder().url("http://"+factory.host+path).build()).execute()
            get("/sse?events=3&size=1024&gapMs=20").use{
                assertEquals(200,it.code)
                val body=it.body!!.string()
                assertTrue(body.contains("id: 1\n"))
                assertTrue(body.contains("id: 3\n"))
                assertTrue(body.contains("event: end"))
            }
            val worker=java.util.concurrent.Executors.newSingleThreadExecutor()
            try {
                get("/hang").use{response->
                    val src=response.body!!.source()
                    assertEquals("data: start",src.readUtf8Line())
                    assertEquals("",src.readUtf8Line())
                    val waiting=java.util.concurrent.CountDownLatch(1)
                    val read=worker.submit<Boolean>{
                        waiting.countDown()
                        try { src.readUtf8Line();false }catch(_:java.io.IOException){true}
                    }
                    assertTrue(waiting.await(2,TimeUnit.SECONDS))
                    factory.close()
                    assertTrue(read.get(3,TimeUnit.SECONDS))
                }
                inner.connectionPool.evictAll()
                assertFailsWith<java.io.IOException>{get("/api/health").close()}
            }finally{worker.shutdownNow();inner.connectionPool.evictAll()}
        }
    }

    @Test fun loopbackServerRestartReconnects(){
        val root=System.getenv("OMB_RELAY_FIXTURE_ROOT") ?: error("Set OMB_RELAY_FIXTURE_ROOT")
        fun start(port:Int):Pair<Process,JsonObject>{
            val proc=ProcessBuilder("node","--experimental-strip-types",File(root,"companion/src/e2e/interop-server.ts").absolutePath,"--port",port.toString())
                .directory(File(root)).redirectError(ProcessBuilder.Redirect.INHERIT).start()
            try{
                val line=proc.inputStream.bufferedReader().readLine() ?:error("No interop fixture")
                return proc to CompanionJson.parseToJsonElement(line).jsonObject
            }catch(e:Throwable){proc.destroyForcibly();throw e}
        }
        fun stop(p:Process){p.destroy();if(!p.waitFor(5,TimeUnit.SECONDS)){p.destroyForcibly();p.waitFor(5,TimeUnit.SECONDS)}}
        val (first,v)=start(0)
        var running=first
        try{
            RelaySocketFactory(desc(v),v.s("deviceToken"),OkHttpClient.Builder().proxy(Proxy.NO_PROXY).build(),v.s("relayTransport"),true).use{factory->
                val inner=OkHttpClient.Builder().proxy(Proxy.NO_PROXY).socketFactory(factory).dns(factory.dns)
                    .followRedirects(false).retryOnConnectionFailure(false).callTimeout(5,TimeUnit.SECONDS).build()
                fun get(path:String)=inner.newCall(Request.Builder().url("http://"+factory.host+path).build()).execute()
                try {
                    get("/api/health").use{assertEquals(200,it.code)}
                    get("/hang").use{
                        assertEquals("data: start",it.body!!.source().readUtf8Line())
                        stop(first)
                        assertFailsWith<java.io.IOException>{it.body!!.source().readUtf8()}
                    }
                    inner.connectionPool.evictAll()
                    val (second,_)=start(v["port"]!!.jsonPrimitive.int)
                    running=second
                    get("/api/health").use{assertEquals(200,it.code);assertEquals("{\"ok\":true}",it.body!!.string())}
                }finally{inner.connectionPool.evictAll()}
            }
        }finally{if(running.isAlive)stop(running)}
    }

}