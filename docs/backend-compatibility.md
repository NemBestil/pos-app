# POS 1.3 and 1.4 compatibility

App 1.4.8 builds on the published `apk-1.4.7` source (`b0007f46d0a9dce08b9fe2e70d85583174904e4d`), adding Samport v1 and manual IP detection without changing native whoami or socket protocols. Current launcher discovery and saved-domain migration are documented below. There is no alternate-backend resolver or native whoami endpoint selection. No APK update is required for the shared domain or server-side routing.

## Discovery and launch

`app/utils/installation-url.ts` resolves only `https://<id>.nbpos.eu`; the `*.pos3.nemkasse.com` fallback is removed. `NGROK` uses only `https://nbpos3.ngrok.dev`. Verification, selected-installation connection checks and launch all request `/api/public/installation` through this resolver. On startup, saved origins and legacy customer-logo URLs are normalized and persisted even if the network is unavailable. Native `ForwarderService` also migrates its saved installation origin before automatic/sticky restart, configuration reads or explicit start, retaining its token and device identity. See [launcher behavior](launcher.md). The cluster service-router sends explicitly registered POS 1.4 installations to Cloudflare before considering a same-slug POS 1.3 installation.

`capacitor.config.ts` allows only `*.nbpos.eu` and the NGROK development host; neither legacy installation wildcard remains in navigation or native bridge injection. The native external whoami request is independent of this allowlist. `BridgeReinjector.java` uses that list for native bridge injection, so loading POS 1.4 at the same origin retains native plugin access. The hosted POS supplies its own origin to `ForwarderService.start`; native WebSocket/HTTP forwarding and customer-display URLs follow that installation.

The selected installation supplies the supported app versions. See [release targets and update behavior](app-versions.md).

## Native contracts

Both POS generations retain these contracts, already supported by app 1.4.7:

| Feature                            | Contract                                                                                                |
| ---------------------------------- | ------------------------------------------------------------------------------------------------------- |
| Installation/version/branding      | `GET /api/public/installation`                                                                          |
| Android service credentials        | `POST /api/auth/android-sync-token`                                                                     |
| Native service WebSocket           | `/api/_internal/android-forwarder`, bearer token, protocols 3/4                                         |
| Payment terminals                  | `terminal.*`, signed requests/responses, delivery/lifecycle tokens and existing reconciliation          |
| LAN/Bluetooth/USB receipt printing | `print.job` / `print.result` / `print.result-ack`, native-cut protocol 4                                |
| Notifications and sounds           | `takeaway.event`, `table-booking.event`, `client.state` and `configuration.snapshot.notificationSounds` |
| Browser live updates               | `/api/query-invalidations`                                                                              |

See [receipt delivery](receipt-printing.md), [terminal monitoring](payment-terminals.md) and [USB access](usb-access.md) for hardware behavior.

## Optional WebView page zoom

The primary WebView advertises `PageZoom` through the existing Capacitor bridge on allowed installation hosts. `getStatus({ host })` returns `{ supported: true, percent }` for the current HTTPS installation on a non-wide WebView and `{ supported: false }` otherwise. `setZoom({ host, percent })` accepts 80, 90, 100, 110, 120 or 130 and returns the accepted `percent`. Both calls check the current host against the bridge allowlist. Hosted POS shows the control only after successful capability detection, independently of the installation's app version requirements.

Android stores the chosen step per installation host. It uses the WebView's native initial scale with the display density accounted for, allowing the document viewport to reflow. The default step (100%) restores the WebView default. Navigation reapplies the destination's setting, and the launcher uses its default scale. Zoom has no forwarding or server dependency.

## Hibernating sockets in app 1.4.11

The WebSocket upgrade includes `X-Nembestil-Hibernation: 1`, and `connection.register` adds `hibernation: true` without changing protocol version 4. The header lets Cloudflare select the hibernating endpoint before upgrading; registration verifies the capability. An older server ignores both additions. Only `connection.ready` with `heartbeatMode: "cloudflare-auto"`, `heartbeatIntervalMs: 30000` and `heartbeatTimeoutMs: 90000` enables the new mode.

In the negotiated mode, the APK sends the exact text `__nbpos_ping__` every 30 seconds and accepts `__nbpos_pong__`. Cloudflare answers it without running the Durable Object. The native watchdog and `getStatus().connected` use a 90-second response window; socket failure, network recovery and explicit reconnect still act immediately. Without that acknowledgement the existing five-second server JSON `connection.ping`/`connection.pong` contract and ten-second native watchdog remain in force. OkHttp protocol pings are disabled; application heartbeats own liveness in both modes. Mode selection resets on every new connection.

The hibernating mode suppresses the minute's forced snapshot, last-seen/battery-only reports and the idle two-minute `configuration.request`. Device availability, endpoint, name, candidate and screen changes report immediately. Starting with app 1.4.12, registration sends current devices and battery. When the server acknowledges `registeredDeviceSnapshot`, the post-ready check compares against that exact registration and reports intervening changes. Servers without the acknowledgement receive the initial post-ready snapshot. A live hibernating socket represents device availability until a changed snapshot or disconnect. Battery and last-seen values in admin tools can be older than the current local observation. The server pushes configuration changes, and explicit refreshes request a snapshot.

Keyboard-style barcode scanners send digits and Enter to the hosted POS. The Android forwarder handles printers and payment terminals.

## Whoami compatibility

App 1.4.7 hardcodes `https://whoami.nemkasse.com` in `ForwarderService.java` and sends its signed token as `network.location`. It ignores the optional `configuration.snapshot.networkAttestationUrl` field. Serving POS 1.4's own `/api/public/whoami` therefore does not change where this native service fetches its token. The hosted browser uses the configured same-origin endpoint independently of the APK.

Production POS 1.4 retains the verified POS 1.3/legacy-whoami signing key through private `WHOAMI_SIGNING_TOKEN` on its control and customer Workers. Both the external native report and same-origin browser report therefore validate, including the existing signature, issuer and expiry checks. Native reports populate the device overview's public IP/city/country. The key stays on the servers; it is never supplied to an APK or browser.

App 1.4.7 works with this shared signing setup without a native change. Keep the external signer available for installed apps and coordinate future key rotation across both signers and verifiers. Changing only the control Worker's key does not update existing customer Workers. Different keys cause a rejected `network.location` report without closing the registered socket or disrupting printing, terminal requests or notifications; never bypass signature checks. Do not describe the original release as supporting configurable native whoami URLs.

## Original 1.4.7 baseline verification

The original rollback compared application code, native sources, Capacitor configuration, dependencies and Android settings with `apk-1.4.7`; documentation was the only source difference at that point. Current changes intentionally narrow installation navigation as described above. Generate the Nuxt shell, sync Capacitor, apply `scripts/android-patch.sh` and compile Android with JDK 21. Generated Capacitor configuration must match the current source allowlist.

Isolated runs of the POS repository's existing compiled-worker checks verified both outcomes: a report with a different signing key is rejected, and a current legacy-signed report with the shared key populates native device IP/location. Configuration, signed terminal identity/replay checks, native receipt delivery/ACKs and takeaway/booking notifications passed on protocols 3/4. POS resources and hardware were simulated locally; only the public legacy-whoami report was fetched from production. Live signatures from legacy-whoami, a POS 1.3 hostname and the POS 1.4 Koi endpoint were also verified with the same key after the private secret update. This does not replace testing a physical tablet's printer, terminal, notifications or secondary display.

The original rollback did not publish an APK. App 1.4.8 now adds the terminal transport/setup changes documented in [terminal monitoring](payment-terminals.md#samport-v1-and-app-148); publish it before the hosted target changes.

## Optional direct checkout in 1.4.9

App 1.4.9 adds a feature-specific DirectCardPayment bridge and `terminal.direct-cancel` handling. Hosted POS must check both installed version >=1.4.9 and local bridge/reachability support before using it. POS 1.3 and older POS 1.4 implementations continue using the existing socket forwarding contract; protocols 3/4, discovery and native whoami are unchanged. Publish the signed 1.4.9 APK before raising an installation's target/inclusive maximum. POS source prepares target 1.4.9 and retains minimum 1.4.7; production requirements change only with their POS deployment. See [direct checkout](payment-terminals.md#direct-local-checkout-in-app-149).

## Optional Xprinter setup

Network-printer IP recovery is gated by `supportsXprinterRepair`, independently of APK version requirements. Updated POS explicitly opts into the extended scan; older POS receives the original ordinary-only `printers` array and needs no update to keep scanning/adding. Updated POS on an older APK retains ordinary scanning without repair calls. See [the additive discovery contract](network-printers.md).
