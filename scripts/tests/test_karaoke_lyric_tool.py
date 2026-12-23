import unittest
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import karaoke_lyric_tool as tool


class KaraokeLyricToolTest(unittest.TestCase):
    def test_parse_media_stem_four_segment(self):
        artist, title = tool.parse_media_stem(r"T:\QBdownload\新歌\段奥娟-一生一念-国语-流行.mp4")
        self.assertEqual(artist, "段奥娟")
        self.assertEqual(title, "一生一念")

    def test_krc_to_enhanced_lrc_strips_credits_and_adds_end_tag(self):
        krc = "\n".join([
            "[0,1000]<0,500,0>一生一念<500,500,0> - 段奥娟",
            "[1000,1000]<0,500,0>词：<500,500,0>雷子",
            "[21350,3936]<0,280,0>一<280,241,0>封<521,360,0>信",
        ])
        out = tool.krc_to_enhanced_lrc(krc, title="一生一念", artist="段奥娟")
        self.assertNotIn("词：雷子", out)
        self.assertNotIn("一生一念 - 段奥娟", out)
        self.assertIn("[00:21.350]<00:21.350>一<00:21.630>封<00:21.871>信<00:25.286>", out)

    def test_srt_to_lrc_and_shift(self):
        srt = "1\n00:00:01,000 --> 00:00:05,000\n作词:测试\n\n2\n00:00:31,671 --> 00:00:36,238\n告诉我 风中为何 多挽歌\n"
        lrc = tool.srt_to_lrc(srt, title="淡雪浓墨", artist="蒋敦豪")
        self.assertNotIn("作词:测试", lrc)
        self.assertIn("[00:31.671]告诉我 风中为何 多挽歌<00:36.238>", lrc)

        shifted = tool.shift_lrc("[00:10.000]<00:10.000>字<00:11.500>", -500)
        self.assertEqual(shifted, "[00:09.500]<00:09.500>字<00:11.000>")


if __name__ == "__main__":
    unittest.main()
