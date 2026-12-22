# Progress

## What Changed
- 2026-12-22: 0.13.0 adds the on-device bilingual neural reranker (`reranker.bin`), upgraded decoder and tap geometry, cross-thread KV/context cache sharing, and battery drain fixes across polling, IME lifecycle, theming, offline ASR, and NLP (#30, #31).
- 2026-11-17: 0.12.1 keeps the bottom key row above Android's hide-keyboard arrow and keyboard switcher on phones that report too little space for them, such as some Motorola phones with Android 15 (#28, #29).
- 2026-11-08: 0.12.0 ships the n-gram prediction and autocorrect engine for English, Dutch and Dutch with English (#27). Phone benchmark: 1.33x Gboard keystroke savings and 0.43x Gboard word error rate after typos. [Decisions](../projects/autocorrect-engine/decisions.md).
- 2026-10-29: 0.11.0 ships the minimal redesign of settings and keyboard (#24), the English-only UI, voice-bar rewrite and language buttons, and reorganized AI settings (#23). Wear OS support is removed. [Minimal redesign delivery](../projects/minimal-redesign/).
- 2026-10-03: 0.10.0 lets public arm64 installs with a 64-bit process download and activate Orukeet. The owner chose to ship before the physical phone gates were measured. [Decision](../projects/orukeet-offline-dictation/decisions.md).
- 2026-09-17: The recovered internal build reopens the existing onboarding flow once after updating, preserving other preferences. [Setup verification](../projects/ownkey-brand-system-refresh/updates/2026-09-17-reopen-setup.md).
- 2026-09-17: Recovered the uncommitted Orukeet integration and combined it with saved-voice persistence recovery on `fix/saved-voices-orukeet`. [Validation and internal APK handoff](../projects/voice-prompt-rewrite/updates/2026-09-17-orukeet-reconciliation.md).
- 2026-09-15: Orukeet local dictation implemented for internal builds, including model downloads, explicit activation, session snapshots, local instruction transcription and separate inference process. [Delivery evidence](../projects/orukeet-offline-dictation/research/implementation-verification.md) records checks and remaining public-release gates.
- Context pack refreshed on 2026-06-02 to match current Ownkey direction instead of the older typing-speed-only scope.
- Brand refresh shipped in commit `7ca917ec` (`Complete Ownkey brand refresh`).
- Default keyboard theme accent updated to `#f56c1e` in commit `eb241853` (`Set Ownkey keyboard theme orange`).
- AI settings refresh shipped in commit `df6657e0` (`Refresh Ownkey AI settings`).
- Play Store USP working list added in `play-store-usps.md`.

## Current Product State
- Settings home starts with an `AI` card that shows what dictation and rewrite use, with a dot when setup is missing.
- AI settings group the dictation choice and personal dictionary, the on-device model, cloud dictation, then rewrite. Each group names the host that receives its data.
- Rewrite provider presets exist for OpenAI Responses, OpenAI Chat Completions, Anthropic, Mistral, OpenRouter, and Other / Custom.
- Rewrite client handles OpenAI Responses, Anthropic Messages, and chat-completions-shaped providers separately.
- Default rewrite provider is OpenRouter with model setting `meta/muse-spark-1.1`.
- Existing installations preserve their dictation route. Since 0.10.0, public arm64 installs with a 64-bit process can explicitly download and activate Orukeet, as internal builds already could. Phone qualification is still open.
- Store icon and feature graphic were refreshed during the brand pass.

## Latest Validation
- `:app:compileDebugKotlin`
- `:app:compileReleaseKotlin`
- `:app:assembleRelease`
- `git diff --check`
- stale visible Voxtral umbrella label scan
- APK badging
- `bash .agents/scripts/pm/validate.sh` / `delano validate`

## What Is Next
- Review and choose the final Google Play USP angle from `play-store-usps.md`.
- Update Fastlane Play Store metadata only after Bart approves the copy direction.
- Complete Orukeet physical arm64 accuracy/performance/accessibility and older-API transfer validation. Public download already shipped in 0.10.0, so the results now set the supported-device policy and may restrict availability again.
- Consider renaming internal `voxtral` package/settings identifiers later if the user-facing AI naming sticks and the churn is worth it.

## Remaining Risks
- Play Store copy must not overclaim privacy or hosted AI functionality.
- Default model names can age quickly; verify provider docs before release-facing copy that mentions specific model names.
- AI settings and Orukeet activation were visually verified on API 36 emulators; physical layout/accessibility coverage remains pending.
