# AllSet Backend

Python API, SQLite persistence, signed wallet linking, and Devnet transaction coordination.

## Local run

On macOS, double-click `start.command`. The first run creates a local virtual environment and installs `requirements.txt`. Leave the Terminal window open. The API listens on port `8787`; its database is created in `data/`.

The Android emulator uses `http://10.0.2.2:8787`. A physical Android device must use the Mac's local network address and the same Wi-Fi. Local HTTP is for development only; public hosting must use HTTPS.

## Devnet wallet and escrow

The backend is locked to Solana Devnet and Circle's Devnet USDC mint (`4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU`). It prepares unsigned transactions; the participant's wallet signs each transaction. The API verifies the confirmed transaction and reads the escrow account before updating payment status. It never stores a wallet seed phrase or private key.

Copy `.env.example` to `.env` to configure the API. The on-chain program ID in the example is a source placeholder until `allset-chain` is built and deployed. Set `ALLSET_PROGRAM_ID` to the actual deployed address before connecting wallets. `ALLSET_SOLANA_RPC_URL` must remain a Devnet RPC endpoint for this release.

Amounts entered in the app are treated as Devnet USDC at a demo 1:1 numeric rate (for example, 125.00 entered in the form becomes 125 test USDC). This is test-token behavior, not a currency conversion or real-money payment.

## API additions

- POST /api/wallet/challenge and POST /api/wallet create and verify a one-time Ed25519 wallet signature.
- GET /api/payments/requests returns each user's assigned items as well as their share.
- POST /api/solana/broadcast sends a Phantom-signed Devnet transaction to Solana.
- `GET /api/bills/{id}/escrow` reads on-chain escrow status.
- `POST /api/bills/{id}/escrow/initialize|deposit|settle|refund` prepares an unsigned Devnet transaction.
- `POST /api/bills/{id}/escrow/confirm` verifies a wallet-submitted transaction and syncs the account status into SQLite.

Expired, partially funded escrows allow each payer to sign a one-time refund transaction. Fully funded escrows can only settle the exact total to the merchant address fixed at initialization.

The Android app refreshes payment state every 15 seconds and also offers a manual refresh button.

## Public hosting

Do not expose the development HTTP server directly to the internet. A hosted instance needs HTTPS, persistent storage for the database, backups, a Devnet RPC endpoint, and a matching `ALLSET_PROGRAM_ID`. Set `allsetApiBaseUrl` in `allset-android/local.properties` to that HTTPS address, then rebuild the Android app. For local Android emulators the default remains `http://10.0.2.2:8787`.
