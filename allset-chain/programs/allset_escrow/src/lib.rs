use anchor_lang::prelude::*;
use anchor_spl::associated_token::AssociatedToken;
use anchor_spl::token_interface::{self, Mint, TokenAccount, TokenInterface, TransferChecked};

declare_id!("5vNQ9pD2DK3BUB4hEh8DnkSd3YQVj3vm3JW9gViLsr1y");

const ESCROW_SEED: &[u8] = b"allset-escrow";
const MAX_PARTICIPANTS: usize = 40;
const OPEN: u8 = 0;
const FUNDED: u8 = 1;
const SETTLED: u8 = 2;
const REFUNDING: u8 = 3;
const REFUNDED: u8 = 4;
const MAX_DURATION_SECONDS: i64 = 4 * 60 * 60;
const DEVNET_USDC: Pubkey = pubkey!("4zMMC9srt5Ri5X14GAgXhaHii3GnPAEERYPJgZJDncDU");

#[program]
pub mod allset_escrow {
    use super::*;

    pub fn initialize_escrow(
        ctx: Context<InitializeEscrow>,
        bill_id: [u8; 32],
        total_amount: u64,
        deadline: i64,
        allocations: Vec<AllocationInput>,
    ) -> Result<()> {
        let now = Clock::get()?.unix_timestamp;
        require!(total_amount > 0, EscrowError::InvalidAmount);
        require!(deadline > now && deadline <= now + MAX_DURATION_SECONDS, EscrowError::InvalidDeadline);
        require!(ctx.accounts.mint.key() == DEVNET_USDC, EscrowError::InvalidMint);
        require!(ctx.accounts.merchant.key() != Pubkey::default(), EscrowError::InvalidMerchant);
        validate_allocations(&allocations, total_amount)?;

        let escrow = &mut ctx.accounts.escrow;
        escrow.bill_id = bill_id;
        escrow.creator = ctx.accounts.payer.key();
        escrow.merchant = ctx.accounts.merchant.key();
        escrow.mint = ctx.accounts.mint.key();
        escrow.total_amount = total_amount;
        escrow.paid_amount = 0;
        escrow.deadline = deadline;
        escrow.status = OPEN;
        escrow.allocations = allocations
            .into_iter()
            .map(|a| ParticipantAllocation { wallet: a.wallet, amount: a.amount, paid: false, refunded: false })
            .collect();
        escrow.bump = ctx.bumps.escrow;
        emit!(EscrowInitialized { bill_id, escrow: escrow.key(), merchant: escrow.merchant, total_amount, deadline });
        Ok(())
    }

    pub fn deposit(ctx: Context<Deposit>, bill_id: [u8; 32], amount: u64) -> Result<()> {
        let now = Clock::get()?.unix_timestamp;
        let escrow = &mut ctx.accounts.escrow;
        require!(escrow.status == OPEN && now <= escrow.deadline, EscrowError::PaymentsClosed);
        require!(amount > 0, EscrowError::InvalidAmount);

        let index = escrow.allocations.iter().position(|allocation| allocation.wallet == ctx.accounts.payer.key())
            .ok_or(EscrowError::NotParticipant)?;
        let allocation = &escrow.allocations[index];
        require!(!allocation.paid, EscrowError::AlreadyPaid);
        require!(allocation.amount == amount, EscrowError::WrongAmount);

        token_interface::transfer_checked(
            CpiContext::new(
                ctx.accounts.token_program.to_account_info(),
                TransferChecked {
                    from: ctx.accounts.source.to_account_info(),
                    mint: ctx.accounts.mint.to_account_info(),
                    to: ctx.accounts.vault.to_account_info(),
                    authority: ctx.accounts.payer.to_account_info(),
                },
            ),
            amount,
            ctx.accounts.mint.decimals,
        )?;

        escrow.allocations[index].paid = true;
        escrow.paid_amount = escrow.paid_amount.checked_add(amount).ok_or(EscrowError::MathOverflow)?;
        if escrow.paid_amount == escrow.total_amount && escrow.allocations.iter().all(|a| a.paid) {
            escrow.status = FUNDED;
        }
        emit!(PaymentDeposited { bill_id, payer: ctx.accounts.payer.key(), amount, paid_amount: escrow.paid_amount });
        Ok(())
    }

    pub fn settle(ctx: Context<Settle>, bill_id: [u8; 32]) -> Result<()> {
        let escrow = &mut ctx.accounts.escrow;
        require!(escrow.status == FUNDED && escrow.paid_amount == escrow.total_amount, EscrowError::NotFullyFunded);
        require!(ctx.accounts.merchant.key() == escrow.merchant, EscrowError::InvalidMerchant);

        let bump = [escrow.bump];
        let bill_seed = escrow.bill_id;
        let signer_seeds: &[&[u8]] = &[ESCROW_SEED, &bill_seed, &bump];
        token_interface::transfer_checked(
            CpiContext::new_with_signer(
                ctx.accounts.token_program.to_account_info(),
                TransferChecked {
                    from: ctx.accounts.vault.to_account_info(),
                    mint: ctx.accounts.mint.to_account_info(),
                    to: ctx.accounts.merchant_token_account.to_account_info(),
                    authority: escrow.to_account_info(),
                },
                &[signer_seeds],
            ),
            escrow.total_amount,
            ctx.accounts.mint.decimals,
        )?;
        escrow.status = SETTLED;
        emit!(EscrowSettled { bill_id, merchant: escrow.merchant, amount: escrow.total_amount });
        Ok(())
    }

    pub fn refund(ctx: Context<Refund>, bill_id: [u8; 32]) -> Result<()> {
        let now = Clock::get()?.unix_timestamp;
        let escrow = &mut ctx.accounts.escrow;
        require!(now >= escrow.deadline, EscrowError::RefundNotAvailable);
        require!(escrow.status == OPEN || escrow.status == REFUNDING, EscrowError::RefundNotAvailable);

        let index = escrow.allocations.iter().position(|allocation| allocation.wallet == ctx.accounts.payer.key())
            .ok_or(EscrowError::NotParticipant)?;
        let allocation = &escrow.allocations[index];
        require!(allocation.paid, EscrowError::NothingToRefund);
        require!(!allocation.refunded, EscrowError::AlreadyRefunded);
        let amount = allocation.amount;

        let bump = [escrow.bump];
        let bill_seed = escrow.bill_id;
        let signer_seeds: &[&[u8]] = &[ESCROW_SEED, &bill_seed, &bump];
        token_interface::transfer_checked(
            CpiContext::new_with_signer(
                ctx.accounts.token_program.to_account_info(),
                TransferChecked {
                    from: ctx.accounts.vault.to_account_info(),
                    mint: ctx.accounts.mint.to_account_info(),
                    to: ctx.accounts.refund_token_account.to_account_info(),
                    authority: escrow.to_account_info(),
                },
                &[signer_seeds],
            ),
            amount,
            ctx.accounts.mint.decimals,
        )?;

        escrow.allocations[index].refunded = true;
        escrow.status = REFUNDING;
        if escrow.allocations.iter().filter(|a| a.paid).all(|a| a.refunded) {
            escrow.status = REFUNDED;
        }
        emit!(PaymentRefunded { bill_id, payer: ctx.accounts.payer.key(), amount });
        Ok(())
    }
}

fn validate_allocations(allocations: &[AllocationInput], total: u64) -> Result<()> {
    require!(!allocations.is_empty() && allocations.len() <= MAX_PARTICIPANTS, EscrowError::InvalidParticipants);
    let mut seen = Vec::with_capacity(allocations.len());
    let mut sum = 0u64;
    for allocation in allocations {
        require!(allocation.wallet != Pubkey::default() && allocation.amount > 0, EscrowError::InvalidParticipants);
        require!(!seen.contains(&allocation.wallet), EscrowError::DuplicateParticipant);
        seen.push(allocation.wallet);
        sum = sum.checked_add(allocation.amount).ok_or(EscrowError::MathOverflow)?;
    }
    require!(sum == total, EscrowError::AllocationMismatch);
    Ok(())
}

#[derive(AnchorSerialize, AnchorDeserialize, Clone, InitSpace)]
pub struct AllocationInput {
    pub wallet: Pubkey,
    pub amount: u64,
}

#[account]
#[derive(InitSpace)]
pub struct Escrow {
    pub bill_id: [u8; 32],
    pub creator: Pubkey,
    pub merchant: Pubkey,
    pub mint: Pubkey,
    pub total_amount: u64,
    pub paid_amount: u64,
    pub deadline: i64,
    pub status: u8,
    #[max_len(40)]
    pub allocations: Vec<ParticipantAllocation>,
    pub bump: u8,
}

#[derive(AnchorSerialize, AnchorDeserialize, Clone, InitSpace)]
pub struct ParticipantAllocation {
    pub wallet: Pubkey,
    pub amount: u64,
    pub paid: bool,
    pub refunded: bool,
}

#[derive(Accounts)]
#[instruction(bill_id: [u8; 32])]
pub struct InitializeEscrow<'info> {
    #[account(mut)]
    pub payer: Signer<'info>,
    /// CHECK: Stored as the fixed recipient; the settle instruction validates this address.
    pub merchant: UncheckedAccount<'info>,
    pub mint: InterfaceAccount<'info, Mint>,
    #[account(init, payer = payer, space = 8 + Escrow::INIT_SPACE, seeds = [ESCROW_SEED, &bill_id], bump)]
    pub escrow: Account<'info, Escrow>,
    #[account(
        init,
        payer = payer,
        associated_token::mint = mint,
        associated_token::authority = escrow,
        associated_token::token_program = token_program
    )]
    pub vault: InterfaceAccount<'info, TokenAccount>,
    pub token_program: Interface<'info, TokenInterface>,
    pub associated_token_program: Program<'info, AssociatedToken>,
    pub system_program: Program<'info, System>,
}

#[derive(Accounts)]
#[instruction(bill_id: [u8; 32])]
pub struct Deposit<'info> {
    #[account(mut)]
    pub payer: Signer<'info>,
    #[account(mut, seeds = [ESCROW_SEED, &bill_id], bump = escrow.bump, has_one = mint)]
    pub escrow: Account<'info, Escrow>,
    pub mint: InterfaceAccount<'info, Mint>,
    #[account(mut, associated_token::mint = mint, associated_token::authority = escrow, associated_token::token_program = token_program)]
    pub vault: InterfaceAccount<'info, TokenAccount>,
    #[account(mut, associated_token::mint = mint, associated_token::authority = payer, associated_token::token_program = token_program)]
    pub source: InterfaceAccount<'info, TokenAccount>,
    pub token_program: Interface<'info, TokenInterface>,
}

#[derive(Accounts)]
#[instruction(bill_id: [u8; 32])]
pub struct Settle<'info> {
    #[account(mut)]
    pub settler: Signer<'info>,
    #[account(mut, seeds = [ESCROW_SEED, &bill_id], bump = escrow.bump, has_one = mint)]
    pub escrow: Account<'info, Escrow>,
    /// CHECK: Its key is compared with escrow.merchant in the handler.
    #[account(mut)]
    pub merchant: UncheckedAccount<'info>,
    pub mint: InterfaceAccount<'info, Mint>,
    #[account(mut, associated_token::mint = mint, associated_token::authority = escrow, associated_token::token_program = token_program)]
    pub vault: InterfaceAccount<'info, TokenAccount>,
    #[account(
        init_if_needed,
        payer = settler,
        associated_token::mint = mint,
        associated_token::authority = merchant,
        associated_token::token_program = token_program
    )]
    pub merchant_token_account: InterfaceAccount<'info, TokenAccount>,
    pub token_program: Interface<'info, TokenInterface>,
    pub associated_token_program: Program<'info, AssociatedToken>,
    pub system_program: Program<'info, System>,
}

#[derive(Accounts)]
#[instruction(bill_id: [u8; 32])]
pub struct Refund<'info> {
    #[account(mut)]
    pub payer: Signer<'info>,
    #[account(mut, seeds = [ESCROW_SEED, &bill_id], bump = escrow.bump, has_one = mint)]
    pub escrow: Account<'info, Escrow>,
    pub mint: InterfaceAccount<'info, Mint>,
    #[account(mut, associated_token::mint = mint, associated_token::authority = escrow, associated_token::token_program = token_program)]
    pub vault: InterfaceAccount<'info, TokenAccount>,
    #[account(
        init_if_needed,
        payer = payer,
        associated_token::mint = mint,
        associated_token::authority = payer,
        associated_token::token_program = token_program
    )]
    pub refund_token_account: InterfaceAccount<'info, TokenAccount>,
    pub token_program: Interface<'info, TokenInterface>,
    pub associated_token_program: Program<'info, AssociatedToken>,
    pub system_program: Program<'info, System>,
}

#[event]
pub struct EscrowInitialized { pub bill_id: [u8; 32], pub escrow: Pubkey, pub merchant: Pubkey, pub total_amount: u64, pub deadline: i64 }
#[event]
pub struct PaymentDeposited { pub bill_id: [u8; 32], pub payer: Pubkey, pub amount: u64, pub paid_amount: u64 }
#[event]
pub struct EscrowSettled { pub bill_id: [u8; 32], pub merchant: Pubkey, pub amount: u64 }
#[event]
pub struct PaymentRefunded { pub bill_id: [u8; 32], pub payer: Pubkey, pub amount: u64 }

#[error_code]
pub enum EscrowError {
    #[msg("The amount must be greater than zero.")] InvalidAmount,
    #[msg("The deadline must be in the future and no more than four hours away.")] InvalidDeadline,
    #[msg("Only the configured Devnet USDC mint is accepted.")] InvalidMint,
    #[msg("The merchant address is invalid.")] InvalidMerchant,
    #[msg("The participant list is empty, too large, or contains an invalid allocation.")] InvalidParticipants,
    #[msg("A participant can appear only once.")] DuplicateParticipant,
    #[msg("Participant allocations must add up to the bill total.")] AllocationMismatch,
    #[msg("The payment amount overflowed.")] MathOverflow,
    #[msg("The payer is not a participant in this bill.")] NotParticipant,
    #[msg("This participant has already paid.")] AlreadyPaid,
    #[msg("The payment must match the participant's exact assigned amount.")] WrongAmount,
    #[msg("Payments are closed or the bill has expired.")] PaymentsClosed,
    #[msg("The escrow is not fully funded.")] NotFullyFunded,
    #[msg("Refunds are available only after an incomplete bill expires.")] RefundNotAvailable,
    #[msg("This participant did not pay into the escrow.")] NothingToRefund,
    #[msg("This payment was already refunded.")] AlreadyRefunded,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn allocations_must_match_total_and_be_unique() {
        let a = Pubkey::new_unique();
        let b = Pubkey::new_unique();
        assert!(validate_allocations(&[
            AllocationInput { wallet: a, amount: 40 },
            AllocationInput { wallet: b, amount: 60 },
        ], 100).is_ok());
        assert!(validate_allocations(&[
            AllocationInput { wallet: a, amount: 40 },
            AllocationInput { wallet: b, amount: 61 },
        ], 100).is_err());
        assert!(validate_allocations(&[
            AllocationInput { wallet: a, amount: 40 },
            AllocationInput { wallet: a, amount: 60 },
        ], 100).is_err());
    }

    #[test]
    fn allocations_require_one_to_forty_positive_members() {
        assert!(validate_allocations(&[], 0).is_err());
        assert!(validate_allocations(&[AllocationInput { wallet: Pubkey::new_unique(), amount: 0 }], 0).is_err());
    }
}
