# Moonshot Realtime

This directory contains the standalone Android voice client and its diagnostic variants. The parent project preserves the earlier Android wake checkpoint. Check out a version tag and use this directory as the Gradle project.

## Source checkpoint · 20 December 2026

- `realtime-2026-12-20-log` reconstructs the earlier request-journal version from the saved relay source and startup prompt. Its reference device APK had SHA-256 `07C110ACCB94A91B87365C24EFB8896F12B6405AD2BEAF068B51F3BD08E97D64`. The reconstruction has not been tested for binary equivalence.

The live build uses `ORG_GRADLE_PROJECT_liveRelay=true` with `Build-Alexa40.ps1 -Threshold 70 -FastSearch`. The scripts expect an already provisioned local ARM64 runtime, Android SDK, Gradle, and staged Alexa assets from the sibling DSP project. The device-specific assets, signed binaries, authentication state, recordings and research logs stay local. This is a source checkpoint and requires those local inputs to rebuild.

The request journal contains conversation text. Use the app to inspect or clear it. Keep exports outside source control.

## Local routing update

- `realtime-2026-12-20-router` includes the local lookup rules, transcript replay tests and the revised GPT-Live instructions. The installed test APK had SHA-256 `C8B3C5A2601A336D34D31EBF408B783819AEA7145728051D32773F391921017A`.

The routing replay uses a private call fixture and a mock App Server. Run `node tests/routing/replay.mjs <path-to-original-jsonl>` with JDK 17. Its assertions target the original test conversation. It writes a local replay summary beside the input.
