# GPT-Live call: design notes (t_d514f3da)

Branch botapp/p19-gpt-live from vc100 head f363a28. Built as vc101 (0.4.0-beta.25).
Server (Otto, t_c87fe66e, 12-04): ezra has voice_chat_mode: gpt-live; available=false until Tzvi puts
OPENAI_API_KEY in ezra's profile .env. No APK change needed when it flips.

## Server contract (upstream, read 2026-12-04, hermes-agent a6d60eda2a)
- GET  /api/audio/voice-live/status?profile=P -> {ok, mode: chained|gpt-live, available, reason, model, voice}. Non-secret.
- POST /api/audio/voice-live/session?profile=P {sdp, history} -> {ok, session:{id}, transport:{type:webrtc, sdp}}.
  503 = no key, 502 = vendor refused. The route checks ONLY the key, not voice_chat_mode.
- Data channel "oai-events": session.started, input/output_transcript.delta, session.delegation.created, error,
  session.closed; out: session.commentary.append (<=1400), session.thinking.append, input_audio.mute/unmute, session.close.
- Delegation -> prompt.submit surface "voice-live" + voice_context (<=6000). No voice_turn.

## What the app does (vc101)
- data/VoiceLiveRules.kt: status parse, events, delegationPrompt, chunking, history seed, client events.
  Gate = VoiceLive.useLive(status): available && mode == gpt-live. ONE line (`requireMode`) to gate on the key alone.
- data/VoiceLiveLoop.kt: pure state machine (phases reuse VoiceCallLoop.Phase; same call screen).
- features/VoiceLiveEngine.kt: stream-webrtc-android 1.3.10, JavaAudioDeviceModule, one rtc thread.
- features/CallAudio.kt: focus + routing extracted from VoiceCallEngine; both engines use it.
- VM: startCall -> status (4 s) -> placeCall(live). LIVE_UNAVAILABLE (start failed) -> placeCall(chained) + snackbar.
- OutboxEntry.voiceContext: memory only (not encoded).
- APK: abiFilters arm64-v8a + armeabi-v7a (WebRTC .so is ~12 MB/ABI).

## Closing the vendor session (Shomer t_c6a25317 fixes, card t_9d2130f3)
- data/LiveSession.kt (pure, LiveSessionTest with a dummy transport) owns offer -> request -> answer -> open -> close.
  Runs on the engine's own scope (SupervisorJob + Main), so a hung-up call still finishes closing.
- A hang-up while the POST is in flight does NOT abandon it: the answer is applied with mic + voice off, the
  channel opens, session.close goes out, session.closed is awaited, then dispose.
- Close = send (DataChannel.send's boolean) + wait <=5 s for session.closed. Outcome: Confirmed(reason, usage) /
  NoSession (hung up before the POST, or a 4xx/502/503 from the dashboard) / Unconfirmed(code). Unconfirmed ->
  Log.w(code) + snackbar call_live_close_unconfirmed. Never the session id.
- Residual (needs the server, i.e. Ezra/Otto, upstream): app killed / network gone while the POST is out or before
  session.closed. Vendor docs (live-conversations "Usage and graceful close") list reasons expired /
  connection_lost / remote_hangup, so a dropped connection ends the session, but a session that NEVER connects is
  not documented. Server-side options: on client disconnect during create, close it via the sideband
  (wss .../v1/live/sessions/{id}/attach + session.close, documented for WebRTC) or POST /v1/live/sessions/{id}/hangup
  (documented "End a SIP call"; WebRTC unverified); plus a close-by-id route for the app's Unconfirmed case.

## Not tested on a device
- Real WebRTC with the vendor (no key yet), echo cancellation on speaker, Bluetooth routing under WebRTC.
