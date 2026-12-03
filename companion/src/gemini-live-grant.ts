import { randomUUID } from "node:crypto";

export const GEMINI_LIVE_GRANT = "/api/companion/gemini-live/grant";
const model = "models/gemini-4-live";
const socket = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContentConstrained";
const fail = (status: number, error: string) => ({ status, body: { error } });

export function createGeminiLiveGrantIssuer(env: NodeJS.ProcessEnv = process.env, request: typeof fetch = fetch, now = Date.now) {
  const expiry = new Map<string, number>();
  let inFlight = 0;
  return async (deviceId: string | undefined) => {
    if (env.TECHOCHEF_GEMINI_LIVE_PREVIEW !== "1") return fail(404, "Gemini Live preview is off");
    const approved = (env.TECHOCHEF_GEMINI_LIVE_DEVICES ?? "").split(",").map(x => x.trim());
    if (!deviceId || !approved.includes(deviceId)) return fail(403, "Gemini Live is not enabled for this device");
    const key = env.GEMINI_API_KEY?.trim();
    if (!key) return fail(503, "Gemini Live is not configured on the computer");
    const started = now();
    for (const [id, until] of expiry) if (until <= started) expiry.delete(id);
    if (expiry.has(deviceId) || expiry.size >= 24 || inFlight >= 2) return fail(429, "Try again in a minute");
    expiry.set(deviceId, started + 60_000);
    inFlight++;
    const openUntil = new Date(started + 50_000).toISOString();
    try {
      const result = await request("https://generativelanguage.googleapis.com/v1beta/auth_tokens", {
        method: "POST",
        headers: { "content-type": "application/json", "x-goog-api-key": key },
        redirect: "error", signal: AbortSignal.timeout(10_000),
        body: JSON.stringify({
          uses: 1, expireTime: new Date(started + 6 * 60_000).toISOString(), newSessionExpireTime: openUntil,
          bidiGenerateContentSetup: {
            model, generationConfig: { responseModalities: ["AUDIO"] },
            sessionResumption: {}, inputAudioTranscription: {}, outputAudioTranscription: {},
            systemInstruction: { parts: [{ text: "Prefer spoken Persian. Do not claim access to orders, payments, inventory, or private records." }] },
          },
        }),
      });
      if (!result.ok || !result.body) {
        await result.body?.cancel();
        return fail(502, "Gemini Live could not issue a session");
      }
      const reader = result.body.getReader();
      const decode = new TextDecoder();
      let count = 0, raw = "";
      try {
        for (;;) {
          const { done, value } = await reader.read();
          if (done) break;
          count += value.byteLength;
          if (count > 16_384) {
            await reader.cancel();
            return fail(502, "Gemini Live session unavailable");
          }
          raw += decode.decode(value, { stream: true });
        }
        raw += decode.decode();
      } finally { reader.releaseLock(); }
      if (now() >= Date.parse(openUntil)) return fail(502, "Gemini Live session unavailable");
      const data = JSON.parse(raw) as { name?: unknown };
      if (typeof data.name !== "string" || !/^auth_tokens\/[A-Za-z0-9_.-]{1,512}$/.test(data.name))
        return fail(502, "Gemini Live session unavailable");
      return { status: 201, body: { session_id: randomUUID(), token: data.name, ws_url: socket, model, expires_at: openUntil } };
    } catch { return fail(502, "Gemini Live could not issue a session"); }
    finally { inFlight--; }
  };
}
