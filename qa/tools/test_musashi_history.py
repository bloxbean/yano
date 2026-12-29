import tempfile
import unittest
from pathlib import Path
from unittest.mock import patch

import musashi_history as history


TIP = b'{"epoch":12,"block":12502,"hash":"abc","syncProgress":"100.00"}'


class MusashiCaptureTest(unittest.TestCase):
    def setUp(self):
        directory = tempfile.TemporaryDirectory()
        self.addCleanup(directory.cleanup)
        self.root = Path(directory.name)

    @patch("musashi_history.query")
    def test_capture_and_export_same_point(self, query):
        query.side_effect = [TIP, b'{}', b'{}', b'{}', TIP, TIP, b'{"lastEpoch":12}', b'utxo', TIP]
        history.watch(self.root)
        history.export(self.root)
        self.assertEqual((self.root / "reference/e12/tip.json").read_bytes(), TIP)
        self.assertEqual((self.root / "utxo.cbor").read_bytes(), b'utxo')
        with self.assertRaises(FileExistsError):
            history.export(self.root)

    @patch("musashi_history.query")
    def test_reject_crossing_and_missing_epochs(self, query):
        query.side_effect = [TIP, b'{}', b'{}', b'{}', b'{"epoch":13}', b'{"epoch":13}']
        with self.assertRaisesRegex(ValueError, "crossed epoch"):
            history.watch(self.root)
        with self.assertRaisesRegex(ValueError, "Missing reference epoch"):
            history.watch(self.root)
        self.assertFalse((self.root / "reference/e12/tip.json").exists())

    @patch("musashi_history.query")
    def test_reject_moving_tip_before_writing_any_export(self, query):
        query.side_effect = [TIP, b'{}', b'{}', b'{}', TIP, TIP, b'{"lastEpoch":12}', b'utxo', b'{"hash":"def"}']
        history.watch(self.root)
        with self.assertRaisesRegex(ValueError, "Reference moved"):
            history.export(self.root)
        self.assertEqual(list(self.root.iterdir()), [self.root / "reference"])
