package com.ledgerguard.ledger;

import com.ledgerguard.audit.TrialBalanceProvider;
import com.ledgerguard.audit.TrialBalanceSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Component
@RequiredArgsConstructor
class LedgerTrialBalanceProvider implements TrialBalanceProvider {

    private final AccountRepository accountRepository;

    @Override
    @Transactional(readOnly = true)
    public TrialBalanceSnapshot snapshot() {
        List<AccountEntity> accounts = accountRepository.findAll();
        long assets = 0L;
        long liabilities = 0L;
        long revenue = 0L;
        long expenses = 0L;
        long equity = 0L;
        long clearing = 0L;

        for (AccountEntity account : accounts) {
            switch (account.getAccountType()) {
                case ASSET -> assets = Math.addExact(assets, account.getBalancePaise());
                case LIABILITY -> liabilities = Math.addExact(liabilities, account.getBalancePaise());
                case REVENUE -> revenue = Math.addExact(revenue, account.getBalancePaise());
                case EXPENSE -> expenses = Math.addExact(expenses, account.getBalancePaise());
                case EQUITY -> equity = Math.addExact(equity, account.getBalancePaise());
                case CLEARING -> clearing = Math.addExact(clearing, account.getBalancePaise());
            }
        }

        return new TrialBalanceSnapshot(
                accounts.size(),
                assets,
                liabilities,
                revenue,
                expenses,
                equity,
                clearing
        );
    }
}
