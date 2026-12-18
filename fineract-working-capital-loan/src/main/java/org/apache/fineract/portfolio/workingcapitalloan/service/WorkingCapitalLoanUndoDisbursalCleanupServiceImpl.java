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

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.Validate;
import org.apache.fineract.infrastructure.event.business.domain.workingcapitalloan.loan.WorkingCapitalLoanBreachScheduleChangedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.workingcapitalloan.loan.WorkingCapitalLoanDelinquencyScheduleChangedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanBreachActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanDelinquencyActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanNearBreachActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanPeriodPaymentRateChangeRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
@Slf4j
public class WorkingCapitalLoanUndoDisbursalCleanupServiceImpl implements WorkingCapitalLoanUndoDisbursalCleanupService {

    private final WorkingCapitalLoanDelinquencyRangeScheduleService delinquencyRangeScheduleService;
    private final WorkingCapitalLoanBreachScheduleService breachScheduleService;
    private final WorkingCapitalLoanDelinquencyActionRepository delinquencyActionRepository;
    private final WorkingCapitalLoanBreachActionRepository breachActionRepository;
    private final WorkingCapitalLoanNearBreachActionRepository nearBreachActionRepository;
    private final WorkingCapitalLoanPeriodPaymentRateChangeRepository rateChangeRepository;
    private final WorkingCapitalLoanAmortizationScheduleWriteService amortizationScheduleWriteService;
    private final BusinessEventNotifierService businessEventNotifierService;

    @Override
    @Transactional
    public void discardDisbursementDerivedState(final WorkingCapitalLoan loan) {
        Validate.notNull(loan, "loan must not be null");
        final Long loanId = loan.getId();

        // Schedules first: the actions below are what their periods were rescheduled, paused or reset with, and
        // nothing may re-derive a period from them once they are gone.
        final boolean delinquencyScheduleRemoved = delinquencyRangeScheduleService.removeSchedule(loan);
        final boolean breachScheduleRemoved = breachScheduleService.removeSchedule(loan);

        // Actions and rate changes can only be recorded on an active loan, so every one of them belongs to the
        // disbursement being undone.
        final long delinquencyActions = delinquencyActionRepository.deleteByWorkingCapitalLoanId(loanId);
        final long breachActions = breachActionRepository.deleteByWorkingCapitalLoanId(loanId);
        final long nearBreachActions = nearBreachActionRepository.deleteByWorkingCapitalLoanId(loanId);
        final long rateChanges = rateChangeRepository.deleteByWorkingCapitalLoanId(loanId);

        // Last, so the projection cannot see a rate change that is about to be deleted.
        amortizationScheduleWriteService.regenerateAmortizationScheduleOnUndoDisbursal(loan);

        if (delinquencyScheduleRemoved) {
            businessEventNotifierService.notifyPostBusinessEvent(new WorkingCapitalLoanDelinquencyScheduleChangedBusinessEvent(loan));
        }
        if (breachScheduleRemoved) {
            businessEventNotifierService.notifyPostBusinessEvent(new WorkingCapitalLoanBreachScheduleChangedBusinessEvent(loan));
        }
        log.debug(
                "Undo disbursal of WC loan {} discarded {} delinquency action(s), {} breach action(s), {} near breach action(s) and {} rate change(s)",
                loanId, delinquencyActions, breachActions, nearBreachActions, rateChanges);
    }
}
