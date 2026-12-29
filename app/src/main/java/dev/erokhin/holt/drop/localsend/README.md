[← Documentation](../../../../../../../../README.md)

# LocalSend

[LocalSend](https://localsend.org) is a free, open-source app for iPhone, iPad, Mac, Windows, Linux
and Android. With it, devices that have no Quick Share send to the TV: open LocalSend, pick what to
send, and the TV is in the list under the same name as in Quick Share. What arrives goes through the
same prompt and opens the same way as with Quick Share ([the app on the TV](../ui/README.md)).

If the TV isn't listed (another network segment, multicast blocked by the router), **Send to IP**
in LocalSend with the TV's address works too.

## The protocol
Holt Drop implements the receiving side of the [LocalSend protocol v2](https://github.com/localsend/protocol)
in plain HTTP (it announces `"protocol": "http"`; LocalSend talks to each device the way it announces).

- **Discovery** (`LocalSendDiscovery.kt`): UDP multicast on `224.0.0.167:53317`. On start the TV
  announces itself (`announce: true`, three times); every announcement from a LocalSend app gets an
  answer (`announce: false`), so the app lists the TV right away. The fingerprint is random, made
  once per install (in HTTP mode it only tells devices apart). Device type `desktop`: the protocol
  has no TV, and that one shows a screen.
- **HTTP** (`LocalSendServer.kt`, `Http.kt`) on TCP port 53317:
  - `POST /api/localsend/v2/register`, `GET /api/localsend/v2/info` — the TV's info.
  - `POST /api/localsend/v2/prepare-upload` — what the sender offers. The request waits while the
    TV asks; declined → 403, another transfer in progress or a prompt open → 409. A single text
    (LocalSend sends a message as a `.txt` with the text in `preview`) is handled right here: 204,
    and the text opens (a link) or goes to the clipboard. Otherwise: a session ID and a token per file.
  - `POST /api/localsend/v2/upload?sessionId=&fileId=&token=` — one file's bytes. Wrong token → 403,
    no such session → 409, SHA-256 doesn't match the announced one → 422 (the file is deleted).
  - `POST /api/localsend/v2/cancel` — the sender gave up: the transfer ends, or the prompt closes.
- One sender at a time, like LocalSend's own receiver. A session without uploads for 2 minutes is dropped.

Not done: HTTPS (the self-signed certificate mode), PIN, and the download API (`/download`, the
TV offering files). The LocalSend app hasn't been tried against it yet; the API was tested with curl.

## Sending
The TV also sends to LocalSend ([Sending from the TV](../ui/README.md#sending-from-the-tv)):

- **Who's around** (`LocalSendPeers`): every other device's multicast message and every
  `/register` call is remembered; the device list asks with an announcement every few seconds, and
  a device counts as there for 15 s after its last answer.
- **Sending** (`LocalSendSender`): `prepare-upload` (waits up to 3 minutes for the other side to
  accept), then one `upload` per file; a text or link goes as a `.txt` with the text in `preview`,
  as LocalSend does. 403 → declined, 409 → busy. Cancelling calls `/cancel` (while the phone
  still asks, without a session: LocalSend then closes its prompt).
- **HTTPS** (LocalSend apps): the TV accepts exactly the certificate whose SHA-256 is the device's
  announced fingerprint. LocalSend also wants a certificate from the sender (mutual TLS) and takes
  its SHA-256 as the sender's fingerprint (403 if `info.fingerprint` differs), so the TV shows its
  own: a self-signed EC key made once in the Android Keystore (`ClientIdentity`). Devices that
  announce plain HTTP (another Holt Drop TV) need cleartext traffic, allowed in
  `res/xml/network_security_config.xml`.

## Trying it with curl
```bash
TV=http://<tv-ip>:53317/api/localsend/v2
curl $TV/info
# A file: offer it, press Accept on the TV, then upload with the token from the answer.
curl -X POST $TV/prepare-upload -d '{"info":{"alias":"curl","version":"2.1","deviceType":"desktop","fingerprint":"x","port":53317,"protocol":"http"},
  "files":{"f1":{"id":"f1","fileName":"hello.txt","size":6,"fileType":"text/plain"}}}'
curl -X POST "$TV/upload?sessionId=<sessionId>&fileId=f1&token=<token>" --data-binary @hello.txt
# A link: opens on the TV after Accept.
curl -X POST $TV/prepare-upload -d '{"info":{"alias":"curl","version":"2.1","deviceType":"desktop","fingerprint":"x","port":53317,"protocol":"http"},
  "files":{"t1":{"id":"t1","fileName":"t.txt","size":19,"fileType":"text/plain","preview":"https://example.com"}}}'
```

## Files
- `LocalSendServer.kt` — the HTTP API, sessions, the prompt, writing and checking files.
- `LocalSendDiscovery.kt` — multicast announce and answers.
- `LocalSendPeers.kt` — the LocalSend devices seen recently. `LocalSendSender.kt` — sending to one.
  `ClientIdentity.kt` — the TV's certificate for sending over HTTPS.
- `Http.kt` — just enough HTTP/1.1: request line, headers, Content-Length and chunked bodies, keep-alive.
