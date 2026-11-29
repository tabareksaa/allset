import base64
import json
import os
import sys
import tempfile
import threading
import unittest
import urllib.error
import urllib.request
from http.server import ThreadingHTTPServer
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import server


def b58encode(raw: bytes) -> str:
    alphabet = "123456789ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz"
    number = int.from_bytes(raw, "big")
    encoded = ""
    while number:
        number, remainder = divmod(number, 58)
        encoded = alphabet[remainder] + encoded
    return "1" * (len(raw) - len(raw.lstrip(b"\0"))) + (encoded or ("1" if not raw else ""))


class ApiTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        server.DATA_DIR = Path(self.temp.name)
        server.DB_PATH = Path(self.temp.name) / "test.sqlite3"
        server.initialize()
        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), server.Handler)
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        self.base = f"http://127.0.0.1:{self.httpd.server_address[1]}"

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.thread.join(timeout=2)
        self.temp.cleanup()

    def test_env_file_values_are_loaded_without_overriding_shell_values(self):
        file_value = "ALLSET_TEST_ENV_FILE_VALUE"
        shell_value = "ALLSET_TEST_ENV_SHELL_VALUE"
        old_file_value = os.environ.pop(file_value, None)
        old_shell_value = os.environ.get(shell_value)
        try:
            os.environ[shell_value] = "from-shell"
            env_path = Path(self.temp.name) / ".env"
            env_path.write_text(
                f'{file_value}="from-file"\n{shell_value}=from-env-file\n',
                encoding="utf-8",
            )
            server.load_env_file(env_path)
            self.assertEqual(os.environ[file_value], "from-file")
            self.assertEqual(os.environ[shell_value], "from-shell")
        finally:
            os.environ.pop(file_value, None)
            if old_file_value is not None:
                os.environ[file_value] = old_file_value
            if old_shell_value is None:
                os.environ.pop(shell_value, None)
            else:
                os.environ[shell_value] = old_shell_value

    def request(self, method, path, token=None, body=None):
        headers = {"Accept": "application/json"}
        raw = None
        if body is not None:
            raw = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        if token:
            headers["Authorization"] = f"Bearer {token}"
        request = urllib.request.Request(self.base + path, data=raw, headers=headers, method=method)
        try:
            with urllib.request.urlopen(request, timeout=5) as response:
                return response.status, json.loads(response.read())
        except urllib.error.HTTPError as response:
            with response:
                return response.code, json.loads(response.read())

    def register(self, name, email):
        status, data = self.request("POST", "/api/auth/register", body={
            "name": name, "email": email, "password": "correct-horse-42"
        })
        self.assertEqual(status, 201, data)
        return data

    def add_friend(self, owner, friend, group_id):
        status, data = self.request("POST", f"/api/groups/{group_id}/members", owner["token"], {"email": friend["user"]["email"]})
        self.assertEqual(status, 200, data)

    def create_bill(self, owner):
        status, data = self.request("POST", "/api/bills", owner["token"], {
            "merchantName": "AllSet Test Cafe", "items": [
                {"name": "Kahve", "quantity": 2, "unitPriceMinor": 1250},
                {"name": "Pasta", "quantity": 1, "unitPriceMinor": 1500},
            ],
        })
        self.assertEqual(status, 201, data)
        return data["bill"]

    def test_registration_authenticates_and_creates_default_group(self):
        result = self.register("Ada", "ada@example.test")
        status, profile = self.request("GET", "/api/me", result["token"])
        self.assertEqual(status, 200)
        self.assertEqual(profile["user"]["name"], "Ada")
        self.assertEqual(profile["user"]["walletAddress"], None)
        self.assertTrue(result["defaultGroupId"])

    def test_group_member_can_be_added_then_removed(self):
        owner = self.register("Ada", "ada@example.test")
        friend = self.register("Deniz", "deniz@example.test")
        group_id = owner["defaultGroupId"]
        self.add_friend(owner, friend, group_id)
        status, data = self.request("GET", "/api/groups", owner["token"])
        self.assertEqual(status, 200)
        self.assertEqual(len(data["groups"][0]["members"]), 2)
        status, data = self.request("DELETE", f"/api/groups/{group_id}/members", owner["token"], {"userId": friend["user"]["id"]})
        self.assertEqual(status, 200)
        self.assertTrue(data["removed"])

    def test_equal_split_rounds_minor_units_and_creates_requests(self):
        owner = self.register("Ada", "ada@example.test")
        friend = self.register("Deniz", "deniz@example.test")
        self.add_friend(owner, friend, owner["defaultGroupId"])
        bill = self.create_bill(owner)
        status, result = self.request("POST", f"/api/bills/{bill['id']}/split", owner["token"], {
            "mode": "equal", "participantIds": [owner["user"]["id"], friend["user"]["id"]]
        })
        self.assertEqual(status, 201, result)
        amounts = [p["amountMinor"] for p in result["bill"]["participants"]]
        self.assertEqual(sum(amounts), bill["totalMinor"])
        self.assertCountEqual(amounts, [2000, 2000])
        status, requests = self.request("GET", "/api/payments/requests", friend["token"])
        self.assertEqual(status, 200)
        self.assertEqual(len(requests["requests"]), 1)
        self.assertEqual(requests["requests"][0]["billId"], bill["id"])

    def test_item_split_rejects_missing_and_duplicate_units(self):
        owner = self.register("Ada", "ada@example.test")
        friend = self.register("Deniz", "deniz@example.test")
        self.add_friend(owner, friend, owner["defaultGroupId"])
        bill = self.create_bill(owner)
        ids = [owner["user"]["id"], friend["user"]["id"]]
        status, failure = self.request("POST", f"/api/bills/{bill['id']}/split", owner["token"], {"mode": "items", "participantIds": ids, "assignments": []})
        self.assertEqual(status, 400)
        item = bill["items"][0]
        duplicate = [{"itemId": item["id"], "unitIndex": 0, "userId": ids[0]}] * 2
        status, failure = self.request("POST", f"/api/bills/{bill['id']}/split", owner["token"], {"mode": "items", "participantIds": ids, "assignments": duplicate})
        self.assertEqual(status, 400)

    def test_item_split_shows_assigned_products_in_payment_request(self):
        owner = self.register("Ada", "ada@example.test")
        friend = self.register("Deniz", "deniz@example.test")
        self.add_friend(owner, friend, owner["defaultGroupId"])
        bill = self.create_bill(owner)
        ids = [owner["user"]["id"], friend["user"]["id"]]
        assignments = [
            {"itemId": bill["items"][0]["id"], "unitIndex": 0, "userId": ids[0]},
            {"itemId": bill["items"][0]["id"], "unitIndex": 1, "userId": ids[1]},
            {"itemId": bill["items"][1]["id"], "unitIndex": 0, "userId": ids[1]},
        ]
        status, result = self.request("POST", f"/api/bills/{bill['id']}/split", owner["token"], {
            "mode": "items", "participantIds": ids, "assignments": assignments
        })
        self.assertEqual(status, 201, result)
        status, requests = self.request("GET", "/api/payments/requests", friend["token"])
        self.assertEqual(status, 200)
        self.assertEqual(requests["requests"][0]["items"], [
            {"name": "Kahve", "quantity": 1, "totalMinor": 1250},
            {"name": "Pasta", "quantity": 1, "totalMinor": 1500},
        ])

    def test_broadcast_rejects_malformed_transaction_before_rpc(self):
        user = self.register("Ada", "ada@example.test")
        status, data = self.request("POST", "/api/solana/broadcast", user["token"], {"transaction": "not-base64"})
        self.assertEqual(status, 400)
        self.assertIn("Base64", data["error"])

    def test_only_one_group_member_can_lock_a_bill_split(self):
        owner = self.register("Ada", "ada@example.test")
        friend = self.register("Deniz", "deniz@example.test")
        self.add_friend(owner, friend, owner["defaultGroupId"])
        bill = self.create_bill(owner)
        ids = [owner["user"]["id"], friend["user"]["id"]]
        status, _ = self.request("POST", f"/api/bills/{bill['id']}/split", owner["token"], {"mode": "equal", "participantIds": ids})
        self.assertEqual(status, 201)
        status, failure = self.request("POST", f"/api/bills/{bill['id']}/split", friend["token"], {"mode": "equal", "participantIds": ids})
        self.assertEqual(status, 409)

    def test_wallet_challenge_requires_a_valid_signature_and_is_one_time(self):
        try:
            from cryptography.hazmat.primitives import serialization
            from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey
        except ImportError:
            self.skipTest("Install backend requirements to test Ed25519 wallet signatures.")
        user = self.register("Ada", "ada@example.test")
        private = Ed25519PrivateKey.generate()
        public = private.public_key().public_bytes(serialization.Encoding.Raw, serialization.PublicFormat.Raw)
        address = b58encode(public)
        status, challenge = self.request("POST", "/api/wallet/challenge", user["token"], {"address": address})
        self.assertEqual(status, 201, challenge)
        signature = b58encode(private.sign(challenge["message"].encode()))
        status, linked = self.request("POST", "/api/wallet", user["token"], {
            "address": address, "challengeId": challenge["challengeId"], "signature": signature
        })
        self.assertEqual(status, 200, linked)
        self.assertTrue(linked["verified"])
        self.assertEqual(linked["user"]["walletAddress"], address)
        status, _ = self.request("POST", "/api/wallet", user["token"], {
            "address": address, "challengeId": challenge["challengeId"], "signature": signature
        })
        self.assertEqual(status, 400)


if __name__ == "__main__":
    unittest.main()
