import json
import unittest

from trace_errors import is_error


class TraceErrorsTest(unittest.TestCase):
    def test_only_zero_informational_counters_are_clean(self):
        data = dict(readErrors=0, writeErrors=0, protocolErrors=0, otherErrors=0,
                    miniProtocolFailures=0, miniProtocolFailuresByProtocol=[])
        event = {"ns": "Net.Mux.Counters.Remote", "sev": "Info", "data": data}
        self.assertFalse(is_error(json.dumps(event)))
        for key in data:
            with self.subTest(key=key):
                self.assertTrue(is_error(json.dumps(dict(event, data=dict(data, **{key: 1})))))
        self.assertTrue(is_error(json.dumps(dict(event, sev="Error"))))
        self.assertTrue(is_error(json.dumps(dict(event, ns="ChainDB.InvalidBlock"))))
        self.assertTrue(is_error("Invalid block rejected"))
        self.assertFalse(is_error("Chain extended, new tip at slot 42"))
