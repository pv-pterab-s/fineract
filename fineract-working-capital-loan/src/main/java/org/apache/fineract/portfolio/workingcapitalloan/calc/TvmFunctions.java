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
package org.apache.fineract.portfolio.workingcapitalloan.calc;

import java.math.BigDecimal;
import java.math.MathContext;
import java.util.List;

/**
 * Time Value of Money (TVM) utility functions for working capital loan calculations.
 *
 * <ul>
 * <li>{@link #rate} — periodic interest rate via Newton-Raphson (Excel RATE equivalent), for a uniform annuity</li>
 * <li>{@link #irr} — internal rate of return via Newton-Raphson (Excel IRR equivalent), for an arbitrary cash-flow
 * series (e.g. a schedule whose final payment is a smaller remainder)</li>
 * <li>{@link #discountFactor} — present value discount factor: {@code 1 / (1 + r)^days}</li>
 * </ul>
 */
public final class TvmFunctions {

    private static final int MAX_ITERATIONS = 500;
    private static final BigDecimal TOLERANCE = new BigDecimal("1E-12");
    private static final BigDecimal DEFAULT_GUESS = new BigDecimal("0.01");
    private static final BigDecimal MIN_GUESS = new BigDecimal("1E-9");
    private static final BigDecimal MAX_GUESS = new BigDecimal("0.1");
    private static final BigDecimal TWO = BigDecimal.valueOf(2);

    private TvmFunctions() {}

    /**
     * Solves for the periodic interest rate in the present-value annuity equation. Equivalent to Excel
     * {@code RATE(nper, pmt, pv)} with {@code fv=0, type=0}.
     *
     * <p>
     * Finds {@code r} satisfying: {@code pv·(1+r)^n + pmt·((1+r)^n − 1)/r = 0}
     *
     * <p>
     * Initial guess is derived via linear approximation: {@code r ≈ 2·(pmt·n + pv) / (pv·n)}
     *
     * @param nper
     *            number of periods (must be positive)
     * @param pmt
     *            payment per period (negative = outgoing cash flow)
     * @param pv
     *            present value (positive = loan disbursement)
     * @param mc
     *            math context for precision
     * @return the periodic interest rate
     * @throws IllegalArgumentException
     *             if nper &lt;= 0
     * @throws IllegalStateException
     *             if Newton-Raphson does not converge
     */
    public static BigDecimal rate(final int nper, final BigDecimal pmt, final BigDecimal pv, final MathContext mc) {
        return rate(nper, pmt, pv, estimateInitialGuess(nper, pmt, pv, mc), mc);
    }

    /**
     * Solves for the periodic interest rate with an explicit initial guess.
     *
     * @see #rate(int, BigDecimal, BigDecimal, MathContext)
     */
    private static BigDecimal rate(final int nper, final BigDecimal pmt, final BigDecimal pv, final BigDecimal guess,
            final MathContext mc) {
        if (nper <= 0) {
            throw new IllegalArgumentException("nper must be positive, got: " + nper);
        }

        final BigDecimal n = BigDecimal.valueOf(nper);

        // Zero-rate case: pv + pmt·n ≈ 0
        if (pv.add(pmt.multiply(n, mc), mc).abs().compareTo(TOLERANCE) < 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal r = guess;

        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
            if (r.signum() == 0) {
                r = TOLERANCE; // nudge away from zero to avoid division by zero
            }

            final BigDecimal onePlusR = BigDecimal.ONE.add(r, mc);
            final BigDecimal compound = onePlusR.pow(nper, mc); // (1+r)^n
            final BigDecimal compoundMinusOne = compound.subtract(BigDecimal.ONE, mc); // (1+r)^n − 1

            // f(r) = pv·(1+r)^n + pmt·((1+r)^n − 1) / r
            final BigDecimal f = pv.multiply(compound, mc).add(pmt.multiply(compoundMinusOne, mc).divide(r, mc));

            // f'(r) = pv·n·(1+r)^(n−1) + pmt·[n·(1+r)^(n−1)·r − ((1+r)^n−1)] / r²
            final BigDecimal dCompound = n.multiply(onePlusR.pow(nper - 1, mc), mc); // n·(1+r)^(n−1)
            final BigDecimal rSquared = r.multiply(r, mc);
            final BigDecimal fPrime = pv.multiply(dCompound, mc)
                    .add(pmt.multiply(dCompound.multiply(r, mc).subtract(compoundMinusOne, mc), mc).divide(rSquared, mc));

            if (fPrime.signum() == 0) {
                throw new IllegalStateException("RATE: zero derivative at iteration " + iter + ", r=" + r);
            }

            final BigDecimal correction = f.divide(fPrime, mc);
            r = r.subtract(correction, mc);

            if (correction.abs().compareTo(TOLERANCE) < 0) {
                return r;
            }
        }

        throw new IllegalStateException("RATE did not converge after " + MAX_ITERATIONS + " iterations");
    }

    /**
     * Solves for the internal rate of return, deriving the initial Newton-Raphson guess from the cash-flow series via
     * {@link #estimateInitialGuess} (day-0 flow as the present value, the first payment as the representative periodic
     * payment). This avoids running a full uniform-annuity {@link #rate} solve purely to seed the IRR search — the
     * linear estimate is already the point that solve would start from, and the IRR sits close to it.
     *
     * @see #irr(List, BigDecimal, MathContext)
     */
    public static BigDecimal irr(final List<BigDecimal> cashFlows, final MathContext mc) {
        if (cashFlows == null || cashFlows.size() < 2) {
            throw new IllegalArgumentException("cashFlows must contain at least two entries");
        }
        final int nper = cashFlows.size() - 1;
        final BigDecimal pv = cashFlows.get(0).negate();
        final BigDecimal pmt = cashFlows.get(1).negate();
        return irr(cashFlows, estimateInitialGuess(nper, pmt, pv, mc), mc);
    }

    /**
     * Solves for the internal rate of return of an arbitrary cash-flow series. Equivalent to Excel
     * {@code IRR(values, guess)}.
     *
     * <p>
     * Finds {@code r} satisfying: {@code Σ cf[k] / (1 + r)^k = 0} for {@code k = 0 .. cashFlows.size()-1}, where
     * {@code cf[0]} is the day-0 flow (typically the negated outstanding balance).
     *
     * <p>
     * Unlike {@link #rate}, this does not assume a uniform payment, so it correctly handles a schedule whose final
     * payment is a smaller remainder. Seed the search with the uniform-annuity {@link #rate} result (mirrors the Excel
     * {@code IRR(range, RATE(...))} pattern) for fast, stable convergence.
     *
     * @param cashFlows
     *            the cash-flow series, index 0 = day-0 flow; must contain at least one sign change
     * @param guess
     *            the initial Newton-Raphson guess (e.g. the uniform-annuity rate)
     * @param mc
     *            math context for precision
     * @return the periodic internal rate of return
     * @throws IllegalArgumentException
     *             if {@code cashFlows} is null or has fewer than two entries
     * @throws IllegalStateException
     *             if Newton-Raphson does not converge or hits a zero derivative
     */
    public static BigDecimal irr(final List<BigDecimal> cashFlows, final BigDecimal guess, final MathContext mc) {
        if (cashFlows == null || cashFlows.size() < 2) {
            throw new IllegalArgumentException("cashFlows must contain at least two entries");
        }

        // Zero-rate case: the r→0 limit of the NPV is the plain (undiscounted) sum of the cash flows. When that is
        // ≈ 0 the IRR is 0 (e.g. a no-discount loan whose payments exactly repay the balance). Short-circuit so the
        // result is exactly zero rather than a tiny Newton residual.
        BigDecimal undiscountedSum = BigDecimal.ZERO;
        for (final BigDecimal cf : cashFlows) {
            undiscountedSum = undiscountedSum.add(cf, mc);
        }
        if (undiscountedSum.abs().compareTo(TOLERANCE) < 0) {
            return BigDecimal.ZERO;
        }

        BigDecimal r = guess;

        for (int iter = 0; iter < MAX_ITERATIONS; iter++) {
            if (r.signum() == 0) {
                r = TOLERANCE; // nudge away from zero to avoid division by zero
            }

            final BigDecimal onePlusR = BigDecimal.ONE.add(r, mc);

            // f(r) = Σ cf[k] / (1+r)^k
            // f'(r) = Σ −k·cf[k] / (1+r)^(k+1)
            BigDecimal f = BigDecimal.ZERO;
            BigDecimal fPrime = BigDecimal.ZERO;
            BigDecimal discount = BigDecimal.ONE; // (1+r)^-k, starts at k=0
            for (int k = 0; k < cashFlows.size(); k++) {
                final BigDecimal cf = cashFlows.get(k);
                f = f.add(cf.multiply(discount, mc), mc);
                if (k > 0) {
                    // −k·cf / (1+r)^(k+1) = −k·cf · discount / (1+r)
                    final BigDecimal term = BigDecimal.valueOf(k).multiply(cf, mc).multiply(discount, mc).divide(onePlusR, mc);
                    fPrime = fPrime.subtract(term, mc);
                }
                discount = discount.divide(onePlusR, mc);
            }

            if (fPrime.signum() == 0) {
                throw new IllegalStateException("IRR: zero derivative at iteration " + iter + ", r=" + r);
            }

            final BigDecimal correction = f.divide(fPrime, mc);
            r = r.subtract(correction, mc);

            if (correction.abs().compareTo(TOLERANCE) < 0) {
                return r;
            }
        }

        throw new IllegalStateException("IRR did not converge after " + MAX_ITERATIONS + " iterations");
    }

    /**
     * Linear approximation for the initial Newton-Raphson guess: {@code r ≈ 2·(pmt·n + pv) / (pv·n)}.
     *
     * <p>
     * When total payments exceed the present value (typical for loans with origination fees), the formula yields a
     * negative estimate. Its <em>absolute</em> value is still a good approximation of the periodic rate — it equals
     * {@code 2·interest / (pv·n)} — so we return {@code |estimate|} instead of a fixed default. This avoids
     * catastrophic divergence in Newton-Raphson when {@code nper} is large (e.g., daily-payment loans with thousands of
     * periods), where the old default of 0.01 caused {@code (1+0.01)^nper} to explode.
     */
    private static BigDecimal estimateInitialGuess(final int nper, final BigDecimal pmt, final BigDecimal pv, final MathContext mc) {
        final BigDecimal n = BigDecimal.valueOf(nper);
        final BigDecimal pvTimesN = pv.multiply(n, mc);
        if (pvTimesN.signum() == 0) {
            return DEFAULT_GUESS;
        }
        final BigDecimal estimate = pmt.multiply(n, mc).add(pv, mc).multiply(TWO, mc).divide(pvTimesN, mc);
        if (estimate.signum() == 0) {
            return DEFAULT_GUESS;
        }
        return estimate.abs().max(MIN_GUESS);
    }

    /**
     * Computes the discount factor: {@code 1 / (1 + eir)^days}.
     *
     * @param eir
     *            effective interest rate per period
     * @param days
     *            number of periods to discount
     * @param mc
     *            math context for precision
     * @return the discount factor (1.0 when days=0)
     * @throws IllegalArgumentException
     *             if days is negative or exceeds {@link Integer#MAX_VALUE}
     */
    public static BigDecimal discountFactor(final BigDecimal eir, final long days, final MathContext mc) {
        if (days == 0) {
            return BigDecimal.ONE;
        }
        if (days < 0 || days > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("days must be in [0, " + Integer.MAX_VALUE + "], got: " + days);
        }
        return BigDecimal.ONE.divide(BigDecimal.ONE.add(eir, mc).pow((int) days, mc), mc);
    }
}
