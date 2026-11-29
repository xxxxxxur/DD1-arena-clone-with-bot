package com.circus.bot.stochastic;

/**
 * Epistemically typed search value that strictly distinguishes exact values,
 * lower/upper search bounds, heuristic multi-ply evaluations, shallow leaf evaluations,
 * and unexpanded/aborted evaluations.
 *
 * Prevents fail-low / fail-high bounds or aborted probes from ever polluting PV ordering
 * or exact Transposition Table entries.
 */
public record SearchValue(
        double value,
        ValueKind kind,
        int depth,
        ExactTransitionEngine.ModelFidelity fidelity
) {
    public enum ValueKind {
        /** Exact finite-depth Expectiminimax value under {@link #fidelity}. */
        EXACT,
        /** Mathematically valid lower bound (e.g. beta cutoff). */
        LOWER_BOUND,
        /** Mathematically valid upper bound (e.g. alpha cutoff). */
        UPPER_BOUND,
        /** Multi-ply Alpha-Beta / Quiescence heuristic evaluation (not a strict bound). */
        HEURISTIC_DEEP,
        /** Deterministic 0-ply leaf evaluation. */
        SHALLOW_LEAF,
        /** Evaluation not yet performed or aborted by timeout. */
        UNEXPANDED
    }

    public static SearchValue shallow(double v, ExactTransitionEngine.ModelFidelity fidelity) {
        return new SearchValue(v, ValueKind.SHALLOW_LEAF, 0, fidelity);
    }

    public static SearchValue heuristicDeep(double v, int depth, ExactTransitionEngine.ModelFidelity fidelity) {
        return new SearchValue(v, ValueKind.HEURISTIC_DEEP, depth, fidelity);
    }

    public static SearchValue exact(double v, int depth, ExactTransitionEngine.ModelFidelity fidelity) {
        return new SearchValue(v, ValueKind.EXACT, depth, fidelity);
    }

    public static SearchValue unexpanded(ExactTransitionEngine.ModelFidelity fidelity) {
        return new SearchValue(Double.NaN, ValueKind.UNEXPANDED, -1, fidelity);
    }

    public boolean isPointEstimate() {
        return kind == ValueKind.EXACT || kind == ValueKind.HEURISTIC_DEEP || kind == ValueKind.SHALLOW_LEAF;
    }

    public boolean isStrictBound() {
        return kind == ValueKind.EXACT || kind == ValueKind.LOWER_BOUND || kind == ValueKind.UPPER_BOUND;
    }
}
