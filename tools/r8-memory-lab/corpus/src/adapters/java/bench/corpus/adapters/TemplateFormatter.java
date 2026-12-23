package bench.corpus.adapters;

import java.util.Collections;
import java.util.HashMap;
import java.util.Map;

import org.apache.commons.text.StringSubstitutor;

final class TemplateFormatter {
    String format(String name) {
        Map<String, String> values = new HashMap<>();
        values.put("name", new RetainedButObfuscatable().format(name));
        return new StringSubstitutor(Collections.unmodifiableMap(values)).replace("user=${name}");
    }
}