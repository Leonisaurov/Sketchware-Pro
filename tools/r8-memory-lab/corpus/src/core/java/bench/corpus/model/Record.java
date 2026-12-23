package bench.corpus.model;

import androidx.annotation.NonNull;

public abstract class Record {
    private final String name;

    protected Record(@NonNull String name) {
        this.name = name;
    }

    @NonNull
    public String name() {
        return name;
    }
}