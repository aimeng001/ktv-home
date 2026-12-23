#!/usr/bin/env python3
"""
Home KTV 电脑端独立增强逐字 LRC 歌词制作工具（零第三方必选依赖）。

用法示例：
  1. 为新 MV 自动抓取酷狗 KRC / 网易云 YRC / QQ 逐字歌词并生成同名 .lrc：
       python scripts/karaoke_lyric_tool.py fetch "T:\\QBdownload\\新歌\\段奥娟-一生一念-国语-流行.mp4"

  2. 若 MV 片头比音源剪短/加长，可整体平移时间轴（毫秒）：
       python scripts/karaoke_lyric_tool.py fetch song.mp4 --offset-ms -1200

  3. 仅对已有 .lrc 整体平移：
       python scripts/karaoke_lyric_tool.py shift song.lrc --offset-ms 800

  4. 将 SRT 转为带行尾结束标签的标准 LRC（自动去除制作人/版权废行）：
       python scripts/karaoke_lyric_tool.py convert input.srt --output song.lrc

  5. 全网查不到逐字歌词时，可选使用本机 stable-ts 进行人声强制对齐：
       python scripts/karaoke_lyric_tool.py align song.mp4 lyrics.txt --output song.lrc

说明：
  - 所有重型对齐仅在电脑端运行，绝不在 NAS 容器内安装 AI 模型或写入只读源盘。
  - 仅在您显式对某首新 MV 运行本工具时生成同名 .lrc，不会影响 20 万首硬字幕老曲库。
"""

from __future__ import annotations

import argparse
import base64
import json
import os
import re
import subprocess
import sys
import urllib.parse
import urllib.request
import zlib
from pathlib import Path
from typing import Optional

UA = (
    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
    "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
)
KRC_KEY = bytes([
    0x40, 0x47, 0x61, 0x77, 0x5E, 0x32, 0x74, 0x47,
    0x51, 0x36, 0x31, 0x2D, 0xCE, 0xD2, 0x6E, 0x69,
])

CREDIT_PREFIX_RE = re.compile(
    r"^(词|作词|曲|作曲|编曲|制作人|制作|吉他|贝斯|鼓|键盘|钢琴|笛|箫|二胡|古筝|琵琶|"
    r"大提琴|小提琴|弦乐|配唱|和声|合声|录音|人声|混音|母带|统筹|监制|策划|宣传|出品|"
    r"营销|发行|文案|设计|封面|鸣谢|特别鸣谢|感谢|总监|音乐总监|音乐制作|工作室|OP|SP|"
    r"未经许可|版权|企划|推广|项目|艺术指导|演唱|原唱|翻唱|曲绘|视频|混音师|录音师|母带师|"
    r"录音室|混音室|音频编辑|人声编辑|弦乐监制|弦乐编写|弦乐录音|弦乐团|乐团|管弦乐|程序员|"
    r"编程|Program|Mix|Master|Vocal|Guitar|Bass|Drum|Strings|Producer|Arranged|Lyrics|Composed)",
    re.I,
)
CREDIT_CONTENT_RE = re.compile(
    r"(未经许可|不得翻唱|版权所有|@華文|@U\.M\.C|2496\s*top\s*music|99Studio)",
    re.I,
)
TIME_TAG_RE = re.compile(r"([\[<])(\d{1,3}):(\d{2})[.:](\d{1,3})([\]>])")
SRT_TIME_RE = re.compile(
    r"^(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})\s*-->\s*(\d{1,2}):(\d{2}):(\d{2})[,.](\d{1,3})"
)


def fmt_lrc_time(ms: int) -> str:
    ms = max(0, int(round(ms)))
    m, rem = divmod(ms, 60_000)
    s, frac = divmod(rem, 1_000)
    return f"{m:02d}:{s:02d}.{frac:03d}"


def is_credit_line(plain: str) -> bool:
    p = plain.strip()
    if not p:
        return True
    if CREDIT_CONTENT_RE.search(p):
        return True
    if CREDIT_PREFIX_RE.match(p) and (
        "：" in p or ":" in p or any(k in p for k in ("未经", "版权", "出品", "发行", "制作"))
    ):
        return True
    return False


def parse_media_stem(path_or_name: str) -> tuple[str, str]:
    stem = Path(path_or_name).stem
    parts = [p.strip() for p in stem.split("-") if p.strip()]
    if len(parts) >= 2:
        return parts[0], parts[1]
    return "", stem.strip()


def probe_duration_ms(media_path: Path) -> int:
    try:
        res = subprocess.run(
            [
                "ffprobe", "-v", "error",
                "-show_entries", "format=duration",
                "-of", "default=noprint_wrappers=1:nokey=1",
                str(media_path),
            ],
            capture_output=True,
            text=True,
            timeout=10,
        )
        if res.returncode == 0 and res.stdout.strip():
            return int(float(res.stdout.strip()) * 1000)
    except (OSError, ValueError, subprocess.SubprocessError):
        pass
    return 0


def http_get_json(url: str, headers: Optional[dict[str, str]] = None, timeout: int = 12) -> dict:
    req = urllib.request.Request(url, headers={"User-Agent": UA, **(headers or {})})
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        return json.loads(resp.read().decode("utf-8", errors="replace"))


def decode_krc_base64(b64_content: str) -> str:
    raw = base64.b64decode(b64_content.strip())
    if raw[:4] == b"krc1":
        raw = raw[4:]
    xored = bytes(b ^ KRC_KEY[i & 15] for i, b in enumerate(raw))
    return zlib.decompress(xored).decode("utf-8", errors="replace")


def krc_to_enhanced_lrc(krc_text: str, title: str = "", artist: str = "", offset_ms: int = 0) -> str:
    lines: list[str] = []
    if title:
        lines.append(f"[ti:{title}]")
    if artist:
        lines.append(f"[ar:{artist}]")
    lines.append("[by:HomeKTV-KRC]")
    started = False
    sung = 0
    for raw in krc_text.splitlines():
        m = re.match(r"^\[(\d+),(\d+)\](.*)$", raw.strip())
        if not m:
            continue
        start_ms = int(m.group(1)) + offset_ms
        dur_ms = int(m.group(2))
        body = m.group(3)
        plain = re.sub(r"<\d+,\d+,\d+>", "", body).strip()
        if not plain or is_credit_line(plain):
            continue
        if not started and " - " in plain and title and title in plain:
            continue
        started = True
        parts: list[str] = []
        last_end = start_ms
        for wm in re.finditer(r"<(\d+),(\d+),\d+>([^<]*)", body):
            off, wd, wt = int(wm.group(1)), int(wm.group(2)), wm.group(3)
            if not wt:
                continue
            ws = start_ms + off
            last_end = max(last_end, ws + max(0, wd))
            parts.append(f"<{fmt_lrc_time(ws)}>{wt}")
        if not parts:
            continue
        line_end = max(last_end, start_ms + max(0, dur_ms))
        parts.append(f"<{fmt_lrc_time(line_end)}>")
        lines.append(f"[{fmt_lrc_time(start_ms)}]{''.join(parts)}")
        sung += 1
    return "\n".join(lines) + "\n" if sung > 0 else ""


def yrc_to_enhanced_lrc(yrc_text: str, title: str = "", artist: str = "", offset_ms: int = 0) -> str:
    lines: list[str] = []
    if title:
        lines.append(f"[ti:{title}]")
    if artist:
        lines.append(f"[ar:{artist}]")
    lines.append("[by:HomeKTV-YRC]")
    started = False
    sung = 0
    for raw in yrc_text.splitlines():
        t = raw.strip()
        if not t or t.startswith("{"):
            continue
        m = re.match(r"^\[(\d+),(\d+)\](.*)$", t)
        if not m:
            continue
        start_ms = int(m.group(1)) + offset_ms
        dur_ms = int(m.group(2))
        body = m.group(3)
        plain = re.sub(r"\(\d+,\d+,\d+\)", "", body).strip()
        if not plain or is_credit_line(plain):
            continue
        if not started and " - " in plain and title and title in plain:
            continue
        started = True
        parts: list[str] = []
        last_end = start_ms
        for wm in re.finditer(r"\((\d+),(\d+),\d+\)([^()\r\n]*)", body):
            ws = int(wm.group(1)) + offset_ms
            wd = int(wm.group(2))
            wt = wm.group(3)
            if not wt:
                continue
            last_end = max(last_end, ws + max(0, wd))
            parts.append(f"<{fmt_lrc_time(ws)}>{wt}")
        if not parts:
            continue
        line_end = max(last_end, start_ms + max(0, dur_ms))
        parts.append(f"<{fmt_lrc_time(line_end)}>")
        lines.append(f"[{fmt_lrc_time(start_ms)}]{''.join(parts)}")
        sung += 1
    return "\n".join(lines) + "\n" if sung > 0 else ""


def srt_to_lrc(srt_text: str, title: str = "", artist: str = "", offset_ms: int = 0) -> str:
    clean = srt_text.lstrip("\ufeff").replace("\r\n", "\n").replace("\r", "\n")
    rows: list[tuple[int, int, str]] = []
    for block in re.split(r"\n{2,}", clean):
        blines = block.strip().splitlines()
        tm = None
        ti = -1
        for i, bl in enumerate(blines[:3]):
            c = SRT_TIME_RE.match(bl.strip())
            if c:
                tm = c
                ti = i
                break
        if tm is None:
            continue

        def to_ms(h: str, m: str, s: str, f: str) -> int:
            return (int(h) * 3600 + int(m) * 60 + int(s)) * 1000 + int((f + "000")[:3])

        s_ms = to_ms(tm.group(1), tm.group(2), tm.group(3), tm.group(4)) + offset_ms
        e_ms = to_ms(tm.group(5), tm.group(6), tm.group(7), tm.group(8)) + offset_ms
        text = " ".join(re.sub(r"<[^>]+>", "", ln).strip() for ln in blines[ti + 1:]).strip()
        if text:
            rows.append((max(0, s_ms), max(max(0, s_ms), e_ms), text))
    rows.sort(key=lambda x: x[0])
    out: list[str] = []
    if title:
        out.append(f"[ti:{title}]")
    if artist:
        out.append(f"[ar:{artist}]")
    out.append("[by:HomeKTV-SRT]")
    sung = 0
    for s_ms, e_ms, text in rows:
        if is_credit_line(text):
            continue
        end_tag = f"<{fmt_lrc_time(e_ms)}>" if e_ms > s_ms else ""
        out.append(f"[{fmt_lrc_time(s_ms)}]{text}{end_tag}")
        sung += 1
    return "\n".join(out) + "\n" if sung > 0 else ""


def shift_lrc(lrc_text: str, offset_ms: int) -> str:
    def repl(match: re.Match[str]) -> str:
        open_c, mm, ss, ff, close_c = match.groups()
        ms = (int(mm) * 60 + int(ss)) * 1000 + int((ff + "000")[:3]) + offset_ms
        return f"{open_c}{fmt_lrc_time(ms)}{close_c}"

    return TIME_TAG_RE.sub(repl, lrc_text)


def fetch_best_online_lrc(artist: str, title: str, target_dur_ms: int = 0, offset_ms: int = 0) -> tuple[str, str]:
    keyword = f"{artist} {title}".strip()
    # 1. 酷狗 KRC（官方工作室级逐字时间轴覆盖最全）
    try:
        q = urllib.parse.urlencode({"keyword": keyword, "page": 1, "pagesize": 5, "platform": "WebFilter"})
        data = http_get_json(f"https://songsearch.kugou.com/song_search_v2?{q}")
        lists = data.get("data", {}).get("lists", [])
        if lists:
            top = lists[0]
            kq = urllib.parse.urlencode({
                "ver": 1, "man": "yes", "client": "mobi",
                "keyword": f"{artist}-{title}".strip("-"),
                "duration": top.get("Duration", 0) * 1000,
                "hash": top.get("FileHash", ""),
            })
            cands = http_get_json(f"https://lyrics.kugou.com/search?{kq}").get("candidates", [])
            if cands:
                best = cands[0]
                dlq = urllib.parse.urlencode({
                    "ver": 1, "client": "pc",
                    "id": best["id"], "accesskey": best["accesskey"],
                    "fmt": "krc", "charset": "utf8",
                })
                dl = http_get_json(f"https://lyrics.kugou.com/download?{dlq}")
                enhanced = krc_to_enhanced_lrc(decode_krc_base64(dl["content"]), title, artist, offset_ms)
                if enhanced:
                    return enhanced, f"KUGOU-KRC ({best.get('singer', '')} - {best.get('song', '')})"
    except Exception as exc:
        print(f"[warn] 酷狗 KRC 获取失败: {exc}", file=sys.stderr)

    # 2. 网易云 YRC / LRC
    try:
        nq = urllib.parse.urlencode({"s": keyword, "type": 1, "limit": 3})
        ndata = http_get_json(f"https://music.163.com/api/search/get/web?{nq}", {"Referer": "https://music.163.com/"})
        nsongs = ndata.get("result", {}).get("songs", [])
        if nsongs:
            nid = nsongs[0]["id"]
            ldata = http_get_json(
                f"https://music.163.com/api/song/lyric?id={nid}&lv=1&yv=1",
                {"Referer": "https://music.163.com/"},
            )
            yrc = (ldata.get("yrc") or {}).get("lyric", "") if isinstance(ldata.get("yrc"), dict) else ""
            if yrc:
                enhanced = yrc_to_enhanced_lrc(yrc, title, artist, offset_ms)
                if enhanced:
                    return enhanced, f"NETEASE-YRC (id={nid})"
            lrc = (ldata.get("lrc") or {}).get("lyric", "") if isinstance(ldata.get("lrc"), dict) else ""
            if lrc:
                return shift_lrc(lrc, offset_ms), f"NETEASE-LRC (id={nid})"
    except Exception as exc:
        print(f"[warn] 网易云歌词获取失败: {exc}", file=sys.stderr)

    # 3. QQ 音乐 LRC
    try:
        qq = urllib.parse.urlencode({"format": "json", "outCharset": "utf-8", "w": keyword, "p": 1, "n": 3})
        qdata = http_get_json(f"https://c.y.qq.com/soso/fcgi-bin/client_search_cp?{qq}", {"Referer": "https://y.qq.com/"})
        qlist = qdata.get("data", {}).get("song", {}).get("list", [])
        if qlist:
            mid = qlist[0].get("songmid", "")
            if mid:
                lq = urllib.parse.urlencode({"songmid": mid, "format": "json", "nobase64": 0})
                ldata = http_get_json(
                    f"https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?{lq}",
                    {"Referer": "https://y.qq.com/"},
                )
                b64 = ldata.get("lyric", "")
                if b64:
                    text = base64.b64decode(b64).decode("utf-8", errors="replace")
                    return shift_lrc(text, offset_ms), f"QQ-LRC (mid={mid})"
    except Exception as exc:
        print(f"[warn] QQ 音乐歌词获取失败: {exc}", file=sys.stderr)

    raise RuntimeError(f"未在酷狗/网易云/QQ 找到 {artist} - {title} 的时间轴歌词，可使用 align 子命令进行本机人声强制对齐。")


def cmd_fetch(args: argparse.Namespace) -> int:
    media = Path(args.media)
    parsed_artist, parsed_title = parse_media_stem(media.name)
    artist = args.artist or parsed_artist
    title = args.title or parsed_title
    dur_ms = probe_duration_ms(media) if media.exists() else 0
    lrc, source = fetch_best_online_lrc(artist, title, dur_ms, args.offset_ms)
    out = Path(args.output) if args.output else media.with_suffix(".lrc")
    out.write_text(lrc, encoding="utf-8", newline="\n")
    line_count = sum(1 for ln in lrc.splitlines() if re.match(r"^\[\d{1,3}:\d{2}", ln))
    print(f"OK [{source}] -> {out} ({line_count} 行)")
    return 0


def cmd_convert(args: argparse.Namespace) -> int:
    src = Path(args.input)
    raw = src.read_text(encoding="utf-8-sig")
    artist, title = parse_media_stem(src.name)
    lrc = srt_to_lrc(raw, title=args.title or title, artist=args.artist or artist, offset_ms=args.offset_ms)
    if not lrc:
        print("ERROR: 未解析到有效字幕行", file=sys.stderr)
        return 1
    out = Path(args.output) if args.output else src.with_suffix(".lrc")
    out.write_text(lrc, encoding="utf-8", newline="\n")
    print(f"OK [SRT->LRC] -> {out}")
    return 0


def cmd_shift(args: argparse.Namespace) -> int:
    src = Path(args.input)
    shifted = shift_lrc(src.read_text(encoding="utf-8-sig"), args.offset_ms)
    out = Path(args.output) if args.output else src
    out.write_text(shifted, encoding="utf-8", newline="\n")
    print(f"OK [shift {args.offset_ms:+d}ms] -> {out}")
    return 0


def cmd_align(args: argparse.Namespace) -> int:
    try:
        import stable_whisper  # type: ignore
    except ImportError:
        print(
            "未安装本机强制对齐库 stable-ts。\n"
            "仅在全网查不到逐字歌词时才需要安装（电脑端，切勿装在 NAS 上）：\n"
            "  pip install -U stable-ts\n"
            "安装后重新运行本命令即可输出毫秒级逐字增强 .lrc。",
            file=sys.stderr,
        )
        return 2
    media = Path(args.media)
    lyrics_text = Path(args.lyrics).read_text(encoding="utf-8-sig").strip()
    artist, title = parse_media_stem(media.name)
    model = stable_whisper.load_model(args.model)
    result = model.align(str(media), lyrics_text, language="zh")
    lines = [f"[ti:{title}]", f"[ar:{artist}]", "[by:HomeKTV-ForcedAlign]"]
    for seg in result.segments:
        words = getattr(seg, "words", None) or []
        if not words:
            continue
        start_ms = int(words[0].start * 1000) + args.offset_ms
        end_ms = int(words[-1].end * 1000) + args.offset_ms
        body = "".join(f"<{fmt_lrc_time(int(w.start * 1000) + args.offset_ms)}>{w.word.strip()}" for w in words if w.word.strip())
        if body:
            lines.append(f"[{fmt_lrc_time(start_ms)}]{body}<{fmt_lrc_time(end_ms)}>")
    out = Path(args.output) if args.output else media.with_suffix(".lrc")
    out.write_text("\n".join(lines) + "\n", encoding="utf-8", newline="\n")
    print(f"OK [stable-ts forced-align] -> {out}")
    return 0


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(description="Home KTV 增强逐字 LRC 歌词制作工具（PC 端）")
    sub = parser.add_subparsers(dest="command", required=True)

    p_fetch = sub.add_parser("fetch", help="按文件名或歌名歌手自动拉取增强逐字 LRC")
    p_fetch.add_argument("media", help="MV 文件路径（如 歌手-歌名-国语-流行.mp4）")
    p_fetch.add_argument("--artist", default="", help="手动覆盖歌手名")
    p_fetch.add_argument("--title", default="", help="手动覆盖歌名")
    p_fetch.add_argument("--offset-ms", type=int, default=0, help="整体时间轴平移毫秒数")
    p_fetch.add_argument("--output", default="", help="输出 .lrc 路径（默认与 MV 同名）")
    p_fetch.set_defaults(func=cmd_fetch)

    p_conv = sub.add_parser("convert", help="将 SRT 转换为带行尾结束标签的标准 LRC")
    p_conv.add_argument("input", help="输入 .srt 文件")
    p_conv.add_argument("--artist", default="")
    p_conv.add_argument("--title", default="")
    p_conv.add_argument("--offset-ms", type=int, default=0)
    p_conv.add_argument("--output", default="")
    p_conv.set_defaults(func=cmd_convert)

    p_shift = sub.add_parser("shift", help="整体平移已有 LRC 的所有时间戳")
    p_shift.add_argument("input", help="输入 .lrc 文件")
    p_shift.add_argument("--offset-ms", type=int, required=True)
    p_shift.add_argument("--output", default="")
    p_shift.set_defaults(func=cmd_shift)

    p_align = sub.add_parser("align", help="可选：使用本机 stable-ts 将纯文本歌词强制对齐到 MV 音轨")
    p_align.add_argument("media", help="MV 文件路径")
    p_align.add_argument("lyrics", help="正确纯文本歌词文件路径")
    p_align.add_argument("--model", default="base", help="Whisper 模型尺寸（默认 base）")
    p_align.add_argument("--offset-ms", type=int, default=0)
    p_align.add_argument("--output", default="")
    p_align.set_defaults(func=cmd_align)
    return parser


def main(argv: Optional[list[str]] = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    return args.func(args)


if __name__ == "__main__":
    raise SystemExit(main())
