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

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.when;

import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanDelinquencyRangeScheduleRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanDelinquencyRangeScheduleTagHistoryRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

@ExtendWith(MockitoExtension.class)
class WorkingCapitalLoanDelinquencyRangeScheduleRemovalTest {

    private static final Long LOAN_ID = 5L;

    @Mock
    private WorkingCapitalLoanDelinquencyRangeScheduleRepository rangeScheduleRepository;
    @Mock
    private WorkingCapitalLoanDelinquencyRangeScheduleTagHistoryRepository tagHistoryRepository;
    @Mock
    private WorkingCapitalLoan loan;

    @InjectMocks
    private WorkingCapitalLoanDelinquencyRangeScheduleServiceImpl underTest;

    @BeforeEach
    void setUp() {
        when(loan.getId()).thenReturn(LOAN_ID);
    }

    @Test
    void removeScheduleDeletesTheTagsBeforeThePeriodsTheyReference() {
        when(tagHistoryRepository.deleteByLoanId(LOAN_ID)).thenReturn(1L);
        when(rangeScheduleRepository.deleteByLoanId(LOAN_ID)).thenReturn(3L);

        final boolean removed = underTest.removeSchedule(loan);

        assertThat(removed).isTrue();
        final InOrder order = inOrder(tagHistoryRepository, rangeScheduleRepository);
        order.verify(tagHistoryRepository).deleteByLoanId(LOAN_ID);
        order.verify(tagHistoryRepository).flush();
        order.verify(rangeScheduleRepository).deleteByLoanId(LOAN_ID);
        order.verify(rangeScheduleRepository).flush();
    }

    @Test
    void removeScheduleReportsNothingRemovedForALoanWithoutPeriods() {
        when(tagHistoryRepository.deleteByLoanId(LOAN_ID)).thenReturn(0L);
        when(rangeScheduleRepository.deleteByLoanId(LOAN_ID)).thenReturn(0L);

        assertThat(underTest.removeSchedule(loan)).isFalse();
    }
}
