# Moonshot Realtime

This directory contains the standalone Android voice client and its diagnostic variants. The parent project preserves the earlier Android wake checkpoint. Check out a version tag and use this directory as the Gradle project.

## Source checkpoint · 20 December 2026

- `realtime-2026-12-20-log` reconstructs the earlier request-journal version from the saved relay source and startup prompt. Its reference device APK had SHA-256 `07C110ACCB94A91B87365C24EFB8896F12B6405AD2BEAF068B51F3BD08E97D64`. The reconstruction has not been tested for binary equivalence.

The live build uses `ORG_GRADLE_PROJECT_liveRelay=true` with `Build-Alexa40.ps1 -Threshold 70 -FastSearch`. The scripts expect an already provisioned local ARM64 runtime, Android SDK, Gradle, and staged Alexa assets from the sibling DSP project. The device-specific assets, signed binaries, authentication state, recordings and research logs stay local. This is a source checkpoint and requires those local inputs to rebuild.

The request journal contains conversation text. Use the app to inspect or clear it. Keep exports outside source control.
