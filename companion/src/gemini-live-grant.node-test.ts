import test from "node:test";
import assert from "node:assert/strict";
import { createGeminiLiveGrantIssuer } from "./gemini-live-grant.ts";
const env = { TECHOCHEF_GEMINI_LIVE_PREVIEW: "1", TECHOCHEF_GEMINI_LIVE_DEVICES: "preview-device", GEMINI_API_KEY: "test-key-not-real" };

test("off, unauthorized, or missing key never reach Google", async () => {
  let calls = 0;
  const unexpected = () => { calls++; throw new Error("unexpected network"); };
  assert.equal((await createGeminiLiveGrantIssuer({}, unexpected)("preview-device")).status, 404);
  assert.equal((await createGeminiLiveGrantIssuer(env, unexpected)(undefined)).status, 403);
  assert.equal((await createGeminiLiveGrantIssuer(env, unexpected)("another-device")).status, 403);
  assert.equal((await createGeminiLiveGrantIssuer({...env, GEMINI_API_KEY: ""}, unexpected)("preview-device")).status, 503);
  assert.equal(calls, 0);
});

test("restricted single-use session, no API key in response, and rate limit", async () => {
  const request: typeof fetch = async (url, opts) => {
    assert.equal(url, "https://generativelanguage.googleapis.com/v1beta/auth_tokens");
    assert.equal(opts?.redirect, "error");
    assert.equal(new Headers(opts?.headers).get("x-goog-api-key"), env.GEMINI_API_KEY);
    const body = JSON.parse(String(opts?.body));
    assert.equal(body.uses, 1);
    assert.deepEqual(body.bidiGenerateContentSetup.generationConfig.responseModalities, ["AUDIO"]);
    assert.equal(body.bidiGenerateContentSetup.model, "models/gemini-4-live");
    assert.equal(body.bidiGenerateContentSetup.tools, undefined);
    assert.ok(Date.parse(body.newSessionExpireTime) < Date.parse(body.expireTime));
    return Response.json({ name: "auth_tokens/synthetic" });
  };
  const issue = createGeminiLiveGrantIssuer(env, request, () => 1_800_000_000_000);
  const grant = await issue("preview-device");
  assert.equal(grant.status, 201);
  assert.match(JSON.stringify(grant.body), /auth_tokens\/synthetic/);
  assert.doesNotMatch(JSON.stringify(grant), /test-key-not-real/);
  assert.equal((await issue("preview-device")).status, 429);
});

test("provider failures, oversize output, and invalid grants are sanitized", async () => {
  for (const response of [new Response("test-key-not-real", { status: 403 }), Response.json({ name: "wrong-secret" }), new Response("x".repeat(20000))]) {
    const result = await createGeminiLiveGrantIssuer(env, async () => response)("preview-device");
    assert.equal(result.status, 502);
    assert.doesNotMatch(JSON.stringify(result), /secret|test-key/);
  }
});
