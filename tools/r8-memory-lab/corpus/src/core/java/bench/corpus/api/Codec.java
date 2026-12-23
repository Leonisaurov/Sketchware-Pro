package bench.corpus.api;

import bench.corpus.model.Record;

public interface Codec {
    String encode(Record record);
}