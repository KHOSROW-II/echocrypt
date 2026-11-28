# ECHOCRYPT Browser Extensions

These add-ons capture audio from a user-selected browser tab and forward a PCM copy to the local ECHOCRYPT native-messaging host. The extension is not a standalone acoustic modem. It requires the desktop ECHOCRYPT host and its virtual audio endpoints.

## Release packages

The cross-platform Draft Release contains:

- `echocrypt-chrome.zip` — Chrome / Chromium / Brave extension.
- `echocrypt-edge.zip` — Microsoft Edge extension.
- `echocrypt-firefox.xpi` — Firefox extension package.

Each archive has `manifest.json` at its root. Extract the Chrome or Edge ZIP before loading it as an unpacked extension.

## Chrome, Chromium, and Brave

1. Download and extract `echocrypt-chrome.zip`.
2. Open `chrome://extensions` (or the browser's extensions page for Chromium/Brave).
3. Enable **Developer mode**, choose **Load unpacked**, and select the extracted directory that directly contains `manifest.json`.
4. Copy the extension ID shown by the browser.
5. Register the desktop native-messaging host for that ID using the install script included with the matching ECHOCRYPT desktop package. On supported Linux installations:

   ```bash
   bash scripts/install_browser_tab_host.sh YOUR_EXTENSION_ID chrome
   ```

   Use `chromium` or `brave` as the browser argument when appropriate.
6. Restart the browser and enable the ECHOCRYPT selected-tab RX endpoint in desktop Audio settings.

## Microsoft Edge

1. Download and extract `echocrypt-edge.zip`.
2. Open `edge://extensions`.
3. Enable **Developer mode**, choose **Load unpacked**, and select the extracted directory that directly contains `manifest.json`.
4. Copy the extension ID and register the native host using the matching desktop package's installation tooling.
5. Restart Edge and enable the ECHOCRYPT selected-tab RX endpoint in desktop Audio settings.

## Firefox

1. Download `echocrypt-firefox.xpi`.
2. Open `about:debugging#/runtime/this-firefox`.
3. Choose **Load Temporary Add-on**, then select the downloaded `.xpi`.
4. Register the native-messaging host with the Firefox extension ID in the manifest, using the matching desktop package's installation tooling where Firefox registration is supported.

**This XPI is unsigned.** Firefox loads it as a temporary add-on, which is removed when Firefox closes or restarts. Permanent end-user installation requires signing or publishing through Mozilla Add-ons. No signing credential is included in this repository.

## Requirements and limitations

- The extension requires the matching ECHOCRYPT desktop native-messaging host; installing only the browser package is insufficient.
- The current capture backend targets Linux with PulseAudio/PipeWire-Pulse and requires `pactl` and `pacat` in the same user session. Equivalent routing on Windows, macOS, and Android is not currently supported.
- Capture begins only after the user activates the extension for a selected tab. It does not capture the physical microphone or the whole desktop.
- The website's microphone must be configured separately to use ECHOCRYPT Virtual Microphone when sending audio back. Keep the website's speaker on normal system output while selected-tab capture is active to avoid a duplicate/feedback route.
- The call provider may apply noise suppression, echo cancellation, automatic gain control, or lossy codecs that corrupt acoustic modem tones. Real two-device tests through the chosen provider remain necessary.
- Browser tab capture is 48 kHz and does not support ultrasonic modem tones.

## Local data path

```text
Selected browser tab
    -> browser tab capture API
    -> 48 kHz mono AudioWorklet
    -> Native Messaging (local stdio)
    -> ECHOCRYPT native host
    -> echocrypt_tab_rx virtual sink
    -> ECHOCRYPT Browser Tab Monitor
```

Remove a Linux native-host registration with:

```bash
bash scripts/uninstall_browser_tab_host.sh chrome
```
