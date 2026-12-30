#!/usr/bin/env python3
"""Deterministic synthetic verification media fixture generator for Dialbird (G04).

Produces a 100% original, royalty-free, byte-reproducible synthetic media fixture pack
plus a SHA-256 `manifest.json` using only the Python 3 standard library. Optional
`--use-ffmpeg` synthesis is supported when `ffmpeg` is available on PATH, with a
deterministic pure-Python container fallback so every CI and local environment runs
cleanly with zero external pip dependencies.

Usage:
    python android/scripts/generate_verification_media.py --output-dir <dir>
    python android/scripts/generate_verification_media.py --output-dir <dir> --verify-only --format json
"""

from __future__ import annotations

import argparse
import hashlib
import json
import pathlib
import shutil
import struct
import subprocess
import sys
from typing import Any

SCHEMA_VERSION = "1.0.0"
FIXTURE_VERSION = "2026.12.30-g04-v1"
TS_PACKET_SIZE = 188
TS_SYNC_BYTE = 0x47
PAT_PID = 0x0000
PMT_PID = 0x1000
VIDEO_PID = 0x0100
AUDIO_PID = 0x0101
PRIVATE_PID = 0x0102
STREAM_TYPE_H264 = 0x1B
STREAM_TYPE_AAC_ADTS = 0x0F
STREAM_TYPE_PRIVATE_DATA = 0x06


# ---------------------------------------------------------------------------
# MPEG-2 Transport Stream (188-byte packet) deterministic synthesis
# ---------------------------------------------------------------------------

def _mpeg2_crc32(data: bytes) -> int:
    crc = 0xFFFFFFFF
    for byte in data:
        crc ^= byte << 24
        for _ in range(8):
            if crc & 0x80000000:
                crc = ((crc << 1) ^ 0x04C11DB7) & 0xFFFFFFFF
            else:
                crc = (crc << 1) & 0xFFFFFFFF
    return crc


def _encode_pts(pts_90khz: int, marker_prefix: int = 0x20) -> bytes:
    """Encode a 33-bit 90 kHz PTS into 5 PES header bytes."""
    pts = pts_90khz & ((1 << 33) - 1)
    b0 = marker_prefix | (((pts >> 30) & 0x07) << 1) | 0x01
    b1 = (pts >> 22) & 0xFF
    b2 = (((pts >> 15) & 0x7F) << 1) | 0x01
    b3 = (pts >> 7) & 0xFF
    b4 = ((pts & 0x7F) << 1) | 0x01
    return bytes((b0, b1, b2, b3, b4))


def _encode_pcr(pcr_base_90khz: int) -> bytes:
    """Encode a 6-byte MPEG-TS PCR field (33-bit base + 6 reserved + 9-bit ext=0)."""
    base = pcr_base_90khz & ((1 << 33) - 1)
    return bytes((
        (base >> 25) & 0xFF,
        (base >> 17) & 0xFF,
        (base >> 9) & 0xFF,
        (base >> 1) & 0xFF,
        ((base & 0x01) << 7) | 0x7E,
        0x00,
    ))


def _build_psi_packet(pid: int, section: bytes, cc: int) -> bytes:
    crc = _mpeg2_crc32(section)
    full_section = b"\x00" + section + struct.pack(">I", crc)
    header = bytes((
        TS_SYNC_BYTE,
        0x40 | ((pid >> 8) & 0x1F),
        pid & 0xFF,
        0x10 | (cc & 0x0F),
    ))
    pad_len = TS_PACKET_SIZE - len(header) - len(full_section)
    if pad_len < 0:
        raise ValueError(f"PSI section too large for single TS packet: {len(full_section)}")
    return header + full_section + (b"\xFF" * pad_len)


def _build_pat_packet(cc: int = 0) -> bytes:
    # Standard PAT: transport_stream_id=1, version=0, current=1, section=0, last=0, program 1 -> PMT_PID
    sec_body = struct.pack(">HBBBHH", 0x0001, 0xC1, 0x00, 0x00, 0x0001, 0xE000 | PMT_PID)
    section = struct.pack(">BH", 0x00, 0xB000 | (len(sec_body) + 4)) + sec_body
    return _build_psi_packet(PAT_PID, section, cc)


def _build_pmt_packet(pcr_pid: int, streams: list[tuple[int, int]], cc: int = 0) -> bytes:
    # streams: list of (stream_type, elementary_pid)
    entries = b"".join(
        struct.pack(">BHH", stype, 0xE000 | epid, 0xF000)
        for stype, epid in streams
    )
    sec_body = struct.pack(">HBBBHH", 0x0001, 0xC1, 0x00, 0x00, 0xE000 | pcr_pid, 0xF000) + entries
    section = struct.pack(">BH", 0x02, 0xB000 | (len(sec_body) + 4)) + sec_body
    return _build_psi_packet(PMT_PID, section, cc)


def _build_pes_packet(stream_id: int, pts_90khz: int, payload: bytes) -> bytes:
    pts_bytes = _encode_pts(pts_90khz)
    pes_header_data_len = len(pts_bytes)
    # 3 optional PES header bytes (0x80, 0x80=PTS present, header_data_length) + pts + payload
    pes_length = 3 + pes_header_data_len + len(payload)
    if pes_length > 0xFFFF:
        pes_length = 0  # unbounded (valid for video PES)
    return (
        b"\x00\x00\x01"
        + bytes((stream_id,))
        + struct.pack(">H", pes_length)
        + bytes((0x80, 0x80, pes_header_data_len))
        + pts_bytes
        + payload
    )


def _packetize_pes(
    pid: int,
    pes: bytes,
    cc_state: dict[int, int],
    *,
    pcr_90khz: int | None = None,
    discontinuity: bool = False,
) -> bytes:
    out = bytearray()
    offset = 0
    first = True
    while offset < len(pes):
        cc = cc_state.get(pid, 0) & 0x0F
        cc_state[pid] = (cc + 1) & 0x0F

        adaptation = bytearray()
        if first and (pcr_90khz is not None or discontinuity):
            flags = 0x00
            if discontinuity:
                flags |= 0x80
            if pcr_90khz is not None:
                flags |= 0x10
            adaptation.append(flags)
            if pcr_90khz is not None:
                adaptation.extend(_encode_pcr(pcr_90khz))

        max_payload = TS_PACKET_SIZE - 4 - (1 + len(adaptation) if adaptation else 0)
        remaining = len(pes) - offset
        take = min(remaining, max_payload)
        stuffing = max_payload - take

        if stuffing > 0 or adaptation:
            if not adaptation:
                if stuffing == 1:
                    # adaptation_field_length = 0 consumes 1 byte
                    adapt_bytes = b"\x00"
                else:
                    adapt_bytes = bytes((stuffing - 1, 0x00)) + (b"\xFF" * (stuffing - 2))
            else:
                if stuffing > 0:
                    adaptation.extend(b"\xFF" * stuffing)
                adapt_bytes = bytes((len(adaptation),)) + bytes(adaptation)
            afc = 0x30  # adaptation + payload
        else:
            adapt_bytes = b""
            afc = 0x10  # payload only

        pusi = 0x40 if first else 0x00
        header = bytes((
            TS_SYNC_BYTE,
            pusi | ((pid >> 8) & 0x1F),
            pid & 0xFF,
            afc | cc,
        ))
        chunk = pes[offset : offset + take]
        pkt = header + adapt_bytes + chunk
        assert len(pkt) == TS_PACKET_SIZE, f"Invalid TS packet length {len(pkt)}"
        out.extend(pkt)
        offset += take
        first = False
    return bytes(out)


def _silent_adts_aac_frame() -> bytes:
    """Valid 7-byte ADTS header + minimal stereo 48 kHz silent AAC-LC raw data block."""
    # Minimal AAC-LC stereo CPE silent payload (14 bytes total frame length)
    payload = bytes((0x21, 0x10, 0x04, 0x60, 0x8C, 0x1C, 0x00))
    frame_len = 7 + len(payload)
    # sync=0xFFF, ID=0 (MPEG-4), layer=00, protection_absent=1 -> 0xFF, 0xF1
    # profile=1 (AAC-LC -> 01), sampling_freq_idx=3 (48kHz -> 0011), private=0, channel_cfg=2 (010)
    b2 = (0x01 << 6) | (0x03 << 2) | ((0x02 >> 2) & 0x01)
    b3 = ((0x02 & 0x03) << 6) | ((frame_len >> 11) & 0x03)
    b4 = (frame_len >> 3) & 0xFF
    b5 = ((frame_len & 0x07) << 5) | 0x1F
    b6 = 0xFC
    return bytes((0xFF, 0xF1, b2, b3, b4, b5, b6)) + payload


def _synthetic_h264_access_unit(frame_index: int) -> bytes:
    """Deterministic Annex-B H.264 AUD + Baseline SPS/PPS + synthetic IDR slice NAL."""
    aud = b"\x00\x00\x00\x01\x09\x10"
    # Baseline Profile 64x64 SPS & PPS (deterministic valid NAL framing)
    sps = b"\x00\x00\x00\x01\x67\x42\xC0\x0A\xDA\x0F\x0A\x68\x40\x00\x00\x03\x00\x40\x00\x00\x0C\x03\xC4\x89\x54\x80"
    pps = b"\x00\x00\x00\x01\x68\xCE\x3C\x80"
    idr_body = bytes((0x88, 0x84, 0x21, (frame_index & 0x7F) | 0x80)) + bytes(
        ((frame_index * 17 + i * 31) & 0xFF) for i in range(48)
    )
    idr = b"\x00\x00\x00\x01\x65" + idr_body
    return aud + sps + pps + idr


def build_audio_only_ts() -> bytes:
    """MPEG-TS containing ONLY an AAC-ADTS audio PID (zero video PID)."""
    cc: dict[int, int] = {}
    out = bytearray()
    adts_burst = _silent_adts_aac_frame() * 4  # ~85 ms per PES
    for i in range(36):
        if i % 12 == 0:
            pat_cc = cc.get(PAT_PID, 0)
            cc[PAT_PID] = (pat_cc + 1) & 0x0F
            pmt_cc = cc.get(PMT_PID, 0)
            cc[PMT_PID] = (pmt_cc + 1) & 0x0F
            out.extend(_build_pat_packet(pat_cc))
            out.extend(_build_pmt_packet(AUDIO_PID, [(STREAM_TYPE_AAC_ADTS, AUDIO_PID)], pmt_cc))
        pts = 90_000 + i * 7_680  # 4 frames * 1024 / 48000 * 90000 = 7680 ticks
        pes = _build_pes_packet(0xC0, pts, adts_burst)
        out.extend(_packetize_pes(AUDIO_PID, pes, cc, pcr_90khz=pts if i % 6 == 0 else None))
    return bytes(out)


def build_silent_video_ts() -> bytes:
    """MPEG-TS containing ONLY an H.264 video PID (zero audio PID)."""
    cc: dict[int, int] = {}
    out = bytearray()
    for i in range(30):
        if i % 10 == 0:
            pat_cc = cc.get(PAT_PID, 0)
            cc[PAT_PID] = (pat_cc + 1) & 0x0F
            pmt_cc = cc.get(PMT_PID, 0)
            cc[PMT_PID] = (pmt_cc + 1) & 0x0F
            out.extend(_build_pat_packet(pat_cc))
            out.extend(_build_pmt_packet(VIDEO_PID, [(STREAM_TYPE_H264, VIDEO_PID)], pmt_cc))
        pts = 90_000 + i * 3_000  # 30 fps
        pes = _build_pes_packet(0xE0, pts, _synthetic_h264_access_unit(i))
        out.extend(_packetize_pes(VIDEO_PID, pes, cc, pcr_90khz=pts if i % 5 == 0 else None))
    return bytes(out)


def build_pts_discontinuity_ts() -> bytes:
    """MPEG-TS with video+audio and a deliberate TS discontinuity flag + 10-minute PTS jump."""
    cc: dict[int, int] = {}
    out = bytearray()
    streams = [(STREAM_TYPE_H264, VIDEO_PID), (STREAM_TYPE_AAC_ADTS, AUDIO_PID)]
    adts_chunk = _silent_adts_aac_frame() * 2

    def emit_tables() -> None:
        pat_cc = cc.get(PAT_PID, 0)
        cc[PAT_PID] = (pat_cc + 1) & 0x0F
        pmt_cc = cc.get(PMT_PID, 0)
        cc[PMT_PID] = (pmt_cc + 1) & 0x0F
        out.extend(_build_pat_packet(pat_cc))
        out.extend(_build_pmt_packet(VIDEO_PID, streams, pmt_cc))

    # Segment A: PTS 1.0s .. 2.0s
    emit_tables()
    for i in range(15):
        pts = 90_000 + i * 3_000
        out.extend(_packetize_pes(VIDEO_PID, _build_pes_packet(0xE0, pts, _synthetic_h264_access_unit(i)), cc, pcr_90khz=pts if i == 0 else None))
        out.extend(_packetize_pes(AUDIO_PID, _build_pes_packet(0xC0, pts, adts_chunk), cc))

    # Deliberate +10 minute (+54,000,000 ticks at 90 kHz) PTS jump with TS discontinuity_indicator=1
    emit_tables()
    jump_base = 90_000 + 54_000_000
    for i in range(15):
        pts = jump_base + i * 3_000
        out.extend(
            _packetize_pes(
                VIDEO_PID,
                _build_pes_packet(0xE0, pts, _synthetic_h264_access_unit(100 + i)),
                cc,
                pcr_90khz=pts if i == 0 else None,
                discontinuity=(i == 0),
            )
        )
        out.extend(_packetize_pes(AUDIO_PID, _build_pes_packet(0xC0, pts, adts_chunk), cc, discontinuity=(i == 0)))
    return bytes(out)


def build_hls_segment_ts(segment_index: int, start_pts_90khz: int, duration_frames: int = 24) -> bytes:
    """Valid 188-byte MPEG-TS segment for rolling HLS window verification (T04)."""
    cc: dict[int, int] = {}
    out = bytearray()
    streams = [(STREAM_TYPE_H264, VIDEO_PID), (STREAM_TYPE_AAC_ADTS, AUDIO_PID)]
    adts_chunk = _silent_adts_aac_frame() * 2
    out.extend(_build_pat_packet(0))
    out.extend(_build_pmt_packet(VIDEO_PID, streams, 0))
    for i in range(duration_frames):
        pts = start_pts_90khz + i * 15_000  # 24 frames * 15000 = 360000 ticks = 4.000 s
        out.extend(
            _packetize_pes(
                VIDEO_PID,
                _build_pes_packet(0xE0, pts, _synthetic_h264_access_unit(segment_index * 100 + i)),
                cc,
                pcr_90khz=pts if i % 6 == 0 else None,
            )
        )
        out.extend(_packetize_pes(AUDIO_PID, _build_pes_packet(0xC0, pts, adts_chunk), cc))
    return bytes(out)


def build_companion_part_ts(marker_ascii: str, start_pts_90khz: int) -> bytes:
    """Valid MPEG-TS >= 4096 bytes embedding a deterministic ASCII marker inside a private PES stream (D04)."""
    cc: dict[int, int] = {}
    out = bytearray()
    streams = [
        (STREAM_TYPE_H264, VIDEO_PID),
        (STREAM_TYPE_AAC_ADTS, AUDIO_PID),
        (STREAM_TYPE_PRIVATE_DATA, PRIVATE_PID),
    ]
    out.extend(_build_pat_packet(0))
    out.extend(_build_pmt_packet(VIDEO_PID, streams, 0))
    marker_payload = (marker_ascii.encode("ascii") + b"\x00") * 8
    out.extend(_packetize_pes(PRIVATE_PID, _build_pes_packet(0xBD, start_pts_90khz, marker_payload), cc))
    adts_chunk = _silent_adts_aac_frame() * 2
    # Emit enough TS packets so each part exceeds MIN_VALID_TS_BYTES (>= 4096 bytes).
    for i in range(28):
        pts = start_pts_90khz + i * 3_000
        out.extend(
            _packetize_pes(
                VIDEO_PID,
                _build_pes_packet(0xE0, pts, _synthetic_h264_access_unit(i)),
                cc,
                pcr_90khz=pts if i % 7 == 0 else None,
            )
        )
        out.extend(_packetize_pes(AUDIO_PID, _build_pes_packet(0xC0, pts, adts_chunk), cc))
    assert len(out) >= 4096 and len(out) % TS_PACKET_SIZE == 0
    return bytes(out)


# ---------------------------------------------------------------------------
# ISO BMFF MP4 VFR (`stts` variable frame duration) deterministic synthesis
# ---------------------------------------------------------------------------

def _mp4_box(box_type: bytes, payload: bytes) -> bytes:
    return struct.pack(">I4s", 8 + len(payload), box_type) + payload


def _mp4_full_box(box_type: bytes, version: int, flags: int, payload: bytes) -> bytes:
    vf = struct.pack(">I", ((version & 0xFF) << 24) | (flags & 0xFFFFFF))
    return _mp4_box(box_type, vf + payload)


def build_vfr_cadence_mp4() -> bytes:
    """Valid ISO BMFF MP4 container with variable-frame-rate `stts` (23.976 / 29.97 / 59.94 fps)."""
    timescale = 90_000
    # 24 frames @ 23.976 fps (3753 ticks), 30 frames @ 29.97 fps (3003 ticks), 60 frames @ 59.94 fps (1501 ticks)
    stts_entries = [(24, 3_753), (30, 3_003), (60, 1_501)]
    sample_count = sum(cnt for cnt, _ in stts_entries)
    total_duration = sum(cnt * delta for cnt, delta in stts_entries)
    sample_size = 32
    mdat_payload = b"".join(
        struct.pack(">II", 24, idx) + bytes(((idx * 13 + b) & 0xFF) for b in range(24))
        for idx in range(sample_count)
    )

    ftyp = _mp4_box(b"ftyp", b"isom" + struct.pack(">I", 0x00000200) + b"isomiso2avc1mp41")

    identity_matrix = struct.pack(">9I", 0x00010000, 0, 0, 0, 0x00010000, 0, 0, 0, 0x40000000)
    mvhd = _mp4_full_box(
        b"mvhd",
        0,
        0,
        struct.pack(">IIII", 0, 0, timescale, total_duration)
        + struct.pack(">IH", 0x00010000, 0x0100)
        + (b"\x00" * 10)
        + identity_matrix
        + (b"\x00" * 24)
        + struct.pack(">I", 2),
    )
    tkhd = _mp4_full_box(
        b"tkhd",
        0,
        0x000003,  # track enabled + in movie
        struct.pack(">IIIII", 0, 0, 1, 0, total_duration)
        + (b"\x00" * 8)
        + struct.pack(">HHHH", 0, 0, 0, 0)
        + identity_matrix
        + struct.pack(">II", 64 << 16, 64 << 16),
    )
    mdhd = _mp4_full_box(
        b"mdhd",
        0,
        0,
        struct.pack(">IIIIHH", 0, 0, timescale, total_duration, 0x55C4, 0),
    )
    hdlr = _mp4_full_box(
        b"hdlr",
        0,
        0,
        struct.pack(">I4sIII", 0, b"vide", 0, 0, 0) + b"Dialbird Synthetic VFR Video\x00",
    )
    vmhd = _mp4_full_box(b"vmhd", 0, 1, struct.pack(">HHHH", 0, 0, 0, 0))
    url_box = _mp4_full_box(b"url ", 0, 1, b"")
    dref = _mp4_full_box(b"dref", 0, 0, struct.pack(">I", 1) + url_box)
    dinf = _mp4_box(b"dinf", dref)

    avcc = _mp4_box(
        b"avcC",
        bytes((0x01, 0x42, 0xC0, 0x0A, 0xFF, 0xE1, 0x00, 0x08))
        + b"\x67\x42\xC0\x0A\xDA\x0F\x0A\x68"
        + bytes((0x01, 0x00, 0x04))
        + b"\x68\xCE\x3C\x80",
    )
    avc1_body = (
        (b"\x00" * 6)
        + struct.pack(">H", 1)
        + (b"\x00" * 16)
        + struct.pack(">HHII", 64, 64, 0x00480000, 0x00480000)
        + (b"\x00" * 4)
        + struct.pack(">H", 1)
        + (b"\x00" * 32)
        + struct.pack(">Hh", 0x0018, -1)
        + avcc
    )
    stsd = _mp4_full_box(b"stsd", 0, 0, struct.pack(">I", 1) + _mp4_box(b"avc1", avc1_body))
    stts = _mp4_full_box(
        b"stts",
        0,
        0,
        struct.pack(">I", len(stts_entries))
        + b"".join(struct.pack(">II", cnt, delta) for cnt, delta in stts_entries),
    )
    stsc = _mp4_full_box(b"stsc", 0, 0, struct.pack(">IIII", 1, 1, sample_count, 1))
    stsz = _mp4_full_box(b"stsz", 0, 0, struct.pack(">II", sample_size, sample_count))

    def build_moov(mdat_data_offset: int) -> bytes:
        stco = _mp4_full_box(b"stco", 0, 0, struct.pack(">II", 1, mdat_data_offset))
        stbl = _mp4_box(b"stbl", stsd + stts + stsc + stsz + stco)
        minf = _mp4_box(b"minf", vmhd + dinf + stbl)
        mdia = _mp4_box(b"mdia", mdhd + hdlr + minf)
        trak = _mp4_box(b"trak", tkhd + mdia)
        return _mp4_box(b"moov", mvhd + trak)

    moov_placeholder = build_moov(0)
    mdat_data_offset = len(ftyp) + len(moov_placeholder) + 8
    moov = build_moov(mdat_data_offset)
    mdat = _mp4_box(b"mdat", mdat_payload)
    return ftyp + moov + mdat


# ---------------------------------------------------------------------------
# Matroska / EBML v4 subtitle-only edition pair synthesis
# ---------------------------------------------------------------------------

def _ebml_vint_size(length: int) -> bytes:
    if length < 0x7F:
        return bytes((0x80 | length,))
    if length < 0x3FFF:
        return struct.pack(">H", 0x4000 | length)
    if length < 0x1FFFFF:
        val = 0x200000 | length
        return bytes(((val >> 16) & 0xFF, (val >> 8) & 0xFF, val & 0xFF))
    return struct.pack(">I", 0x10000000 | length)


def _ebml_el(el_id: bytes, payload: bytes) -> bytes:
    return el_id + _ebml_vint_size(len(payload)) + payload


def _ebml_uint(el_id: bytes, value: int) -> bytes:
    if value == 0:
        raw = b"\x00"
    else:
        raw = value.to_bytes((value.bit_length() + 7) // 8, "big")
    return _ebml_el(el_id, raw)


def _ebml_str(el_id: bytes, text: str) -> bytes:
    return _ebml_el(el_id, text.encode("utf-8"))


def _ebml_float64(el_id: bytes, value: float) -> bytes:
    return _ebml_el(el_id, struct.pack(">d", value))


def build_synthetic_mkv(
    *,
    title: str,
    duration_ms: float,
    edition_uid: int,
    subtitle_track_name: str,
    subtitle_lang: str,
    subtitle_forced: bool,
) -> bytes:
    """Valid EBML v4 Matroska container distinguishing Theatrical vs Extended edition metadata & subtitle tracks."""
    ebml_header = _ebml_el(
        b"\x1A\x45\xDF\xA3",
        _ebml_uint(b"\x42\x86", 1)
        + _ebml_uint(b"\x42\xF7", 1)
        + _ebml_uint(b"\x42\xF2", 4)
        + _ebml_uint(b"\x42\xF3", 8)
        + _ebml_str(b"\x42\x82", "matroska")
        + _ebml_uint(b"\x42\x87", 4)
        + _ebml_uint(b"\x42\x85", 2),
    )

    segment_uid = hashlib.sha256(f"{FIXTURE_VERSION}:{title}:{edition_uid}".encode("utf-8")).digest()[:16]
    info = _ebml_el(
        b"\x15\x49\xA9\x66",
        _ebml_el(b"\x73\xA4", segment_uid)
        + _ebml_uint(b"\x2A\xD7\xB1", 1_000_000)  # TimestampScale = 1 ms
        + _ebml_float64(b"\x44\x89", duration_ms)
        + _ebml_str(b"\x7B\xA9", title)
        + _ebml_str(b"\x4D\x80", "Dialbird Synthetic Fixture Generator")
        + _ebml_str(b"\x57\x41", f"generate_verification_media.py {FIXTURE_VERSION}"),
    )

    video_track = _ebml_el(
        b"\xAE",
        _ebml_uint(b"\xD7", 1)
        + _ebml_uint(b"\x73\xC5", edition_uid * 10 + 1)
        + _ebml_uint(b"\x83", 1)  # Video
        + _ebml_str(b"\x86", "V_MPEG4/ISO/AVC")
        + _ebml_el(b"\xE0", _ebml_uint(b"\xB0", 64) + _ebml_uint(b"\xBA", 64)),
    )
    audio_track = _ebml_el(
        b"\xAE",
        _ebml_uint(b"\xD7", 2)
        + _ebml_uint(b"\x73\xC5", edition_uid * 10 + 2)
        + _ebml_uint(b"\x83", 2)  # Audio
        + _ebml_str(b"\x22\xB5\x9C", "eng")
        + _ebml_str(b"\x86", "A_AAC")
        + _ebml_el(b"\xE1", _ebml_float64(b"\xB5", 48000.0) + _ebml_uint(b"\x9F", 2)),
    )
    subtitle_track = _ebml_el(
        b"\xAE",
        _ebml_uint(b"\xD7", 3)
        + _ebml_uint(b"\x73\xC5", edition_uid * 10 + 3)
        + _ebml_uint(b"\x83", 17)  # Subtitle
        + _ebml_uint(b"\x55\xAA", 1 if subtitle_forced else 0)  # FlagForced
        + _ebml_str(b"\x53\x6E", subtitle_track_name)
        + _ebml_str(b"\x22\xB5\x9C", subtitle_lang)
        + _ebml_str(b"\x86", "S_TEXT/UTF8"),
    )
    tracks = _ebml_el(b"\x16\x54\xAE\x6B", video_track + audio_track + subtitle_track)

    # Single deterministic Cluster with a SimpleBlock on track 1 + subtitle cue block on track 3
    video_block = b"\x81\x00\x00\x80" + _synthetic_h264_access_unit(edition_uid)
    sub_text = f"[{title}] Synthetic verification cue ({subtitle_track_name})".encode("utf-8")
    sub_block = b"\x83\x00\x64\x00" + sub_text
    cluster = _ebml_el(
        b"\x1F\x43\xB6\x75",
        _ebml_uint(b"\xE7", 0)
        + _ebml_el(b"\xA3", video_block)
        + _ebml_el(b"\xA3", sub_block),
    )

    segment = _ebml_el(b"\x18\x53\x80\x67", info + tracks + cluster)
    return ebml_header + segment


# ---------------------------------------------------------------------------
# External subtitle & playlist generators
# ---------------------------------------------------------------------------

def build_en_srt() -> bytes:
    return (
        "1\r\n"
        "00:00:01,000 --> 00:00:04,500\r\n"
        "Dialbird synthetic verification subtitle (English).\r\n"
        "\r\n"
        "2\r\n"
        "00:00:05,000 --> 00:00:08,500\r\n"
        "Theatrical edition cue two.\r\n"
    ).encode("utf-8")


def build_fr_forced_srt() -> bytes:
    return (
        "1\r\n"
        "00:00:02,000 --> 00:00:05,000\r\n"
        "PARIS — 2026 (sous-titre forcé synthétique)\r\n"
    ).encode("utf-8")


def build_en_sdh_vtt() -> bytes:
    return (
        "WEBVTT\n"
        "\n"
        "00:00:01.000 --> 00:00:04.500\n"
        "[Soft chime rings]\n"
        "NARRATOR: Dialbird synthetic SDH cue.\n"
        "\n"
        "00:00:05.000 --> 00:00:08.500\n"
        "[Door clicks shut]\n"
    ).encode("utf-8")


def build_es_ttml() -> bytes:
    return (
        '<?xml version="1.0" encoding="UTF-8"?>\n'
        '<tt xml:lang="es" xmlns="http://www.w3.org/ns/ttml">\n'
        "  <body>\n"
        "    <div>\n"
        '      <p begin="00:00:01.000" end="00:00:04.500">Subtítulo sintético de verificación en español.</p>\n'
        '      <p begin="00:00:05.000" end="00:00:08.500">Segunda línea de prueba TTML.</p>\n'
        "    </div>\n"
        "  </body>\n"
        "</tt>\n"
    ).encode("utf-8")


def build_hls_playlist(media_sequence: int, segment_names: list[str]) -> bytes:
    lines = [
        "#EXTM3U",
        "#EXT-X-VERSION:3",
        "#EXT-X-TARGETDURATION:4",
        f"#EXT-X-MEDIA-SEQUENCE:{media_sequence}",
    ]
    for name in segment_names:
        lines.append("#EXTINF:4.000,")
        lines.append(name)
    return ("\n".join(lines) + "\n").encode("utf-8")


# ---------------------------------------------------------------------------
# Optional ffmpeg synthesis helper (gracefully falls back to pure Python)
# ---------------------------------------------------------------------------

def _try_ffmpeg_audio_only(dest: pathlib.Path) -> bool:
    ffmpeg = shutil.which("ffmpeg")
    if not ffmpeg:
        return False
    res = subprocess.run(
        [
            ffmpeg,
            "-y",
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            "lavfi",
            "-i",
            "sine=frequency=440:sample_rate=48000:duration=3",
            "-vn",
            "-c:a",
            "aac",
            "-b:a",
            "96k",
            "-f",
            "mpegts",
            str(dest),
        ],
        capture_output=True,
        check=False,
    )
    return res.returncode == 0 and dest.is_file() and dest.stat().st_size > 0


# ---------------------------------------------------------------------------
# Orchestration & SHA-256 manifest verification
# ---------------------------------------------------------------------------

def _sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def _sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        for chunk in iter(lambda: f.read(65536), b""):
            h.update(chunk)
    return h.hexdigest()


def _compute_manifest_digest(artifacts: list[dict[str, Any]]) -> str:
    h = hashlib.sha256()
    for item in sorted(artifacts, key=lambda x: x["path"]):
        h.update(f"{item['path']}:{item['sizeBytes']}:{item['sha256']}\n".encode("utf-8"))
    return h.hexdigest()


def generate_pack(output_dir: pathlib.Path, use_ffmpeg: bool = False) -> dict[str, Any]:
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "live_rotating").mkdir(parents=True, exist_ok=True)
    (output_dir / "companion_3part").mkdir(parents=True, exist_ok=True)

    used_ffmpeg = False
    specs: list[dict[str, Any]] = []

    def write_artifact(
        rel_path: str,
        data: bytes,
        *,
        category: str,
        findings: list[str],
        properties: dict[str, Any],
        expected_behavior: str,
    ) -> dict[str, Any]:
        target = output_dir / rel_path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        entry = {
            "path": rel_path,
            "sizeBytes": len(data),
            "sha256": _sha256_bytes(data),
            "category": category,
            "findings": findings,
            "properties": properties,
            "expectedBehavior": expected_behavior,
        }
        specs.append(entry)
        return entry

    # 1. audio_only.ts
    audio_dest = output_dir / "audio_only.ts"
    if use_ffmpeg and _try_ffmpeg_audio_only(audio_dest):
        used_ffmpeg = True
        audio_bytes = audio_dest.read_bytes()
        audio_mode = "ffmpeg_440hz_aac"
    else:
        audio_bytes = build_audio_only_ts()
        audio_mode = "pure_python_adts_aac"
    write_artifact(
        "audio_only.ts",
        audio_bytes,
        category="audio_only",
        findings=["G04", "G03", "U04"],
        properties={"container": "mpegts", "videoPids": [], "audioPids": [AUDIO_PID], "synthesis": audio_mode},
        expected_behavior="Opens as audio-only without video-frame stall fallback.",
    )

    # 2. silent_video.ts
    write_artifact(
        "silent_video.ts",
        build_silent_video_ts(),
        category="silent_video",
        findings=["G04", "G03", "P02"],
        properties={"container": "mpegts", "videoPids": [VIDEO_PID], "audioPids": [], "videoCodec": "h264"},
        expected_behavior="Renders video-only H.264 stream without audio underrun errors.",
    )

    # 3. vfr_cadence.mp4
    write_artifact(
        "vfr_cadence.mp4",
        build_vfr_cadence_mp4(),
        category="vfr_cadence",
        findings=["G04", "P06"],
        properties={
            "container": "mp4",
            "timescale": 90_000,
            "sttsFrameDurations": [[24, 3_753], [30, 3_003], [60, 1_501]],
            "simulatedFpsSteps": [23.976, 29.97, 59.94],
        },
        expected_behavior="Handles VFR stts cadence cleanly without AFR oscillation or seek drift.",
    )

    # 4. Subtitle-only edition pair + external SRT/VTT/TTML forced & SDH tracks
    write_artifact(
        "edition_theatrical.mkv",
        build_synthetic_mkv(
            title="Synthetic Horizon (Theatrical Edition)",
            duration_ms=6_720_000.0,
            edition_uid=101,
            subtitle_track_name="English Embedded",
            subtitle_lang="eng",
            subtitle_forced=False,
        ),
        category="edition_pair",
        findings=["P01", "P05", "G01", "G02", "G04"],
        properties={"container": "mkv", "edition": "Theatrical", "durationMs": 6_720_000, "embeddedSubtitleForced": False},
        expected_behavior="Remains distinct from Extended Edition across offline/local selection.",
    )
    write_artifact(
        "edition_extended.mkv",
        build_synthetic_mkv(
            title="Synthetic Horizon (Extended Edition)",
            duration_ms=7_740_000.0,
            edition_uid=202,
            subtitle_track_name="French Forced Embedded",
            subtitle_lang="fre",
            subtitle_forced=True,
        ),
        category="edition_pair",
        findings=["P01", "P05", "G01", "G02", "G04"],
        properties={"container": "mkv", "edition": "Extended", "durationMs": 7_740_000, "embeddedSubtitleForced": True},
        expected_behavior="Never silently replaced by Theatrical Edition on disconnect or source reorder.",
    )
    write_artifact(
        "edition_theatrical.en.srt",
        build_en_srt(),
        category="external_subtitle",
        findings=["P04", "G01", "G04"],
        properties={"format": "srt", "language": "en", "forced": False, "sdh": False},
        expected_behavior="Discovered as external English SubRip track.",
    )
    write_artifact(
        "edition_theatrical.fr.forced.srt",
        build_fr_forced_srt(),
        category="external_subtitle",
        findings=["P04", "U04", "G01", "G04"],
        properties={"format": "srt", "language": "fr", "forced": True, "sdh": False},
        expected_behavior="Discovered as forced French subtitle and preserved across engine handoff.",
    )
    write_artifact(
        "edition_theatrical.en.sdh.vtt",
        build_en_sdh_vtt(),
        category="external_subtitle",
        findings=["P04", "U04", "G01", "G04"],
        properties={"format": "vtt", "language": "en", "forced": False, "sdh": True},
        expected_behavior="Discovered as English SDH WebVTT subtitle distinct from standard English.",
    )
    write_artifact(
        "edition_theatrical.es.ttml",
        build_es_ttml(),
        category="external_subtitle",
        findings=["P04", "G01", "G04"],
        properties={"format": "ttml", "mimeType": "application/ttml+xml", "language": "es", "forced": False, "sdh": False},
        expected_behavior="Loaded with MIME type application/ttml+xml offline and locally.",
    )

    # 5. pts_discontinuity.ts
    write_artifact(
        "pts_discontinuity.ts",
        build_pts_discontinuity_ts(),
        category="pts_discontinuity",
        findings=["P06", "T04", "G04"],
        properties={"container": "mpegts", "ptsJumpTicks90kHz": 54_000_000, "ptsJumpSeconds": 600, "discontinuityFlag": True},
        expected_behavior="Maintains stable confirmed playback position across TS discontinuity flag and +10 min PTS jump.",
    )

    # 6. live_rotating HLS rolling 10-12s live window
    for idx in range(1, 5):
        seg_name = f"live_rotating/seg_{idx:03d}.ts"
        start_pts = 90_000 + (idx - 1) * 360_000
        write_artifact(
            seg_name,
            build_hls_segment_ts(idx, start_pts),
            category="live_hls_segment",
            findings=["T04", "G04"],
            properties={"container": "mpegts", "segmentIndex": idx, "durationSec": 4.0, "startPts90kHz": start_pts},
            expected_behavior="Contiguous rolling live segment for HLS timeshift window clamping.",
        )
    write_artifact(
        "live_rotating/playlist_v1.m3u8",
        build_hls_playlist(101, ["seg_001.ts", "seg_002.ts", "seg_003.ts"]),
        category="live_hls_playlist",
        findings=["T04", "G04"],
        properties={"mediaSequence": 101, "windowDurationSec": 12.0, "segments": ["seg_001.ts", "seg_002.ts", "seg_003.ts"]},
        expected_behavior="Initial rolling live window; -30s rewind must clamp to window start.",
    )
    write_artifact(
        "live_rotating/playlist_v2.m3u8",
        build_hls_playlist(102, ["seg_002.ts", "seg_003.ts", "seg_004.ts"]),
        category="live_hls_playlist",
        findings=["T04", "G04"],
        properties={"mediaSequence": 102, "windowDurationSec": 12.0, "segments": ["seg_002.ts", "seg_003.ts", "seg_004.ts"]},
        expected_behavior="Advanced rolling live window after seg_001 expires; rewind clamp advances cleanly.",
    )

    # 7. companion_3part mixed NAS/local continuation + HTTP 503 outage fixture (D04)
    part0 = write_artifact(
        "companion_3part/part0_nas.ts",
        build_companion_part_ts("PART0_NAS_SYNTHETIC", 90_000),
        category="companion_recording_part",
        findings=["D04", "U06", "G04"],
        properties={"segmentId": "seg_nas_0", "partIndex": 0, "storageTier": "nas_smb", "marker": "PART0_NAS_SYNTHETIC"},
        expected_behavior="Leading NAS part; simulated outage returns HTTP 503 without shifting part 1 to index 0.",
    )
    part1 = write_artifact(
        "companion_3part/part1_local.ts",
        build_companion_part_ts("PART1_LOCAL_SYNTHETIC", 990_000),
        category="companion_recording_part",
        findings=["D04", "U06", "G04"],
        properties={"segmentId": "seg_local_part1.ts", "partIndex": 1, "storageTier": "local_disk", "marker": "PART1_LOCAL_SYNTHETIC"},
        expected_behavior="Local continuation part 1 remains addressable at part=1 and seg_local_part1.ts during NAS outage.",
    )
    part2 = write_artifact(
        "companion_3part/part2_local.ts",
        build_companion_part_ts("PART2_LOCAL_SYNTHETIC", 1_890_000),
        category="companion_recording_part",
        findings=["D04", "U06", "G04"],
        properties={"segmentId": "seg_local_part2.ts", "partIndex": 2, "storageTier": "local_disk", "marker": "PART2_LOCAL_SYNTHETIC"},
        expected_behavior="Final local continuation part 2 serves cleanly and exercises post-EOF Replay from part 0.",
    )

    companion_manifest = {
        "schemaVersion": SCHEMA_VERSION,
        "recordingId": "00000000-0000-4000-8000-00000000d040",
        "manifestRevision": 1,
        "nasSlotReserved": True,
        "segments": [
            {
                "segmentId": "seg_nas_0",
                "partIndex": 0,
                "file": "part0_nas.ts",
                "storageTier": "nas_smb",
                "sizeBytes": part0["sizeBytes"],
                "sha256": part0["sha256"],
                "marker": "PART0_NAS_SYNTHETIC",
            },
            {
                "segmentId": "seg_local_part1.ts",
                "partIndex": 1,
                "file": "part1_local.ts",
                "storageTier": "local_disk",
                "sizeBytes": part1["sizeBytes"],
                "sha256": part1["sha256"],
                "marker": "PART1_LOCAL_SYNTHETIC",
            },
            {
                "segmentId": "seg_local_part2.ts",
                "partIndex": 2,
                "file": "part2_local.ts",
                "storageTier": "local_disk",
                "sizeBytes": part2["sizeBytes"],
                "sha256": part2["sha256"],
                "marker": "PART2_LOCAL_SYNTHETIC",
            },
        ],
        "outageSimulation": {
            "findingId": "D04",
            "unavailableSegmentId": "seg_nas_0",
            "unavailablePartIndex": 0,
            "expectedHttpStatus": 503,
            "retryable": True,
            "preserveSlotZeroIndex": True,
            "unaffectedSegments": [
                {"segmentId": "seg_local_part1.ts", "partIndex": 1, "expectedMarker": "PART1_LOCAL_SYNTHETIC"},
                {"segmentId": "seg_local_part2.ts", "partIndex": 2, "expectedMarker": "PART2_LOCAL_SYNTHETIC"},
            ],
        },
    }
    companion_manifest_bytes = (json.dumps(companion_manifest, indent=2, sort_keys=False) + "\n").encode("utf-8")
    write_artifact(
        "companion_3part/companion_manifest.json",
        companion_manifest_bytes,
        category="companion_manifest",
        findings=["D04", "G04"],
        properties={"manifestRevision": 1, "nasSlotReserved": True, "segmentCount": 3},
        expected_behavior="Defines immutable segment IDs and HTTP 503 outage contract for D04.",
    )

    manifest = {
        "schemaVersion": SCHEMA_VERSION,
        "fixtureVersion": FIXTURE_VERSION,
        "generatorMode": "ffmpeg" if used_ffmpeg else "pure_python",
        "totalFiles": len(specs),
        "totalBytes": sum(item["sizeBytes"] for item in specs),
        "manifestDigestSha256": _compute_manifest_digest(specs),
        "artifacts": specs,
    }
    manifest_path = output_dir / "manifest.json"
    manifest_path.write_text(json.dumps(manifest, indent=2) + "\n", encoding="utf-8")
    return manifest


def verify_pack(output_dir: pathlib.Path) -> tuple[bool, dict[str, Any]]:
    manifest_path = output_dir / "manifest.json"
    if not manifest_path.is_file():
        return False, {"ok": False, "error": f"Missing manifest: {manifest_path}"}
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    artifacts = manifest.get("artifacts", [])
    errors: list[str] = []

    if not artifacts:
        errors.append("manifest.json lists zero artifacts")

    for item in artifacts:
        rel = item["path"]
        fpath = output_dir / rel
        if not fpath.is_file():
            errors.append(f"Missing artifact: {rel}")
            continue
        actual_size = fpath.stat().st_size
        if actual_size != item["sizeBytes"]:
            errors.append(f"Size mismatch for {rel}: expected {item['sizeBytes']}, got {actual_size}")
        actual_sha = _sha256_file(fpath)
        if actual_sha != item["sha256"]:
            errors.append(f"SHA-256 mismatch for {rel}: expected {item['sha256']}, got {actual_sha}")
        if rel.endswith(".ts"):
            raw = fpath.read_bytes()
            if len(raw) == 0 or len(raw) % TS_PACKET_SIZE != 0 or raw[0] != TS_SYNC_BYTE:
                errors.append(f"Invalid MPEG-TS packet alignment in {rel}")
        elif rel.endswith(".mp4"):
            raw = fpath.read_bytes()
            if len(raw) < 12 or raw[4:8] != b"ftyp" or b"stts" not in raw:
                errors.append(f"Invalid MP4/stts box structure in {rel}")
        elif rel.endswith(".mkv"):
            raw = fpath.read_bytes()
            if not raw.startswith(b"\x1A\x45\xDF\xA3") or b"matroska" not in raw[:64]:
                errors.append(f"Invalid Matroska EBML header in {rel}")

    expected_digest = _compute_manifest_digest(artifacts)
    if manifest.get("manifestDigestSha256") != expected_digest:
        errors.append(
            f"Manifest aggregate digest mismatch: expected {expected_digest}, got {manifest.get('manifestDigestSha256')}"
        )

    # Verify companion marker bytes explicitly for D04
    marker_checks = [
        ("companion_3part/part0_nas.ts", b"PART0_NAS_SYNTHETIC"),
        ("companion_3part/part1_local.ts", b"PART1_LOCAL_SYNTHETIC"),
        ("companion_3part/part2_local.ts", b"PART2_LOCAL_SYNTHETIC"),
    ]
    for rel, marker in marker_checks:
        fpath = output_dir / rel
        if fpath.is_file() and marker not in fpath.read_bytes():
            errors.append(f"Missing expected D04 marker {marker!r} in {rel}")

    ok = len(errors) == 0
    report = {
        "ok": ok,
        "fixtureVersion": manifest.get("fixtureVersion"),
        "generatorMode": manifest.get("generatorMode"),
        "verifiedFiles": len(artifacts),
        "manifestDigestSha256": manifest.get("manifestDigestSha256"),
        "errors": errors,
    }
    return ok, report


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="Generate or verify Dialbird's versioned synthetic verification media pack (G04)."
    )
    parser.add_argument(
        "--output-dir",
        required=True,
        type=pathlib.Path,
        help="Target directory for synthetic fixtures and manifest.json.",
    )
    parser.add_argument(
        "--verify-only",
        action="store_true",
        help="Verify existing fixtures against manifest.json without modifying files.",
    )
    parser.add_argument(
        "--format",
        choices=("text", "json"),
        default="text",
        help="Output format (default: text).",
    )
    parser.add_argument(
        "--use-ffmpeg",
        action="store_true",
        help="Optionally synthesize 440Hz AAC audio_only.ts via ffmpeg if available (falls back to pure Python).",
    )
    args = parser.parse_args(argv)

    if args.verify_only:
        ok, report = verify_pack(args.output_dir)
        if args.format == "json":
            print(json.dumps(report, indent=2))
        else:
            if ok:
                print(
                    f"Verification OK: {report['verifiedFiles']} artifacts "
                    f"({report['fixtureVersion']}, mode={report['generatorMode']}, "
                    f"digest={report['manifestDigestSha256']})"
                )
            else:
                print("Verification FAILED:", file=sys.stderr)
                for err in report["errors"]:
                    print(f"  - {err}", file=sys.stderr)
        return 0 if ok else 1

    manifest = generate_pack(args.output_dir, use_ffmpeg=args.use_ffmpeg)
    ok, verify_report = verify_pack(args.output_dir)
    if not ok:
        print(f"Self-verification failed after generation: {verify_report['errors']}", file=sys.stderr)
        return 1

    if args.format == "json":
        print(json.dumps(manifest, indent=2))
    else:
        print(
            f"Generated {manifest['totalFiles']} synthetic verification fixtures "
            f"({manifest['totalBytes']} bytes) in {args.output_dir}\n"
            f"FixtureVersion: {manifest['fixtureVersion']} | Mode: {manifest['generatorMode']}\n"
            f"ManifestDigestSha256: {manifest['manifestDigestSha256']}"
        )
    return 0


if __name__ == "__main__":
    sys.exit(main())
