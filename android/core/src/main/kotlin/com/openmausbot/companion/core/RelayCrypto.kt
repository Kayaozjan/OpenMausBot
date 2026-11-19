package com.openmausbot.companion.core

import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.*
import java.security.interfaces.ECPublicKey
import java.security.spec.*
import java.util.Base64
import javax.crypto.*
import javax.crypto.spec.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

/** Wire v1: pinned server key; no plaintext fallback. JCA primitives only. */
@Serializable
internal data class RelayDescriptor(val v: Int, val k: String, val h: String? = null, val r: List<String>? = null, val routes: String? = null) {
    fun validated(): RelayDescriptor {
        require(v == 1 && RelayCrypto.publicKey(RelayCrypto.unb64(k)) != null)
        require((h == null) == (r == null))
        require(routes == null || routes == "any" || routes == "local")
        if (h != null) {
            require(RelayCrypto.unb64(h).size == 16)
            require(r!!.size in 1..4 && r.all { Regex("relay[1-9][0-9]?\\.openmausbot\\.com").matches(it) })
        }
        return this
    }
    companion object {
        fun parse(raw: String): RelayDescriptor {
            require(raw.length <= 1024)
            return CompanionJson.decodeFromString<RelayDescriptor>(RelayCrypto.unb64(raw).decodeToString()).validated()
        }
    }
}

internal object RelayCrypto {
    private val params = AlgorithmParameters.getInstance("EC").apply { init(ECGenParameterSpec("secp256r1")) }.getParameterSpec(ECParameterSpec::class.java)
    private val factory = KeyFactory.getInstance("EC")
    private val rng = SecureRandom()
    fun b64(b: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(b)
    fun unb64(s: String): ByteArray {
        require(Regex("[A-Za-z0-9_-]*").matches(s) && s.length % 4 != 1)
        return Base64.getUrlDecoder().decode(s).also { require(b64(it) == s) }
    }
    fun sha(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b)
    fun hmac(k: ByteArray, b: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(k, "HmacSHA256")); doFinal(b) }
    fun psk(token: String, key: ByteArray) = hmac(sha(token.encodeToByteArray()), "omb-e2e psk v1".encodeToByteArray() + sha(key).copyOf(16))
    fun admission(token: String, host: ByteArray) = hmac(sha(token.encodeToByteArray()), "omb-relay admission v1".encodeToByteArray() + host)
    fun random(n: Int) = ByteArray(n).also(rng::nextBytes)
    fun publicKey(b: ByteArray): PublicKey? = runCatching {
        require(b.size == 65 && b[0] == 4.toByte())
        val x = BigInteger(1,b.copyOfRange(1,33)); val y = BigInteger(1,b.copyOfRange(33,65))
        val p = (params.curve.field as ECFieldFp).p
        require(x < p && y < p)
        require(y.multiply(y).mod(p) == x.multiply(x).multiply(x).add(params.curve.a.multiply(x)).add(params.curve.b).mod(p))
        factory.generatePublic(ECPublicKeySpec(ECPoint(x,y),params))
    }.getOrNull()
    fun privateKey(b: ByteArray): PrivateKey {
        val d = BigInteger(1,b)
        require(b.size == 32 && d.signum() > 0 && d < params.order)
        return factory.generatePrivate(ECPrivateKeySpec(d, params))
    }
    private fun fixed(n: BigInteger): ByteArray {
        val b = n.toByteArray()
        require(b.size <= 33)
        val raw = if (b.size == 33) b.copyOfRange(1,33) else b
        return ByteArray(32-raw.size) + raw
    }
    fun generate(): Pair<PrivateKey,ByteArray> {
        val kp = KeyPairGenerator.getInstance("EC").apply { initialize(ECGenParameterSpec("secp256r1"),rng) }.generateKeyPair()
        val point = (kp.public as ECPublicKey).w
        return kp.private to (byteArrayOf(4)+fixed(point.affineX)+fixed(point.affineY))
    }
    fun dh(priv: PrivateKey, pub: ByteArray): ByteArray = KeyAgreement.getInstance("ECDH").run {
        init(priv); doPhase(requireNotNull(publicKey(pub)), true); generateSecret().also { require(it.size == 32) }
    }
    fun hkdf(ck: ByteArray, input: ByteArray, n: Int): List<ByteArray> {
        val temp = hmac(ck,input)
        var prev = byteArrayOf()
        return (1..n).map { i -> hmac(temp,prev+byteArrayOf(i.toByte())).also { prev=it } }
    }
    fun aead(encrypt: Boolean,key: ByteArray,n: Long,ad: ByteArray,body: ByteArray): ByteArray {
        require(n in 0 until 4294967296L)
        return Cipher.getInstance("AES/GCM/NoPadding").run {
            init(if(encrypt) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,SecretKeySpec(key,"AES"),GCMParameterSpec(128,ByteBuffer.allocate(12).putInt(0).putLong(n).array()))
            updateAAD(ad); doFinal(body)
        }
    }
}

internal class RelayRecord(private val key: ByteArray) {
    private var n=0L
    private var failed=false
    @Synchronized fun seal(body:ByteArray):ByteArray = applyRecord(true,body)
    @Synchronized fun open(body:ByteArray):ByteArray = applyRecord(false,body)
    private fun applyRecord(out:Boolean,body:ByteArray):ByteArray {
        check(!failed)
        try {
            require(if(out) body.size in 12..65519 else body.size in 28..65535)
            return RelayCrypto.aead(out,key,n,byteArrayOf(),body).also {n++}
        } catch(e:Exception){failed=true;throw e}
    }
}
internal class RelayKeys(pc: ByteArray, cp:ByteArray, val handshakeHash:ByteArray) {
    val send=RelayRecord(pc); val receive=RelayRecord(cp)
}
internal class RelayHandshake private constructor(
    private val ep:Pair<PrivateKey,ByteArray>,private val conn:String, private val sym:Sym,
    val message1:ByteArray
) {
    private var done=false
    @Synchronized fun finish(msg:ByteArray):RelayKeys {
        check(!done);done=true
        require(msg.size in 81..593)
        val re=msg.copyOfRange(0,65)
        val ee=RelayCrypto.dh(ep.first,re)
        sym.hash(re);sym.key(re);sym.key(ee)
        val clear=sym.crypt(false,msg.copyOfRange(65,msg.size))
        val p=CompanionJson.parseToJsonElement(clear.decodeToString()).jsonObject
        require(p["v"]==JsonPrimitive(1)&&p["conn"]==JsonPrimitive(conn))
        val keys=RelayCrypto.hkdf(sym.ck,byteArrayOf(),2)
        return RelayKeys(keys[0],keys[1],sym.h)
    }
    private class Sym {
        var h="Noise_NKpsk0_P256_AESGCM_SHA256".encodeToByteArray().copyOf(32)
        var ck=h.copyOf()
        private lateinit var k:ByteArray
        private var n=0L
        fun hash(b:ByteArray){h=RelayCrypto.sha(h+b)}
        fun key(b:ByteArray){val a=RelayCrypto.hkdf(ck,b,2);ck=a[0];k=a[1];n=0}
        fun psk(b:ByteArray){val a=RelayCrypto.hkdf(ck,b,3);ck=a[0];hash(a[1]);k=a[2];n=0}
        fun crypt(enc:Boolean,b:ByteArray):ByteArray {
            val v=RelayCrypto.aead(enc,k,n,h,b);n++;hash(if(enc)v else b);return v
        }
    }
    companion object {
        fun start(remote:ByteArray,psk:ByteArray,transport:Int=1,
                  ep:Pair<PrivateKey,ByteArray> = RelayCrypto.generate(),
                  conn:String = RelayCrypto.b64(RelayCrypto.random(16)),
                  payload:ByteArray=buildJsonObject {put("v",1);put("conn",conn);put("app","techochef-preview/1")}.toString().encodeToByteArray()
        ):RelayHandshake {
            require(transport in 1..2 && RelayCrypto.publicKey(remote)!=null && psk.size==32 && payload.size<=512 && RelayCrypto.unb64(conn).size==16)
            val s=Sym();s.hash("omb-e2e/1".encodeToByteArray()+byteArrayOf(0,transport.toByte()));s.hash(remote)
            s.psk(psk);s.hash(ep.second);s.key(ep.second);s.key(RelayCrypto.dh(ep.first,remote))
            return RelayHandshake(ep,conn,s,ep.second+s.crypt(true,payload))
        }
    }
}
