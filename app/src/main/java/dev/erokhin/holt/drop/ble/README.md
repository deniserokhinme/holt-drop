[← Documentation](../../../../../../../../README.md)

# Bluetooth

On by default. Phones find the TV over Bluetooth LE within a second or two and can send even with
their Wi-Fi off. Android 12+ asks for the Bluetooth permissions on the first start of the Holt Drop
app; **Bluetooth: On / Off** on the screen switches it. If the TV's own Bluetooth is off, the button
says so and offers to turn it on.

- **Discovery** (`quickshare/QsBle.kt`, format from google/nearby `connections/implementation/mediums/ble.cc`):
  connectable advertisement with service data 0xFEF3 = 17-byte header (V2, bloom filter of
  "NearbySharing", advertisement hash); GATT service 0xFEF3 serves the full advertisement
  (endpoint ID + name) from characteristic `00000000-0000-3000-8000-000000000000`.
- **Connection** (`BleReceiver.kt`): Nearby's Weave socket on the same service. The phone writes
  packets to `00000100-0004-1000-8000-001a11000101`, we indicate on `…0102`. Packet header:
  bit 7 control, bits 6-4 counter, bit 3 first, bit 2 last; control 0 = ConnectionRequest
  (answered with ConnectionConfirm: version 1, packet size ≤ 509). A message is
  `FC 9F 5E` + 4-byte length + frame (control messages start `00 00 00` and are ignored).
  The frames feed the same `InboundConnection` as Wi-Fi.
- **Wi-Fi upgrade** (`quickshare/QsTransport.kt`, `LanUpgrade`): for files, if the phone's
  ConnectionRequest lists WIFI_LAN, we offer `UPGRADE_PATH_AVAILABLE` (our IP + a fresh port);
  the phone connects, sends a plaintext CLIENT_INTRODUCTION (we ACK), then LAST_WRITE on
  Bluetooth; we answer SAFE_TO_CLOSE and continue the encrypted stream on TCP. Without Wi-Fi on
  the phone, files go over Bluetooth: 12–185 KB/s depending on the phone (a 1.1 MB picture took
  1.5 min from a Samsung tablet).

Tested: a link and a 5.7 MB photo from a Samsung tablet with Wi-Fi off. Not yet seen in the wild:
the Wi-Fi upgrade (a phone with Wi-Fi on normally finds the TV over mDNS and uses Wi-Fi directly).

## Files
- `BleReceiver.kt` — advertising, GATT server, routing Weave packets to the session.
- `WeaveSession.kt` — one phone's Weave socket as a `QsTransport` (sender thread, indications).
- `Weave.kt` — the Weave packet format (pure JVM).
- `Streams.kt` — blocking input stream / frame-collecting output stream.
