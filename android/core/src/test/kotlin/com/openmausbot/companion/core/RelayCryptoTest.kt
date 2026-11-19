package com.openmausbot.companion.core
import kotlin.test.*
import kotlinx.serialization.json.*
class RelayCryptoTest {
 private val v=CompanionJson.parseToJsonElement(javaClass.getResource("/relay-v1.json")!!.readText()).jsonObject
 private fun JsonObject.obj(s:String)=get(s)!!.jsonObject
 private fun JsonObject.str(s:String)=get(s)!!.jsonPrimitive.content
 private fun hex(s:String)=s.chunked(2).map{it.toInt(16).toByte()}.toByteArray()
 private fun ByteArray.hex()=joinToString(""){"%02x".format(it.toInt() and 255)}
 @Test fun credentials(){
  val key=hex(v.obj("V1").str("transportPublic"));val host=hex(v.obj("inputs").str("hostId"))
  for(c in v.obj("V1")["credentials"]!!.jsonArray.map{it.jsonObject}){
   assertEquals(c.str("psk"),RelayCrypto.psk(c.str("token"),key).hex())
   assertEquals(c.str("adm"),RelayCrypto.admission(c.str("token"),host).hex())
  }
 }
 @Test fun bothHandshakeVectors(){
  val a=v.obj("inputs");val k=v.obj("V1")
  for(name in listOf("V2","V3")){
   val x=v.obj(name)
   val h=RelayHandshake.start(hex(k.str("transportPublic")),hex(k["credentials"]!!.jsonArray.map{it.jsonObject}.first{it.str("name")==x.str("psk")}.str("psk")),x["transport"]!!.jsonPrimitive.int,
    RelayCrypto.privateKey(hex(a.str("phoneEphemeralPrivate"))) to hex(k.str("phoneEphemeralPublic")),
    a.str("connB64u"),a.str("payload1").encodeToByteArray())
   assertEquals(x.str("message1"),h.message1.hex())
   val keys=h.finish(hex(x.str("message2")))
   assertEquals(x.str("handshakeHash"),keys.handshakeHash.hex())
   assertFails{h.finish(hex(x.str("message2")))}
   if(name=="V2"){
    for(r in v.obj("V4")["records"]!!.jsonArray.map{it.jsonObject}){
     if(r.str("direction")=="pc")assertEquals(r.str("record"),keys.send.seal(hex(r.str("frame"))).hex())
     else assertEquals(r.str("frame"),keys.receive.open(hex(r.str("record"))).hex())
    }
   }
  }
 }
 @Test fun rejectsTamperedAndInvalidPoint(){
  val a=v.obj("inputs");val k=v.obj("V1");val x=v.obj("V2")
  val h=RelayHandshake.start(hex(k.str("transportPublic")),hex(k["credentials"]!!.jsonArray.map{it.jsonObject}.first{it.str("name")==x.str("psk")}.str("psk")),1,
    RelayCrypto.privateKey(hex(a.str("phoneEphemeralPrivate"))) to hex(k.str("phoneEphemeralPublic")),a.str("connB64u"),a.str("payload1").encodeToByteArray())
  val m=hex(x.str("message2"));m[m.lastIndex]=(m.last().toInt() xor 1).toByte()
  assertFails{h.finish(m)};assertFails{h.finish(hex(x.str("message2")))}
  assertNull(RelayCrypto.publicKey(ByteArray(65).also{it[0]=4}))
 }
 @Test fun descriptorVectors(){
  val cases=v.obj("V7")
  for(c in cases["valid"]!!.jsonArray.map{it.jsonObject}){
   assertEquals(1,RelayDescriptor.parse(c.str("value")).v)
  }
  assertFails{RelayDescriptor.parse("!!!")}
  val k=v.obj("V1").str("transportPublicB64u");val host=v.obj("V1").str("hostIdB64u")
  assertFails{RelayDescriptor(1,k,host,listOf("evil.example")).validated()}
 }
}
