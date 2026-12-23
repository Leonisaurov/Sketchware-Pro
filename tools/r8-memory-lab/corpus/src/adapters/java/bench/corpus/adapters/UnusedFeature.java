package bench.corpus.adapters;

public final class UnusedFeature {
    public String neverCalled(String input) {
        return input + "-unused";
    }
}