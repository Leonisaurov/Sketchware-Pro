import java.io.IOException;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordedMethod;
import jdk.jfr.consumer.RecordedStackTrace;
import jdk.jfr.consumer.RecordingFile;

public final class JfrAllocationStackReport {
    private static final String ALLOCATION_EVENT = "jdk.ObjectAllocationSample";
    private static final String IDENTITY_MAP = "java.util.IdentityHashMap";
    private static final String SET_FROM_MAP = "java.util.Collections$SetFromMap";
    private static final String R8_PACKAGE = "com.android.tools.r8.";

    private static final class Aggregate {
        private long samples;
        private long weight;

        private void add(long sampleWeight) {
            samples++;
            weight += sampleWeight;
        }
    }

    public static void main(String[] args) throws IOException {
        if (args.length != 1 && args.length != 2) {
            System.err.println("Usage: JfrAllocationStackReport <recording.jfr> [candidate.jfr]");
            System.exit(2);
        }
        if (args.length == 1) {
            analyze("recording", Path.of(args[0]));
            return;
        }
        analyze("baseline", Path.of(args[0]));
        analyze("candidate", Path.of(args[1]));
    }

    private static void analyze(String label, Path path) throws IOException {
        Map<String, Aggregate> byClass = new HashMap<>();
        Map<String, Aggregate> identityCollectionsByR8Stack = new HashMap<>();
        Map<String, Aggregate> selectedCollectionsByR8Stack = new HashMap<>();
        Map<String, Aggregate> selectedArraysByR8Stack = new HashMap<>();
        long totalSamples = 0;
        long totalWeight = 0;
        long identityMapSamples = 0;
        long identityMapWeight = 0;

        try (RecordingFile recording = new RecordingFile(path)) {
            while (recording.hasMoreEvents()) {
                RecordedEvent event = recording.readEvent();
                if (!ALLOCATION_EVENT.equals(event.getEventType().getName())) {
                    continue;
                }
                long weight = event.getLong("weight");
                String className = event.getClass("objectClass").getName();
                totalSamples++;
                totalWeight += weight;
                byClass.computeIfAbsent(className, ignored -> new Aggregate()).add(weight);

                if (IDENTITY_MAP.equals(className)) {
                    identityMapSamples++;
                    identityMapWeight += weight;
                }
                if (IDENTITY_MAP.equals(className) || SET_FROM_MAP.equals(className)) {
                    String r8Stack = firstR8Stack(event.getStackTrace());
                    if (r8Stack != null) {
                        String key = className + " | " + r8Stack;
                        identityCollectionsByR8Stack
                                .computeIfAbsent(key, ignored -> new Aggregate())
                                .add(weight);
                    }
                }
                if (isSelectedCollection(className)) {
                    String r8Stack = firstR8Stack(event.getStackTrace());
                    if (r8Stack != null) {
                        String key = className + " | " + r8Stack;
                        selectedCollectionsByR8Stack
                                .computeIfAbsent(key, ignored -> new Aggregate())
                                .add(weight);
                    }
                }
                if (isSelectedArray(className)) {
                    String r8Stack = firstR8Stack(event.getStackTrace());
                    if (r8Stack != null) {
                        String key = className + " | " + r8Stack;
                        selectedArraysByR8Stack
                                .computeIfAbsent(key, ignored -> new Aggregate())
                                .add(weight);
                    }
                }
            }
        }

        System.out.printf(
                "%s: samples=%d sampled_weight=%d IdentityHashMap_samples=%d "
                        + "IdentityHashMap_weight=%d IdentityHashMap_share=%.3f%%%n",
                label,
                totalSamples,
                totalWeight,
                identityMapSamples,
                identityMapWeight,
                percentage(identityMapWeight, totalWeight));
        System.out.println(label + " top allocation classes:");
        printTop(byClass, totalWeight, 12);
        System.out.println(label + " IdentityHashMap/SetFromMap allocations by first R8 stack:");
        printTop(identityCollectionsByR8Stack, totalWeight, 20);
        System.out.println(label + " IndexedItemTransaction collection allocations:");
        printMatching(identityCollectionsByR8Stack, totalWeight, "IndexedItemTransaction");
        System.out.println(label + " selected collection/keep-info allocations by R8 stack "
                + "(sampled weight, not exact allocation totals):");
        printTop(selectedCollectionsByR8Stack, totalWeight, 30);
        System.out.println(label + " selected array allocations by R8 stack "
                + "(sampled weight, not exact allocation totals):");
        printTop(selectedArraysByR8Stack, totalWeight, 30);
    }

    private static boolean isSelectedCollection(String className) {
        return className.equals("java.util.HashSet")
                || className.startsWith("java.util.HashMap")
                || className.startsWith("java.util.concurrent.ConcurrentHashMap")
                || className.equals("java.util.IdentityHashMap")
                || className.startsWith("com.android.tools.r8.shaking.KeepAnnotationCollectionInfo")
                || className.equals("com.android.tools.r8.utils.collections.SingletonIdentitySet");
    }

    private static boolean isSelectedArray(String className) {
        return className.equals("[Ljava.lang.Object;")
                || className.equals("[B")
                || className.equals("[I")
                || className.equals("[Ljava.util.HashMap$Node;");
    }

    private static String firstR8Stack(RecordedStackTrace stackTrace) {
        if (stackTrace == null) {
            return null;
        }
        StringBuilder result = new StringBuilder();
        int r8Frames = 0;
        for (RecordedFrame frame : stackTrace.getFrames()) {
            RecordedMethod method = frame.getMethod();
            String className = method.getType().getName();
            if (!className.startsWith(R8_PACKAGE)) {
                continue;
            }
            if (r8Frames > 0) {
                result.append(" <- ");
            }
            result.append(className).append('.').append(method.getName());
            if (++r8Frames == 3) {
                break;
            }
        }
        return r8Frames == 0 ? null : result.toString();
    }

    private static void printTop(Map<String, Aggregate> aggregates, long totalWeight, int limit) {
        List<Map.Entry<String, Aggregate>> entries = aggregates.entrySet().stream()
                .sorted(Comparator.comparingLong((Map.Entry<String, Aggregate> entry) ->
                        entry.getValue().weight).reversed())
                .limit(limit)
                .toList();
        for (Map.Entry<String, Aggregate> entry : entries) {
            printAggregate(entry, totalWeight);
        }
    }

    private static void printMatching(
            Map<String, Aggregate> aggregates, long totalWeight, String match) {
        List<Map.Entry<String, Aggregate>> entries = aggregates.entrySet().stream()
                .filter(entry -> entry.getKey().contains(match))
                .sorted(Comparator.comparingLong((Map.Entry<String, Aggregate> entry) ->
                        entry.getValue().weight).reversed())
                .toList();
        if (entries.isEmpty()) {
            System.out.println("  none");
            return;
        }
        for (Map.Entry<String, Aggregate> entry : entries) {
            printAggregate(entry, totalWeight);
        }
    }

    private static void printAggregate(Map.Entry<String, Aggregate> entry, long totalWeight) {
        Aggregate aggregate = entry.getValue();
        System.out.printf("  samples=%d weight=%d share=%.3f%% %s%n",
                aggregate.samples,
                aggregate.weight,
                percentage(aggregate.weight, totalWeight),
                entry.getKey());
    }

    private static double percentage(long value, long total) {
        return total == 0 ? 0 : value * 100.0 / total;
    }
}