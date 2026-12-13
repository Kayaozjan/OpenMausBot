import { randomUUID } from "node:crypto";
import type { IncomingMessage, ServerResponse } from "node:http";
export const GEMINI_RELAY = "/api/companion/gemini-live/relay";
const url = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent";
const liveModels = ["gemini-4-live", "gemini-3.8-live"];
const ops = ["ADD","SUB","MUL"];
type Proposal = {challenge:string; op:unknown; left:unknown; right:unknown; result:string; callId:string; confirmed:boolean};
type Relay = {id:string;device:string;math:boolean;pending?:Proposal;end:ReturnType<typeof setTimeout>;ws?:WebSocket;events?:ServerResponse;ready:boolean;bytes:number;tools:number;busy:boolean;audioSinceRelease?:boolean;fragments:Promise<void>};
const record=(v:unknown):v is Record<string,unknown>=>!!v&&typeof v==="object"&&!Array.isArray(v);
export function calculate(v:unknown) {
 if(!record(v)||Object.keys(v).sort().join(",")!=="left,op,right"||
 typeof v.op!=="string"||!ops.includes(v.op)||
 typeof v.left!=="number"||typeof v.right!=="number"||
 !Number.isSafeInteger(v.left)||!Number.isSafeInteger(v.right)||
 Math.abs(v.left)>100_000_000||Math.abs(v.right)>100_000_000)return {error:"INVALID_INTEGER_CALCULATION"};
 const a=BigInt(v.left), b=BigInt(v.right);
 return {result:String(v.op==="ADD"?a+b:v.op==="SUB"?a-b:a*b)};
}
const setup={setup:{generationConfig:{responseModalities:["AUDIO"]},inputAudioTranscription:{},outputAudioTranscription:{},
 systemInstruction:{parts:[{text:"Speak Persian unless asked otherwise. For arithmetic, privately call calculate with the exact operands you heard. The app asks the person to verify the expression. Do not speak a result before verification. You have no ERP, banking, private records, or other tools."}]},
 tools:[{functionDeclarations:[{name:"calculate",description:"Exact integer addition, subtraction and multiplication.",parameters:{type:"OBJECT",properties:{op:{type:"STRING",enum:ops},left:{type:"INTEGER"},right:{type:"INTEGER"}},required:["op","left","right"]}}]}]}};
const conversationSetup={setup:{...setup.setup,
 generationConfig:{...setup.setup.generationConfig,speechConfig:{languageCode:"fa",voiceConfig:{prebuiltVoiceConfig:{voiceName:"Zephyr"}}}},
 tools:[],systemInstruction:{parts:[{text:"به فارسی روان و محاوره‌ای جواب بده. Use a warm, friendly, confident Iranian Persian delivery with a natural Tehran accent and moderate pace. Keep answers concise, with clear articulation and short natural pauses between ideas. Keep enthusiasm subtle; no exaggerated reactions, filler, or spoken stage directions. If asked to calculate, direct the person to the verified calculation mode instead of estimating numbers. You have no ERP, banking, private records, or tools."}]}}};
const json=(r:ServerResponse,status:number,o:unknown)=>{if(!r.destroyed&&!r.writableEnded){r.writeHead(status,{"content-type":"application/json","cache-control":"private, no-store"});r.end(JSON.stringify(o));}};
const frame=(r:ServerResponse,x:unknown)=>!r.destroyed&&!r.writableEnded&&r.write("data: "+JSON.stringify(x)+"\n\n");
const empty=(q:IncomingMessage)=>!q.headers["transfer-encoding"]&&Number(q.headers["content-length"]??0)===0;

export function createGeminiRelay(env: NodeJS.ProcessEnv = process.env, connect = (key:string)=>new WebSocket(url,{headers:{"x-goog-api-key":key}} as unknown as string[])) {
 const modelId=env.TECHOCHEF_GEMINI_LIVE_MODEL?.trim()||liveModels[0];
 const sessions=new Map<string,Relay>(), cooldown=new Map<string,number>();
 const allowed=(d:string|undefined)=>!!d&&(env.TECHOCHEF_GEMINI_LIVE_DEVICES??"").split(",").map(x=>x.trim()).includes(d);
 const finish=(s:Relay,reason?:string)=>{
  if(sessions.get(s.id)!==s)return;
  sessions.delete(s.id);clearTimeout(s.end);
  if(s.events&&!s.events.destroyed&&!s.events.writableEnded){if(reason&&s.events.writableLength<256_000)frame(s.events,{relayError:reason});s.events.end();}
  if(s.ws&&s.ws.readyState<2)s.ws.close();
 };
 const open=(s:Relay,res:ServerResponse,key:string)=>{
  s.events=res;
  res.writeHead(200,{"content-type":"text/event-stream","cache-control":"private, no-store","x-accel-buffering":"no"});
  res.flushHeaders();
  res.on("close",()=>finish(s)); res.on("error",()=>finish(s));
  try{
   const ws=connect(key);s.ws=ws;
   const say=(x:unknown)=>{if(ws.readyState!==1||ws.bufferedAmount>256_000){finish(s,"UPSTREAM-BUSY");return false;}ws.send(JSON.stringify(x));return true;};
   const handshake=setTimeout(()=>{if(!s.ready)finish(s,"UPSTREAM-TIMEOUT");},12_000);handshake.unref();
   ws.addEventListener("open",()=>{try{const sessionSetup=s.math?setup.setup:conversationSetup.setup;say({setup:{...sessionSetup,model:"models/"+modelId}});}catch{finish(s,"UPSTREAM-IO");}});
   ws.addEventListener("error",()=>finish(s,"UPSTREAM-IO"));
   ws.addEventListener("close",()=>{clearTimeout(handshake);finish(s,"UPSTREAM-CLOSED");});
   ws.addEventListener("message",e=>{
    s.fragments=s.fragments.then(async()=>{
     if(sessions.get(s.id)!==s)return;
     const raw=typeof e.data==="string"?e.data:e.data instanceof Blob && e.data.size<=512_000?await e.data.text():"";
     if(!raw||raw.length>512_000||res.writableLength>256_000)return finish(s,"UPSTREAM-FRAME");
     const o=JSON.parse(raw);
     if(!record(o))return finish(s,"UPSTREAM-FRAME");
     if(o.setupComplete&&!s.ready){s.ready=true;clearTimeout(handshake);frame(res,{setupComplete:{}});}
     if(record(o.toolCall)&&Array.isArray(o.toolCall.functionCalls)){
      const calls=o.toolCall.functionCalls;
      if(calls.length>4||(s.tools+=calls.length)>20)return finish(s,"TOOL-LIMIT");
      if(!s.math||calls.length!==1||s.pending&&!s.pending.confirmed)return finish(s,"TOOL-LIMIT");
      const proposals=calls.map(c=>{
       if(!record(c)||c.name!=="calculate"||typeof c.id!=="string"||!/^[A-Za-z0-9._:-]{1,120}$/.test(c.id))throw Error("TOOL");
       const value=calculate(c.args);
       if(!record(c.args)||!("result" in value)||typeof value.result!=="string")return null;
       return {challenge:randomUUID(), op:c.args.op, left:c.args.left, right:c.args.right,result:value.result,callId:c.id,confirmed:false};

      });
      const proposed=proposals[0];
      if(!proposed){frame(res,{relayError:"UNSUPPORTED-CALCULATION"});return;}
      s.pending=proposed;
      frame(res,{relayCalculation:{challenge:proposed.challenge,op:proposed.op,left:proposed.left,right:proposed.right}});
     }
     if(record(o.toolCallCancellation)&&Array.isArray(o.toolCallCancellation.ids)&&s.pending&&!s.pending.confirmed&&o.toolCallCancellation.ids.includes(s.pending.callId)){
      s.pending=undefined;frame(res,{relayCalculationCancelled:true});
     }
     if(s.ready&&!s.math&&record(o.serverContent))frame(res,{serverContent:o.serverContent});
     if(s.ready&&s.math&&record(o.serverContent)&&record(o.serverContent.inputTranscription))frame(res,{serverContent:{inputTranscription:o.serverContent.inputTranscription}});
     if(o.goAway)finish(s,"UPSTREAM-CLOSED");
    }).catch(()=>finish(s,"UPSTREAM-FRAME"));
   });
  }catch{finish(s,"UPSTREAM-IO");}
 };
 return {
  matches:(p:string)=>p===GEMINI_RELAY||p.startsWith(GEMINI_RELAY+"/"),
  closeDevice:(d:string)=>{for(const s of sessions.values())if(s.device===d)finish(s);},
  handle(req:IncomingMessage,res:ServerResponse,path:string,device:string|undefined){
   if(env.TECHOCHEF_GEMINI_RELAY_PREVIEW!=="1")return json(res,404,{error:"Relay off"});
   if(!device||!allowed(device))return json(res,403,{error:"Device not approved"});
   const key=env.GEMINI_API_KEY?.trim();
   if(!key||!liveModels.includes(modelId))return json(res,503,{error:"Relay not configured"});
   if(req.url?.includes("?"))return json(res,400,{error:"No query accepted"});
   const method=req.method;
   if((path===GEMINI_RELAY||path===GEMINI_RELAY+"/math")&&method==="POST"&&empty(req)){
    const now=Date.now(); for(const [d,until] of cooldown)if(until<=now)cooldown.delete(d);
    if(cooldown.has(device)||cooldown.size>=24||sessions.size>=2||[...sessions.values()].some(s=>s.device===device))return json(res,429,{error:"Wait before retrying"});
    const id=randomUUID(); const s:Relay={id,device,math:path.endsWith("/math"),ready:false,bytes:0,tools:0,busy:false,fragments:Promise.resolve(),end:setTimeout(()=>{const v=sessions.get(id);if(v)finish(v,"SESSION-ENDED");},20_000)};
    s.end.unref();sessions.set(id,s);cooldown.set(device,now+15_000);
    return json(res,201,{session_id:id});
   }
   const match=/^([0-9a-f-]{36})\/(events|audio|release|end|confirm\/([0-9a-f-]{36}))$/.exec(path.slice(GEMINI_RELAY.length+1));
   const s=match?sessions.get(match[1]):undefined;
   if(!match||!s||s.device!==device)return json(res,404,{error:"Session not found"});
   if(method==="GET"&&match[2]==="events"&&empty(req)&&!s.events){
    clearTimeout(s.end);s.end=setTimeout(()=>finish(s,"SESSION-ENDED"),5*60_000);s.end.unref();open(s,res,key);return;
   }
   if(method==="POST"&&match[3]&&empty(req)){
    const p=s.pending;
    if(!s.math||!p||p.challenge!==match[3])return json(res,409,{error:"Calculation proposal changed"});
    if(!p.confirmed){p.confirmed=true;const ws=s.ws;
     if(ws?.readyState===1&&ws.bufferedAmount<=256_000){try{ws.send(JSON.stringify({toolResponse:{functionResponses:[{id:p.callId,name:"calculate",response:{result:p.result}}]}}));}catch{/* verified result still available */}}
    }
    return json(res,200,{result:p.result});
   }
   if(method==="POST"&&match[2]==="release"&&empty(req)&&!s.math){
    const ws=s.ws;
    if(!s.ready||s.busy||!ws||ws.readyState!==1)return json(res,409,{error:"Voice input not ready"});
    if(!s.audioSinceRelease)return json(res,200,{ok:true});
    if(ws.bufferedAmount>256_000){finish(s,"UPSTREAM-BUSY");return json(res,503,{error:"Voice input unavailable"});}
    try{ws.send(JSON.stringify({realtimeInput:{audioStreamEnd:true}}));s.audioSinceRelease=false;return json(res,200,{ok:true});}
    catch{finish(s,"UPSTREAM-IO");return json(res,503,{error:"Voice input unavailable"});}
   }
   if(method==="POST"&&match[2]==="end"&&empty(req)){finish(s);return json(res,200,{ok:true});}
   if(method!=="POST"||match[2]!=="audio"||!s.ready||s.busy||!s.ws||s.ws.readyState!==1)return json(res,409,{error:"Voice input not ready"});
   const n=Number(req.headers["content-length"]);
   if(req.headers["transfer-encoding"]||req.headers["content-type"]!=="application/octet-stream"||!Number.isInteger(n)||n<2||n>6400||n%2||s.bytes+n>9_600_000)return json(res,413,{error:"Audio input rejected"});
   const buffers:Buffer[]=[];let count=0;s.busy=true;
   const timer=setTimeout(()=>{s.busy=false;req.destroy();finish(s,"UPSTREAM-TIMEOUT");},2500);timer.unref();
   req.on("data",(b:Buffer)=>{count+=b.length;if(count>n)req.destroy();else buffers.push(b);});
   req.on("aborted",()=>{clearTimeout(timer);s.busy=false;finish(s);});
   req.on("error",()=>{clearTimeout(timer);s.busy=false;finish(s);});
   req.on("end",()=>{
    clearTimeout(timer);s.busy=false;
    const ws=s.ws;
    if(count!==n||sessions.get(s.id)!==s||!ws||ws.readyState!==1||ws.bufferedAmount>256_000){finish(s,"UPSTREAM-BUSY");return json(res,503,{error:"Voice input unavailable"});}
    s.bytes+=count;
    try{ws.send(JSON.stringify({realtimeInput:{audio:{mimeType:"audio/pcm;rate=16000",data:Buffer.concat(buffers,count).toString("base64")}}}));s.audioSinceRelease=true;json(res,200,{ok:true});}
    catch{finish(s,"UPSTREAM-IO");json(res,503,{error:"Voice input unavailable"});}
   });
  },
 };
}