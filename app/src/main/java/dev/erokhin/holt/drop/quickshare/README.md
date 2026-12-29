[← Documentation](../../../../../../../../README.md)

# Quick Share

Android phones and tablets send with Quick Share (Google/Samsung's "AirDrop for Android", formerly
Nearby Share). No app is needed on the phone: Share → Quick Share → the TV's name. Tested with
Samsung phones and tablets on a TCL Google TV.

This folder is a pure-JVM Quick Share **receiver** and **sender**: no Android imports, it runs on a
desktop too.
The protocol follows [NearDrop](https://github.com/grishka/NearDrop)'s `PROTOCOL.md`; the message
definitions are Chromium's (`app/src/main/proto`).

## How a transfer goes
1. The phone finds the TV over mDNS (Wi-Fi) or [Bluetooth](../ble/README.md) and connects over TCP
   (or Bluetooth).
2. `InboundConnection`: connection request → UKEY2 handshake (`Ukey2Server`, gives the PIN and the
   session keys) → encrypted frames (`SecureChannel`: AES-256-CBC + HMAC-SHA256).
3. The phone's introduction (files, texts) becomes a `TransferRequest`; the listener asks on the TV
   (or doesn't, see [Receiving](../ui/README.md)).
4. Accepted: payloads arrive in chunks; files are written by `IncomingFiles`, texts are passed on as
   they finish. Over Bluetooth, files can move to Wi-Fi first (`LanUpgrade`).

## Sending
`QuickShareSender` is the other side of the same conversation, ported from
[`tools/qs_send.py`](../../../../../../../../../tools/qs_send.py): connection request → UKEY2 as the
client (`SecureChannel.forClient`) → the introduction (files with name, type and size, or a
link/text) → the phone accepts (it shows the PIN, so does the TV) → 512 KiB chunks → wait for the
phone to hang up. Phones are found over mDNS by Quick Share's client (`protocol/QuickShareProtocol`), which also
sends the Bluetooth wake-up; devices with a hidden name
(visibility *Contacts*) are skipped, as that needs Google's account certificates.

## Staying visible
Over Wi-Fi, phones find the TV through its mDNS record (`_FC9F5ED42C8A._tcp`, name and TXT from
`QsAdvertising`). The record goes stale when the TV sleeps or changes network, so the service
(`service/StayVisible.kt`) re-announces it:

- when the network or IP address changes;
- 5 s after the TV wakes up (screen on);
- every 5 minutes if the receiver or its mDNS record has disappeared.

A re-announce waits while a prompt is open. The endpoint ID and the random part of the endpoint
info are stored once per install, so the TV keeps the same identity and doesn't appear twice. The
TCP port is kept too, when it's free.

## Files
- `QuickShareServer.kt` — TCP listener, advertisement data, hands transports to connections.
- `InboundConnection.kt` — per-connection state machine: request → UKEY2 → consent → payloads → upgrade.
- `Ukey2Server.kt` — UKEY2 handshake, server side (PIN + session keys).
- `QuickShareSender.kt` — sending: client handshake, introduction, chunks, keep-alive.
- `FrameIo.kt` — length-prefixed frames, encryption on/off, switching sockets.
- `Frames.kt` — builders for every frame we send (offline + sharing layers).
- `IncomingFiles.kt` — writing received files chunk by chunk, safe names, cleanup.
- `QsTransport.kt` — transport interface (TCP / Bluetooth).
- `LanUpgrade.kt` — Bluetooth → Wi-Fi LAN bandwidth upgrade, receiver side.
- `SecureChannel.kt` — the SecureMessage layer. `QsCrypto.kt` — HKDF, P-256 ECDH, PIN.
- `QsAdvertising.kt` — mDNS service name / TXT "n" record. `QsBle.kt` — Bluetooth advertisement bytes.
- `Model.kt` — the listener interface and data types, shared with [LocalSend](../localsend/README.md).

A desktop sender for testing without a phone: [`tools/qs_send.py`](../../../../../../../../../tools/qs_send.py)
([Testing](../../../../../../../../README.md#testing)).
