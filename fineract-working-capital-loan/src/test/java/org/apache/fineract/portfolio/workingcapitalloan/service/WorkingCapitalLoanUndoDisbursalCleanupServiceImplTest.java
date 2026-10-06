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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import org.apache.fineract.infrastructure.event.business.domain.workingcapitalloan.loan.WorkingCapitalLoanBreachScheduleChangedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.domain.workingcapitalloan.loan.WorkingCapitalLoanDelinquencyScheduleChangedBusinessEvent;
import org.apache.fineract.infrastructure.event.business.service.BusinessEventNotifierService;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanBreachActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanDelinquencyActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanNearBreachActionRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanPeriodPaymentRateChangeRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WorkingCapitalLoanUndoDisbursalCleanupServiceImplTest {

    private static final Long LOAN_ID = 7L;

    @Mock
    private WorkingCapitalLoanDelinquencyRangeScheduleService delinquencyRangeScheduleService;
    @Mock
    private WorkingCapitalLoanBreachScheduleService breachScheduleService;
    @Mock
    private WorkingCapitalLoanDelinquencyActionRepository delinquencyActionRepository;
    @Mock
    private WorkingCapitalLoanBreachActionRepository breachActionRepository;
    @Mock
    private WorkingCapitalLoanNearBreachActionRepository nearBreachActionRepository;
    @Mock
    private WorkingCapitalLoanPeriodPaymentRateChangeRepository rateChangeRepository;
    @Mock
    private WorkingCapitalLoanAmortizationScheduleWriteService amortizationScheduleWriteService;
    @Mock
    private BusinessEventNotifierService businessEventNotifierService;
    @Mock
    private WorkingCapitalLoan loan;

    @InjectMocks
    private WorkingCapitalLoanUndoDisbursalCleanupServiceImpl underTest;

    @BeforeEach
    void setUp() {
        when(loan.getId()).thenReturn(LOAN_ID);
    }

    @Test
    void discardsSchedulesActionsAndRateChangesBeforeProjectingTheApprovedStateSchedule() {
        when(delinquencyRangeScheduleService.removeSchedule(loan)).thenReturn(true);
        when(breachScheduleService.removeSchedule(loan)).thenReturn(true);

        underTest.discardDisbursementDerivedState(loan);

        final InOrder order = inOrder(delinquencyRangeScheduleService, breachScheduleService, delinquencyActionRepository,
                breachActionRepository, nearBreachActionRepository, rateChangeRepository, amortizationScheduleWriteService);
        order.verify(delinquencyRangeScheduleService).removeSchedule(loan);
        order.verify(breachScheduleService).removeSchedule(loan);
        order.verify(delinquencyActionRepository).deleteByWorkingCapitalLoanId(LOAN_ID);
        order.verify(breachActionRepository).deleteByWorkingCapitalLoanId(LOAN_ID);
        order.verify(nearBreachActionRepository).deleteByWorkingCapitalLoanId(LOAN_ID);
        order.verify(rateChangeRepository).deleteByWorkingCapitalLoanId(LOAN_ID);
        // The projection must not see a rate change that is about to go, so it runs after the deletes.
        order.verify(amortizationScheduleWriteService).regenerateAmortizationScheduleOnUndoDisbursal(loan);

        verify(businessEventNotifierService).notifyPostBusinessEvent(any(WorkingCapitalLoanDelinquencyScheduleChangedBusinessEvent.class));
        verify(businessEventNotifierService).notifyPostBusinessEvent(any(WorkingCapitalLoanBreachScheduleChangedBusinessEvent.class));
    }

    @Test
    void aLoanThatNeverHadSchedulesRaisesNoScheduleChangedEvents() {
        when(delinquencyRangeScheduleService.removeSchedule(loan)).thenReturn(false);
        when(breachScheduleService.removeSchedule(loan)).thenReturn(false);

        underTest.discardDisbursementDerivedState(loan);

        verify(amortizationScheduleWriteService).regenerateAmortizationScheduleOnUndoDisbursal(loan);
        verify(businessEventNotifierService, never()).notifyPostBusinessEvent(any());
    }
}
