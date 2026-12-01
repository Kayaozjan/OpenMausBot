# Gemini Live integration contract — MausBot Preview
Verified 2026-12-01 against official Google documentation.
Sources:
https://ai.google.dev/gemini-api/docs/live
https://ai.google.dev/gemini-api/docs/live-api/get-started-websocket
https://ai.google.dev/gemini-api/docs/live-api/ephemeral-tokens

Implementation decisions: keep the existing authenticated Relay and ERP permission boundary. Do not embed a provider API key in the APK. Backend issues a short-lived, restricted session grant; Android opens the constrained WSS connection only after grant validation. Model must be configurable.
Audio: signed little-endian mono PCM16 at 16000 Hz capture and 24000 Hz playback. Wait for setupComplete before streaming; bound queues; discard obsolete callbacks and playback on interruption. Release microphone, playback and socket on cancellation or lifecycle stop.
Offline acceptance: use synthetic grants and a local fake transport, never pretend fake provider responses are live ERP data. Check setup, PCM encoding/decoding, interrupted playback, disconnect/reconnect, duplicate callbacks, permission denied and cancellation. Existing authenticated read-only ERP interface must remain enforced. No device actuation or financial writes.
Real Gemini acceptance requires valid server-side credentials and a real provider session. Until then explicitly report unconfigured; keep existing voice fallback. No production deployment.
