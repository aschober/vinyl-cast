"""Interop check: a reference Sendspin player (aiosendspin) connecting to Vinyl Cast's server.

Run by InteropHarnessTest. Prints `TOKEN <pairing token>` first (pair mode) so the harness can stage it,
then connects, collects what the server sends, verifies the audio decodes bit-exactly to the harness's
test signal, and writes a JSON report.
"""
from __future__ import annotations

import argparse
import asyncio
import io
import json
import secrets
import sys

import numpy as np
import soundfile as sf
from aiosendspin.client import SendspinClient
from aiosendspin.models.player import ClientHelloPlayerSupport, SupportedAudioFormat
from aiosendspin.models.types import AudioCodec, PlayerCommand, Roles
from aiosendspin.noise.keys import Identity, psk_id_for
from aiosendspin.noise.pairing_token import PSKPairingToken, encode_psk_token
from aiosendspin.noise.trust_store import ClientPairingConfig, InMemoryClientPairingStore, PairingPsk


def expected_signal(n: int) -> np.ndarray:
    """Must match InteropHarnessTest.sample(): integer-only so it is identical across languages."""
    i = np.arange(n, dtype=np.int64)
    tri = (i * 37) % 20000 - 10000
    noise = (((i * 1103515245 + 12345) & 0x7FFFFFFF) >> 16) % 201 - 100
    return np.stack([tri + noise, -tri + 2 * noise], axis=1).astype(np.int64)


def decode(codec: str, header: bytes | None, chunks: list[bytes], channels: int, bits: int, out: dict) -> np.ndarray:
    if codec == "flac":
        # A live stream's STREAMINFO says "total samples unknown" (0); libsndfile wants the real count.
        block = int.from_bytes(header[8:10], "big")
        si = bytearray(header)
        packed = int.from_bytes(si[18:26], "big")  # sample rate(20) channels(3) bps(5) total(36)
        packed = (packed & ~((1 << 36) - 1)) | (block * len(chunks))
        si[18:26] = packed.to_bytes(8, "big")
        data = io.BytesIO(bytes(si) + b"".join(chunks))
        pcm, _ = sf.read(data, dtype="int32", always_2d=True)  # libFLAC via libsndfile: CRC-checked
        return (pcm.astype(np.int64) >> (32 - bits)) >> (bits - 16)
    raw = b"".join(chunks)
    if bits == 16:
        return np.frombuffer(raw, dtype="<i2").astype(np.int64).reshape(-1, channels)
    b = np.frombuffer(raw, dtype=np.uint8).reshape(-1, 3)
    v = (b[:, 0].astype(np.int64) | (b[:, 1].astype(np.int64) << 8) | (b[:, 2].astype(np.int64) << 16))
    v = np.where(v & 0x800000, v - (1 << 24), v)
    return (v >> 8).reshape(-1, channels)


def find_offset(expected: np.ndarray, got: np.ndarray) -> int | None:
    probe = got[:64]
    for k in np.nonzero(expected[:, 0] == probe[0, 0])[0]:
        if k + len(got) <= len(expected) and np.array_equal(expected[k:k + 64], probe):
            return int(k)
    return None


async def session(connect, client: SendspinClient, seconds: float, report: dict, key: str) -> None:
    got = {"stream_start": None, "chunks": [], "send_ahead": [], "commands": [], "group": [], "metadata": [],
           "ended": None}
    client.add_stream_start_listener(lambda m: got.__setitem__("stream_start", m.payload.player.to_dict()))
    def on_chunk(ts, data, fmt, send_ahead):
        got["chunks"].append((ts, data))
        got["send_ahead"].append(send_ahead)
    client.add_audio_chunk_listener(on_chunk)
    client.add_server_command_listener(lambda p: got["commands"].append(p.to_dict()))
    client.add_group_update_listener(lambda p: got["group"].append(p.to_dict()))
    client.add_metadata_listener(
        lambda st: got["metadata"].append(st.metadata.title if st is not None and st.metadata else None))
    client.add_connection_ended_listener(lambda r: got.__setitem__("ended", str(r)))
    try:
        await connect(client)
        await asyncio.sleep(seconds)
    except Exception as e:  # noqa: BLE001
        got["error"] = f"{type(e).__name__}: {e}"
    finally:
        try:
            await client.disconnect()
        except Exception:  # noqa: BLE001
            pass

    out = {k: got[k] for k in ("stream_start", "commands", "group", "ended")}
    out["error"] = got.get("error")
    out["metadata_titles"] = got["metadata"]
    out["chunk_count"] = len(got["chunks"])
    if got["send_ahead"]:
        out["send_ahead_ms_median"] = float(np.median(got["send_ahead"])) / 1000
    ss = got["stream_start"]
    if ss and got["chunks"]:
        ts = [t for t, _ in got["chunks"]]
        out["timestamps_monotonic"] = all(b > a for a, b in zip(ts, ts[1:]))
        steps = sorted({b - a for a, b in zip(ts, ts[1:])})
        out["timestamp_steps_us"] = steps[:5]
        header = bytes(__import__("base64").b64decode(ss["codec_header"])) if ss.get("codec_header") else None
        pcm = decode(ss["codec"], header, [d for _, d in got["chunks"]], ss["channels"], ss["bit_depth"], out)
        out["decoded_frames"] = int(len(pcm))
        exp = expected_signal(48000 * 120)
        off = find_offset(exp, pcm)
        out["bit_exact"] = off is not None and bool(np.array_equal(exp[off:off + len(pcm)], pcm))
        out["signal_offset"] = off
    report[key] = out


async def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--url", help="client-initiated: dial the server at this ws:// URL")
    ap.add_argument("--listen-port", type=int, help="server-initiated: listen here and wait for the server")
    ap.add_argument("--mode", choices=["unpaired", "pair", "denied"], required=True)
    ap.add_argument("--codec", choices=["flac", "pcm", "pcm24"], default="flac")
    ap.add_argument("--seconds", type=float, default=3.0)
    ap.add_argument("--out", required=True)
    a = ap.parse_args()

    codec = {"flac": (AudioCodec.FLAC, 16), "pcm": (AudioCodec.PCM, 16), "pcm24": (AudioCodec.PCM, 24)}[a.codec]
    store = InMemoryClientPairingStore()
    identity = Identity.generate()
    report: dict = {"client_id": identity.peer_id}

    if a.mode == "unpaired":
        await store.store_pairing_config(ClientPairingConfig(unpaired_access_enabled=True))
    if a.mode == "pair":
        psk = secrets.token_bytes(32)
        await store.set_pairing_psk(PairingPsk(psk_id_for(psk), psk))
        print("TOKEN", encode_psk_token(PSKPairingToken(identity.peer_id, psk)), flush=True)
        await asyncio.sleep(1.0)  # let the harness stage it

    def make_client() -> SendspinClient:
        return SendspinClient(
            identity, "Interop Player", [Roles.PLAYER, Roles.METADATA],
            pairing_store=store,
            player_support=ClientHelloPlayerSupport(
                supported_formats=[
                    SupportedAudioFormat(codec=AudioCodec.PCM, channels=2, sample_rate=96000, bit_depth=24),  # not producible: skipped
                    SupportedAudioFormat(codec=codec[0], channels=2, sample_rate=48000, bit_depth=codec[1]),
                ],
                buffer_capacity=2_000_000,
            ),
            state_supported_commands=[PlayerCommand.VOLUME, PlayerCommand.MUTE],
        )

    listeners: list = []

    async def stop_listeners() -> None:
        while listeners:
            await listeners.pop().stop()

    if a.listen_port:
        from aiosendspin.client import ClientListener

        async def connect(client: SendspinClient) -> None:
            connected = asyncio.Event()

            async def handle(ws) -> None:
                connected.set()
                await client.attach_websocket(ws)  # serves the connection until it ends

            listener = ClientListener(client_id=identity.peer_id, on_connection=handle, port=a.listen_port,
                                      advertise_mdns=False)
            await listener.start()
            listeners.append(listener)
            print("LISTENING", flush=True)
            await asyncio.wait_for(connected.wait(), 20)
    else:
        async def connect(client: SendspinClient) -> None:
            await client.connect(a.url)

    await session(connect, make_client(), a.seconds, report, "first")
    await stop_listeners()
    if a.mode == "pair":
        report["records_after_pairing"] = len(await store.list_records())
        await session(connect, make_client(), a.seconds, report, "second")  # must now be paired (long-term PSK)
        await stop_listeners()

    with open(a.out, "w") as f:
        json.dump(report, f, indent=2, default=str)
    print("DONE", flush=True)


if __name__ == "__main__":
    asyncio.run(main())
