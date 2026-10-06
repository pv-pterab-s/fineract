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

import org.apache.fineract.portfolio.workingcapitalloan.domain.WorkingCapitalLoan;

/**
 * Puts a loan whose disbursement is being undone back on a clean slate: everything the loan accumulated because it was
 * active is discarded, so it is indistinguishable from a loan that was approved and never disbursed, and a later
 * re-disbursement builds its schedules afresh instead of inheriting periods anchored on the undone disbursement.
 */
public interface WorkingCapitalLoanUndoDisbursalCleanupService {

    /**
     * Deletes the breach schedule, the delinquency range schedule and its tags, the breach, delinquency and near breach
     * actions, and the period payment rate changes of the loan, then replaces the amortization schedule with one
     * projected from the approved state. Must run after the loan is back in approved status with its disbursement
     * details cleared, because the amortization projection reads that state.
     */
    void discardDisbursementDerivedState(WorkingCapitalLoan loan);
}
