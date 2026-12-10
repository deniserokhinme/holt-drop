#!/usr/bin/env python3
"""
Minimal Quick Share *sender* for testing Holt Drop without a phone.

Speaks the same Wi-Fi LAN protocol as Android (see NearDrop's PROTOCOL.md):
connection request -> UKEY2 -> encrypted payload layer -> introduction -> payload.

Usage:
    pip install protobuf cryptography
    python3 tools/qs_send.py <tv-ip> <port> --url https://example.com
    python3 tools/qs_send.py <tv-ip> <port> --text "hello"
    python3 tools/qs_send.py <tv-ip> <port> --file video.mp4

The port is shown in the Holt Drop app on the TV (and in `adb logcat -s HoltDrop`).
"""
import argparse
import hashlib
import hmac
import mimetypes
import os
import random
import socket
import struct
import sys

sys.path.insert(0, os.path.join(os.path.dirname(os.path.abspath(__file__)), "qs_pb"))

from cryptography.hazmat.primitives import hashes, padding  # noqa: E402
from cryptography.hazmat.primitives.asymmetric import ec  # noqa: E402
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes  # noqa: E402
from cryptography.hazmat.primitives.kdf.hkdf import HKDF  # noqa: E402

import device_to_device_messages_pb2 as d2d_pb  # noqa: E402
import offline_wire_formats_pb2 as off_pb  # noqa: E402
import securegcm_pb2 as gcm_pb  # noqa: E402
import securemessage_pb2 as sm_pb  # noqa: E402
import ukey_pb2 as ukey_pb  # noqa: E402
import wire_format_pb2 as wf_pb  # noqa: E402

LAST_CHUNK = 1
CHUNK_SIZE = 512 * 1024


def hkdf(ikm: bytes, salt: bytes, info: bytes, length: int = 32) -> bytes:
    return HKDF(algorithm=hashes.SHA256(), length=length, salt=salt, info=info).derive(ikm)


def signed_bytes(n: int) -> bytes:
    """Two's-complement big-endian, like Java BigInteger.toByteArray()."""
    return n.to_bytes((n.bit_length() + 8) // 8, "big", signed=True)


def pin_from_auth_key(key: bytes) -> str:
    """Same as the receiver: signed bytes, remainder truncated toward zero (C/Java semantics)."""
    def cmod(a: int, m: int) -> int:
        return -((-a) % m) if a < 0 else a % m

    h, mult = 0, 1
    for b in key:
        sb = b - 256 if b > 127 else b
        h = cmod(h + sb * mult, 9973)
        mult = (mult * 31) % 9973
    return f"{abs(h):04d}"


class Sender:
    def __init__(self, host: str, port: int, name: str):
        self.sock = socket.create_connection((host, port), timeout=60)
        self.name = name
        self.send_seq = 0
        self.recv_seq = 0
        self.keys = None

    # --- framing ---
    def write(self, data: bytes):
        self.sock.sendall(struct.pack(">I", len(data)) + data)

    def read(self) -> bytes:
        def exact(n):
            buf = b""
            while len(buf) < n:
                part = self.sock.recv(n - len(buf))
                if not part:
                    raise ConnectionError("connection closed by receiver")
                buf += part
            return buf

        (length,) = struct.unpack(">I", exact(4))
        return exact(length)

    # --- handshake ---
    def endpoint_info(self) -> bytes:
        name = self.name.encode()[:255]
        return bytes([3 << 1]) + os.urandom(16) + bytes([len(name)]) + name

    def handshake(self):
        req = off_pb.OfflineFrame()
        req.version = off_pb.OfflineFrame.V1
        req.v1.type = off_pb.V1Frame.CONNECTION_REQUEST
        req.v1.connection_request.endpoint_id = "TEST"
        req.v1.connection_request.endpoint_name = self.name
        req.v1.connection_request.endpoint_info = self.endpoint_info()
        req.v1.connection_request.mediums.append(off_pb.ConnectionRequestFrame.WIFI_LAN)
        self.write(req.SerializeToString())

        priv = ec.generate_private_key(ec.SECP256R1())
        pub = priv.public_key().public_numbers()
        gpk = sm_pb.GenericPublicKey()
        gpk.type = sm_pb.EC_P256
        gpk.ec_p256_public_key.x = signed_bytes(pub.x)
        gpk.ec_p256_public_key.y = signed_bytes(pub.y)
        finish = ukey_pb.Ukey2ClientFinished(public_key=gpk.SerializeToString())
        finish_msg = ukey_pb.Ukey2Message(
            message_type=ukey_pb.Ukey2Message.CLIENT_FINISH, message_data=finish.SerializeToString()
        ).SerializeToString()

        init = ukey_pb.Ukey2ClientInit(version=1, random=os.urandom(32), next_protocol="AES_256_CBC-HMAC_SHA256")
        c = init.cipher_commitments.add()
        c.handshake_cipher = ukey_pb.P256_SHA512
        c.commitment = hashlib.sha512(finish_msg).digest()
        client_init = ukey_pb.Ukey2Message(
            message_type=ukey_pb.Ukey2Message.CLIENT_INIT, message_data=init.SerializeToString()
        ).SerializeToString()
        self.write(client_init)

        server_init_raw = self.read()
        server_msg = ukey_pb.Ukey2Message.FromString(server_init_raw)
        if server_msg.message_type != ukey_pb.Ukey2Message.SERVER_INIT:
            raise RuntimeError(f"expected SERVER_INIT, got {server_msg}")
        server_init = ukey_pb.Ukey2ServerInit.FromString(server_msg.message_data)
        peer = sm_pb.GenericPublicKey.FromString(server_init.public_key).ec_p256_public_key
        peer_key = ec.EllipticCurvePublicNumbers(
            int.from_bytes(peer.x, "big"), int.from_bytes(peer.y, "big"), ec.SECP256R1()
        ).public_key()
        shared = priv.exchange(ec.ECDH(), peer_key)
        derived = hashlib.sha256(shared).digest()
        info = client_init + server_init_raw
        auth = hkdf(derived, b"UKEY2 v1 auth", info)
        nxt = hkdf(derived, b"UKEY2 v1 next", info)
        print(f"PIN {pin_from_auth_key(auth)}")

        d2d_salt = hashlib.sha256(b"D2D").digest()
        sm_salt = hashlib.sha256(b"SecureMessage").digest()
        d2d_client = hkdf(nxt, d2d_salt, b"client")
        d2d_server = hkdf(nxt, d2d_salt, b"server")
        # Client point of view: we encrypt with the client keys.
        self.keys = {
            "enc": hkdf(d2d_client, sm_salt, b"ENC:2"),
            "send_hmac": hkdf(d2d_client, sm_salt, b"SIG:1"),
            "dec": hkdf(d2d_server, sm_salt, b"ENC:2"),
            "recv_hmac": hkdf(d2d_server, sm_salt, b"SIG:1"),
        }

        self.write(finish_msg)
        resp = off_pb.OfflineFrame()
        resp.version = off_pb.OfflineFrame.V1
        resp.v1.type = off_pb.V1Frame.CONNECTION_RESPONSE
        resp.v1.connection_response.response = off_pb.ConnectionResponseFrame.ACCEPT
        resp.v1.connection_response.os_info.type = off_pb.OsInfo.LINUX
        self.write(resp.SerializeToString())

        their = off_pb.OfflineFrame.FromString(self.read())
        if their.v1.type != off_pb.V1Frame.CONNECTION_RESPONSE:
            raise RuntimeError(f"expected CONNECTION_RESPONSE, got {their}")

    # --- encrypted layer ---
    def send_offline(self, frame):
        self.send_seq += 1
        d2d = d2d_pb.DeviceToDeviceMessage(sequence_number=self.send_seq, message=frame.SerializeToString())
        iv = os.urandom(16)
        padder = padding.PKCS7(128).padder()
        data = padder.update(d2d.SerializeToString()) + padder.finalize()
        enc = Cipher(algorithms.AES(self.keys["enc"]), modes.CBC(iv)).encryptor()
        body = enc.update(data) + enc.finalize()
        md = gcm_pb.GcmMetadata(type=gcm_pb.DEVICE_TO_DEVICE_MESSAGE, version=1)
        hb = sm_pb.HeaderAndBody()
        hb.header.signature_scheme = sm_pb.HMAC_SHA256
        hb.header.encryption_scheme = sm_pb.AES_256_CBC
        hb.header.iv = iv
        hb.header.public_metadata = md.SerializeToString()
        hb.body = body
        hb_raw = hb.SerializeToString()
        msg = sm_pb.SecureMessage(
            header_and_body=hb_raw, signature=hmac.new(self.keys["send_hmac"], hb_raw, hashlib.sha256).digest()
        )
        self.write(msg.SerializeToString())

    def recv_offline(self):
        msg = sm_pb.SecureMessage.FromString(self.read())
        expected = hmac.new(self.keys["recv_hmac"], msg.header_and_body, hashlib.sha256).digest()
        if not hmac.compare_digest(expected, msg.signature):
            raise RuntimeError("HMAC mismatch")
        hb = sm_pb.HeaderAndBody.FromString(msg.header_and_body)
        dec = Cipher(algorithms.AES(self.keys["dec"]), modes.CBC(hb.header.iv)).decryptor()
        data = dec.update(hb.body) + dec.finalize()
        unpadder = padding.PKCS7(128).unpadder()
        data = unpadder.update(data) + unpadder.finalize()
        d2d = d2d_pb.DeviceToDeviceMessage.FromString(data)
        self.recv_seq += 1
        if d2d.sequence_number != self.recv_seq:
            raise RuntimeError(f"bad sequence {d2d.sequence_number}, expected {self.recv_seq}")
        return off_pb.OfflineFrame.FromString(d2d.message)

    def payload_frame(self, payload_id, ptype, total, offset, body, flags):
        f = off_pb.OfflineFrame()
        f.version = off_pb.OfflineFrame.V1
        f.v1.type = off_pb.V1Frame.PAYLOAD_TRANSFER
        pt = f.v1.payload_transfer
        pt.packet_type = off_pb.PayloadTransferFrame.DATA
        pt.payload_header.id = payload_id
        pt.payload_header.type = ptype
        pt.payload_header.total_size = total
        pt.payload_chunk.offset = offset
        pt.payload_chunk.flags = flags
        if body is not None:
            pt.payload_chunk.body = body
        return f

    def send_bytes(self, data: bytes, payload_id: int):
        t = off_pb.PayloadTransferFrame.PayloadHeader.BYTES
        self.send_offline(self.payload_frame(payload_id, t, len(data), 0, data, 0))
        self.send_offline(self.payload_frame(payload_id, t, len(data), len(data), None, LAST_CHUNK))

    def send_sharing(self, frame):
        self.send_bytes(frame.SerializeToString(), random.getrandbits(63))

    def recv_sharing(self):
        """Reads frames until a complete bytes payload arrives; answers keep-alives."""
        buffers = {}
        while True:
            f = self.recv_offline()
            if f.v1.type == off_pb.V1Frame.KEEP_ALIVE:
                if not f.v1.keep_alive.ack:
                    ka = off_pb.OfflineFrame()
                    ka.version = off_pb.OfflineFrame.V1
                    ka.v1.type = off_pb.V1Frame.KEEP_ALIVE
                    ka.v1.keep_alive.ack = True
                    self.send_offline(ka)
                continue
            if f.v1.type == off_pb.V1Frame.DISCONNECTION:
                raise ConnectionError("receiver disconnected")
            if f.v1.type != off_pb.V1Frame.PAYLOAD_TRANSFER:
                continue
            pt = f.v1.payload_transfer
            buf = buffers.setdefault(pt.payload_header.id, b"") + pt.payload_chunk.body
            buffers[pt.payload_header.id] = buf
            if pt.payload_chunk.flags & LAST_CHUNK:
                return wf_pb.Frame.FromString(buf)

    def sharing(self, ftype):
        f = wf_pb.Frame()
        f.version = wf_pb.Frame.V1
        f.v1.type = ftype
        return f

    def send(self, url=None, text=None, path=None):
        self.handshake()
        self.recv_sharing()  # receiver's paired key encryption
        pke = self.sharing(wf_pb.V1Frame.PAIRED_KEY_ENCRYPTION)
        pke.v1.paired_key_encryption.secret_id_hash = os.urandom(6)
        pke.v1.paired_key_encryption.signed_data = os.urandom(72)
        self.send_sharing(pke)
        self.recv_sharing()  # receiver's paired key result
        pkr = self.sharing(wf_pb.V1Frame.PAIRED_KEY_RESULT)
        pkr.v1.paired_key_result.status = wf_pb.PairedKeyResultFrame.UNABLE
        self.send_sharing(pkr)

        intro = self.sharing(wf_pb.V1Frame.INTRODUCTION)
        payload_id = random.getrandbits(63)
        if path:
            size = os.path.getsize(path)
            meta = intro.v1.introduction.file_metadata.add()
            meta.name = os.path.basename(path)
            meta.size = size
            meta.mime_type = mimetypes.guess_type(path)[0] or "application/octet-stream"
            meta.payload_id = payload_id
        else:
            content = url if url else text
            meta = intro.v1.introduction.text_metadata.add()
            meta.type = wf_pb.TextMetadata.URL if url else wf_pb.TextMetadata.TEXT
            meta.text_title = content[:40]
            meta.size = len(content.encode())
            meta.payload_id = payload_id
        self.send_sharing(intro)
        print("Introduction sent, waiting for the receiver to accept...")

        response = self.recv_sharing()
        status = response.v1.connection_response.status
        if status != wf_pb.ConnectionResponseFrame.ACCEPT:
            print(f"Rejected: {wf_pb.ConnectionResponseFrame.Status.Name(status)}")
            return False
        print("Accepted")

        if path:
            t = off_pb.PayloadTransferFrame.PayloadHeader.FILE
            offset = 0
            with open(path, "rb") as fh:
                while True:
                    chunk = fh.read(CHUNK_SIZE)
                    if not chunk:
                        break
                    self.send_offline(self.payload_frame(payload_id, t, size, offset, chunk, 0))
                    offset += len(chunk)
            self.send_offline(self.payload_frame(payload_id, t, size, offset, None, LAST_CHUNK))
        else:
            self.send_bytes(content.encode(), payload_id)

        # Wait for the receiver to disconnect (it does so after handling the payload).
        try:
            while True:
                self.recv_offline()
        except (ConnectionError, OSError):
            pass
        print("Done")
        return True


def main():
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("host")
    p.add_argument("port", type=int)
    g = p.add_mutually_exclusive_group(required=True)
    g.add_argument("--url")
    g.add_argument("--text")
    g.add_argument("--file")
    p.add_argument("--name", default="qs_send.py")
    a = p.parse_args()
    ok = Sender(a.host, a.port, a.name).send(url=a.url, text=a.text, path=a.file)
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
