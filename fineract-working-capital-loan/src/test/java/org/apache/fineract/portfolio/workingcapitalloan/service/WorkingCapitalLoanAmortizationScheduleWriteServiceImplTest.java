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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.apache.fineract.infrastructure.businessdate.domain.BusinessDateType;
import org.apache.fineract.infrastructure.core.data.ApiParameterError;
import org.apache.fineract.infrastructure.core.domain.FineractPlatformTenant;
import org.apache.fineract.infrastructure.core.exception.PlatformApiDataValidationException;
import org.apache.fineract.infrastructure.core.service.ThreadLocalContextUtil;
import org.apache.fineract.organisation.monetary.domain.MonetaryCurrency;
import org.apache.fineract.organisation.monetary.domain.MoneyHelper;
import org.apache.fineract.portfolio.workingcapitalloan.WorkingCapitalLoanConstants;
import org.apache.fineract.portfolio.workingcapitalloan.calc.ProjectedAmortizationScheduleModel;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;
import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoanDisbursementDetails;
import org.apache.fineract.portfolio.workingcapitalloan.exception.WorkingCapitalLoanEirNotCalculableException;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanPeriodPaymentRateChangeRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanRepository;
import org.apache.fineract.portfolio.workingcapitalloan.repository.WorkingCapitalLoanTransactionRepository;
import org.apache.fineract.portfolio.workingcapitalloanproduct.domain.WorkingCapitalAmortizationType;
import org.apache.fineract.portfolio.workingcapitalloanproduct.domain.WorkingCapitalLoanProduct;
import org.apache.fineract.portfolio.workingcapitalloanproduct.domain.WorkingCapitalLoanProductRelatedDetail;
import org.apache.fineract.portfolio.workingcapitalloanproduct.domain.WorkingCapitalLoanProductRelatedDetails;
import org.apache.fineract.portfolio.workingcapitalloanproduct.domain.WorkingCapitalPaymentAmountCalculationStrategy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;

class WorkingCapitalLoanAmortizationScheduleWriteServiceImplTest {

    private static final Long LOAN_ID = 3L;

    private final ProjectedAmortizationScheduleRepositoryWrapper scheduleRepositoryWrapper = mock(
            ProjectedAmortizationScheduleRepositoryWrapper.class);
    private final WorkingCapitalLoanAmortizationScheduleWriteServiceImpl service = new WorkingCapitalLoanAmortizationScheduleWriteServiceImpl(
            mock(WorkingCapitalLoanRepository.class), scheduleRepositoryWrapper,
            mock(WorkingCapitalLoanPeriodPaymentRateChangeRepository.class), mock(WorkingCapitalLoanTransactionRepository.class));

    @BeforeEach
    void setUp() {
        ThreadLocalContextUtil.setTenant(new FineractPlatformTenant(1L, "default", "Default", "Asia/Kolkata", null));
        MoneyHelper.initializeTenantRoundingMode("default", 6);
        ThreadLocalContextUtil.setBusinessDates(new HashMap<>(Map.of(BusinessDateType.BUSINESS_DATE, LocalDate.of(2026, 1, 2))));
    }

    @AfterEach
    void tearDown() {
        ThreadLocalContextUtil.reset();
    }

    /**
     * A strategy input that cannot be resolved is a 400 naming it, never a 500 from a null check, whatever the
     * strategy.
     */
    @ParameterizedTest
    @CsvSource({ "PAYMENT_AMOUNT, paymentAmount, , ", "ANNUAL_EIR, annualEir, , ", "TPV, totalPaymentVolume, , 18",
            "TPV, periodPaymentRate, 100000, " })
    void missingStrategyInput_ShouldBeAValidationError(final WorkingCapitalPaymentAmountCalculationStrategy strategy,
            final String paramName, final BigDecimal totalPaymentVolume, final BigDecimal periodPaymentRate) {
        final WorkingCapitalLoan loan = loan(strategy, totalPaymentVolume, periodPaymentRate);

        final PlatformApiDataValidationException exception = assertThrows(PlatformApiDataValidationException.class,
                () -> service.generateAndSaveAmortizationScheduleOnDisbursement(loan, new BigDecimal("9000"), LocalDate.of(2026, 1, 1)));

        assertEquals(List.of("validation.msg." + WorkingCapitalLoanConstants.WCL_RESOURCE_NAME + "." + paramName + ".cannot.be.blank"),
                exception.getErrors().stream().map(ApiParameterError::getUserMessageGlobalisationCode).toList());
        verify(scheduleRepositoryWrapper, never()).writeModel(any(), any());
    }

    /** A zero volume is present but unusable: the same not-calculable domain error as any other unpayable input. */
    @ParameterizedTest
    @CsvSource({ "0, 18", "100000, 0" })
    void unusableTpvInput_ShouldBeNotCalculable(final BigDecimal totalPaymentVolume, final BigDecimal periodPaymentRate) {
        final WorkingCapitalLoan loan = loan(WorkingCapitalPaymentAmountCalculationStrategy.TPV, totalPaymentVolume, periodPaymentRate);

        assertThrows(WorkingCapitalLoanEirNotCalculableException.class,
                () -> service.generateAndSaveAmortizationScheduleOnDisbursement(loan, new BigDecimal("9000"), LocalDate.of(2026, 1, 1)));
        verify(scheduleRepositoryWrapper, never()).writeModel(any(), any());
    }

    /** Undoing the disbursement throws the disbursement-time model away before projecting the approved state again. */
    @Test
    void undoDisbursal_ShouldRemoveTheStoredModelBeforeWritingTheApprovedStateProjection() {
        final WorkingCapitalLoan loan = notYetDisbursedLoan();
        when(loan.isApproved()).thenReturn(true);
        when(loan.getApprovedPrincipal()).thenReturn(new BigDecimal("9000"));
        when(loan.getLoanProductRelatedDetails().getDiscountApproved()).thenReturn(BigDecimal.ZERO);

        service.regenerateAmortizationScheduleOnUndoDisbursal(loan);

        final InOrder order = inOrder(scheduleRepositoryWrapper);
        order.verify(scheduleRepositoryWrapper).removeModel(LOAN_ID);
        order.verify(scheduleRepositoryWrapper).writeModel(eq(loan), any());
    }

    /**
     * Undoing the approval projects from the submitted values: the expected amount, not the (now zero) approved one.
     */
    @Test
    void undoApproval_ShouldRemoveTheStoredModelBeforeWritingTheSubmittedStateProjection() {
        final WorkingCapitalLoan loan = notYetDisbursedLoan();
        when(loan.isSubmittedAndPendingApproval()).thenReturn(true);
        when(loan.getApprovedPrincipal()).thenReturn(BigDecimal.ZERO);
        when(loan.getLoanProductRelatedDetails().getDiscountProposed()).thenReturn(BigDecimal.ZERO);

        service.regenerateAmortizationScheduleOnUndoApproval(loan);

        final InOrder order = inOrder(scheduleRepositoryWrapper);
        order.verify(scheduleRepositoryWrapper).removeModel(LOAN_ID);
        final ArgumentCaptor<ProjectedAmortizationScheduleModel> model = ArgumentCaptor.forClass(ProjectedAmortizationScheduleModel.class);
        order.verify(scheduleRepositoryWrapper).writeModel(eq(loan), model.capture());
        assertEquals(0, new BigDecimal("9000").compareTo(model.getValue().netDisbursementAmount().getAmount()));
    }

    /** A calculable TPV loan with one tranche expected on 1 January 2026 for 9000, as submitted. */
    private static WorkingCapitalLoan notYetDisbursedLoan() {
        final WorkingCapitalLoan loan = loan(WorkingCapitalPaymentAmountCalculationStrategy.TPV, new BigDecimal("100000"),
                new BigDecimal("18"));
        when(loan.getId()).thenReturn(LOAN_ID);
        when(loan.getLoanProductRelatedDetails().getAmortizationType()).thenReturn(WorkingCapitalAmortizationType.EIR);
        final WorkingCapitalLoanDisbursementDetails detail = mock(WorkingCapitalLoanDisbursementDetails.class);
        when(detail.getExpectedDisbursementDate()).thenReturn(LocalDate.of(2026, 1, 1));
        when(detail.getExpectedAmount()).thenReturn(new BigDecimal("9000"));
        when(loan.getDisbursementDetails()).thenReturn(List.of(detail));
        return loan;
    }

    /** A loan whose product carries no default for any strategy input, so only the loan's own values count. */
    private static WorkingCapitalLoan loan(final WorkingCapitalPaymentAmountCalculationStrategy strategy,
            final BigDecimal totalPaymentVolume, final BigDecimal periodPaymentRate) {
        final WorkingCapitalLoanProductRelatedDetails loanDetails = mock(WorkingCapitalLoanProductRelatedDetails.class);
        when(loanDetails.getPaymentAmountCalculationStrategy()).thenReturn(strategy);
        when(loanDetails.getPeriodPaymentRate()).thenReturn(periodPaymentRate);
        when(loanDetails.getNpvDayCount()).thenReturn(360);
        when(loanDetails.getDiscount()).thenReturn(new BigDecimal("1000"));
        final WorkingCapitalLoanProduct product = mock(WorkingCapitalLoanProduct.class);
        when(product.getRelatedDetail()).thenReturn(mock(WorkingCapitalLoanProductRelatedDetail.class));
        when(product.getCurrency()).thenReturn(new MonetaryCurrency("EUR", 2, null));
        final WorkingCapitalLoan loan = mock(WorkingCapitalLoan.class);
        when(loan.getLoanProductRelatedDetails()).thenReturn(loanDetails);
        when(loan.getLoanProduct()).thenReturn(product);
        when(loan.getTotalPaymentVolume()).thenReturn(totalPaymentVolume);
        return loan;
    }
}
