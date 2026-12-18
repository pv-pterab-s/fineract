/**
 * Licensed to the Apache Software Foundation (ASF) under one
 * or more contributor license agreements. See the NOTICE file
 * distributed with this work for additional information
 * regarding copyright ownership. The ASF licenses this file
 * to you under the Apache License, Version 2.0 (the
 * "License"); you may not use this file except in compliance
 * with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing,
 * software distributed under the License is distributed on an
 * "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY
 * KIND, either express or implied. See the License for the
 * specific language governing permissions and limitations
 * under the License.
 */
package org.apache.fineract.portfolio.workingcapitalloan.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Collectors;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.fineract.infrastructure.core.service.MathUtil;
import org.apache.fineract.portfolio.loanaccount.domain.LoanTransactionType;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoanBalance;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoanCharge;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoanTransaction;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoanTransactionAllocation;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanBalanceRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanChargeRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanTransactionAllocationRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanTransactionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.service.WorkingCapitalLoanAmortizationScheduleWriteService.PrincipalPayment;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Slf4j
@Service
@RequiredArgsConstructor
@Transactional
public class WorkingCapitalLoanTransactionReprocessingServiceImpl implements WorkingCapitalLoanTransactionReprocessingService {

    // Replay order matches the standard loan transaction ordering, simplified for WC (no accrual/income posting):
    // transaction date, then submitted date, then id.
    private static final Comparator<WorkingCapitalLoanTransaction> TRANSACTION_ORDER = Comparator
            .comparing(WorkingCapitalLoanTransaction::getTransactionDate)
            .thenComparing(WorkingCapitalLoanTransaction::getSubmittedOnDate, Comparator.nullsLast(Comparator.naturalOrder()))
            .thenComparing(WorkingCapitalLoanTransaction::getId);

    private final WorkingCapitalLoanTransactionRepository transactionRepository;
    private final WorkingCapitalLoanChargeRepository chargeRepository;
    private final WorkingCapitalLoanBalanceRepository balanceRepository;
    private final WorkingCapitalLoanTransactionAllocationRepository allocationRepository;
    private final WorkingCapitalLoanPaymentAllocationProcessor allocationProcessor;
    private final WorkingCapitalLoanAmortizationScheduleWriteService amortizationScheduleWriteService;

    @Override
    public void reprocessTransactions(final WorkingCapitalLoan loan) {
        final List<WorkingCapitalLoanTransaction> allTransactions = transactionRepository
                .findByWcLoan_IdOrderByTransactionDateAscIdAsc(loan.getId());
        reprocessTransactions(loan, allTransactions);
    }

    @Override
    public void reprocessTransactions(final WorkingCapitalLoan loan, final List<WorkingCapitalLoanTransaction> allTransactions) {
        // Allocation order only matters when payments compete for charge buckets. Without charges, every
        // repayment-like transaction allocates to principal only — min(amount, outstanding) — which is
        // order-independent, so a changed chronological order cannot change any allocation. A Credit Balance
        // Refund (CBR) is the exception: it is an inverse-money-movement whose outcome depends on the recomputed
        // overpayment, so a charge-free loan carrying a CBR must still be reprocessed.
        final List<WorkingCapitalLoanCharge> charges = chargeRepository.findByLoanIdAndActiveTrueOrderByDueDateAscIdAsc(loan.getId());
        final boolean hasCreditBalanceRefund = allTransactions.stream()
                .anyMatch(txn -> !txn.isReversed() && txn.getTypeOf() == LoanTransactionType.CREDIT_BALANCE_REFUND);
        if (charges.isEmpty() && !hasCreditBalanceRefund) {
            log.debug("Skipping transaction reprocessing for WC loan {}: no active charges, allocations are order-independent",
                    loan.getId());
            return;
        }

        final WorkingCapitalLoanBalance balance = balanceRepository.findByWcLoan_Id(loan.getId()).orElse(null);
        if (balance == null) {
            log.debug("Skipping transaction reprocessing for WC loan {}: no balance to recompute", loan.getId());
            return;
        }

        // Reset the paid distribution; the principal/fee/penalty totals stay, only how much of each is paid is
        // recomputed.
        balance.setPrincipalPaid(BigDecimal.ZERO);
        balance.setFeePaid(BigDecimal.ZERO);
        balance.setPenaltyPaid(BigDecimal.ZERO);
        balance.setOverpaymentAmount(BigDecimal.ZERO);
        balance.setPrincipalAdjustment(BigDecimal.ZERO);
        for (final WorkingCapitalLoanCharge charge : charges) {
            charge.setAmountPaid(BigDecimal.ZERO);
            charge.setPaid(false);
        }

        // Re-allocate every non-reversed repayment-like transaction (and replay each CBR) in chronological order.
        final List<WorkingCapitalLoanTransaction> replayable = allTransactions.stream()
                .filter(txn -> !txn.isReversed() && (isRepaymentLike(txn.getTypeOf()) || isCreditBalanceRefund(txn.getTypeOf())))
                .sorted(TRANSACTION_ORDER).toList();

        // Pre-load the existing allocations in one query rather than per transaction. Looking them up via the
        // repository (instead of txn.getAllocation()) also avoids the lazy inverse side being stale for the
        // transaction that just triggered the reprocessing, which would otherwise create a second allocation row and
        // violate the one-allocation-per-transaction unique constraint.
        final Map<Long, WorkingCapitalLoanTransactionAllocation> allocationsByTxnId = allocationRepository
                .findByWcLoanTransactionIdIn(replayable.stream().map(WorkingCapitalLoanTransaction::getId).toList()).stream()
                .collect(Collectors.toMap(allocation -> allocation.getWcLoanTransaction().getId(), Function.identity()));

        final List<PrincipalPayment> principalPayments = new ArrayList<>();
        final List<WorkingCapitalLoanTransactionAllocation> updatedAllocations = new ArrayList<>();
        // Principal credited by over-refund CBRs ("Credit Principal"): the projected schedule must own the same
        // increase in principal-to-be-paid that the balance's principalAdjustment captures, so the schedule and the
        // balance stay in agreement.
        BigDecimal creditedPrincipalTotal = BigDecimal.ZERO;
        for (final WorkingCapitalLoanTransaction txn : replayable) {
            if (isCreditBalanceRefund(txn.getTypeOf())) {
                // A CBR is an inverse-money-movement: it does not allocate to charges/principal buckets. Re-derive
                // its outcome against the overpayment recomputed so far (its allocation row is left untouched). The
                // consumed overpayment is fed to the schedule as a principal repayment on the CBR date, and the
                // credited principal grosses up the schedule's disbursed amount below.
                final CreditBalanceRefundResult cbr = replayCreditBalanceRefund(balance, txn.getTransactionAmount());
                creditedPrincipalTotal = MathUtil.add(creditedPrincipalTotal, cbr.creditedPrincipal());
                if (MathUtil.isGreaterThanZero(cbr.principalRepayment())) {
                    principalPayments.add(new PrincipalPayment(txn.getTransactionDate(), cbr.principalRepayment()));
                }
                continue;
            }
            final WorkingCapitalLoanPaymentAllocationProcessor.AllocationResult result = allocationProcessor.allocate(loan, balance,
                    charges, txn.getTransactionDate(), txn.getTransactionAmount());
            updatedAllocations.add(applyAllocation(txn, allocationsByTxnId.get(txn.getId()), result));
            principalPayments.add(new PrincipalPayment(txn.getTransactionDate(), result.principalPortion()));
        }

        allocationRepository.saveAll(updatedAllocations);
        chargeRepository.saveAll(charges);
        balanceRepository.saveAndFlush(balance);

        // The amortization schedule depends on the principal paid per day (which can shift when the principal portions
        // are re-allocated) and on any principal credited by an over-refund CBR, which is appended as new principal
        // owed at the end of the schedule; rebuild it from the recomputed portions and the credited principal.
        amortizationScheduleWriteService.rebuildScheduleFromPrincipalPayments(loan, principalPayments, creditedPrincipalTotal);
    }

    private WorkingCapitalLoanTransactionAllocation applyAllocation(final WorkingCapitalLoanTransaction txn,
            final WorkingCapitalLoanTransactionAllocation existing,
            final WorkingCapitalLoanPaymentAllocationProcessor.AllocationResult result) {
        if (existing == null) {
            return WorkingCapitalLoanTransactionAllocation.forPortions(txn, result.principalPortion(), result.feeChargesPortion(),
                    result.penaltyChargesPortion());
        }
        existing.setPrincipalPortion(result.principalPortion());
        existing.setFeeChargesPortion(result.feeChargesPortion());
        existing.setPenaltyChargesPortion(result.penaltyChargesPortion());
        return existing;
    }

    private boolean isRepaymentLike(final LoanTransactionType type) {
        return type == LoanTransactionType.REPAYMENT || type == LoanTransactionType.GOODWILL_CREDIT;
    }

    private boolean isCreditBalanceRefund(final LoanTransactionType type) {
        return type == LoanTransactionType.CREDIT_BALANCE_REFUND;
    }

    private CreditBalanceRefundResult replayCreditBalanceRefund(final WorkingCapitalLoanBalance balance, final BigDecimal refundAmount) {
        final BigDecimal fullRefund = MathUtil.nullToZero(refundAmount);
        final BigDecimal overpayment = MathUtil.nullToZero(balance.getOverpaymentAmount());
        final BigDecimal excessPrincipal = MathUtil.subtract(fullRefund, overpayment).max(BigDecimal.ZERO);
        final BigDecimal overpaymentConsumed = MathUtil.subtract(fullRefund, excessPrincipal);
        balance.setOverpaymentAmount(MathUtil.subtract(overpayment, overpaymentConsumed).max(BigDecimal.ZERO));
        if (MathUtil.isGreaterThanZero(excessPrincipal)) {
            balance.setPrincipalAdjustment(MathUtil.add(MathUtil.nullToZero(balance.getPrincipalAdjustment()), fullRefund));
            balance.setPrincipalPaid(MathUtil.add(MathUtil.nullToZero(balance.getPrincipalPaid()), overpaymentConsumed));
            return new CreditBalanceRefundResult(fullRefund, overpaymentConsumed);
        }
        return new CreditBalanceRefundResult(BigDecimal.ZERO, BigDecimal.ZERO);
    }

    private record CreditBalanceRefundResult(BigDecimal creditedPrincipal, BigDecimal principalRepayment) {
    }
}
