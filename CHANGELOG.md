# Changelog

This file lists notable changes to Ownkey Keyboard. Version numbers match the [GitHub releases](https://github.com/MajesteitBart/ownkey-keyboard/releases). Ownkey is a fork of FlorisBoard 0.6.0-alpha02. For changes before the fork, see [FlorisBoard's releases](https://github.com/florisboard/florisboard/releases).

## 0.13.0 (2026-12-22)

Version code 129.

### Added
- On-device bilingual neural reranker (`reranker.bin`) for English and Dutch next-word predictions, completions, and autocorrect ([#31](https://github.com/MajesteitBart/ownkey-keyboard/pull/31)). The compact INT8 model is memory-mapped directly from the app file without internet access and shares its recent sentence cache across background threads so typing stays fast.

### Changed
- Upgraded the n-gram decoder, tap geometry tracking, missed-space splitting, and personal phrase indexing for faster, more accurate suggestions ([#31](https://github.com/MajesteitBart/ownkey-keyboard/pull/31)).
- The app is slightly larger, about 113 MB on arm64 phones, because it bundles the uncompressed bilingual neural reranker alongside the English and Dutch n-gram models ([#31](https://github.com/MajesteitBart/ownkey-keyboard/pull/31)).

### Fixed
- Major battery drain fixes across Settings, Setup, keyboard lifecycle, theming, voice dictation, and prediction ([#30](https://github.com/MajesteitBart/ownkey-keyboard/pull/30), [#31](https://github.com/MajesteitBart/ownkey-keyboard/pull/31)): stopped background polling after opening Settings or Setup, paused Compose work while the keyboard is hidden, removed unused cursor update requests and per-word toolbar disk writes, batched learned-word saves, stopped idle offline dictation processes, and skipped repeated full-file hashing of verified offline speech models on startup.

## 0.12.1 (2026-11-17)

Version code 128.

### Fixed
- The hide-keyboard arrow and the keyboard switcher that Android shows below the keyboard with gesture navigation no longer cover the bottom key row on phones that report too little space for them, such as some Motorola phones with Android 15 ([#29](https://github.com/MajesteitBart/ownkey-keyboard/pull/29)). Taps at the bottom of keys such as `?123` used to reach the system button instead. The voice-only bar, toasts and the language and toolbar panels keep clear of the buttons too.

## 0.12.0 (2026-11-08)

Version code 127.

### Added
- A new prediction and autocorrect engine for English, Dutch, and Dutch with English ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)). It runs on the device with word statistics for both languages and uses the previous two words, the keys you tapped and where you tapped them. On a test against Gboard on a Galaxy S24, it saved 55% of keystrokes with suggestions (Gboard 42%) and left 0.9% of words wrong after typos (Gboard 2.0%).
- Autocorrect can fix the previous word once the next word makes the mistake clear, such as "ok heb" becoming "ik heb" ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)). Undo restores the word you typed, and words you keep three times are left alone.
- **Additional languages** in the language editor ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)). The Dutch preset adds English, so Dutch and English words are both suggested and corrected on one keyboard.

### Changed
- Chat abbreviations such as "wss", "idd" and "mss" still stay as typed, but "jk" and "ok" can now become "ik" when the sentence clearly means it ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)).
- The app is larger, about 106 MB on arm64 phones, because it now includes the word statistics for English and Dutch ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)). They are read from the app file and use little memory.
- Developer tools can switch between the new engine and the previous ones ([#27](https://github.com/MajesteitBart/ownkey-keyboard/pull/27)).

## 0.11.0 (2026-10-29)

Version code 126.

### Added
- The voice-only bar has a rewrite button and, with more than one keyboard language, a language button ([#23](https://github.com/MajesteitBart/ownkey-keyboard/pull/23)). Rewrite opens the rewrite panel in the full keyboard, and the bar returns when you close the panel or insert the result. The language button shows the active keyboard language and switches to the next one.
- **Privacy & backup** in Settings holds incognito mode, personalized suggestions, Clear learned data, Back up and Restore ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Backup files don't include API keys, so you enter them again after a restore.
- A Dutch preset under **Add language**, which now lists your phone's languages first ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). **Set up another language** opens the manual editor for languages without a preset.
- A **Not now** button on the microphone and notification steps of setup ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)).

### Changed
- Settings and the keyboard have a new, minimal dark design ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Settings uses a black background, grey rounded cards, white buttons and the Inter font. On the keyboard, Enter is no longer orange, keys have no borders or shadows, and the mic is the only key in the accent color. The rewrite panel, the voice-only bar and toasts use the theme's colors.
- Home has 7 rows instead of 11 and starts with an AI card ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). The card shows what dictation and rewrite use, with a dot when something needs setup. Smartbar and Gestures moved to **Keyboard**, Emojis to **Clipboard & emoji**, and the contents of Other to **Privacy & backup** and **About**.
- **Appearance** replaces Theme ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Pick Dark, Light or Auto, Graphite or Black, and one of six accent colors or your own. The mic, the recording ring, the waveform and caps lock use the accent. Graphite is now clearly grey and Black is pure black. The theme manager and editor are under Advanced.
- **Keyboard** settings group layout, keys, toolbar, sound and vibration, and gestures ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Pairs of switches and lists became one choice each, such as Key sounds (Off, Follow phone, Always) and Autocorrect (Off, Gentle, Normal, Strong).
- **Settings → AI** is reorganized ([#23](https://github.com/MajesteitBart/ownkey-keyboard/pull/23), [#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Dictation is one choice between Orukeet, cloud dictation and system voice input, and an option that can't work yet says what is missing. The Orukeet card only manages the model. Rewrite asks for the provider first, then its API key, then the model. Cloud dictation and rewrite name the host that receives your data, for example "Audio goes to api.mistral.ai". Rewrite voices have their own **Rewrite styles** screen.
- A rewrite voice such as Fix grammar now rewrites the whole field when nothing is selected, the same as a spoken instruction ([#23](https://github.com/MajesteitBart/ownkey-keyboard/pull/23)). It used to take only the sentence before the cursor.
- The app is English only ([#23](https://github.com/MajesteitBart/ownkey-keyboard/pull/23)). It used to show a partial Dutch translation on Dutch phones, so screens switched between Dutch and English. Language names, such as the one on the space bar, are now in English too. Keyboard layouts, autocorrect and dictation languages are unaffected. The settings language option is gone.
- New installs show one smartbar row with suggestions and the mic ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Keyboards set to another smartbar layout switch to this one, because the other layouts could hide the mic.
- Settings that did nothing or confused people are hidden, such as key spacing, swipe thresholds, emoji history limits and clipboard sync ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). Their stored values stay. A hidden setting remains visible while it differs from its default, so you can still reset it.
- Developer tools open when you tap the version in **About** seven times ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)).
- The keyboard stops growing with the system font size above 130%, so the keys keep their layout at 200% ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)).

### Removed
- The Wear OS keyboard and **Sync to Wear** in Settings → AI ([#23](https://github.com/MajesteitBart/ownkey-keyboard/pull/23)). The phone app no longer depends on Google Play services for Wear.
- The settings for the launcher icon, the toolbar icon color, size and style, the Follow time theme mode and Orukeet recognition hints ([#24](https://github.com/MajesteitBart/ownkey-keyboard/pull/24)). If you hid the launcher icon, it shows again. Follow time becomes Follow system, toolbar icons follow the keyboard theme, and Orukeet no longer uses your saved words as hints.

## 0.10.0 (2026-10-03)

Version code 125.

### Added
- On-device dictation with Orukeet on 64-bit ARM phones ([#13](https://github.com/MajesteitBart/ownkey-keyboard/pull/13), [#20](https://github.com/MajesteitBart/ownkey-keyboard/pull/20)). Under **Settings → AI**, download the 672 MB model and activate it to dictate Dutch and English without an internet connection or API key. The audio stays on the phone. Words appear in the text field while you talk, and a recording runs until you stop it, with a safety stop after 10 minutes. Voice rewrite can use Orukeet for the spoken instruction; the selected text and the instruction still go to your rewrite provider.

### Known limits
- Orukeet has had little testing on physical phones. Speed and memory use on older or low-memory phones are not measured yet. The download isn't offered on 32-bit phones.

## 0.9.0 (2026-10-03)

Version code 124. It also contains the voice rewrite crash fix from 0.8.1, which was never published on its own.

### Added
- Emoji search ([#21](https://github.com/MajesteitBart/ownkey-keyboard/pull/21)). Tap "Search emoji" in the emoji palette and type a name or keyword in any of your keyboard languages or English. Case and accents don't matter. With Dutch as a keyboard language, "duim" finds 👍 and "hart" finds ❤️. Flags also match their country code. Tap a result to insert it, or press Enter for the best match.
- Dutch emoji names and keywords ([#21](https://github.com/MajesteitBart/ownkey-keyboard/pull/21)).

### Changed
- Emojis are larger ([#21](https://github.com/MajesteitBart/ownkey-keyboard/pull/21)). Most phones show 9 or 10 per row, and the system font size no longer changes them.

### Fixed
- Keywords the old emoji data dropped are back for 91 English, 699 German and 266 Italian emojis, and escaped text such as `&lt;3` reads `<3` again ([#21](https://github.com/MajesteitBart/ownkey-keyboard/pull/21)).
- The keycap emoji #️⃣ is back in the palette ([#21](https://github.com/MajesteitBart/ownkey-keyboard/pull/21)).

### Internal builds only
- Live dictation with Orukeet ([#20](https://github.com/MajesteitBart/ownkey-keyboard/pull/20)). Words appear in the text field while you talk. Only the sentence you're saying can still change, at most its last 12 words, so finished sentences stay put. With TalkBack on, or in fields that can't show text while it's being written, the text goes in when you stop. In a pause the text settles after about two seconds, and after 1.6 seconds of quiet the silence isn't processed.
- Orukeet dictation no longer stops after 30 seconds. A recording runs until you stop it, with a safety stop after 10 minutes ([#20](https://github.com/MajesteitBart/ownkey-keyboard/pull/20)).

## 0.8.1 (2026-10-02)

Version code 123. This version was never published. Its fix ships in 0.9.0.

### Fixed
- Voice rewrite no longer crashes the keyboard when the rewrite provider answers ([#19](https://github.com/MajesteitBart/ownkey-keyboard/pull/19)). The crash hit every voice rewrite that reached the provider, with any dictation provider, including Orukeet.

## 0.8.0 (2026-09-25)

Version code 122.

### Added
- Rebuilt autocorrect for English, Dutch and mixed Dutch and English typing ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)). Typos are fixed on space using key distances, where each tap landed and the previous word. Typos with two wrong letters, missing apostrophes (`dont` becomes "don't") and words typed without a space (`ofthe`) are fixed as well.
- Next-word predictions and context-aware suggestions from English and Dutch word-pair data ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)).
- One Autocorrect strength setting with Gentle, Normal and Strong. It replaces the tuning sliders ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)).
- After a correction, the typed word is the first suggestion and one tap restores it. Words you keep typing stop being corrected ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)).
- Personal dictionary for dictation ([#14](https://github.com/MajesteitBart/ownkey-keyboard/pull/14)). Saved words steer recognition, saved corrections rewrite transcripts, and filler words can be removed. "Fix a word" on the keyboard turns a misheard word into a saved correction.
- Floating split keyboard for tablets ([#16](https://github.com/MajesteitBart/ownkey-keyboard/pull/16)). It has two floating panels, actions above the keys and a background opacity setting.
- Voice-only mode ([#16](https://github.com/MajesteitBart/ownkey-keyboard/pull/16)). A draggable dictation bar replaces the keyboard. Password, incognito and number fields keep the full keyboard.
- Ownkey Signal themes: Graphite, Black and Bone ([#16](https://github.com/MajesteitBart/ownkey-keyboard/pull/16)).

### Changed
- Signal Graphite and Heroicons Mini are the default theme and icon style, unless you picked your own ([#16](https://github.com/MajesteitBart/ownkey-keyboard/pull/16)).
- "Block possibly offensive words" now also keeps words on the reviewed block lists out of autocorrect and next-word predictions ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)).
- Releases contain one APK per processor type instead of a universal APK.

### Fixed
- The autocorrect quick action and settings switch now turn autocorrect on and off ([#17](https://github.com/MajesteitBart/ownkey-keyboard/pull/17)).
- Edited and added rewrite voices no longer reset when settings reload or a backup is restored ([#13](https://github.com/MajesteitBart/ownkey-keyboard/pull/13)).

### Internal builds only
- Orukeet on-device dictation is included in debug and beta builds ([#13](https://github.com/MajesteitBart/ownkey-keyboard/pull/13)). Public releases don't include it yet.

## 0.7.0 (2026-09-09)

Version code 121. The 0.6.1-alpha01 build from the same day was never published.

### Added
- Voice rewrite ([#9](https://github.com/MajesteitBart/ownkey-keyboard/pull/9)). Hold the microphone key, say what to change, and review the result before it replaces your text.
- The mic key gives press and hold haptics and shows a hold ring with a "Hold to rewrite" hint ([#11](https://github.com/MajesteitBart/ownkey-keyboard/pull/11)).

### Changed
- The AI rewrite panel shows one step at a time: choose, record, process, then review and replace ([#10](https://github.com/MajesteitBart/ownkey-keyboard/pull/10)).
- The dictation waveform is a fixed nine-bar mark that shows speech at any microphone volume ([#11](https://github.com/MajesteitBart/ownkey-keyboard/pull/11)).
- Dictation and rewrite requests stop when the keyboard closes. The keyboard no longer samples audio, polls or cleans the clipboard while idle, which saves battery ([#9](https://github.com/MajesteitBart/ownkey-keyboard/pull/9)).

### Fixed
- Dictated text after punctuation gets a space, so it reads "keyboard. When I" instead of "keyboard.When I" ([#10](https://github.com/MajesteitBart/ownkey-keyboard/pull/10)).
- Dictation shows one processing indicator instead of two ([#10](https://github.com/MajesteitBart/ownkey-keyboard/pull/10)).

## 0.6.0 (2026-07-24)

Version name 0.6.0-alpha02, version code 119. This was the first published Ownkey release, and it covers everything since the fork.

### Added
- Voice dictation with Mistral Voxtral as the default, plus a configurable endpoint and model.
- AI rewrite for selected text, with presets for OpenAI, Anthropic, Mistral, OpenRouter and custom OpenAI-compatible endpoints. Rewrite voices include Improve writing, Fix grammar, Make shorter, Rewrite in Dutch and Plainspoken, and you can add your own.
- **Settings → AI** configures dictation and rewrite in one place.
- English and Dutch frequency dictionaries for suggestions.
- Autocorrect recovery. One tap undoes the last correction, backspace restores the typed word, and a correction you reverted isn't repeated. Autocorrect also adjusts per app.
- On-device next-word learning from your own typing, with a toggle and a "Clear learned data" action. Email addresses you type are offered again in email fields. Learning is skipped in incognito mode and password fields.
- Split keyboard for unfolded foldables and tablets, with never, automatic and always modes and an adjustable gap.
- Ownkey Liquid Glass theme and Glass presets, four icon packages and a live accent color.
- Direct numeric keypad shortcut from the ?123 key.
- Wear OS keyboard with dictation.

### Changed
- Renamed to Ownkey Keyboard with package name `nl.bartvandermeeren.ownkey`.
- Auto-space after punctuation waits until the next word starts. This no longer breaks URLs, email addresses and decimals.

### Fixed
- An out-of-memory crash at startup while building the typo index.

### Security
- API keys are stored in Android Keystore-backed encrypted storage. The dictation key is removed from settings backups.
