import unittest

from q5_attested_seam import Fixture, Marker, analyze, choose_seam, fixtures, render


class AttestedSeamTest(unittest.TestCase):
    def test_periodic_seam_preserves_samples_and_reports_the_exact_omission(self):
        # The +10% omission is exactly three periods; no phase change is needed.
        period = tuple(i / 24 for i in range(24))
        source = period * 33
        result = render(source, 10)
        self.assertEqual(len(result.cuts), 1)
        cut = result.cuts[0]
        self.assertEqual(cut.end - cut.start, 72)
        self.assertEqual(result.samples, source[:cut.start] + source[cut.end:])
        self.assertEqual(result.samples, source[:720])
        report = analyze(Fixture("periodic", source, (
            Marker("before", cut.start - 1), Marker("inside", cut.start),
            Marker("after", cut.end),
        )), 10)
        self.assertEqual(report["omitted_frames"], 72)
        self.assertEqual(report["seam_excess_jump_peak_fs"], 0)
        self.assertEqual([marker["output_frame"] for marker in report["markers"]],
                         [cut.start - 1, None, cut.start])
        self.assertEqual(report["drain_ms_per_second_of_output"], 100)

    def test_isolated_center_transient_cannot_be_silently_removed(self):
        source = [0.0] * 792
        source[400] = 0.8  # Every allowed 72-frame cut would omit this impulse.
        self.assertIsNone(choose_seam(source, 0, 72))
        report = analyze(Fixture("impulse", tuple(source), (Marker("impulse", 400),)), 10)
        self.assertEqual(report["rejected_seams"], 1)
        self.assertEqual(report["omitted_frames"], 0)
        self.assertEqual(report["markers"][0]["output_frame"], 400)

    def test_rejection_never_spends_the_missed_omissions_on_a_later_hop(self):
        period = tuple(i / 24 for i in range(24))
        first = [0.0] * 720
        first[400] = 0.8
        source = tuple(first) + period * 33
        result = render(source, 10)
        self.assertEqual((result.attempted, result.rejected), (2, 1))
        self.assertEqual(len(result.cuts), 1)
        self.assertEqual(result.cuts[0].end - result.cuts[0].start, 72)
        self.assertEqual(result.samples[:720], tuple(first))

    def test_three_percent_burst_rejects_then_uses_only_the_next_fractional_omission(self):
        markers = tuple(Marker(f"burst-{frame}", frame) for frame in (340, 355, 370, 385))
        source = [0.0] * (720 + 720 + 22)
        for marker in markers:
            source[marker.frame] = 0.8
        self.assertIsNone(choose_seam(source, 0, 21))
        result = render(source, 3)
        self.assertEqual((result.attempted, result.rejected), (2, 1))
        cut, = result.cuts
        self.assertGreaterEqual(cut.start, 720)
        self.assertEqual(cut.end - cut.start, 22)
        self.assertEqual(result.samples[:720], tuple(source[:720]))
        report = analyze(Fixture("three-percent-burst", tuple(source), markers), 3)
        self.assertEqual(report["omitted_marker_count"], 0)
        self.assertEqual([marker["output_frame"] for marker in report["markers"]],
                         [marker.frame for marker in markers])

    def test_report_reconciles_frames_and_markers_at_both_rates(self):
        for fixture in fixtures():
            for rate in (3, 10):
                with self.subTest(fixture=fixture.name, rate=rate):
                    report = analyze(fixture, rate)
                    self.assertGreater(report["attempted_seams"], 0)
                    self.assertEqual(report["attempted_seams"],
                                     report["accepted_seams"] + report["rejected_seams"])
                    self.assertEqual(report["input_frames"],
                                     report["output_frames"] + report["omitted_frames"])
                    for marker in report["markers"]:
                        self.assertTrue(marker["output_frame"] is None or
                                        0 <= marker["output_frame"] <= marker["source_frame"])
                    self.assertLessEqual(report["drain_ms_per_second_of_output"], 10 * rate)


if __name__ == "__main__":
    unittest.main()
