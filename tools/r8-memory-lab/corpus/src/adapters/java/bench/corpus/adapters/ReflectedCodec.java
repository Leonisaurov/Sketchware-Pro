package bench.corpus.adapters;

import androidx.annotation.Keep;
import bench.corpus.api.Codec;
import bench.corpus.model.Record;

@Keep
public final class ReflectedCodec extends BaseCodec implements Codec {
    @Override
    public String encode(Record record) {
        return new TemplateFormatter().format(record.name());
    }
}