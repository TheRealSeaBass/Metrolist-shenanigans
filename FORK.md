# Metrolist fork

This repository is a fork of [Metrolist](https://github.com/MetrolistGroup/Metrolist). It follows Metrolist's main and adds the changes below on top. Everything in [CLAUDE.md](CLAUDE.md) and [docs](docs/README.md) still applies; this file covers only what the fork does differently.

## What the fork changes

- AutoMix, a DJ-style transition mode next to crossfade, on desktop and Android. The planner is `shared/src/commonMain/kotlin/com/metrolist/shared/playback/Automix.kt`; desktop runs it in `desktopApp/.../state/playback/DesktopQueueTransitions.kt` and Android in `androidApp/.../playback/AndroidQueueTransitions.kt`, `AutomixAudioProcessor.kt` and `AutomixSectionScanner.kt`.
- One shared desktop audio output. Every desktop player renders into a voice of `AudioOutputMixer` (`shared/src/desktopMain/.../playback/ffmpeg/AudioOutputMixer.kt`), which mixes the voices and writes a single stream: PipeWire on Linux through Metrolist's `PipeWireAudioSink`, Java Sound elsewhere and as the fallback. AutoMix's sample-accurate holds and fades, its bass handover and the tempo stretcher (`AutomixTempoStretcher.kt`) depend on this.
- Seeks, Next and Previous during or before a mix finish or cancel it instead of restarting songs (`PlayerState.kt` calls `transitions.beforeSeek` and `transitions.finishMix`; Android's `ExoPlaybackPlayer` calls `finishTransitionAt`).
- Linux desktop fixes: Hyprland and Sway Xwayland scaling (`WaylandScale.kt`), WebView focus, tray memory release.
- The in-app updaters read this fork's releases (`UPDATE_REPOSITORY` in `shared/src/commonMain/kotlin/com/metrolist/shared/update/LatestRelease.kt`).
- Workflows that run on GitHub-hosted runners: `fork-checks.yml` (pull request checks), `fork-nightly.yml` (nightly AppImage and APK) and `fork-sync.yml` (merging Metrolist). Metrolist's own CI, Nightly, Release, Reporter labels and FFmpeg cache workflows need Metrolist's runners, so their runs here wait until GitHub cancels them; disable them in the Actions tab.

## Staying in sync

`fork-sync.yml` merges Metrolist's main into this main every six hours and starts the nightly build. When the merge conflicts, or cannot be pushed because it changes workflow files and no `FORK_SYNC_TOKEN` secret with the Workflows permission is set, the run fails and its summary lists the conflicting files.

A scheduled Claude Code task checks twice a day. When main is behind Metrolist and the sync has not caught up, it merges Metrolist's main on a `chore/sync-metrolist-<date>` branch, resolves any conflicts, opens a pull request, waits for Fork checks and merges it.

## Resolving a sync merge

- Merge Metrolist's main into a branch with a merge commit, and merge the pull request with a merge commit. A squash or rebase drops Metrolist's history from main, and the next sync conflicts again.
- Keep both sides. Take Metrolist's change, then re-apply the fork's behaviour on top of it rather than discarding either.
- Desktop renderers get their output only from `AudioOutputMixer.shared.openVoice`, and a voice must stay reachable as a `MixedLine`, not wrapped in another sink, or AutoMix silently stops fading. When Metrolist changes how a renderer opens or drives its output, apply that to the mixer's single output instead.
- When Metrolist changes `PipeWireAudioSink`, check what the mixer relies on: `available`, `write`, `start`, `stop`, `flush`, `close`, `longFramePosition` and `failure`, and that the stream can play out its last audio without being drained.
- Keep the fork's workflows in step with Metrolist's: new script checks in `ci.yml` belong in `fork-checks.yml`, and setup steps that Metrolist's desktop or Android jobs add before Gradle belong in the fork's jobs too.
- Where Metrolist's docs describe per-player output, describe the shared mixer instead, and keep the AutoMix paragraphs in `docs/playback.md`.
- Never push to `MetrolistGroup/Metrolist`.

## Signing the nightly APK

The nightly APK is signed with this fork's own key, so it installs beside, not over, Metrolist's releases. Add these repository secrets under Settings, Secrets and variables, Actions: `KEYSTORE_PATH` (the keystore file as base64), `KEYSTORE_PASSWORD`, `KEY_ALIAS` and `KEY_PASSWORD`. Without them, the nightly publishes only the Linux AppImage.
