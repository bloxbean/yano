import unittest
from unittest.mock import Mock

from koios_compare import FetchError, compare_rewards


class RewardComparisonTest(unittest.TestCase):
    def setUp(self):
        self.address = "stake_test1example"
        self.koios = Mock()
        self.yano = Mock()

    def compare(self, expected, actual):
        self.koios.get.return_value = [{"stake_address": self.address, "rewards": expected}]
        self.yano.pages.return_value = actual
        return compare_rewards(self.koios, self.yano, [self.address, self.address], 5, 10)[0]

    def test_spendable_window_and_zero_entries(self):
        row = {"earned_epoch": 10, "type": "leader", "pool_id": "pool1", "amount": "7"}
        actual = {"epoch": 10, "type": "leader", "pool_id": "pool1", "amount": "7"}
        result = self.compare([row, dict(row, amount="0"), dict(row, earned_epoch=11),
                               dict(row, earned_epoch=4), dict(row, type="refund")],
                              [actual, dict(actual, type="pool_deposit_refund")])
        self.assertEqual(result, {"account": self.address, "checked": 1, "zeros": 1, "missing": [], "extra": []})
        self.koios.get.assert_called_once_with("account_rewards", {"_stake_addresses": "{" + self.address + "}"})
        self.yano.pages.assert_called_once_with("accounts/" + self.address + "/rewards", {"order": "asc"})

    def test_duplicates_and_changed_role_pool_or_amount_are_visible(self):
        row = {"earned_epoch": 8, "type": "member", "pool_id": "pool1", "amount": "3"}
        actual = {"epoch": 8, "type": "member", "pool_id": "pool1", "amount": "3"}
        for changed in (dict(actual, epoch=9), dict(actual, type="leader"),
                        dict(actual, pool_id="pool2"), dict(actual, amount="4")):
            result = self.compare([row, row], [actual, changed])
            self.assertEqual(result["missing"], [(8, "member", "pool1", 3)])
            self.assertEqual(len(result["extra"]), 1)

    def test_unavailable_or_ambiguous_history_cannot_pass(self):
        row = {"stake_address": self.address, "rewards": []}
        for rows in ([], [dict(row, stake_address="stake_test1other")], [row, row]):
            self.koios.get.return_value = rows
            with self.assertRaisesRegex(FetchError, "no unique reward history"):
                compare_rewards(self.koios, self.yano, [self.address], 5, 10)
        self.yano.pages.assert_not_called()

    def test_empty_sample_cannot_pass(self):
        with self.assertRaises(FetchError):
            self.compare([], [])
        self.assertEqual(compare_rewards(self.koios, self.yano, [], 0, 4), [])
