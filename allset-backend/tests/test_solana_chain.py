import base64
import importlib.util
import struct
import unittest
from unittest.mock import patch

if importlib.util.find_spec("solders") is not None:
    import solana_chain as chain
    from solders.hash import Hash
    from solders.pubkey import Pubkey
    from solders.transaction import Transaction


@unittest.skipIf(importlib.util.find_spec("solders") is None, "Install backend requirements to test Solana transaction construction.")
class SolanaChainTest(unittest.TestCase):
    def test_prepare_initialize_builds_unsigned_transaction_for_expected_payer(self):
        payer, merchant = Pubkey.new_unique(), Pubkey.new_unique()
        bill = b"a" * 32
        with patch.object(chain, "rpc", return_value={"value": {"blockhash": str(Hash.default())}}):
            encoded, escrow = chain.prepare_initialize(str(payer), str(merchant), bill, 2_000_000, 1_900_000_000, [
                (str(Pubkey.new_unique()), 1_000_000), (str(Pubkey.new_unique()), 1_000_000),
            ])
        transaction = Transaction.from_bytes(base64.b64decode(encoded))
        self.assertEqual(len(transaction.signatures), 1)
        self.assertEqual(str(transaction.message.account_keys[0]), str(payer))
        self.assertEqual(str(chain.escrow_pda(bill)), escrow)

    def test_read_escrow_decodes_allocations_and_rejects_wrong_bill(self):
        creator, merchant, mint, participant = (Pubkey.new_unique() for _ in range(4))
        bill_hash = b"b" * 32
        raw = bytearray(chain.sha_discriminator("account", "Escrow"))
        raw.extend(bill_hash + bytes(creator) + bytes(merchant) + bytes(chain.usdc_mint()))
        raw.extend(struct.pack("<QQq", 1_000_000, 250_000, 1_900_000_000))
        raw.append(0)
        raw.extend(struct.pack("<I", 1))
        raw.extend(bytes(participant) + struct.pack("<Q", 250_000) + b"\x01\x00\x01")
        account = {"owner": str(chain.program_id()), "data": [base64.b64encode(raw).decode(), "base64"]}
        with patch.object(chain, "rpc", return_value={"value": account}):
            state = chain.read_escrow(str(Pubkey.new_unique()), bill_hash)
            self.assertEqual(state["paidAmount"], 250_000)
            self.assertTrue(state["participants"][0]["paid"])
            self.assertFalse(state["participants"][0]["refunded"])
            with self.assertRaises(chain.ChainError):
                chain.read_escrow(str(Pubkey.new_unique()), b"c" * 32)


if __name__ == "__main__":
    unittest.main()
