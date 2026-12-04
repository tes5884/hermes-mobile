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

## Not tested on a device
- Real WebRTC with the vendor (no key yet), echo cancellation on speaker, Bluetooth routing under WebRTC.
