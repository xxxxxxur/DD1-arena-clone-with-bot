package com.circus.bot.stochastic;

/**
 * Closed interval {@code [lower, upper]} bounding the finite-depth Expectiminimax value
 * of a state or action.
 *
 * Strictly distinguishes provable mathematical bounds from heuristic point estimates.
 */
public record ValueInterval(double lower, double upper) {
    public static final double EPS = 1e-9;

    public ValueInterval {
        if (lower > upper + EPS) {
            throw new IllegalArgumentException("Invalid ValueInterval: lower=" + lower + " > upper=" + upper);
        }
        if (lower > upper) {
            double mid = 0.5 * (lower + upper);
            lower = mid;
            upper = mid;
        }
    }

    public static ValueInterval exact(double value) {
        return new ValueInterval(value, value);
    }

    public double width() {
        return Math.max(0.0, upper - lower);
    }

    public double midpoint() {
        return 0.5 * (lower + upper);
    }

    public boolean isExact() {
        return width() <= EPS;
    }

    public boolean contains(double v) {
        return v >= lower - EPS && v <= upper + EPS;
    }

    public ValueInterval intersect(ValueInterval other) {
        double lo = Math.max(this.lower, other.lower);
        double hi = Math.min(this.upper, other.upper);
        if (lo > hi) {
            // Conservatively widen to avoid numerical inversion
            return new ValueInterval(Math.min(lo, hi), Math.max(lo, hi));
        }
        return new ValueInterval(lo, hi);
    }

    public ValueInterval shift(double delta) {
        return new ValueInterval(lower + delta, upper + delta);
    }

    @Override
    public String toString() {
        return String.format("[%.2f, %.2f] (w=%.2f)", lower, upper, width());
    }
}
