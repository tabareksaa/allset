"""Devnet transaction builder and verifier for the AllSet Anchor program."""
from __future__ import annotations

import base64
import hashlib
import json
import os
import struct
import time
import urllib.error
import urllib.request
from typing import Any

from solders.hash import Hash
from solders.instruction import AccountMeta, Instruction
from solders.message import Message
from solders.pubkey import Pubkey
from solders.transaction import Transaction

DEVNET_RPC = "https://api.devnet.solana.com"
DEFAULT_PROGRAM_ID = "Buqk5qPj7Es3VU8fXPdnJs13TeiRvE8XZnS5oDVLwo2S"
DEVNET_USDC_MINT = "4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU"
TOKEN_PROGRAM_ID = Pubkey.from_string("TokenkegQfeZyiNwAJbNbGKPFXCWuBvf9Ss623VQ5DA")
ASSOCIATED_TOKEN_PROGRAM_ID = Pubkey.from_string("ATokenGPvbdGVxr1b2hvZbsiqW5xWH25efTNsLJA8knL")
SYSTEM_PROGRAM_ID = Pubkey.from_string("11111111111111111111111111111111")
ESCROW_SEED = b"allset-escrow"
STATUS_NAMES = {0: "open", 1: "funded", 2: "settled", 3: "refunding", 4: "refunded"}


class ChainError(Exception):
    pass


def program_id() -> Pubkey:
    return Pubkey.from_string(os.environ.get("ALLSET_PROGRAM_ID", DEFAULT_PROGRAM_ID))


def usdc_mint() -> Pubkey:
    configured = os.environ.get("ALLSET_USDC_MINT", DEVNET_USDC_MINT)
    if configured != DEVNET_USDC_MINT:
        raise ChainError("AllSet escrow is locked to official Devnet USDC.")
    return Pubkey.from_string(configured)


def rpc_url() -> str:
    url = os.environ.get("ALLSET_SOLANA_RPC_URL", DEVNET_RPC)
    if "devnet" not in url.lower():
        raise ChainError("This build accepts Devnet RPC endpoints only.")
    return url


def rpc(method: str, params: list[Any]) -> Any:
    payload = json.dumps({"jsonrpc": "2.0", "id": 1, "method": method, "params": params}).encode()
    request = urllib.request.Request(rpc_url(), payload, {"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=15) as response:
            result = json.loads(response.read())
    except (urllib.error.URLError, TimeoutError, json.JSONDecodeError) as exc:
        raise ChainError(f"Could not connect to Devnet: {exc}") from exc
    if "error" in result:
        raise ChainError(result["error"].get("message", "The Solana RPC request failed."))
    return result.get("result")


def sha_discriminator(namespace: str, name: str) -> bytes:
    return hashlib.sha256(f"{namespace}:{name}".encode()).digest()[:8]


def bill_hash(bill_id: str) -> bytes:
    return hashlib.sha256(bill_id.encode("utf-8")).digest()


def escrow_pda(bill_id_bytes: bytes) -> Pubkey:
    address, _ = Pubkey.find_program_address([ESCROW_SEED, bill_id_bytes], program_id())
    return address


def associated_token_address(owner: Pubkey, mint: Pubkey | None = None) -> Pubkey:
    target_mint = mint or usdc_mint()
    address, _ = Pubkey.find_program_address(
        [bytes(owner), bytes(TOKEN_PROGRAM_ID), bytes(target_mint)], ASSOCIATED_TOKEN_PROGRAM_ID
    )
    return address


def escrow_vault_address(escrow: Pubkey) -> Pubkey:
    return associated_token_address(escrow)


def _meta(key: Pubkey, signer: bool = False, writable: bool = False) -> AccountMeta:
    return AccountMeta(key, signer, writable)


def _unsigned_transaction(payer: Pubkey, instruction: Instruction) -> str:
    blockhash = rpc("getLatestBlockhash", [{"commitment": "confirmed"}])["value"]["blockhash"]
    message = Message.new_with_blockhash([instruction], payer, Hash.from_string(blockhash))
    transaction = Transaction.new_unsigned(message)
    return base64.b64encode(bytes(transaction)).decode("ascii")


def broadcast_transaction(signed_transaction_base64: str) -> str:
    try:
        raw = base64.b64decode(signed_transaction_base64, validate=True)
    except (ValueError, base64.binascii.Error) as exc:
        raise ChainError("The signed Solana transaction has invalid Base64 encoding.") from exc
    if not 65 <= len(raw) <= 1232:
        raise ChainError("The signed Solana transaction has an invalid size.")
    signature = rpc("sendTransaction", [signed_transaction_base64, {
        "encoding": "base64",
        "skipPreflight": False,
        "preflightCommitment": "confirmed",
        "maxRetries": 3,
    }])
    if not isinstance(signature, str) or not signature:
        raise ChainError("The Solana RPC did not return a transaction signature.")
    return signature


def prepare_initialize(
    payer: str, merchant: str, bill_id_bytes: bytes, total_amount: int, deadline: int,
    allocations: list[tuple[str, int]],
) -> tuple[str, str]:
    payer_key, merchant_key, mint = Pubkey.from_string(payer), Pubkey.from_string(merchant), usdc_mint()
    escrow = escrow_pda(bill_id_bytes)
    vault = escrow_vault_address(escrow)
    data = bytearray(sha_discriminator("global", "initialize_escrow"))
    data.extend(bill_id_bytes)
    data.extend(struct.pack("<QqI", total_amount, deadline, len(allocations)))
    for address, amount in allocations:
        data.extend(bytes(Pubkey.from_string(address)))
        data.extend(struct.pack("<Q", amount))
    instruction = Instruction(program_id(), bytes(data), [
        _meta(payer_key, True, True), _meta(merchant_key), _meta(mint), _meta(escrow, False, True),
        _meta(vault, False, True), _meta(TOKEN_PROGRAM_ID), _meta(ASSOCIATED_TOKEN_PROGRAM_ID), _meta(SYSTEM_PROGRAM_ID),
    ])
    return _unsigned_transaction(payer_key, instruction), str(escrow)


def prepare_deposit(payer: str, bill_id_bytes: bytes, amount: int, escrow: Pubkey) -> str:
    payer_key, mint = Pubkey.from_string(payer), usdc_mint()
    data = sha_discriminator("global", "deposit") + bill_id_bytes + struct.pack("<Q", amount)
    instruction = Instruction(program_id(), data, [
        _meta(payer_key, True, True), _meta(escrow, False, True), _meta(mint),
        _meta(escrow_vault_address(escrow), False, True),
        _meta(associated_token_address(payer_key), False, True), _meta(TOKEN_PROGRAM_ID),
    ])
    return _unsigned_transaction(payer_key, instruction)


def prepare_settle(payer: str, merchant: str, bill_id_bytes: bytes, escrow: Pubkey) -> str:
    payer_key, merchant_key, mint = Pubkey.from_string(payer), Pubkey.from_string(merchant), usdc_mint()
    data = sha_discriminator("global", "settle") + bill_id_bytes
    instruction = Instruction(program_id(), data, [
        _meta(payer_key, True, True), _meta(escrow, False, True), _meta(merchant_key, False, True),
        _meta(mint), _meta(escrow_vault_address(escrow), False, True),
        _meta(associated_token_address(merchant_key), False, True), _meta(TOKEN_PROGRAM_ID),
        _meta(ASSOCIATED_TOKEN_PROGRAM_ID), _meta(SYSTEM_PROGRAM_ID),
    ])
    return _unsigned_transaction(payer_key, instruction)


def prepare_refund(payer: str, bill_id_bytes: bytes, escrow: Pubkey) -> str:
    payer_key, mint = Pubkey.from_string(payer), usdc_mint()
    data = sha_discriminator("global", "refund") + bill_id_bytes
    instruction = Instruction(program_id(), data, [
        _meta(payer_key, True, True), _meta(escrow, False, True), _meta(mint),
        _meta(escrow_vault_address(escrow), False, True),
        _meta(associated_token_address(payer_key), False, True), _meta(TOKEN_PROGRAM_ID),
        _meta(ASSOCIATED_TOKEN_PROGRAM_ID), _meta(SYSTEM_PROGRAM_ID),
    ])
    return _unsigned_transaction(payer_key, instruction)


def read_escrow(address: str, expected_bill_id: bytes | None = None) -> dict[str, Any] | None:
    result = rpc("getAccountInfo", [address, {"encoding": "base64", "commitment": "confirmed"}])
    account = (result or {}).get("value")
    if account is None:
        return None
    if account.get("owner") != str(program_id()):
        raise ChainError("The escrow account is not owned by the expected AllSet program.")
    raw = base64.b64decode(account["data"][0])
    if raw[:8] != sha_discriminator("account", "Escrow"):
        raise ChainError("The escrow account data is invalid.")
    offset = 8
    stored_bill_id = raw[offset:offset + 32]; offset += 32
    creator = str(Pubkey.from_bytes(raw[offset:offset + 32])); offset += 32
    merchant = str(Pubkey.from_bytes(raw[offset:offset + 32])); offset += 32
    mint = str(Pubkey.from_bytes(raw[offset:offset + 32])); offset += 32
    total_amount, paid_amount, deadline = struct.unpack_from("<QQq", raw, offset); offset += 24
    status = raw[offset]; offset += 1
    count = struct.unpack_from("<I", raw, offset)[0]; offset += 4
    if count > 40:
        raise ChainError("The escrow account has an invalid participant count.")
    allocations = []
    for _ in range(count):
        wallet = str(Pubkey.from_bytes(raw[offset:offset + 32])); offset += 32
        amount = struct.unpack_from("<Q", raw, offset)[0]; offset += 8
        paid, refunded = raw[offset] != 0, raw[offset + 1] != 0; offset += 2
        allocations.append({"wallet": wallet, "amount": amount, "paid": paid, "refunded": refunded})
    if expected_bill_id is not None and stored_bill_id != expected_bill_id:
        raise ChainError("The escrow account belongs to a different bill.")
    if mint != str(usdc_mint()):
        raise ChainError("The escrow account uses a token other than Devnet USDC.")
    return {
        "address": address, "billIdHash": stored_bill_id.hex(), "creator": creator, "merchant": merchant,
        "mint": mint, "totalAmount": total_amount, "paidAmount": paid_amount, "deadline": deadline,
        "status": STATUS_NAMES.get(status, "unknown"), "participants": allocations,
    }


def _decode_base58(value: str) -> bytes:
    alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    number = 0
    for char in value:
        try:
            number = number * 58 + alphabet.index(char)
        except ValueError as exc:
            raise ChainError("Invalid transaction signature.") from exc
    raw = number.to_bytes((number.bit_length() + 7) // 8, "big") if number else b""
    return b"\0" * (len(value) - len(value.lstrip("1"))) + raw


def verify_program_transaction(signature: str, action: str, expected_bill_id: bytes, expected_signer: str,
                                expected_escrow: str) -> None:
    if len(_decode_base58(signature)) != 64:
        raise ChainError("Invalid transaction signature format.")
    result = rpc("getSignatureStatuses", [[signature], {"searchTransactionHistory": True}])
    status = result["value"][0]
    if status is None or status.get("err") is not None:
        raise ChainError("The transaction has not been confirmed on-chain yet.")
    if status.get("confirmationStatus") not in ("confirmed", "finalized"):
        raise ChainError("The transaction has not been finalized yet.")
    transaction = rpc("getTransaction", [signature, {"encoding": "json", "commitment": "confirmed", "maxSupportedTransactionVersion": 0}])
    if transaction is None or transaction.get("meta", {}).get("err") is not None:
        raise ChainError("The transaction failed or cannot be read yet.")
    message = transaction["transaction"]["message"]
    keys = message.get("accountKeys", [])
    key_strings = [item.get("pubkey") if isinstance(item, dict) else item for item in keys]
    discriminator = sha_discriminator("global", action)
    verified = False
    for instruction in message.get("instructions", []):
        program_index = instruction.get("programIdIndex")
        if program_index is None or key_strings[program_index] != str(program_id()):
            continue
        data = _decode_base58(instruction.get("data", ""))
        if data[:8] != discriminator or data[8:40] != expected_bill_id:
            continue
        accounts = [key_strings[index] for index in instruction.get("accounts", [])]
        escrow_index = 3 if action == "initialize_escrow" else 1
        if len(accounts) <= escrow_index or accounts[0] != expected_signer or accounts[escrow_index] != expected_escrow:
            continue
        verified = True
        break
    if not verified:
        raise ChainError("This is not the transaction signed by this user for this AllSet bill.")

