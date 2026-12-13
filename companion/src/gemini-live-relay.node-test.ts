import assert from "node:assert/strict";
import {createServer} from "node:http";
import test from "node:test";
import {calculate,createGeminiRelay,GEMINI_RELAY} from "./gemini-live-relay.ts";
test("arithmetic is exact and rejects model-supplied code and unsafe operands",()=>{
 assert.deepEqual(calculate({op:"MUL",left:100000000,right:99999999}),{result:"9999999900000000"});
 assert.deepEqual(calculate({op:"SUB",left:4,right:7}),{result:"-3"});
 for(const a of [{op:"DIV",left:1,right:0},{op:"ADD",left:0.1,right:0.2},{op:"MUL",left:1,right:2,payload:"abc"},{op:"ADD",left:1e10,right:2}]) assert("error" in calculate(a));
});
class Fake extends EventTarget {
 readyState=1; bufferedAmount=0; sent:Record<string, unknown>[]=[];
 send(s:string){this.sent.push(JSON.parse(s));}
 close(){this.readyState=3;this.dispatchEvent(new Event("close"));}
 message(v:unknown){this.dispatchEvent(new MessageEvent("message",{data:JSON.stringify(v)}));}
}
test("paired ownership, bounded audio, no unconfirmed numerical reply, exact replay",async t=>{
 const fake=new Fake();
 const relay=createGeminiRelay({TECHOCHEF_GEMINI_RELAY_PREVIEW:"1",TECHOCHEF_GEMINI_LIVE_DEVICES:"a,b",TECHOCHEF_GEMINI_LIVE_MODEL:"gemini-3.8-live",GEMINI_API_KEY:"fake-key"},k=>{assert.equal(k,"fake-key");setTimeout(()=>{fake.dispatchEvent(new Event("open"));fake.message({setupComplete:{}});},15);return fake as unknown as WebSocket;});
 const server=createServer((q,s)=>relay.handle(q,s,q.url!,q.headers.device as string|undefined));
 await new Promise<void>(r=>server.listen(0,"127.0.0.1",r));t.after(()=>{server.closeAllConnections();server.close();});
 const a=server.address();assert(a&&typeof a!=="string");
 const base="http://127.0.0.1:"+a.port+GEMINI_RELAY;
 const request=(suffix:string,method:string,device:string,body?:Uint8Array)=>fetch(base+suffix,{method,headers:body?{device,"content-type":"application/octet-stream"}:{device},body,signal:AbortSignal.timeout(3000)});
 assert.equal((await request("/math","POST","no")).status,403);
 const grant=await request("/math","POST","a");assert.equal(grant.status,201);const {session_id:id}=await grant.json();
 assert.equal((await request("/"+id+"/events","GET","b")).status,404);
 assert.equal((await request("","POST","a")).status,429);
 const stream=await request("/"+id+"/events","GET","a");assert.equal(stream.status,200); const rd=stream.body!.getReader();
 const read=async()=>new TextDecoder().decode((await rd.read()).value);
 assert.match(await read(),/setupComplete/);
 assert.equal((fake.sent[0]?.setup as {model:string}).model,"models/gemini-3.8-live");
 assert.equal((await request("/"+id+"/audio","POST","a",new Uint8Array(6401))).status,413);
 assert.equal((await request("/"+id+"/audio","POST","a",new Uint8Array(3200))).status,200);
 fake.message({serverContent:{outputTranscription:{text:"UNVERIFIED"},modelTurn:{parts:[{inlineData:{data:"AAAA"}}]}}});
 fake.message({toolCall:{functionCalls:[{id:"f-1",name:"calculate",args:{op:"MUL",left:37,right:24}}]}});
 const raw=await read();assert(!raw.includes("UNVERIFIED"));
 const proposal=JSON.parse(raw.trim().slice(6));
 assert.deepEqual([proposal.relayCalculation.op,proposal.relayCalculation.left,proposal.relayCalculation.right],["MUL",37,24]);
 assert.equal(proposal.relayCalculation.result,undefined);
 const c="/"+id+"/confirm/"+proposal.relayCalculation.challenge;
 assert.equal((await request(c,"POST","b")).status,404);
 assert.equal(fake.sent.some(x=>x.toolResponse),false);
 assert.deepEqual(await (await request(c,"POST","a")).json(),{result:"888"});
 assert.deepEqual(await (await request(c,"POST","a")).json(),{result:"888"});
 assert.equal(fake.sent.filter(x=>x.toolResponse).length,1);
 relay.closeDevice("a");assert.equal((await rd.read()).done,true);
});


test("conversation sets the Persian Zephyr profile and exposes no tools",async t=>{
 const fake=new Fake();
 const relay=createGeminiRelay({TECHOCHEF_GEMINI_RELAY_PREVIEW:"1",TECHOCHEF_GEMINI_LIVE_DEVICES:"a",GEMINI_API_KEY:"fake-key"},()=>{setTimeout(()=>{fake.dispatchEvent(new Event("open"));fake.message({setupComplete:{}});},15);return fake as unknown as WebSocket;});
 const server=createServer((q,s)=>relay.handle(q,s,q.url!,q.headers.device as string|undefined));
 await new Promise<void>(r=>server.listen(0,"127.0.0.1",r));t.after(()=>{server.closeAllConnections();server.close();});
 const a=server.address();assert(a&&typeof a!=="string");
 const base="http://127.0.0.1:"+a.port+GEMINI_RELAY;
 const options={headers:{device:"a"},signal:AbortSignal.timeout(3000)};
 const grant=await fetch(base,{...options,method:"POST"});assert.equal(grant.status,201);
 const {session_id:id}=await grant.json();
 const stream=await fetch(base+"/"+id+"/events",options);
 const rd=stream.body!.getReader();
 assert.match(new TextDecoder().decode((await rd.read()).value),/setupComplete/);
 const init=fake.sent[0]?.setup as {model:string;generationConfig:{speechConfig:unknown};tools:unknown;systemInstruction:{parts:{text:string}[]}};
 assert.equal(init.model,"models/gemini-4-live");
 assert.deepEqual(init.generationConfig.speechConfig,{languageCode:"fa",voiceConfig:{prebuiltVoiceConfig:{voiceName:"Zephyr"}}});
 assert.deepEqual(init.tools,[]);
 const root=base+"/"+id; const empty={...options,method:"POST"};
 assert.equal((await fetch(root+"/release",{...empty,headers:{device:"no"}})).status,403);
 assert.equal((await fetch(root+"/release",empty)).status,200);
 assert.equal(fake.sent.length,1,"empty release does not reach Google");
 const pcm={...empty,headers:{...options.headers,"content-type":"application/octet-stream"},body:new Uint8Array(3200)};
 for(let i=0;i<2;i++){
  assert.equal((await fetch(root+"/audio",pcm)).status,200);
  assert.equal((await fetch(root+"/release",empty)).status,200);
  assert.equal((await fetch(root+"/release",empty)).status,200);
 }
 const frames=fake.sent.slice(1).map(x=>x.realtimeInput as Record<string,unknown>);
 assert.deepEqual(frames.map(x=> x.audio ? "audio":x.audioStreamEnd),["audio",true,"audio",true]);
 assert.match(init.systemInstruction.parts[0].text,/verified calculation mode/);
 relay.closeDevice("a");
});