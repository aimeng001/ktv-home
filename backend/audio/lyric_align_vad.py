#!/usr/bin/env python3
"""
Ultra-lightweight pure-NumPy FSMN-VAD lyric-to-audio alignment worker.

Zero PyTorch / ONNX Runtime / disk-cache dependencies:
  - Reads mono 16 kHz PCM from FFmpeg via stdout memory pipe (`pipe:1`).
  - Runs 4-layer FSMN-VAD (428k params, ~0.86 MB FP16 weights) in pure NumPy
    to produce a 10 ms frame-level vocal-activity probability curve p_speech(t).
  - Cross-correlates p_speech(t) against the LRC sung-interval mask via FFT
    to find the global constant time shift delta_ms such that:
        aligned_time_ms = raw_lrc_time_ms + delta_ms
    (negative delta_ms means the lyrics originally lagged behind the vocals
    and must be shifted earlier).
  - Also evaluates 1st-half vs 2nd-half correlation independently to detect
    mid-song cuts / speed drift.
"""

import argparse
import json
import math
import os
import re
import subprocess
import sys
import time
from typing import List, Tuple

import numpy as np

SAMPLE_RATE = 16000
FRAME_LENGTH_MS = 25
FRAME_SHIFT_MS = 10
FRAME_LEN = SAMPLE_RATE * FRAME_LENGTH_MS // 1000   # 400
FRAME_SHIFT = SAMPLE_RATE * FRAME_SHIFT_MS // 1000  # 160
N_FFT = 512
N_MELS = 80
LFR_M = 5
MAX_AUDIO_SECONDS = 900  # 15 minutes safety cap

LINE_TAG_RE = re.compile(r"\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]")
WORD_TAG_RE = re.compile(r"<(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?>")
OFFSET_TAG_RE = re.compile(r"^\s*\[offset\s*:\s*([+-]?\d+)\s*\]\s*$", re.IGNORECASE)
CREDIT_PREFIX_RE = re.compile(
    r"^(词|作词|曲|作曲|编曲|制作人|制作|吉他|贝斯|鼓|键盘|钢琴|笛|箫|二胡|古筝|琵琶|大提琴|小提琴|弦乐|"
    r"配唱|和声|合声|录音|人声|混音|母带|统筹|监制|策划|宣传|出品|营销|发行|文案|设计|封面|鸣谢|"
    r"特别鸣谢|感谢|总监|音乐总监|音乐制作|工作室|OP|SP|未经许可|版权|企划|推广|项目|艺术指导|"
    r"演唱|原唱|翻唱|曲绘|视频|混音师|录音师|母带师|录音室|混音室|音频编辑|人声编辑|"
    r"Program|Mix|Master|Vocal|Guitar|Bass|Drum|Strings|Producer|Arranged|Lyrics|Composed)",
    re.IGNORECASE,
)


def _to_ms(minutes: str, seconds: str, frac: str) -> int:
    ms = int((frac or "").ljust(3, "0")[:3]) if frac else 0
    return (int(minutes) * 60 + int(seconds)) * 1000 + ms


def parse_lrc_intervals(lrc_text: str) -> List[Tuple[float, float]]:
    """Parse LRC / enhanced LRC into sung (start_sec, end_sec) intervals."""
    if not lrc_text:
        return []
    offset_ms = 0
    raw_lines: List[Tuple[int, int]] = []
    for raw in lrc_text.splitlines():
        stripped = raw.strip()
        if not stripped:
            continue
        om = OFFSET_TAG_RE.match(stripped)
        if om:
            try:
                offset_ms = int(om.group(1))
            except ValueError:
                pass
            continue
        line_matches = list(LINE_TAG_RE.finditer(stripped))
        if not line_matches:
            continue
        body = LINE_TAG_RE.sub("", stripped).strip()
        if not body:
            continue
        plain = WORD_TAG_RE.sub("", body).strip()
        if not plain:
            continue
        if CREDIT_PREFIX_RE.match(plain) and any(k in plain for k in (":", "：", "未经", "版权", "出品", "发行", "制作")):
            continue

        word_matches = list(WORD_TAG_RE.finditer(body))
        trailing_end_ms = None
        first_word_ms = None
        last_word_ms = None
        if word_matches:
            for idx, wm in enumerate(word_matches):
                t_ms = _to_ms(wm.group(1), wm.group(2), wm.group(3))
                seg_start = wm.end()
                seg_end = word_matches[idx + 1].start() if idx + 1 < len(word_matches) else len(body)
                seg_text = body[seg_start:seg_end]
                if seg_text:
                    if first_word_ms is None:
                        first_word_ms = t_ms
                    last_word_ms = t_ms
                elif idx == len(word_matches) - 1:
                    trailing_end_ms = t_ms

        for lm in line_matches:
            start_ms = _to_ms(lm.group(1), lm.group(2), lm.group(3))
            if first_word_ms is not None and len(line_matches) == 1:
                start_ms = first_word_ms
            if last_word_ms is not None and last_word_ms >= start_ms:
                # KRC trailing_end_ms often includes long breath/fade tails; anchor to the last
                # sung character + typical syllable decay so the mask tracks active vocal energy.
                vocal_end_ms = last_word_ms + 350
                if trailing_end_ms is not None and trailing_end_ms > start_ms:
                    end_ms = min(trailing_end_ms, vocal_end_ms)
                else:
                    end_ms = vocal_end_ms
            elif trailing_end_ms is not None and trailing_end_ms > start_ms:
                end_ms = trailing_end_ms
            else:
                char_count = len(re.sub(r"\s+", "", plain))
                est_dur_ms = max(1200, min(5500, char_count * 350 + 400))
                end_ms = start_ms + est_dur_ms
            # Standard LRC [offset:+X] shifts timestamps earlier by X ms.
            eff_start = max(0, start_ms - offset_ms)
            eff_end = max(eff_start + 200, end_ms - offset_ms)
            raw_lines.append((eff_start, eff_end))

    if not raw_lines:
        return []
    raw_lines.sort(key=lambda pair: pair[0])
    intervals: List[Tuple[float, float]] = []
    for i, (s_ms, e_ms) in enumerate(raw_lines):
        if i + 1 < len(raw_lines) and e_ms > raw_lines[i + 1][0]:
            e_ms = raw_lines[i + 1][0]
        e_ms = max(s_ms + 200, e_ms)
        intervals.append((s_ms / 1000.0, e_ms / 1000.0))
    return intervals


def _kaldi_mel_filterbank(
    sr: int = SAMPLE_RATE,
    n_fft: int = N_FFT,
    n_mels: int = N_MELS,
    low_freq: float = 20.0,
    high_freq: float = 8000.0,
) -> np.ndarray:
    """Exact Kaldi triangular mel filterbank matching torchaudio.compliance.kaldi.fbank."""
    def hz_to_mel(hz: float) -> float:
        return 1127.0 * math.log(1.0 + hz / 700.0)

    fft_bin_width = sr / float(n_fft)
    mel_low = hz_to_mel(low_freq)
    mel_high = hz_to_mel(high_freq)
    mel_delta = (mel_high - mel_low) / (n_mels + 1)

    bins = np.arange(n_fft // 2 + 1, dtype=np.float32)
    bin_mels = 1127.0 * np.log(1.0 + (bins * fft_bin_width) / 700.0)

    fb = np.zeros((n_fft // 2 + 1, n_mels), dtype=np.float32)
    for m in range(n_mels):
        left = mel_low + m * mel_delta
        center = mel_low + (m + 1) * mel_delta
        right = mel_low + (m + 2) * mel_delta
        up = (bin_mels - left) / (center - left)
        down = (right - bin_mels) / (right - center)
        fb[:, m] = np.maximum(0.0, np.minimum(up, down))
    return fb


def extract_kaldi_fbank(pcm_int16: np.ndarray) -> np.ndarray:
    """Compute 80-dim Kaldi log-mel filterbank features from int16-scale PCM."""
    n_samples = pcm_int16.shape[0]
    if n_samples < FRAME_LEN:
        return np.empty((0, N_MELS), dtype=np.float32)
    n_frames = 1 + (n_samples - FRAME_LEN) // FRAME_SHIFT
    # Strided view (zero-copy) -> float32 in int16 scale (matches upsacle_samples=True)
    stride = pcm_int16.strides[0]
    frames = np.lib.stride_tricks.as_strided(
        pcm_int16,
        shape=(n_frames, FRAME_LEN),
        strides=(FRAME_SHIFT * stride, stride),
    ).astype(np.float32)

    # Kaldi remove_dc_offset=True
    frames -= frames.mean(axis=1, keepdims=True)

    # Kaldi preemphasis_coefficient=0.97
    pre = np.empty_like(frames)
    pre[:, 0] = frames[:, 0] * (1.0 - 0.97)
    pre[:, 1:] = frames[:, 1:] - 0.97 * frames[:, :-1]

    # Kaldi Hamming window: periodic=False -> 0.54 - 0.46 * cos(2*pi*n/(N-1))
    n_idx = np.arange(FRAME_LEN, dtype=np.float32)
    window = (0.54 - 0.46 * np.cos(2.0 * math.pi * n_idx / (FRAME_LEN - 1))).astype(np.float32)
    pre *= window

    spec = np.fft.rfft(pre, n=N_FFT, axis=1)
    power = (spec.real ** 2 + spec.imag ** 2).astype(np.float32)

    fb = _kaldi_mel_filterbank()
    mel_energies = np.maximum(power @ fb, np.float32(1.1920929e-7))
    return np.log(mel_energies)


def apply_lfr_cmvn(fbank: np.ndarray, cmvn_shift: np.ndarray, cmvn_scale: np.ndarray) -> np.ndarray:
    """Apply LFR(m=5, n=1) with left-edge repeat padding + Kaldi CMVN."""
    t_len, d = fbank.shape
    if t_len == 0:
        return np.empty((0, d * LFR_M), dtype=np.float32)
    left_pad = (LFR_M - 1) // 2  # 2
    right_pad = LFR_M - 1 - left_pad  # 2
    padded = np.concatenate(
        [
            np.repeat(fbank[:1], left_pad, axis=0),
            fbank,
            np.repeat(fbank[-1:], right_pad, axis=0),
        ],
        axis=0,
    )
    # Build [T, 5 * 80]
    spliced = np.concatenate([padded[i : i + t_len] for i in range(LFR_M)], axis=1)
    return (spliced + cmvn_shift) * cmvn_scale


def run_fsmn_vad_probs(pcm_int16: np.ndarray, weights_path: str) -> np.ndarray:
    """Run 4-layer FSMN-VAD in pure NumPy and return per-10ms-frame speech probability."""
    data = np.load(weights_path)
    cmvn_shift = data["cmvn_shift"].astype(np.float32)
    cmvn_scale = data["cmvn_scale"].astype(np.float32)

    w_in1 = data["in_linear1.linear.weight"].astype(np.float32).T
    b_in1 = data["in_linear1.linear.bias"].astype(np.float32)
    w_in2 = data["in_linear2.linear.weight"].astype(np.float32).T
    b_in2 = data["in_linear2.linear.bias"].astype(np.float32)

    blocks = []
    for i in range(4):
        blocks.append(
            (
                data[f"fsmn.{i}.linear.linear.weight"].astype(np.float32).T,
                data[f"fsmn.{i}.fsmn_block.conv_left.weight"].astype(np.float32),  # (20, 128)
                data[f"fsmn.{i}.affine.linear.weight"].astype(np.float32).T,
                data[f"fsmn.{i}.affine.linear.bias"].astype(np.float32),
            )
        )

    w_out1 = data["out_linear1.linear.weight"].astype(np.float32).T
    b_out1 = data["out_linear1.linear.bias"].astype(np.float32)
    w_out2 = data["out_linear2.linear.weight"].astype(np.float32).T
    b_out2 = data["out_linear2.linear.bias"].astype(np.float32)

    fbank = extract_kaldi_fbank(pcm_int16)
    if fbank.shape[0] == 0:
        return np.empty(0, dtype=np.float32)
    feats = apply_lfr_cmvn(fbank, cmvn_shift, cmvn_scale)

    # Process in 4096-frame chunks with 19-frame causal overlap to bound peak RAM (<45 MB)
    t_total = feats.shape[0]
    p_speech = np.empty(t_total, dtype=np.float32)
    chunk_size = 4096
    # 4 causal layers * (20 - 1) = 76 frames exact receptive field overlap
    overlap = 4 * 19

    pos = 0
    while pos < t_total:
        ctx_start = max(0, pos - overlap)
        end = min(t_total, pos + chunk_size)
        x = feats[ctx_start:end]
        x = x @ w_in1 + b_in1
        x = np.maximum(0.0, x @ w_in2 + b_in2)

        for w_lin, w_conv, w_aff, b_aff in blocks:
            p = x @ w_lin  # [Tc, 128]
            k_len = w_conv.shape[0]  # 20
            p_pad = np.pad(p, ((k_len - 1, 0), (0, 0)), mode="constant")
            tc = p.shape[0]
            conv_out = p.copy()
            for k in range(k_len):
                conv_out += p_pad[k : k + tc] * w_conv[k]
            x = np.maximum(0.0, conv_out @ w_aff + b_aff)

        logits = (x @ w_out1 + b_out1) @ w_out2 + b_out2
        # Softmax only needs class-0 (silence) probability: exp(l0 - max) / sum(exp(l - max))
        l_max = logits.max(axis=1, keepdims=True)
        exps = np.exp(logits - l_max)
        p_sil = exps[:, 0] / exps.sum(axis=1)
        valid_offset = pos - ctx_start
        p_speech[pos:end] = 1.0 - p_sil[valid_offset:]
        pos = end

    return p_speech


def decode_pcm_from_ffmpeg(ffmpeg_path: str, media_path: str) -> np.ndarray:
    """Decode mono 16kHz s16le PCM directly from FFmpeg stdout pipe (0 disk cache)."""
    cmd = [
        ffmpeg_path,
        "-nostdin",
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        media_path,
        "-vn",
        "-sn",
        "-dn",
        "-t",
        str(MAX_AUDIO_SECONDS),
        "-f",
        "s16le",
        "-acodec",
        "pcm_s16le",
        "-ac",
        "1",
        "-ar",
        str(SAMPLE_RATE),
        "pipe:1",
    ]
    proc = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    try:
        raw, err = proc.communicate(timeout=45)
    except subprocess.TimeoutExpired:
        proc.kill()
        proc.communicate()
        raise RuntimeError("ffmpeg audio decode timeout")
    if proc.returncode != 0:
        msg = err.decode("utf-8", errors="ignore").strip()
        raise RuntimeError(f"ffmpeg failed (code={proc.returncode}): {msg}")
    if not raw:
        raise RuntimeError("empty audio stream")
    even_len = (len(raw) // 2) * 2
    return np.frombuffer(raw[:even_len], dtype=np.int16)


def _xcorr_offset(p_speech: np.ndarray, lrc_mask: np.ndarray, max_shift_ms: int) -> Tuple[int, float]:
    """FFT cross-correlation returning (delta_ms, pearson_r)."""
    n = min(len(p_speech), len(lrc_mask))
    if n < 200:
        return 0, 0.0
    a = p_speech[:n]
    b = lrc_mask[:n]
    a_std = float(a.std())
    b_std = float(b.std())
    if a_std < 1e-6 or b_std < 1e-6:
        return 0, 0.0
    a0 = (a - a.mean()) / a_std
    b0 = (b - b.mean()) / b_std
    sz = 1 << int(math.ceil(math.log2(2 * n)))
    cc = np.fft.irfft(np.fft.rfft(a0, sz) * np.conj(np.fft.rfft(b0, sz)), sz) / float(n)
    max_lag = min(n // 2, max(1, max_shift_ms // FRAME_SHIFT_MS))
    full = np.concatenate([cc[sz - max_lag :], cc[: max_lag + 1]])
    lags = np.arange(-max_lag, max_lag + 1)
    best_i = int(np.argmax(full))
    return int(lags[best_i] * FRAME_SHIFT_MS), float(full[best_i])


def align_lyrics(
    media_path: str,
    lrc_text: str,
    model_path: str,
    ffmpeg_path: str = "ffmpeg",
    max_shift_ms: int = 15000,
) -> dict:
    t0 = time.monotonic()
    intervals = parse_lrc_intervals(lrc_text)
    if len(intervals) < 3:
        return {
            "ok": False,
            "reason": "insufficient_lyric_lines",
            "message": "有效歌词行不足（至少需要 3 行）",
        }

    pcm = decode_pcm_from_ffmpeg(ffmpeg_path, media_path)
    duration_ms = int(len(pcm) * 1000 / SAMPLE_RATE)
    p_speech = run_fsmn_vad_probs(pcm, model_path)
    n = len(p_speech)
    if n < 300:
        return {
            "ok": False,
            "reason": "audio_too_short",
            "message": "媒体音频过短，无法自动对齐",
        }

    fps = 1000.0 / FRAME_SHIFT_MS  # 100 Hz
    lrc_mask = np.zeros(n, dtype=np.float32)
    for start_s, end_s in intervals:
        i0 = max(0, min(n, int(round(start_s * fps))))
        i1 = max(i0, min(n, int(round(end_s * fps))))
        lrc_mask[i0:i1] = 1.0

    delta_ms, corr = _xcorr_offset(p_speech, lrc_mask, max_shift_ms)

    # Half-song drift check over active sung range
    first_sung_idx = max(0, int(intervals[0][0] * fps) - 200)
    last_sung_idx = min(n, int(intervals[-1][1] * fps) + 200)
    mid_idx = (first_sung_idx + last_sung_idx) // 2
    drift_ms = 0
    first_half_ms = delta_ms
    second_half_ms = delta_ms
    if mid_idx - first_sung_idx >= 1500 and last_sung_idx - mid_idx >= 1500:
        first_half_ms, _ = _xcorr_offset(
            p_speech[first_sung_idx:mid_idx], lrc_mask[first_sung_idx:mid_idx], max_shift_ms
        )
        second_half_ms, _ = _xcorr_offset(
            p_speech[mid_idx:last_sung_idx], lrc_mask[mid_idx:last_sung_idx], max_shift_ms
        )
        drift_ms = second_half_ms - first_half_ms

    elapsed_ms = int((time.monotonic() - t0) * 1000)
    confident = corr >= 0.25
    drift_warning = abs(drift_ms) > 250
    return {
        "ok": True,
        "offsetMs": int(delta_ms),
        "confidence": round(float(corr), 4),
        "confident": bool(confident),
        "firstHalfOffsetMs": int(first_half_ms),
        "secondHalfOffsetMs": int(second_half_ms),
        "driftMs": int(drift_ms),
        "driftWarning": bool(drift_warning),
        "lineCount": len(intervals),
        "durationMs": duration_ms,
        "elapsedMs": elapsed_ms,
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="Pure-NumPy FSMN-VAD lyric aligner")
    parser.add_argument("--model", required=True, help="Path to fsmn_vad_fp16.npz")
    parser.add_argument("--media", required=True, help="Path to read-only media file")
    parser.add_argument("--ffmpeg", default="ffmpeg", help="FFmpeg executable path")
    parser.add_argument("--max-shift-ms", type=int, default=15000, help="Max alignment shift in ms")
    parser.add_argument("--lrc-file", default="", help="Optional LRC file path (defaults to stdin)")
    args = parser.parse_args()

    try:
        if args.lrc_file:
            with open(args.lrc_file, "r", encoding="utf-8-sig") as fh:
                lrc_text = fh.read()
        else:
            lrc_text = sys.stdin.read()
        result = align_lyrics(
            media_path=args.media,
            lrc_text=lrc_text,
            model_path=args.model,
            ffmpeg_path=args.ffmpeg,
            max_shift_ms=max(1000, min(60000, args.max_shift_ms)),
        )
    except Exception as exc:
        result = {"ok": False, "reason": "align_error", "message": str(exc)}

    sys.stdout.write(json.dumps(result, ensure_ascii=False) + "\n")
    sys.stdout.flush()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
