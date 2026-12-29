import unittest
from unittest.mock import patch

import haskell_check


class AdoptionTest(unittest.TestCase):
    @patch("haskell_check.time.sleep")
    @patch("haskell_check.adopted_from_log")
    def test_delayed_trace(self, read, sleep):
        early = {3600: "a"}
        late = {**early, 3618: "b"}
        read.side_effect = [early, late]
        self.assertEqual(haskell_check.wait_for_adoptions("node.log", 3613), late)
        sleep.assert_called_once()

    @patch("haskell_check.time.sleep")
    @patch("haskell_check.adopted_from_log")
    def test_stalled_trace_does_not_cover_target(self, read, sleep):
        read.return_value = {3600: "a"}
        self.assertEqual(haskell_check.wait_for_adoptions("node.log", 3613), {3600: "a"})
        self.assertGreater(sleep.call_count, 0)
