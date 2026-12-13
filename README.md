# ringkit

An unofficial Ring doorbell and camera library in plain Java (Java 8+, Android included; only dependency `org.json`),
plus an Android TV app that pops up a live view when someone rings the doorbell.

<p align="center"><img src="docs/demo.gif" alt="A doorbell pop-up with live video sliding in at the top right of a TV while a film plays" width="800"></p>
<p align="center"><img src="docs/demo-home.gif" alt="The doorbell pop-up over a TV home screen" width="800"></p>
<p align="center"><sub>Mock-ups of the TV app's pop-up, built from its layout code, with a doorbell snapshot as the feed.
Film: <a href="https://durian.blender.org">Sintel</a> trailer, © Blender Foundation, CC BY 3.0.</sub></p>

Not affiliated with or endorsed by Ring or Amazon. It uses Ring's private API, which can change without notice.

## What's in it

| Module | What it does |
|---|---|
| `ring-core` | The library: sign-in with 2FA, devices, cameras, chimes, intercoms, locations, alarm and lighting hubs, push events, snapshots, live view signalling |
| `ring-cli` | `ringkit login`, `cameras`, `snapshot`, `listen`, `token` |
| `tv` | Android TV app: doorbell chime plus a corner toast with live video, over whatever is playing |

## Credits

The API knowledge is ported from [ring-client-api](https://github.com/dgreif/ring) by Dusty Greif (MIT),
and the push receiver follows [push-receiver](https://github.com/MatthieuLemoine/push-receiver) (MIT).

## How well tested

- **Tested on hardware** (a Ring wired doorbell, Android TV): sign-in and 2FA, devices, locations, push events for
  dings and motion, snapshots, event history, video search, recording URLs, device health and settings, location
  modes, and live view (WebRTC with H.264, on the TV).
- **Request-checked:** every API method sends exactly the requests ring-client-api sends (method, URL, body);
  see `test/parity`.
- **Ported, not tested on hardware:** Ring Alarm (arming, siren, sensors, keypads, alarm dispatch), Smart Lighting,
  chimes, intercoms, location mode settings and sharing, and two-way talk. Reports welcome.

## Android TV app

1. Download `ringkit-tv-*.apk` from [Releases](https://github.com/EnemyBot3/ringkit/releases) and install it:
   `adb connect <tv-ip>` then `adb install ringkit-tv-0.2.0.apk`
2. Sign in on a computer with the CLI (`ringkit login`, below).
3. Send the login to the TV (PowerShell):
   ```
   $s = [Convert]::ToBase64String([IO.File]::ReadAllBytes("$HOME\.ringkit\state.json"))
   adb shell am start-foreground-service -n dev.ringkit.tv/.DoorbellService --es import64 $s
   ```
   On macOS or Linux: `adb shell am start-foreground-service -n dev.ringkit.tv/.DoorbellService --es import64 $(base64 -w0 ~/.ringkit/state.json)`
4. Test it without the doorbell: `adb shell am start-foreground-service -n dev.ringkit.tv/.DoorbellService --ez test true`

The app starts on boot. The TV uses the same push registration as the computer you signed in on, because Ring
only delivers to the first one made under a login.

## Quick start (CLI)

```
ringkit login          # email, password, 2FA code; saves ~/.ringkit/state.json
ringkit cameras
ringkit snapshot <camera id> door.jpg
ringkit listen         # prints dings and motion as they happen
```

Keep `state.json` private: it holds your refresh token.

## Library

```java
Ring ring = new Ring(state, "my app");           // state: JSONObject persisted between runs
for (RingCamera cam : ring.cameras()) System.out.println(cam);
byte[] jpeg = ring.cameras().get(0).snapshot();
ring.listen(new Ring.Listener() {
    public void onEvent(Ring.Event e) { if (e.isDoorbell()) System.out.println("Ding at " + e.deviceName); }
    public void onStateChanged(JSONObject s) { /* save s */ }
});
```

Live view: implement `LiveCall.PeerConnection` with your WebRTC stack and call `camera.startLiveCall(pc, listener)`.
`tv/src/main/java/dev/ringkit/tv/LiveView.java` does it with Google's WebRTC.

## Checking requests against ring-client-api

```
cd test/parity && npm install ring-client-api && node node-calls.mjs > node.json
java -cp "out;lib/json-20240303.jar" dev.ringkit.ParityTest > java.json
python compare.py
```

## Licence

MIT — see [LICENSE](LICENSE) and [THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
