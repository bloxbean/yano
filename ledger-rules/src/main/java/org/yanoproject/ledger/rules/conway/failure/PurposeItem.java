package org.yanoproject.ledger.rules.conway.failure;

import org.yanoproject.ledger.rules.conway.tx.RawVoter;
import org.yanoproject.ledger.rules.conway.tx.TxInRef;

import java.util.Objects;

/**
 * A script purpose with its item, {@code ConwayPlutusPurpose AsItem} (Conway/Scripts.hs). {@code toString} renders the
 * item alone.
 */
public sealed interface PurposeItem {

    /** @return the purpose's redeemer tag, its constructor's position in {@code ConwayPlutusPurpose} */
    int tag();

    /** {@code ConwaySpending TxIn}. */
    record Spending(TxInRef input) implements PurposeItem {
        public Spending {
            Objects.requireNonNull(input, "input");
        }

        @Override
        public int tag() {
            return 0;
        }

        @Override
        public String toString() {
            return input.toString();
        }
    }

    /** {@code ConwayMinting PolicyID}, lowercase hex. */
    record Minting(String policyId) implements PurposeItem {
        public Minting {
            Objects.requireNonNull(policyId, "policyId");
        }

        @Override
        public int tag() {
            return 1;
        }

        @Override
        public String toString() {
            return policyId;
        }
    }

    /** {@code ConwayRewarding AccountAddress}: the reward account's bytes, lowercase hex. */
    record Rewarding(String account) implements PurposeItem {
        public Rewarding {
            Objects.requireNonNull(account, "account");
        }

        @Override
        public int tag() {
            return 3;
        }

        @Override
        public String toString() {
            return account;
        }
    }

    /** {@code ConwayVoting Voter}. */
    record Voting(RawVoter voter) implements PurposeItem {
        public Voting {
            Objects.requireNonNull(voter, "voter");
        }

        @Override
        public int tag() {
            return 4;
        }

        @Override
        public String toString() {
            return voter.toString();
        }
    }

    /**
     * {@code ConwayCertifying TxCert} (tag 2), {@code ConwayProposing ProposalProcedure} (tag 5) or Dijkstra's guarding
     * purpose (tag 6), whose items are kept as text only.
     */
    record Untyped(int tag, String text) implements PurposeItem {
        public Untyped {
            Objects.requireNonNull(text, "text");
        }

        @Override
        public String toString() {
            return text;
        }
    }
}
