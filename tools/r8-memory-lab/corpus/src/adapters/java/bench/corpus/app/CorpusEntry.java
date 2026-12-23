package bench.corpus.app;

import bench.corpus.api.Codec;
import bench.corpus.model.UserRecord;

public final class CorpusEntry {
    private static final String REFLECTED_CODEC = "bench.corpus.adapters.ReflectedCodec";

    private CorpusEntry() {
    }

    public static String run(String name) throws ReflectiveOperationException {
        Class<?> implementation = Class.forName(REFLECTED_CODEC);
        Codec codec = (Codec) implementation.getDeclaredConstructor().newInstance();
        return codec.encode(new UserRecord(name));
    }
}