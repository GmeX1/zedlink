# ZedLink

Continue a desktop Zed Agent conversation from a browser or phone. Expose a thread in Zed, pair a device over HTTPS, and use that device to send a message, inspect the project, or resolve a tool request. Zed runs the tools and keeps the conversation and model credentials on your workstation.

[Quick Setup (Linux & Windows)](SETUP.md) · [Installation](wiki/Installation.md) · [Pair a device](wiki/Pairing-and-First-Run.md) · [Mobile apps](wiki/Mobile-Apps.md) · [Security](wiki/Security.md)

## About this fork (`GmeX1/zedlink`)

This is a maintained fork of [`tjnull/zedlink`](https://github.com/tjnull/zedlink) focused on **Zed `v1.34.0`**, **external ACP agents** (e.g. Google Antigravity, Codex, Claude Code), a **native Android app with Direct LAN / Hotspot + FCM**, and a smooth **mobile PWA + Web Push** workflow.

### Key differences from upstream

- **Zed `v1.34.0` rebase:** bridge patch rebased cleanly onto Zed `v1.34.0` (`26894dd00047`) with `MultiWorkspace` active-window ranking, ACP `context_usage`, and native `activity_duration`.
- **Native Android app (`foss` & `fcm` flavors):** full feature parity with the fork PWA — Direct LAN / Phone Hotspot over pinned TLS + mDNS (`_zedlink._tcp`, zero manual CA certificate installation) with automatic failover to remote HTTPS, optional **Firebase Cloud Messaging (FCM HTTP v1)** background push (`fcm` flavor) or zero-Google **`foss` flavor**, multi-workspace badges & picker, all-projects history, ACP settings & thinking-level display (`Gemini 4 Neon High`, etc.), two-way draft sync, clickable Markdown links, copyable code blocks, and native Gboard/IME + Back-gesture navigation.
- **Zero-friction multi-workspace & auto-expose:** optional `zedlink.auto_expose`, `allow_all_workspaces` / `allowed_project_roots`, project badges on sessions, and a project selector when creating new chats.
- **Full chat history across all projects:** browse and reopen closed Zed conversations from **History** — including chats from closed projects, loaded cleanly in the background (`OpenMode::Add`) without stealing desktop focus.
- **External ACP agent controls:** read and update ACP `config_options` (model, thinking/reasoning effort, mode) and `session_modes` directly from mobile, with active model & thinking level display and full question/answer rendering for `ask_question` / elicitations.
- **Two-way draft sync:** debounced synchronization between desktop Zed's `MessageEditor` and the mobile input box with active-typing conflict protection and automatic clear on send.
- **Mobile PWA polish:** official Zed SVG icons (`Copy`, `Scroll to User Message`, `Scroll to Top`, `Queue message`, `Stop`), distinct user message bubbles, a dedicated **Queue** button while an agent is running, two-tap **Stop** confirmation, relative last-activity timestamps, dismissible auto-clearing network notices, and smoother mobile scrolling.
- **Tunnel-agnostic `serve-loopback` & installers:** loopback HTTP listener (`serve-loopback`) + Direct LAN TLS (`ZEDLINK_LAN_PORT=5791`) for **Tailscale Funnel**, **`zrok2`**, **Cloudflare Tunnel**, or your own VPS reverse proxy (`Caddy` / `Nginx`), plus end-to-end installers for **Linux** (`tools/setup_linux.sh`, `zedlink-ctl`, `ZedLink` app launcher with multi-window CLI support) and **native Windows** (cross-platform loopback+token bridge, `tools/setup_windows.ps1`, `zedlink-ctl.ps1`).

See **[SETUP.md](SETUP.md)** for Linux and Windows installation instructions.

---

## Watch the walkthrough

**Orbit Notes** is a small Python project with a retry policy and three unit tests. The two recordings follow the same conversation in patched Zed 1.31.0.

<table>
  <tr>
    <th>Desktop browser</th>
    <th>Mobile browser</th>
  </tr>
  <tr>
    <td align="center"><a href="assets/recordings/desktop-browser.mp4"><img src="assets/recordings/desktop-browser.png" width="620" alt="Play the desktop walkthrough showing the retry policy in the project workspace"></a></td>
    <td align="center"><a href="assets/recordings/mobile-browser.mp4"><img src="assets/recordings/mobile-browser.png" width="180" alt="Play the mobile walkthrough showing the completed test run"></a></td>
  </tr>
  <tr>
    <td><a href="assets/recordings/desktop-browser.mp4"><strong>Watch the code review · 22s</strong></a><br>Ask how retries are timed, then inspect the Python implementation in Workspace.</td>
    <td><a href="assets/recordings/mobile-browser.mp4"><strong>Watch the test run · 18s</strong></a><br>Resume the thread, review the command, and allow Zed to run the tests.</td>
  </tr>
</table>

Both films use the gateway and native Zed thread with a scripted local model. The mobile film uses Chromium’s touch-enabled phone viewport. [Recording details](assets/recordings/README.md)

> [!IMPORTANT]
> ZedLink requires a patched Zed build. The Linux installer builds Zed 1.31.0 from pinned upstream source and applies the integration patch. The browser client is the most complete path today. [Host installation](wiki/Installation.md)

## Choose your client

| Client | Current status |
| --- | --- |
| Browser / installed web app | Most complete path. Connect over trusted HTTPS; no native app build required. |
| iOS | SwiftUI source with local Agent alerts and Apple Watch notification mirroring. Requires a macOS/Xcode build and signing; device validation is ongoing. |
| Android | Compose source and development APK builds. Terminal keyboard visibility and speech recording have unresolved device reports; the latest layout fix still needs verification. |

Native apps connect to the same gateway. Updating the gateway or website does **not** update an installed app: build and install a new native package. See [mobile setup and known issues](wiki/Mobile-Apps.md).

## How it works

1. Open a project in patched Zed and explicitly expose an Agent conversation with `/remote-control`.
2. Start the local gateway and pair your device over trusted HTTPS.
3. Select that conversation remotely. Your messages enter the same Zed-hosted thread, using its existing model and permissions.

```text
Phone, tablet, or browser
          │  HTTPS / WebSocket + device pairing
          ▼
    ZedLink gateway
          │  private local Unix socket
          ▼
    Patched desktop Zed
          └─ Exposed conversation · configured model · tools · project
```

Zed must remain open. Disconnecting your phone does not stop the agent. ZedLink does not run a separate model client, and your model credentials remain on the host.

## What you can do

| Feature | What it gives you |
| --- | --- |
| Conversations | Continue native Zed Agent or configured Zed-hosted ACP conversations, including Codex and Claude Code |
| Live work | Read streamed responses, expandable thinking, tool output, errors, and pending approvals; stop a running turn |
| Workspace | Browse folders, read files, search project text, attach context, and review highlighted code and diffs |
| Terminal & debugger | Opt-in access to existing Zed terminals, configured tasks, and native debugger controls |
| Connections | Save gateway profiles, switch configured Zed targets, pair devices, and revoke access |
| Mobile input | Editable voice drafts, explicit text clipboard transfers, wrapped terminal output, and saved drafts |

Availability follows the selected agent and permissions advertised by the bridge. See [validation and remaining gaps](wiki/Project-Status.md) for limits, including native client parity and approval coverage.

<details>
<summary><strong>Configure connections inside patched Zed</strong></summary>

![Native ZedLink settings in an isolated demo profile](assets/screenshots/zed-settings.png)

Use ZedLink Settings to configure connections, check connectivity, manage gateway status and paired devices, and choose which remote controls are enabled.

</details>

## Get started

**You need:** a Linux host, Rust/Cargo, Git, Python 3, [Zed build dependencies](wiki/Installation.md#requirements), and a trusted HTTPS route reachable from your device. Tailscale is the recommended first setup. The first patched Zed build can take a while.

```sh
git clone https://github.com/tjnull/zedlink.git
cd zedlink
bash tools/setup_zed_ide.sh
```

The guided setup builds patched Zed and the gateway, configures the connection, and installs Zed tasks. For Tailscale, sign both devices into your tailnet and enable MagicDNS and HTTPS certificates first. Setup can provision certificates and install automatic renewal.

Then:

1. Launch **ZedLink — Patched Zed** and open the project you want to use.
2. Enable ZedLink in Settings and expose the desired conversation with `/remote-control`.
3. Start the gateway and choose **Pair a device**. Use either the browser QR page or the terminal QR option.
4. Open the trusted HTTPS address on your device, pair, and select the session.

For connection problems, use **Check Tailscale Connection** and **Guided Tailscale Repair** in ZedLink settings. The guided flow checks DNS, certificate trust, the active gateway certificate, and renewal before a separate phone-side HTTPS check. See the [troubleshooting guide](wiki/Troubleshooting.md#phone-can-ping-but-https-times-out).

Follow the [installation guide](wiki/Installation.md), [configuration guide](wiki/Configuration.md), and [pairing guide](wiki/Pairing-and-First-Run.md) for the full walkthrough.

## Security & status

- Network access alone never grants control: devices must pair, and TLS is required.
- Only explicitly exposed projects and conversations are available remotely.
- Terminal, debugger, and desktop clipboard access require their respective permissions.
- Zed remains authoritative for execution and approvals. Remote clients do not blanket-approve tools.

The Linux/browser path has local gateway fixtures and real patched-Zed tests; a physical iPhone Safari same-thread round trip over Tailscale has also been recorded. These results do not establish every feature on every client. Signed app releases, background notifications requiring push credentials, and broader physical-device testing remain pending. See [project status](wiki/Project-Status.md) and the [public-release checklist](wiki/Development.md#public-release-check).

Report vulnerabilities through [SECURITY.md](SECURITY.md).

## Develop & contribute

The repository contains the gateway and web UI in `gateway/`, protocol types in `protocol-core/`, native client source in `ios/` and `android/`, and setup/test tools in `tools/`. The ignored `zed-source/` checkout comes from the maintained fork; the reviewable integration patch is in `patches/`.

```sh
bash tools/check_linux.sh
python3 tools/test_gateway_transport.py
python3 tools/check_public_release.py
```

Start with [CONTRIBUTING.md](CONTRIBUTING.md), [development and testing](wiki/Development.md), and the [Zed upstream proposal](wiki/Zed-Upstream-Proposal.md). The bridge is based on pinned upstream revision `d62d34e7670e83f6972ce583a54530bab66e8d9e` (Zed 1.31.0); see the proposal for the extension API gaps and core contribution path.

## Credits

Thank you to **Ringmast4r** and **diablo_rain** for helping test ZedLink and supporting the project. Their feedback helps identify device issues and improve the experience.

ZedLink builds on Zed and its contributors' work. See [credits](wiki/Credits.md) for acknowledgements and the separate licensing boundary.

## License

[Apache License 2.0](LICENSE). The separately maintained Zed fork retains its upstream licenses.
