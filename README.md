# LocalCast

Low-lag screen casting between Android devices over a local network. One APK: install it on the phone (Send) and on the projector (Receive).

## Build
1. Open this folder in Android Studio (Koala or newer, JDK 17). Let Gradle sync.
2. Run on the phone, then on the projector (or `Build > Build APK(s)` and sideload the debug APK).
   Command line: `gradle assembleDebug` -> `app/build/outputs/apk/debug/app-debug.apk`.

## Use
1. Same Wi-Fi, or hotspot on either device with the other joined to it (use the 5 GHz band).
2. Projector: open LocalCast -> Receive. It shows an address and a PIN.
3. Phone: open LocalCast -> Send. The projector appears in the list (or type the address and PIN) -> Start casting.

## How latency is kept low
- Surface-to-surface: MediaProjection -> H.264 encoder (CBR, Baseline, no B-frames, real-time priority) -> TCP_NODELAY socket.
- Decoder runs with KEY_LOW_LATENCY (Android 11+) and only the newest decoded frame is rendered.
- Sender drops frames and requests a keyframe if the network falls behind, instead of queueing delay.
- WIFI_MODE_FULL_LOW_LATENCY lock on both devices; audio is raw PCM with non-blocking playback.

## Ports
TCP 47800 (stream), UDP 47801 (discovery). If discovery finds nothing (some routers isolate clients), type the IP.
