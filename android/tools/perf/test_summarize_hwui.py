import unittest

from summarize_hwui import PACKAGE, summarize


def report(frames=100, janky=20, package=PACKAGE):
    return f"""
** Graphics info for pid 123 [{package}] **
Total frames rendered: {frames}
Janky frames: {janky} (20.00%)
Janky frames (legacy): 99 (99.00%)
50th percentile: 12ms
95th percentile: 48ms
Number Slow UI thread: 4
Other unrelated content must not be forwarded.
"""


class FrameSummaryTest(unittest.TestCase):
    def test_keeps_only_supported_counters_not_legacy_or_unrelated_text(self):
        self.assertEqual(summarize(report()), {
            "rendered_frames": 100, "janky_frames": 20, "janky_percent": 20.0,
            "p50_ms": 12, "p95_ms": 48, "slow_ui_thread_events": 4,
        })

    def test_zero_jank_is_not_an_empty_window(self):
        self.assertEqual(summarize(report(janky=0))["janky_percent"], 0)

    def test_idle_zero_frame_window_has_no_rate_or_percentiles(self):
        self.assertEqual(summarize(report(0, 0)), {"rendered_frames": 0, "janky_frames": 0})

    def test_rejects_missing_ambiguous_or_invalid_samples(self):
        for data in ("", report(0, 1), report(4, 5), report(package="another.app"),
                     report() + report(), report().replace("Janky frames:", "Missing:")):
            with self.subTest(), self.assertRaises(ValueError):
                summarize(data)


if __name__ == "__main__":
    unittest.main()
