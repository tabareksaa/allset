# AllSet Solana escrow

Anchor program for Devnet USDC only. It creates a per-bill escrow PDA, records fixed participant shares, accepts one exact payment per participant, settles the exact total to the fixed merchant wallet, and permits each payer to reclaim their own payment after an incomplete bill expires. It has no admin withdrawal instruction.

## Build and deploy to Devnet

This folder contains source, not a deployed program. Before deployment, install the Rust, Solana/Agave, and Anchor toolchains listed by the official Anchor installation guide, and fund a dedicated Devnet deployer wallet with Devnet SOL.

1. From this folder, create a deployer program keypair at `target/deploy/allset_escrow-keypair.json`.
2. Run `anchor keys sync`, then `anchor build` and `anchor deploy`.
3. Copy the resulting program address from `anchor keys list` into the backend's `ALLSET_PROGRAM_ID` setting. Keep it identical to the `declare_id!` value updated by Anchor.
4. Confirm that the deployed program is on Devnet and that its configured mint is the Devnet USDC mint in this program.

No deployer private key belongs in this repository or in the Android app. Do not deploy this Devnet-only program to mainnet: the program intentionally rejects every mint except Devnet USDC.

## Test

Cargo test -p allset_escrow covers participant count, uniqueness, positive amounts, and exact allocation totals. The Anchor test command runs this Rust unit suite. An actual Phantom/Devnet end-to-end run still needs the program to be deployed, funded Devnet wallets, and the backend URL configured in the Android build.

## On-chain rules

- Maximum 40 participants; each allocation is positive, unique, and totals the bill amount.
- A participant can deposit only their exact assigned share once, before the deadline.
- Settlement is permissionless to trigger after every share has been paid, but funds can only go to the merchant address fixed in the escrow.
- Refunds are available after the deadline only for participants who paid an incomplete bill; each refund is one-time and returns to the original payer's token account.
- The program uses six-decimal Devnet USDC amounts; the app maps its two-decimal demo amount to micro-USDC at 1:1 numeric value.
