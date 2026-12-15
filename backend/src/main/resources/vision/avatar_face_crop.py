#!/usr/bin/env python3
"""Persistent stdio YuNet face-detection worker for artist avatar centering."""

import argparse
import json
import struct
import sys

import cv2
import numpy as np

MAX_PAYLOAD_BYTES = 16 * 1024 * 1024


def silence_opencv_logs():
    try:
        cv2.setLogLevel(0)
    except Exception:
        pass


def read_exact(stream, size):
    chunks = []
    remaining = size
    while remaining > 0:
        chunk = stream.read(remaining)
        if not chunk:
            return None
        chunks.append(chunk)
        remaining -= len(chunk)
    return b"".join(chunks)


def detect_faces(detector, image_bytes):
    buf = np.frombuffer(image_bytes, dtype=np.uint8)
    image = cv2.imdecode(buf, cv2.IMREAD_COLOR)
    if image is None or image.size == 0:
        return {"ok": False, "reason": "decode_failed", "faces": []}

    orig_h, orig_w = image.shape[:2]
    max_side = max(orig_w, orig_h)
    min_side = min(orig_w, orig_h)
    if max_side > 640:
        scale = 640.0 / float(max_side)
        interp = cv2.INTER_AREA
    elif min_side < 180:
        scale = 2.0
        interp = cv2.INTER_LINEAR
    else:
        scale = 1.0
        interp = cv2.INTER_LINEAR

    if scale != 1.0:
        det_w = max(16, int(round(orig_w * scale)))
        det_h = max(16, int(round(orig_h * scale)))
        det_img = cv2.resize(image, (det_w, det_h), interpolation=interp)
    else:
        det_w, det_h = orig_w, orig_h
        det_img = image

    detector.setInputSize((det_w, det_h))
    _, raw_faces = detector.detect(det_img)

    faces = []
    if raw_faces is not None and len(raw_faces) > 0:
        inv = 1.0 / scale
        for row in raw_faces:
            fx = float(row[0]) * inv
            fy = float(row[1]) * inv
            fw = float(row[2]) * inv
            fh = float(row[3]) * inv
            if fw <= 1.0 or fh <= 1.0:
                continue
            faces.append({
                "x": round(fx, 2),
                "y": round(fy, 2),
                "w": round(fw, 2),
                "h": round(fh, 2),
                "reX": round(float(row[4]) * inv, 2),
                "reY": round(float(row[5]) * inv, 2),
                "leX": round(float(row[6]) * inv, 2),
                "leY": round(float(row[7]) * inv, 2),
                "ntX": round(float(row[8]) * inv, 2),
                "ntY": round(float(row[9]) * inv, 2),
                "rcmX": round(float(row[10]) * inv, 2),
                "rcmY": round(float(row[11]) * inv, 2),
                "lcmX": round(float(row[12]) * inv, 2),
                "lcmY": round(float(row[13]) * inv, 2),
                "score": round(float(row[14]), 4),
            })

    return {"ok": True, "width": int(orig_w), "height": int(orig_h), "faces": faces}


def main():
    parser = argparse.ArgumentParser(description="YuNet artist avatar face detector")
    parser.add_argument("--model", required=True, help="Path to face_detection_yunet_2023mar.onnx")
    parser.add_argument("--score-threshold", type=float, default=0.55)
    parser.add_argument("--nms-threshold", type=float, default=0.30)
    args = parser.parse_args()

    silence_opencv_logs()
    detector = cv2.FaceDetectorYN.create(
        args.model, "", (320, 320), args.score_threshold, args.nms_threshold, 10
    )

    stdin = sys.stdin.buffer
    stdout = sys.stdout
    while True:
        header = read_exact(stdin, 4)
        if header is None:
            break
        (length,) = struct.unpack(">I", header)
        if length <= 0 or length > MAX_PAYLOAD_BYTES:
            if length > MAX_PAYLOAD_BYTES:
                # Stream protocol cannot recover frame alignment without draining oversized frames.
                stdout.write(json.dumps({"ok": False, "reason": "payload_too_large", "faces": []}) + "\n")
                stdout.flush()
                break
            stdout.write(json.dumps({"ok": True, "width": 0, "height": 0, "faces": []}) + "\n")
            stdout.flush()
            continue

        payload = read_exact(stdin, length)
        if payload is None:
            break
        try:
            result = detect_faces(detector, payload)
        except Exception as exc:
            result = {"ok": False, "reason": str(exc)[:120], "faces": []}
        stdout.write(json.dumps(result, separators=(",", ":")) + "\n")
        stdout.flush()


if __name__ == "__main__":
    main()
